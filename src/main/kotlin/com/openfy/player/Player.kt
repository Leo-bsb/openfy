package com.openfy.player

import com.openfy.core.DjMixer
import com.openfy.core.MixPlan
import com.openfy.core.RadioList
import com.openfy.core.RadioPage
import com.openfy.core.Recommender
import com.openfy.core.RepeatMode
import com.openfy.core.SessionCodec
import com.openfy.core.Track
import com.openfy.data.Db
import com.openfy.data.StreamServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Fila + estado de reproducao. Dois mpv (A/B) permitem crossfade real: o proximo
 * e pré-carregado mudo no standby e, no fim, os volumes se cruzam por alguns
 * segundos. O "active" e quem manda no estado/UI; o outro fica de standby.
 */
class Player(
    private val mpvA: Mpv,
    private val mpvB: Mpv,
    private val stream: StreamServer,
    private val db: Db,
    private val scope: CoroutineScope,
) {

    val queue = MutableStateFlow<List<Track>>(emptyList())
    val index = MutableStateFlow(-1)
    val current = MutableStateFlow<Track?>(null)
    val playing = MutableStateFlow(false)
    val position = MutableStateFlow(0.0)
    val duration = MutableStateFlow(0.0)
    val volume = MutableStateFlow(80)
    val shuffle = MutableStateFlow(false)
    val repeat = MutableStateFlow(RepeatMode.OFF)
    val busy = MutableStateFlow(false)
    val error = MutableStateFlow<String?>(null)
    val likedIds = MutableStateFlow<Set<String>>(emptySet())
    val radioActive = MutableStateFlow(false)
    val radioLoading = MutableStateFlow(false)
    val queueTitle = MutableStateFlow("")
    val radioSeedTrack = MutableStateFlow<Track?>(null)

    /** Lista temporária da rádio: existe antes de virar fila. */
    val radioTracks = MutableStateFlow<List<Track>>(emptyList())
    val radioTitle = MutableStateFlow("")
    val radioPreparing = MutableStateFlow(false)
    val autoplayRadio = MutableStateFlow(true)
    val eqEnabled = MutableStateFlow(false)
    val eqGains = MutableStateFlow(List(EQ_FREQS.size) { 0 })
    private var eqApplyJob: Job? = null
    val crossfadeSeconds = MutableStateFlow(0)
    val crossfading = MutableStateFlow(false)
    /** true quando o mpv esta sem buffer (rebuffer); nao e pausa do usuario. */
    val buffering = MutableStateFlow(false)

    /** Modo DJ: beatmatch (N2) + fade inteligente (N1). */
    val djMode = MutableStateFlow(false)
    /** Ultimo plano aplicado, para a UI mostrar o que o mix esta fazendo. */
    val djLabel = MutableStateFlow("")

    /** Fornecido pelo AppController: busca mais faixas da radio a partir do token. */
    var radioSource: (suspend (String) -> RadioPage?)? = null

    /** Inicia uma radio a partir de um videoId (usado no fim da fila). */
    var radioStarter: (suspend (String) -> RadioPage?)? = null
    private var radioContinuation: String? = null
    private var radioTracksContinuation: String? = null

    /** Avisa que fila/posição mudaram; o AppController empurra o handoff. */
    var onSessionChanged: (() -> Unit)? = null

    /** Avisa que uma escuta foi finalizada (recap/histórico podem atualizar). */
    var onPlayFinished: (() -> Unit)? = null

    @Volatile private var active: Mpv = mpvA
    private fun standby(): Mpv = if (active === mpvA) mpvB else mpvA

    /** Restauracao de sessao: carrega pausado na posicao salva. */
    private var pendingPause = false
    /** Ignora eventos de pause atrasados logo apos carregar/trocar de faixa. */
    private var ignorePauseUntil = 0L
    private var lastPositionSave = 0L
    private var shuffleSnapshotQueue: List<Track>? = null
    private var shuffleSnapshotIndex = -1

    // evento de escuta ativo (telemetria/recap)
    private var activeEventSeq = -1L
    private var activeEventTrack: Track? = null
    private val historyJobs = java.util.concurrent.ConcurrentLinkedQueue<Job>()
    private var queueOrigin = "desktop"
    private var queueContextId: String? = null
    private var queueContextTitle = ""
    private var radioStartIndex = -1
    private var radioEpoch = 0L
    private var radioJob: Job? = null
    private var pendingRadioAdvance = false
    private var radioEmptyPages = 0
    private var autoplaySuppressed = false
    private val recommender = Recommender(db)

    // crossfade
    private var crossfadeJob: Job? = null
    private var crossfadePrepared = false
    private var crossfadeReady = false
    private var crossfadeActive = false
    private var crossfadeOld: Mpv? = null
    private var crossfadePreparedIndex = -1
    private var crossfadePreparedTrack: Track? = null
    private var crossfadeDuration = 0.0
    private var crossfadePlan: MixPlan? = null

    // Modo DJ: filtros por player (bass swap), tempo do beatmatch e cache de grades.
    private var djFilterA: String? = null
    private var djFilterB: String? = null
    private var speedA = 1.0
    private var speedB = 1.0
    private var speedJob: Job? = null
    private val gridService = BeatGridService(db, scope)

    /** Evita a tela presa em "carregando": recarrega uma vez e desiste com aviso. */
    private var loadWatchdog: Job? = null

    /** Aquecimento da URL da faixa anterior (nao disputa a extracao da atual). */
    private var prefetchPreviousJob: Job? = null

    /** Religacao do mpv quando o IPC cai no meio de uma faixa. */
    @Volatile private var shuttingDown = false
    private var recovering = false
    private var recoverAttempts = 0

    /** Uma segunda chance quando a URL do stream falha logo apos comecar. */
    private var failedTrackId: String? = null
    private var failureRetryJob: Job? = null

    init {
        scope.launch { observeMpv() }
        restoreEq()
        crossfadeSeconds.value = db.get("playback.crossfade")?.toIntOrNull()?.coerceIn(0, 15) ?: 0
        djMode.value = runCatching {
            db.get("playback.dj")?.toBooleanStrict()
        }.getOrNull() ?: false
        autoplayRadio.value = runCatching {
            db.get("playback.autoplayRadio")?.toBooleanStrict()
        }.getOrNull() ?: true
    }

    fun start() {
        active.start()
    }

    private suspend fun observeMpv() {
        scope.launch { mpvA.events.collect { event -> handleEvent(mpvA, event) } }
        scope.launch { mpvB.events.collect { event -> handleEvent(mpvB, event) } }
    }

    private fun handleEvent(source: Mpv, event: Mpv.Event) {
        if (source !== active) {
            // Eventos do standby so importam para preparar o crossfade.
            if (crossfadePrepared) {
                when (event) {
                    is Mpv.Event.Started -> {
                        source.pause(true)
                        crossfadeReady = true
                        if (event.duration > 0) crossfadeDuration = event.duration
                    }
                    else -> Unit
                }
            }
            return
        }

        when (event) {
            is Mpv.Event.Time -> {
                position.value = event.position
                if (event.duration > 0) duration.value = event.duration
                if (event.position > 10.0 && failedTrackId != null) failedTrackId = null
                if (event.position > 0) {
                    busy.value = false
                    cancelLoadWatchdog()
                }
                // So considera a religacao bem-sucedida quando o audio avancou
                // de verdade; assim um loop de crash do mpv nao fica infinito.
                if (event.position > 1.0) recoverAttempts = 0
                checkCrossfade(event.position)
                val now = System.currentTimeMillis()
                if (now - lastPositionSave > 5000) {
                    lastPositionSave = now
                    save()
                }
            }
            is Mpv.Event.Buffering -> {
                buffering.value = event.active
                if (event.active) {
                    // Nao e pausa do usuario: o mpv so esta sem buffer. O log
                    // deixa isso visivel nos relatos de "pausou sozinho".
                    com.openfy.core.Log.write("player: buffering (cache vazio)")
                }
            }
            is Mpv.Event.Started -> {
                buffering.value = false
                if (event.duration > 0) {
                    duration.value = event.duration
                    persistDuration(event.duration)
                }
                if (pendingPause) {
                    pendingPause = false
                    source.pause(true)
                    playing.value = false
                } else {
                    playing.value = true
                }
                busy.value = false
                cancelLoadWatchdog()
                if (error.value != null) error.value = null
            }
            is Mpv.Event.Paused -> {
                // Eventos do pipe podem chegar depois da troca de faixa (o mpv
                // emite pause do standby/crossfade). Ignorar por uma janela
                // curta evita a UI mostrar "pausado" e cancelar o fade sem o
                // usuario ter pausado nada.
                if (event.paused && System.currentTimeMillis() < ignorePauseUntil) return
                playing.value = !event.paused
                if (event.paused) cancelCrossfade()
            }
            is Mpv.Event.Volume -> {
                if (!crossfadeActive) volume.value = event.value
            }
            is Mpv.Event.Ended -> {
                busy.value = false
                finishActive(completed = true, skipped = false)
                onEnded()
            }
            is Mpv.Event.Failed -> {
                cancelCrossfade()
                cancelLoadWatchdog()
                finishActive(completed = false, skipped = true)
                busy.value = false
                playing.value = false
                val track = current.value
                val title = track?.title ?: "faixa"
                com.openfy.core.Log.write("player: falha ao tocar ${track?.id}: ${event.reason}")
                // O stream local costuma falhar quando a URL extraida venceu ou
                // veio truncada. O StreamServer ja descarta o cache; damos uma
                // segunda chance antes de mostrar erro ao usuario.
                if (track != null && track.id != failedTrackId) {
                    failedTrackId = track.id
                    error.value = "Conexão instável. Tentando de novo…"
                    failureRetryJob?.cancel()
                    val resumeAt = position.value.coerceAtLeast(0.0)
                    failureRetryJob = scope.launch {
                        delay(700)
                        if (current.value?.id == track.id) {
                            com.openfy.core.Log.write(
                                "player: repetindo ${track.id} apos falha em ${resumeAt.toInt()}s"
                            )
                            // Retoma no ponto em que a URL caiu; reiniciar do zero
                            // parecia "a musica voltou/pausou sozinha".
                            load(track, resetPlay = false, startAt = resumeAt)
                        }
                    }
                    return
                }
                failedTrackId = null
                error.value = "Não foi possível tocar \"$title\"."
            }
            Mpv.Event.Closed -> {
                cancelCrossfade()
                busy.value = false
                buffering.value = false
                if (shuttingDown) {
                    finishActive(completed = false, skipped = true)
                    playing.value = false
                    return
                }
                val track = current.value
                if (recovering) return
                // O processo/Ipc do mpv caiu com musica no ar: religa e retoma
                // do ponto atual em vez de deixar tudo parado sem aviso.
                if (track != null && playing.value && recoverAttempts < 2) {
                    recoverPlayback(track)
                    return
                }
                finishActive(completed = false, skipped = true)
                playing.value = false
            }
        }
    }

    private fun onEnded() {
        val mode = repeat.value
        if (mode == RepeatMode.ONE) {
            current.value?.let { load(it, resetPlay = false) }
            return
        }
        next(auto = true)
    }

    private fun startActiveEvent(track: Track) {
        val isRadio = radioStartIndex >= 0 && index.value >= radioStartIndex
        val origin = if (isRadio) "radio" else queueOrigin
        val title = if (isRadio) {
            val seed = radioSeedTrack.value?.title
            if (seed.isNullOrBlank()) "Rádio" else "Rádio: $seed"
        } else {
            queueContextTitle
        }
        activeEventTrack = track
        activeEventSeq = runCatching {
            db.beginPlay(track, origin, queueContextId, title)
        }.getOrDefault(-1L)
    }

    private fun finishActive(
        completed: Boolean,
        skipped: Boolean,
        playedOverrideMs: Long? = null,
    ) {
        val seq = activeEventSeq
        val track = activeEventTrack
        if (seq < 0 || track == null) return
        val totalMs = maxOf(track.durationSec * 1000, (duration.value * 1000).toInt())
        val played = playedOverrideMs
            ?: if (completed) totalMs.toLong() else (position.value * 1000).toLong()
        activeEventSeq = -1
        activeEventTrack = null
        val safePlayed = played.coerceIn(0L, totalMs.toLong()).toInt()
        // A escrita no SQLite nao pode bloquear a thread da UI (que chama
        // load/next). O UPDATE ja e independente; agenda no IO.
        val job = scope.launch(Dispatchers.IO) {
            runCatching { db.finishPlay(seq, safePlayed, completed, skipped, totalMs) }
            runCatching { onPlayFinished?.invoke() }
        }
        historyJobs.add(job)
        job.invokeOnCompletion { historyJobs.remove(job) }
    }

    /** Define o contexto da fila para a UI e para os eventos de escuta. */
    fun setQueueContext(title: String, origin: String = "desktop", contextId: String? = null) {
        queueContextTitle = title
        queueOrigin = origin
        queueContextId = contextId
        queueTitle.value = title
    }

    fun setAutoplayRadio(enabled: Boolean) {
        autoplayRadio.value = enabled
        if (enabled) autoplaySuppressed = false
        scope.launch(Dispatchers.IO) { db.put("playback.autoplayRadio", enabled.toString()) }
    }

    fun next(auto: Boolean = false) {
        val q = queue.value
        if (q.isEmpty()) return
        val nextIndex = index.value + 1
        val nextTrack = q.getOrNull(nextIndex)
        // A proxima faixa ja esta carregada e bufferizada no player standby
        // (preparo do crossfade). Emendar nela e instantaneo; descartar e
        // reextrair do zero era o que causava o atraso de ~3s no botao.
        if (nextTrack != null && crossfadePrepared && crossfadeReady &&
            crossfadePreparedIndex == nextIndex && crossfadePreparedTrack?.id == nextTrack.id
        ) {
            val total = duration.value
            val remaining = (total - position.value).coerceAtLeast(0.0)
            val plan = crossfadePlan ?: mixPlanFor(nextTrack, total, remaining)
            com.openfy.core.Log.write("player: next emendando faixa ja preparada (${nextTrack.id})")
            startCrossfade(
                nextIndex = nextIndex,
                nextTrack = nextTrack,
                remaining = remaining,
                plan = plan,
                fadeOverride = if (auto) null else MANUAL_FADE_SECONDS,
                seekToStart = !auto,
                skipped = !auto,
            )
            return
        }
        cancelCrossfade()
        finishActive(
            completed = duration.value > 0 && position.value >= duration.value * 0.9,
            skipped = duration.value <= 0 || position.value < duration.value * 0.9,
        )
        if (nextIndex > q.lastIndex) {
            if (radioActive.value && repeat.value == RepeatMode.OFF) {
                requestRadioAdvance()
                return
            }
            if (repeat.value == RepeatMode.ALL) {
                index.value = 0
                load(q[0])
                save()
                return
            }
            if (autoplayRadio.value && !autoplaySuppressed) startRadioFromCurrent()
            return
        }
        index.value = nextIndex
        load(nextTrack ?: q[nextIndex])
        save()
    }

    fun previous() {
        cancelCrossfade()
        val q = queue.value
        if (q.isEmpty()) return
        if (position.value > 4.0) {
            active.seekSeconds(0.0)
            return
        }
        if (index.value <= 0) {
            active.seekSeconds(0.0)
            return
        }
        finishActive(completed = false, skipped = true)
        val prev = index.value - 1
        index.value = prev
        load(q[prev])
        save()
    }

    fun togglePlay() {
        val track = current.value ?: return
        if (!active.ready.value) {
            load(track)
            return
        }
        val nowPlaying = playing.value
        if (nowPlaying) {
            cancelCrossfade()
            // Se a faixa ainda esta carregando, o evento Started chegaria
            // depois e sobrescreveria a pausa do usuario com playing=true.
            if (busy.value) pendingPause = true
        } else {
            pendingPause = false
        }
        if (!nowPlaying && activeEventSeq < 0) startActiveEvent(track)
        active.pause(nowPlaying)
        playing.value = !nowPlaying
    }

    fun playNow(tracks: List<Track>, startIndex: Int = 0) {
        if (tracks.isEmpty()) return
        cancelCrossfade()
        stopRadio()
        autoplaySuppressed = false
        queue.value = tracks
        index.value = startIndex.coerceIn(0, tracks.lastIndex)
        // Uma nova fila invalida snapshots antigos; o desligar do shuffle
        // restaura esta mesma ordem em vez da fila de outro contexto.
        if (shuffle.value) {
            shuffleSnapshotQueue = tracks
            shuffleSnapshotIndex = index.value
        }
        load(queue.value[index.value])
        save()
    }

    /** Inicia uma radio ja com a primeira pagina de faixas e o token de continuacao. */
    fun startRadio(tracks: List<Track>, continuation: String?) {
        if (tracks.isEmpty()) return
        stopRadio()
        autoplaySuppressed = false
        cancelCrossfade()
        radioActive.value = true
        radioLoading.value = false
        radioContinuation = continuation
        radioStartIndex = 0
        radioSeedTrack.value = tracks.firstOrNull()
        if (queueContextTitle.isBlank()) setQueueContext("Rádio", "radio", tracks.firstOrNull()?.id)
        queue.value = tracks
        index.value = 0
        if (shuffle.value) {
            shuffleSnapshotQueue = tracks
            shuffleSnapshotIndex = 0
        }
        com.openfy.core.Log.write("player: radio iniciada com ${tracks.size} faixas")
        load(tracks[0])
    }

    /**
     * Monta a lista temporária da rádio sem tocar nada. O usuário decide quando
     * ela vira fila (Tocar/Aleatório) e pode salvar como playlist.
     */
    fun prepareRadio(
        seed: Track,
        title: String,
        starter: (suspend () -> RadioPage?)? = null,
    ) {
        radioTitle.value = title
        radioSeedTrack.value = seed
        radioTracks.value = emptyList()
        radioTracksContinuation = null
        radioPreparing.value = true
        radioEpoch++
        val epoch = radioEpoch
        radioJob?.cancel()
        radioJob = scope.launch {
            val page = runCatching {
                if (starter != null) starter() else radioStarter?.invoke(seed.id)
            }.getOrNull()
            if (epoch != radioEpoch) return@launch
            radioPreparing.value = false
            if (page == null || page.tracks.isEmpty()) {
                radioTracks.value = emptyList()
                return@launch
            }
            val ranked = recommender.rankRadio(
                page.tracks,
                seed,
                emptyList(),
                limit = RadioList.MAX_TRACKS / 2,
                policy = Recommender.DiversityPolicy(recentArtistWindow = 3, maxPerArtist = 2),
            )
            // A propria semente abre a radio (o rankevita repeticoes recentes).
            radioTracks.value = RadioList.merge(listOf(seed), ranked.ifEmpty { page.tracks })
            radioTracksContinuation = page.continuation
            com.openfy.core.Log.write("player: radio pronta com ${radioTracks.value.size} faixas")
        }
    }

    /** Transforma a lista temporária na fila do player. */
    fun playRadio(shuffleTracks: Boolean) {
        val base = RadioList.merge(emptyList(), radioTracks.value)
        if (base.isEmpty()) return
        val seed = radioSeedTrack.value ?: base.first()
        stopRadio()
        autoplaySuppressed = false
        cancelCrossfade()
        val list = if (shuffleTracks) base.shuffled() else base
        radioTracks.value = list
        radioActive.value = true
        radioContinuation = radioTracksContinuation
        radioStartIndex = 0
        radioSeedTrack.value = seed
        setQueueContext(radioTitle.value.ifBlank { "Rádio" }, "radio", seed.id)
        queue.value = list
        index.value = 0
        if (shuffle.value) {
            shuffleSnapshotQueue = list
            shuffleSnapshotIndex = 0
        }
        com.openfy.core.Log.write("player: radio tocando ${list.size} faixas")
        load(list[0])
    }

    /** Acrescenta a próxima página à lista temporária (ou à fila, se tocando). */
    fun loadMoreRadio() {
        if (radioActive.value) {
            maybeLoadMoreRadio(force = true)
            return
        }
        if (radioPreparing.value) return
        val token = radioTracksContinuation ?: return
        val seed = radioSeedTrack.value ?: return
        val epoch = radioEpoch
        radioPreparing.value = true
        radioJob?.cancel()
        radioJob = scope.launch {
            val page = runCatching { radioSource?.invoke(token) }.getOrNull()
            if (epoch != radioEpoch) return@launch
            radioPreparing.value = false
            if (page == null) return@launch
            radioTracksContinuation = if (page.continuation == token) null else page.continuation
            val extra = recommender.rankRadio(page.tracks, seed, radioTracks.value, limit = RADIO_PAGE)
            radioTracks.value = RadioList.merge(radioTracks.value, extra)
        }
    }

    fun playSingle(track: Track) = playNow(listOf(track), 0)

    /** Toca uma lista embaralhada e guarda a ordem original para o modo shuffle. */
    fun playShuffled(tracks: List<Track>) {
        if (tracks.isEmpty()) return
        shuffle.value = true
        playNow(tracks.shuffled(), 0)
        shuffleSnapshotQueue = tracks
        shuffleSnapshotIndex = 0
        save()
    }

    fun addNext(track: Track) {
        cancelPrep()
        val q = queue.value.toMutableList()
        val at = (index.value + 1).coerceIn(0, q.size)
        q.add(at, track)
        if (radioStartIndex >= at) radioStartIndex++
        queue.value = q
        if (index.value < 0) {
            index.value = 0
            load(q[0])
        }
        save()
    }

    fun addToQueue(track: Track) {
        cancelPrep()
        queue.value = queue.value + track
        if (index.value < 0) {
            index.value = 0
            load(queue.value[0])
        }
        save()
    }

    fun toggleShuffle() {
        val enable = !shuffle.value
        if (enable) {
            shuffleSnapshotQueue = queue.value
            shuffleSnapshotIndex = index.value
            shuffle.value = true
            val q = queue.value
            val cur = q.getOrNull(index.value)
            if (cur != null) {
                val rest = q.filterIndexed { i, _ -> i != index.value }.shuffled()
                queue.value = listOf(cur) + rest
                index.value = 0
            }
        } else {
            shuffle.value = false
            restoreShuffleSnapshot()
        }
        cancelCrossfade()
        if (enable) radioStartIndex = -1
        save()
    }

    private fun restoreShuffleSnapshot() {
        val snapshot = shuffleSnapshotQueue ?: return
        val currentTrack = current.value
        val extras = queue.value.filter { track -> snapshot.none { it.id == track.id } }
        val restored = snapshot + extras
        if (restored.isNotEmpty()) {
            val at = currentTrack?.let { track ->
                restored.indexOfFirst { it.id == track.id }
            } ?: -1
            queue.value = restored
            index.value = if (at >= 0) at else index.value.coerceIn(0, restored.lastIndex)
        }
        shuffleSnapshotQueue = null
        shuffleSnapshotIndex = -1
    }

    fun cycleRepeat() {
        repeat.value = when (repeat.value) {
            RepeatMode.OFF -> RepeatMode.ALL
            RepeatMode.ALL -> RepeatMode.ONE
            RepeatMode.ONE -> RepeatMode.OFF
        }
        cancelPrep()
        save()
    }

    fun seekToFraction(fraction: Double) {
        cancelCrossfade()
        val total = duration.value
        if (total <= 0) return
        val target = (fraction.coerceIn(0.0, 1.0)) * total
        position.value = target
        active.seekSeconds(target)
    }

    /** Avanca/recua N segundos; usado pelos atalhos de teclado. */
    fun seekBy(deltaSeconds: Double) {
        cancelCrossfade()
        val total = duration.value
        if (total <= 0) return
        val target = (position.value + deltaSeconds).coerceIn(0.0, total)
        position.value = target
        active.seekSeconds(target)
    }

    fun setVolume(value: Int) {
        volume.value = value.coerceIn(0, 130)
        cancelCrossfade()
        active.volume(volume.value)
        save()
    }

    fun stopRadio(clearTail: Boolean = false) {
        if (!radioActive.value && radioContinuation == null && radioJob == null && radioStartIndex < 0) return
        radioEpoch++
        radioJob?.cancel()
        radioJob = null
        pendingRadioAdvance = false
        radioActive.value = false
        radioLoading.value = false
        radioContinuation = null
        radioSeedTrack.value = null
        radioEmptyPages = 0
        if (clearTail && radioStartIndex > 0) {
            val start = radioStartIndex
            queue.value = queue.value.take(start)
            if (index.value >= start) index.value = start - 1
            save()
        }
        radioStartIndex = -1
        com.openfy.core.Log.write("player: radio encerrada")
    }

    /** Toca a faixa agora e emenda a radio dela em seguida (clique na busca). */
    fun playThenRadio(track: Track) {
        setQueueContext("Rádio: ${track.title}", "radio", track.id)
        playNow(listOf(track), 0)
        radioSeedTrack.value = track
        radioEpoch++
        val epoch = radioEpoch
        radioLoading.value = true
        radioJob?.cancel()
        radioJob = scope.launch {
            val page = runCatching { radioStarter?.invoke(track.id) }.getOrNull()
            if (epoch != radioEpoch) return@launch
            radioLoading.value = false
            if (page == null || page.tracks.isEmpty() || current.value?.id != track.id) {
                radioActive.value = false
                return@launch
            }
            val start = queue.value.size
            val extra = recommender.rankRadio(page.tracks, track, queue.value, limit = RADIO_INITIAL)
            radioContinuation = page.continuation
            radioActive.value = extra.isNotEmpty() || page.continuation != null
            if (extra.isEmpty()) return@launch
            queue.value = queue.value + extra
            if (radioStartIndex < 0) radioStartIndex = start
            com.openfy.core.Log.write("player: radio emendada +${extra.size} (fila=${queue.value.size})")
            maybeLoadMoreRadio()
            save()
        }
    }

    /** No fim de uma fila comum, continua com a radio da ultima faixa. */
    private fun startRadioFromCurrent() {
        if (!autoplayRadio.value || autoplaySuppressed) return
        val seed = current.value ?: return
        setQueueContext("Rádio: ${seed.title}", "radio", seed.id)
        radioEpoch++
        val epoch = radioEpoch
        radioLoading.value = true
        radioJob?.cancel()
        radioJob = scope.launch {
            val page = runCatching { radioStarter?.invoke(seed.id) }.getOrNull()
            if (epoch != radioEpoch) return@launch
            radioLoading.value = false
            if (page == null || page.tracks.isEmpty() || current.value?.id != seed.id) {
                radioActive.value = false
                playing.value = false
                active.stop()
                return@launch
            }
            val expectedSize = queue.value.size
            val takeOver = expectedSize <= index.value + 1
            val extra = recommender.rankRadio(page.tracks, seed, queue.value, limit = RADIO_INITIAL)
            radioSeedTrack.value = seed
            radioContinuation = page.continuation
            radioActive.value = extra.isNotEmpty() || page.continuation != null
            if (extra.isEmpty()) {
                requestRadioAdvance()
                return@launch
            }
            queue.value = queue.value + extra
            if (radioStartIndex < 0) radioStartIndex = expectedSize
            trimQueue()
            com.openfy.core.Log.write("player: fim da fila -> radio +${extra.size}")
            if (takeOver) {
                index.value = expectedSize
                load(queue.value[index.value])
            }
        }
    }

    private fun load(track: Track, resetPlay: Boolean = true, startAt: Double = 0.0) {
        failureRetryJob?.cancel()
        if (track.id != failedTrackId) failedTrackId = null
        com.openfy.core.Log.write(
            "player: tocando ${track.id} \"${track.title}\" (mpvReady=${active.ready.value})"
        )
        cancelCrossfade()
        finishActive(completed = false, skipped = true)
        current.value = track
        pendingPause = false
        error.value = null
        busy.value = true
        buffering.value = false
        recoverAttempts = 0
        if (resetPlay) {
            position.value = 0.0
            duration.value = track.durationSec.toDouble()
        }
        playing.value = true
        ignorePauseUntil = System.currentTimeMillis() + 1_500
        active.start()
        active.volume(volume.value)
        // Se o processo do mpv foi reiniciado a cadeia de filtros se perdeu; o
        // setAudioFilters ignora quando a cadeia e a mesma, entao isto e barato.
        applyEq()
        // Sem isso, escolher uma faixa enquanto o player estava pausado
        // carregava o audio mas o mpv continuava com pause=true.
        active.pause(false)
        active.load(stream.urlFor(track.id), startAt = startAt)
        armLoadWatchdog(track, retry = true)
        startActiveEvent(track)
        warmGrids()
        maybeLoadMoreRadio()
        prefetchAround()
        save()
    }

    /**
     * Aquece a URL da proxima faixa assim que a atual comeca. E o que tira o
     * silencio de 1-3s no botao de avancar: o GET do mpv encontra tudo em cache.
     */
    private fun prefetchAround() {
        val q = queue.value
        val cur = index.value
        if (cur < 0) return
        q.getOrNull(cur + 1)?.let { stream.prefetch(it.id) }
        prefetchPreviousJob?.cancel()
        val previous = q.getOrNull(cur - 1) ?: return
        val currentId = current.value?.id
        // A anterior e aquecida depois: nao disputa a extracao com a atual.
        prefetchPreviousJob = scope.launch {
            delay(2_500)
            if (current.value?.id == currentId) stream.prefetch(previous.id)
        }
    }

    /** O IPC do mpv caiu no meio de uma faixa: religa e retoma do ponto atual. */
    private fun recoverPlayback(track: Track) {
        recoverAttempts++
        recovering = true
        val resumeAt = position.value.coerceAtLeast(0.0)
        com.openfy.core.Log.write(
            "player: mpv caiu; retomando ${track.id} em ${resumeAt.toInt()}s " +
                "(tentativa $recoverAttempts)"
        )
        error.value = "Reconectando o áudio…"
        scope.launch {
            delay(600)
            recovering = false
            if (shuttingDown || current.value?.id != track.id) return@launch
            busy.value = true
            playing.value = true
            ignorePauseUntil = System.currentTimeMillis() + 1_500
            active.start()
            active.volume(volume.value)
            applyEq()
            active.pause(false)
            active.load(stream.urlFor(track.id), startAt = resumeAt)
            armLoadWatchdog(track, retry = false)
        }
    }

    /**
     * Se o mpv nao comecar a tocar em [LOAD_TIMEOUT_MS], tenta uma vez de novo
     * (a URL/extraco pode ter falhado) e, se ainda assim nada vier, para o
     * "carregando" e avisa. Era isso que deixava o app parado para sempre
     * quando a rede/os extras travavam sem mandar evento de falha.
     */
    private fun armLoadWatchdog(track: Track, retry: Boolean) {
        loadWatchdog?.cancel()
        loadWatchdog = scope.launch {
            delay(LOAD_TIMEOUT_MS)
            if (current.value?.id != track.id) return@launch
            if (!busy.value || position.value > 1.0) return@launch
            if (retry) {
                com.openfy.core.Log.write("player: watchdog recarregando ${track.id}")
                error.value = "A faixa está demorando. Tentando de novo…"
                runCatching { active.stop() }
                delay(500)
                if (current.value?.id != track.id) return@launch
                active.start()
                active.volume(volume.value)
                active.load(stream.urlFor(track.id), startAt = position.value.coerceAtLeast(0.0))
                armLoadWatchdog(track, retry = false)
            } else {
                com.openfy.core.Log.write("player: watchdog desistiu de ${track.id}")
                busy.value = false
                playing.value = false
                error.value = "Não foi possível carregar \"${track.title}\". Verifique a conexão e tente outra faixa."
                finishActive(completed = false, skipped = true)
                runCatching { active.stop() }
                val idx = index.value
                if (idx >= 0 && (radioActive.value || queue.value.size > idx + 1)) {
                    runCatching { next(auto = true) }
                }
            }
        }
    }

    private fun cancelLoadWatchdog() {
        loadWatchdog?.cancel()
        loadWatchdog = null
    }

    private fun appendRadio(
        page: RadioPage,
        seed: Track,
        epoch: Long,
        token: String,
        autoAdvance: Boolean,
    ) {
        if (epoch != radioEpoch) return
        radioLoading.value = false
        radioContinuation = if (page.continuation == token) null else page.continuation
        val extra = recommender.rankRadio(page.tracks, seed, queue.value, limit = RADIO_PAGE)
        val shouldAdvance = autoAdvance || pendingRadioAdvance
        if (extra.isEmpty()) {
            radioEmptyPages++
            radioActive.value = radioContinuation != null
            if (shouldAdvance && radioContinuation != null && radioEmptyPages <= 3) {
                requestRadioAdvance()
                return
            }
            if (shouldAdvance) {
                pendingRadioAdvance = false
                playing.value = false
                active.stop()
            }
            return
        }
        radioEmptyPages = 0
        pendingRadioAdvance = false
        val expectedSize = queue.value.size
        val takeOver = expectedSize <= index.value + 1
        val start = expectedSize
        queue.value = queue.value + extra
        if (radioStartIndex < 0) radioStartIndex = start
        radioActive.value = true
        trimQueue()
        radioTracks.value = RadioList.merge(queue.value, emptyList())
        if (shouldAdvance && takeOver) {
            index.value = start
            load(queue.value[index.value])
        }
        com.openfy.core.Log.write("player: radio +${extra.size} faixas (fila=${queue.value.size})")
        save()
    }

    /**
     * Mantem a radio abastecida: quando restam poucas faixas, pede a proxima
     * pagina ao controlador sem interromper a reproducao atual.
     */
    private fun maybeLoadMoreRadio(force: Boolean = false) {
        if (!radioActive.value || radioLoading.value || radioJob?.isActive == true) return
        val token = radioContinuation ?: return
        if (!force && queue.value.size - index.value > RADIO_PREFETCH) return
        val seed = radioSeedTrack.value ?: current.value ?: return
        val epoch = radioEpoch
        radioLoading.value = true
        radioJob = scope.launch {
            val page = runCatching { radioSource?.invoke(token) }.getOrNull()
            if (epoch != radioEpoch) return@launch
            if (page == null) {
                radioLoading.value = false
                return@launch
            }
            appendRadio(page, seed, epoch, token, autoAdvance = false)
        }
    }

    /** Evita que a fila de radio cresca sem limite numa sessao longa. */
    private fun trimQueue() {
        val q = queue.value
        val cur = index.value
        if (q.size <= RADIO_MAX_QUEUE || cur < 150) return
        cancelPrep()
        val drop = (cur - 100).coerceAtMost(radioStartIndex.coerceAtLeast(0))
        if (drop <= 0) return
        queue.value = q.drop(drop)
        index.value = cur - drop
        if (radioStartIndex >= 0) radioStartIndex = (radioStartIndex - drop).coerceAtLeast(0)
        com.openfy.core.Log.write("player: fila aparada em $drop faixas (agora ${queue.value.size})")
    }

    /** Fim da fila da radio: busca a proxima pagina e continua em vez de parar. */
    private fun requestRadioAdvance() {
        cancelCrossfade()
        if (radioLoading.value) {
            pendingRadioAdvance = true
            return
        }
        val token = radioContinuation
        if (token == null) {
            radioActive.value = false
            playing.value = false
            active.stop()
            return
        }
        val seed = radioSeedTrack.value ?: current.value ?: return
        val epoch = radioEpoch
        radioLoading.value = true
        radioJob = scope.launch {
            val page = runCatching { radioSource?.invoke(token) }.getOrNull()
            if (epoch != radioEpoch) return@launch
            if (page == null) {
                radioLoading.value = false
                pendingRadioAdvance = false
                playing.value = false
                active.stop()
                return@launch
            }
            appendRadio(page, seed, epoch, token, autoAdvance = true)
        }
    }

    fun clearError() {
        error.value = null
    }

    /**
     * A busca do YouTube Music nao devolve duracao; o mpv devolve ao carregar.
     * Guardamos para playlists e fila mostrarem o tempo certo nas proximas vezes.
     */
    private fun persistDuration(seconds: Double) {
        val track = current.value ?: return
        val rounded = seconds.toInt()
        if (rounded <= 1 || track.durationSec == rounded) return
        val updated = track.copy(durationSec = rounded)
        current.value = updated
        queue.value = queue.value.map { if (it.id == updated.id) updated else it }
        scope.launch(Dispatchers.IO) { db.remember(updated) }
    }

    suspend fun refreshLikes() {
        val ids = withContext(Dispatchers.IO) { db.likedIds().toSet() }
        likedIds.value = ids
    }

    suspend fun toggleLike(track: Track): Boolean {
        val nowLiked = withContext(Dispatchers.IO) {
            db.remember(track)
            db.toggleLike(track.id)
        }
        refreshLikes()
        return nowLiked
    }

    // ------------------------------------------------------------------ session
    /** Retoma a ultima sessao: fila, faixa, posicao (pausado), volume e modos. */
    fun restore() {
        val session = runCatching { SessionCodec.load(db) }.getOrNull() ?: return
        shuffle.value = session.shuffle
        shuffleSnapshotQueue = session.shuffleQueue.takeIf { it.isNotEmpty() }
        shuffleSnapshotIndex = session.shuffleIndex
        queueContextTitle = session.queueTitle
        queueOrigin = session.queueOrigin
        queueContextId = session.queueContextId
        queueTitle.value = queueContextTitle
        repeat.value = runCatching { RepeatMode.valueOf(session.repeat) }.getOrDefault(RepeatMode.OFF)
        volume.value = session.volume.coerceIn(0, 130)
        radioActive.value = false
        radioContinuation = null
        val q = session.queue
        queue.value = q
        val idx = if (q.isEmpty()) -1 else session.index.coerceIn(0, q.lastIndex)
        index.value = idx
        val track = q.getOrNull(idx)
        if (track == null) return
        current.value = track
        position.value = session.position
        duration.value = track.durationSec.toDouble()
        playing.value = false
        pendingPause = true
        active.start()
        active.volume(volume.value)
        active.load(stream.urlFor(track.id), startAt = session.position)
        com.openfy.core.Log.write("player: sessao restaurada (fila=${q.size}, faixa=${track.id})")
    }

    /**
     * Continua a sessão de outro aparelho: mesma fila, faixa, posição e modos.
     * Entra tocando ou pausado, conforme o snapshot remoto.
     */
    fun adoptSession(
        tracks: List<Track>,
        startIndex: Int,
        startAtMs: Long,
        shuffleOn: Boolean,
        repeatMode: RepeatMode,
        autoplay: Boolean,
        title: String = "",
    ) {
        if (tracks.isEmpty()) return
        cancelCrossfade()
        cancelPrep()
        stopRadio()
        autoplaySuppressed = false
        queue.value = tracks
        index.value = startIndex.coerceIn(0, tracks.lastIndex)
        val track = tracks[index.value]
        val seconds = (startAtMs / 1000.0)
            .coerceAtLeast(0.0)
            .let { if (track.durationSec > 0) it.coerceAtMost(track.durationSec.toDouble()) else it }
        current.value = track
        position.value = seconds
        duration.value = track.durationSec.toDouble()
        shuffle.value = shuffleOn
        shuffleSnapshotQueue = null
        shuffleSnapshotIndex = -1
        repeat.value = repeatMode
        if (title.isNotBlank()) {
            queueContextTitle = title
            queueTitle.value = title
        }
        error.value = null
        busy.value = true
        playing.value = autoplay
        pendingPause = !autoplay
        ignorePauseUntil = System.currentTimeMillis() + 1_500
        active.start()
        active.volume(volume.value)
        active.pause(!autoplay)
        active.load(stream.urlFor(track.id), startAt = seconds)
        if (autoplay) startActiveEvent(track)
        save()
        com.openfy.core.Log.write(
            "player: sessao adotada do outro aparelho (fila=${tracks.size}, faixa=${track.id})"
        )
    }

    private var saveJob: Job? = null

    /** Salva em segundo plano e junta mudancas proximas (volume, faixa, posicao). */
    private fun save() {
        onSessionChanged?.invoke()
        saveJob?.cancel()
        saveJob = scope.launch(Dispatchers.IO) {
            delay(250)
            persistSession()
        }
    }

    private fun persistSession() {
        runCatching {
            SessionCodec.save(
                db,
                com.openfy.core.SessionState(
                    queue = queue.value,
                    index = index.value,
                    position = position.value,
                    volume = volume.value,
                    shuffle = shuffle.value,
                    repeat = repeat.value.name,
                    shuffleQueue = shuffleSnapshotQueue.orEmpty(),
                    shuffleIndex = shuffleSnapshotIndex,
                    queueTitle = queueContextTitle,
                    queueOrigin = queueOrigin,
                    queueContextId = queueContextId,
                ),
            )
        }
    }

    private fun saveNow() {
        runCatching { persistSession() }
    }

    // ------------------------------------------------------------------ queue editing
    fun removeAt(at: Int) {
        cancelCrossfade()
        val q = queue.value
        if (at !in q.indices) return
        val new = q.toMutableList().apply { removeAt(at) }
        val cur = index.value
        if (at <= radioStartIndex) radioStartIndex = -1
        queue.value = new
        when {
            at < cur -> index.value = cur - 1
            at == cur -> {
                if (new.isEmpty()) {
                    index.value = -1
                    current.value = null
                    playing.value = false
                    active.stop()
                } else {
                    val next = at.coerceIn(0, new.lastIndex)
                    index.value = next
                    load(new[next])
                }
            }
        }
        save()
    }

    fun clearNext() {
        cancelPrep()
        val q = queue.value
        val cur = index.value
        if (cur < 0 || cur >= q.lastIndex) return
        queue.value = q.subList(0, cur + 1)
        radioStartIndex = -1
        radioActive.value = false
        radioContinuation = null
        save()
    }

    fun move(from: Int, to: Int) {
        cancelCrossfade()
        radioStartIndex = -1
        val q = queue.value.toMutableList()
        if (from !in q.indices || to !in q.indices || from == to) return
        val item = q.removeAt(from)
        q.add(to, item)
        val cur = index.value
        queue.value = q
        index.value = when {
            from == cur -> to
            from < cur && to >= cur -> cur - 1
            from > cur && to <= cur -> cur + 1
            else -> cur
        }
        save()
    }

    fun playAt(index: Int) {
        cancelCrossfade()
        val q = queue.value
        if (index !in q.indices) return
        this.index.value = index
        load(q[index])
    }

    fun restoreAt(at: Int, track: Track) {
        cancelPrep()
        val q = queue.value.toMutableList()
        val pos = at.coerceIn(0, q.size)
        q.add(pos, track)
        val cur = index.value
        queue.value = q
        index.value = if (cur >= pos) cur + 1 else cur
        save()
    }

    fun appendAll(tracks: List<Track>) {
        if (tracks.isEmpty()) return
        cancelPrep()
        queue.value = queue.value + tracks
        if (index.value < 0 && queue.value.isNotEmpty()) {
            index.value = 0
            load(queue.value[0])
        }
        save()
    }

    // ------------------------------------------------------------------ equalizer
    fun setEqEnabled(enabled: Boolean) {
        eqEnabled.value = enabled
        applyEq()
        saveEq()
    }

    fun setEqGain(index: Int, gainDb: Int) {
        val current = eqGains.value.toMutableList()
        if (index !in current.indices) return
        current[index] = gainDb.coerceIn(-12, 12)
        eqGains.value = current
        eqEnabled.value = true
        // Arrastar o slider dispara muitos valores por segundo; reconstruir a
        // cadeia de filtros do mpv a cada um travava o audio. Coalesce em 120ms.
        eqApplyJob?.cancel()
        eqApplyJob = scope.launch {
            delay(120)
            applyEq()
        }
        saveEq()
    }

    /** Aplica enabled + todas as bandas de uma vez (sync de ajustes). */
    fun setEqProfile(enabled: Boolean, gains: List<Int>) {
        eqApplyJob?.cancel()
        eqGains.value = resampleEqGains(gains)
        eqEnabled.value = enabled
        applyEq()
        saveEq()
    }

    fun resetEq() {
        eqGains.value = List(EQ_FREQS.size) { 0 }
        applyEq()
        saveEq()
    }

    fun applyPreset(name: String) {
        val preset = EQ_PRESETS[name] ?: return
        eqEnabled.value = true
        eqGains.value = preset
        applyEq()
        saveEq()
    }

    private fun applyEq() {
        applyEqTo(mpvA)
        applyEqTo(mpvB)
    }

    private fun applyEqTo(target: Mpv) {
        val filters = mutableListOf<String>()
        if (eqEnabled.value) {
            filters += EQ_FREQS.zip(eqGains.value).map { (freq, gain) ->
                "equalizer=f=$freq:t=q:w=1:g=$gain"
            }
        }
        djFilter(target)?.let { filters += it }
        target.setAudioFilters(filters)
    }

    private fun saveEq() {
        scope.launch(Dispatchers.IO) {
            db.put("eq.enabled", eqEnabled.value.toString())
            db.put("eq.gains", eqGains.value.joinToString(","))
        }
    }

    private fun restoreEq() {
        eqEnabled.value = runCatching { db.get("eq.enabled")?.toBooleanStrict() }.getOrNull() ?: false
        val stored = db.get("eq.gains")?.split(',')?.mapNotNull { it.toIntOrNull() }.orEmpty()
        if (stored.isNotEmpty()) {
            eqGains.value = resampleEqGains(stored)
            if (stored.size != EQ_FREQS.size) saveEq()
        }
        if (eqEnabled.value) applyEq()
    }

    // ------------------------------------------------------------------ crossfade (2 players)
    fun setCrossfade(seconds: Int) {
        val value = seconds.coerceIn(0, 15)
        crossfadeSeconds.value = value
        if (value == 0) cancelCrossfade()
        scope.launch(Dispatchers.IO) { db.put("playback.crossfade", value.toString()) }
    }


    private fun checkCrossfade(position: Double) {
        val fade = crossfadeSeconds.value
        if (fade <= 0 || crossfadeActive) return
        if (!playing.value) return
        val total = duration.value
        if (total <= 0) return
        val remaining = total - position
        // Fixa a proxima escolhida no preparo. Sem isso, shuffle poderia
        // trocar o candidato a cada evento de tempo e reiniciar o crossfade.
        val prepared = crossfadePreparedTrack
        val next = if (prepared != null) {
            val preparedIndex = queue.value.indexOfFirst { it.id == prepared.id }
            if (preparedIndex >= 0) preparedIndex to prepared else null
        } else {
            crossfadeNext()
        } ?: run {
            cancelPrep()
            return
        }
        val (nextIndex, nextTrack) = next
        val plan = mixPlanFor(nextTrack, total, remaining)
        val same = crossfadePrepared &&
            crossfadePreparedIndex == nextIndex &&
            crossfadePreparedTrack?.id == nextTrack.id
        // Se a grade da proxima ficou pronta depois do preparo, o plano muda de
        // entrada/tempo. Recarrega o standby para o N2 valer de verdade.
        val currentPlan = crossfadePlan
        val upToDate = same && currentPlan != null &&
            kotlin.math.abs(currentPlan.speed - plan.speed) < 1e-4 &&
            kotlin.math.abs(currentPlan.entrySeconds - plan.entrySeconds) < 1e-3
        // O Modo DJ precisa de mais folga: a faixa que entra comeca no downbeat
        // e o mpv leva alguns segundos para carregar o trecho.
        val lead = if (djMode.value) 5.0 else 3.0
        if (!upToDate) {
            if (remaining <= plan.fadeSeconds + lead) prepareCrossfade(nextIndex, nextTrack, plan)
            return
        }
        if (remaining <= plan.fadeSeconds && crossfadeReady) {
            startCrossfade(nextIndex, nextTrack, remaining, plan)
        }
    }

    /** Plano N1/N2 com as grades que ja estiverem em cache. */
    private fun mixPlanFor(nextTrack: Track, total: Double, remaining: Double): MixPlan =
        DjMixer.plan(
            outgoing = if (djMode.value) gridService.cached(current.value?.id.orEmpty()) else null,
            incoming = if (djMode.value) gridService.cached(nextTrack.id) else null,
            durationSec = total,
            remainingSec = remaining,
            fadeSeconds = crossfadeSeconds.value,
        )

    private fun crossfadeNext(): Pair<Int, Track>? {
        val q = queue.value
        if (q.size < 2) return null
        if (repeat.value == RepeatMode.ONE) return null
        val cur = index.value
        if (cur < 0) return null
        val next = cur + 1
        if (next <= q.lastIndex) return next to q[next]
        if (repeat.value == RepeatMode.ALL) return 0 to q[0]
        return null
    }

    private fun prepareCrossfade(nextIndex: Int, nextTrack: Track, plan: MixPlan) {
        if (crossfadePrepared && crossfadePreparedIndex == nextIndex &&
            crossfadePreparedTrack?.id == nextTrack.id
        ) {
            val current = crossfadePlan
            if (current != null &&
                current.speed == plan.speed &&
                current.entrySeconds == plan.entrySeconds
            ) {
                return
            }
        }
        cancelPrep()
        crossfadePreparedIndex = nextIndex
        crossfadePreparedTrack = nextTrack
        crossfadePrepared = true
        crossfadeReady = false
        crossfadePlan = plan
        crossfadeDuration = nextTrack.durationSec.toDouble()
        val s = standby()
        s.start()
        s.volume(0)
        s.setSpeed(plan.speed)
        // A faixa que entra chega com os graves cortados; eles voltam na
        // metade do fade (bass swap), como num mix de DJ de verdade.
        setDjFilter(s, if (djMode.value) DJ_ENTRY_FILTER else null)
        s.load(stream.urlFor(nextTrack.id), startAt = plan.entrySeconds)
        // No Modo DJ a faixa entra exatamente no downbeat planejado: deixa o
        // mpv pausado no ponto de entrada e so solta quando o fade comecar.
        if (djMode.value) s.pause(true)
        djLabel.value = plan.reason
        com.openfy.core.Log.write(
            "player: crossfade preparando ${nextTrack.id} (${plan.reason}, " +
                "entrada=${String.format("%.2f", plan.entrySeconds)}s, " +
                "speed=${String.format("%.3f", plan.speed)})"
        )
    }

    private fun startCrossfade(
        nextIndex: Int,
        nextTrack: Track,
        remaining: Double,
        plan: MixPlan,
        fadeOverride: Double? = null,
        seekToStart: Boolean = false,
        skipped: Boolean = false,
    ) {
        val fade = (fadeOverride ?: minOf(plan.fadeSeconds, remaining)).coerceAtLeast(0.2)
        val old = active
        val new = standby()
        crossfadeOld = old
        active = new
        crossfadeActive = true
        crossfading.value = true
        crossfadePrepared = false
        crossfadeReady = false
        crossfadePreparedIndex = -1
        crossfadePreparedTrack = null
        crossfadePlan = null
        val oldDuration = duration.value
        val oldPlayedMs = ((oldDuration - remaining).coerceAtLeast(0.0) * 1000).toLong()
        finishActive(
            completed = oldDuration > 0 && oldPlayedMs >= oldDuration * 900,
            skipped = skipped,
            playedOverrideMs = oldPlayedMs,
        )
        index.value = nextIndex
        current.value = nextTrack
        position.value = 0.0
        duration.value = if (crossfadeDuration > 0) crossfadeDuration else nextTrack.durationSec.toDouble()
        playing.value = true
        busy.value = false
        pendingPause = false
        ignorePauseUntil = System.currentTimeMillis() + 1_000
        if (crossfadeDuration > 1) persistDuration(crossfadeDuration)
        // Skip manual: a faixa entra desde o inicio (o standby estava no ponto
        // de entrada do mix) e em tempo normal.
        if (seekToStart) {
            new.seekSeconds(0.0)
            new.setSpeed(1.0)
        }
        // Bass swap: a partir daqui os graves trocam em rampa suave (ver loop).
        new.pause(false)
        val target = volume.value
        val oldGain = plan.oldGain
        val newGain = plan.newGain
        startActiveEvent(nextTrack)
        save()
        maybeLoadMoreRadio()
        prefetchAround()
        crossfadeJob?.cancel()
        crossfadeJob = scope.launch {
            val steps = (fade * 10).toInt().coerceAtLeast(8)
            val stepMs = ((fade * 1000) / steps).toLong().coerceIn(20L, 100L)
            for (i in 0..steps) {
                if (!crossfadeActive) return@launch
                val fraction = i.toDouble() / steps
                if (djMode.value && (i % 2 == 0 || i == steps)) {
                    // Rampa smoothstep: a saida perde e a entrada recupera os
                    // graves aos poucos ate a metade do fade, sem saltos. A
                    // atualizacao e mais lenta que o volume para nao reconstruir
                    // a cadeia de filtros 10x por segundo.
                    setDjFilter(old, DjMixer.exitFilter(fraction))
                    setDjFilter(new, DjMixer.entryFilter(fraction))
                }
                // Curva equal-power suavizada. O ganho da saida tambem entra
                // em rampa (comeca no volume atual e chega ao alvo em ~12%).
                val eased = DjMixer.smoothstep(fraction)
                val angle = eased * Math.PI / 2.0
                val loudness = 1.0 + (oldGain - 1.0) * DjMixer.smoothstep(fraction / 0.12)
                old.volume((target * loudness * cos(angle)).roundToInt().coerceIn(0, 130))
                new.volume((target * newGain * sin(angle)).roundToInt().coerceIn(0, 130))
                delay(stepMs)
            }
            if (!crossfadeActive) return@launch
            old.stop()
            setDjFilter(old, null)
            setDjFilter(new, null)
            setSpeedOf(old, 1.0)
            new.volume(target)
            crossfadeOld = null
            crossfadeActive = false
            crossfading.value = false
            // O tempo casado fica durante o mix; depois volta ao normal devagar
            // para a faixa nao seguir "acelerada" ate o fim.
            if (plan.beatmatched && kotlin.math.abs(plan.speed - 1.0) > 0.002) {
                glideSpeed(new, plan.speed, 1.0, 6.0)
            }
            com.openfy.core.Log.write("player: crossfade concluido (${plan.reason})")
        }
        com.openfy.core.Log.write(
            "player: crossfade ${nextTrack.id} (${fade.roundToInt()}s, ${plan.reason}, " +
                "ganho=${String.format("%.2f", oldGain)}, " +
                "${if (shuffle.value) "shuffle" else "sequencial"})"
        )
    }

    private fun cancelCrossfade() {
        if (crossfadeActive) {
            crossfadeJob?.cancel()
            crossfadeJob = null
            crossfadeActive = false
            crossfading.value = false
            crossfadeOld?.stop()
            crossfadeOld = null
            active.volume(volume.value)
        }
        speedJob?.cancel()
        speedJob = null
        setSpeedOf(mpvA, 1.0)
        setSpeedOf(mpvB, 1.0)
        setDjFilter(mpvA, null)
        setDjFilter(mpvB, null)
        crossfadePlan = null
        djLabel.value = ""
        cancelPrep()
    }

    // ------------------------------------------------------------------ modo DJ
    fun setDjMode(enabled: Boolean) {
        djMode.value = enabled
        scope.launch(Dispatchers.IO) { db.put("playback.dj", enabled.toString()) }
        if (enabled) {
            // Beatmatch precisa de sobreposicao; liga um crossfade padrao.
            if (crossfadeSeconds.value == 0) setCrossfade(6)
            warmGrids()
        } else {
            cancelCrossfade()
        }
        com.openfy.core.Log.write("player: modo DJ ${if (enabled) "ligado" else "desligado"}")
    }

    /** Analisa a faixa atual e a proxima em segundo plano (uma vez por faixa). */
    private fun warmGrids() {
        if (!djMode.value) return
        val track = current.value ?: return
        gridService.ensure(track, stream.urlFor(track.id)) {
            scope.launch { checkCrossfade(position.value) }
        }
        crossfadeNext()?.let { (_, next) ->
            gridService.ensure(next, stream.urlFor(next.id)) {
                scope.launch { checkCrossfade(position.value) }
            }
        }
    }

    private fun djFilter(target: Mpv): String? = if (target === mpvA) djFilterA else djFilterB

    private fun setDjFilter(target: Mpv, filter: String?) {
        val current = djFilter(target)
        if (current == filter) return
        if (target === mpvA) djFilterA = filter else djFilterB = filter
        applyEqTo(target)
    }

    private fun setSpeedOf(target: Mpv, value: Double) {
        val current = if (target === mpvA) speedA else speedB
        if (kotlin.math.abs(current - value) < 1e-4) return
        if (target === mpvA) speedA = value else speedB = value
        target.setSpeed(value)
    }

    private fun glideSpeed(target: Mpv, from: Double, to: Double, seconds: Double) {
        speedJob?.cancel()
        speedJob = scope.launch {
            val steps = (seconds * 4).toInt().coerceAtLeast(4)
            for (i in 1..steps) {
                delay((seconds * 1000 / steps).toLong())
                if (target !== active || crossfading.value) return@launch
                setSpeedOf(target, from + (to - from) * i / steps)
            }
        }
    }

    private fun cancelPrep() {
        if (!crossfadePrepared) return
        crossfadePrepared = false
        crossfadeReady = false
        crossfadePreparedIndex = -1
        crossfadePreparedTrack = null
        crossfadePlan = null
        setDjFilter(standby(), null)
        standby().stop()
    }

    fun shutdown() {
        shuttingDown = true
        prefetchPreviousJob?.cancel()
        failureRetryJob?.cancel()
        finishActive(completed = false, skipped = true)
        // Espera o evento final chegar ao SQLite antes de o Main cancelar o
        // escopo/fechar o banco; sem isso a ultima escuta nao entrava no recap.
        runBlocking {
            historyJobs.toList().forEach { job ->
                withTimeoutOrNull(1_500) { job.join() }
            }
        }
        crossfadeJob?.cancel()
        saveNow()
        mpvA.shutdown()
        mpvB.shutdown()
    }

    companion object {
        val EQ_FREQS = listOf(31, 62, 125, 250, 500, 1000, 2000, 4000, 8000, 16000)

        /** Filtro inicial do bass swap: entrada sem graves. */
        val DJ_ENTRY_FILTER: String = DjMixer.entryFilter(0.0)!!

        val EQ_PRESETS = linkedMapOf(
            "Flat" to List(10) { 0 },
            "Pop" to listOf(-1, 0, 2, 3, 3, 2, 0, -1, -1, -2),
            "Rock" to listOf(4, 3, 2, 0, -1, -1, 1, 2, 3, 4),
            "Graves" to listOf(7, 6, 5, 3, 1, 0, -1, -2, -2, -3),
            "Vocal" to listOf(-3, -3, -2, -1, 1, 4, 5, 4, 2, 0),
            "Eletrônica" to listOf(5, 4, 1, 0, -2, 1, 2, 3, 5, 6),
            "Noturno" to listOf(-4, -3, -2, 0, 1, 2, 1, 0, -2, -4),
        )

        /**
         * Gains salvos por versões antigas podem ter outra quantidade de bandas.
         * Reamostra por interpolação linear para o EQ atual em vez de descartar.
         */
        fun resampleEqGains(source: List<Int>, target: Int = EQ_FREQS.size): List<Int> {
            if (target <= 0) return emptyList()
            if (source.isEmpty()) return List(target) { 0 }
            if (source.size == target) return source.map { it.coerceIn(-12, 12) }
            if (source.size == 1) return List(target) { source[0].coerceIn(-12, 12) }
            return List(target) { index ->
                val position = index * (source.size - 1).toFloat() / (target - 1)
                val low = position.toInt()
                val high = (low + 1).coerceAtMost(source.lastIndex)
                val fraction = position - low
                val value = source[low] * (1 - fraction) + source[high] * fraction
                value.roundToInt().coerceIn(-12, 12)
            }
        }

        private const val RADIO_PREFETCH = 5
        private const val RADIO_INITIAL = 20
        private const val RADIO_PAGE = 20
        private const val RADIO_MAX_QUEUE = 400
        private const val LOAD_TIMEOUT_MS = 14_000L
        /** Fade curto ao pular de faixa com a proxima ja preparada. */
        private const val MANUAL_FADE_SECONDS = 0.4
    }
}
