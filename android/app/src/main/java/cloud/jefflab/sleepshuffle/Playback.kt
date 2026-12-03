package cloud.jefflab.sleepshuffle

import android.content.ComponentName
import android.content.Context
import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import android.content.pm.ApplicationInfo
import android.util.Log
import androidx.media3.exoplayer.upstream.BandwidthMeter
import cloud.jefflab.sleepshuffle.Quality.Choice
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID

enum class Phase { Idle, Connecting, Playing, Ended, Error }

data class NowState(
    val phase: Phase = Phase.Idle,
    val selectionLabel: String = "",
    val episode: Episode? = null,
    val message: String? = null,
    val timer: TimerSpec = TimerSpec.Off,
    /** Wall-clock stop time for minute and clock timers. */
    val stopAtWallMs: Long? = null,
    /** For episode timers: how many episodes remain, counting the current one. */
    val episodesLeft: Int = 0,
    /** 0 = not fading, 1 = fully faded. Drives volume and screen darkness. */
    val fade: Float = 0f,
    val segments: List<Segment> = emptyList(),
    /** What's streaming now, e.g. "Original quality" or "540p · 1.3 Mbps". */
    val quality: String = "",
)

/**
 * The app's brain. Owns the shuffle queue and the sleep timer, and drives the
 * ExoPlayer that lives inside [PlaybackService] (same process).
 */
object Playback {
    private const val TAG = "SleepShuffleQuality"
    const val ALL = "ALL"
    const val FADE_MS = 45_000L
    private const val EXTEND_MINUTES = 15

    lateinit var prefs: Prefs
        private set
    lateinit var client: JellyfinClient
        private set
    private lateinit var appContext: Context
    private var initialized = false

    private val scope = MainScope()
    private val _state = MutableStateFlow(NowState())
    val state: StateFlow<NowState> = _state

    private val _player = MutableStateFlow<ExoPlayer?>(null)
    val player: StateFlow<ExoPlayer?> = _player
    private var playerReady = CompletableDeferred<ExoPlayer>()
    private var controllerFuture: ListenableFuture<MediaController>? = null

    private var selection: List<Show> = emptyList()
    private val pools = mutableMapOf<String, List<Episode>>()
    private val episodesById = mutableMapOf<String, Episode>()
    /** Items that must be transcoded because the device can't play the original. */
    private val mustTranscode = mutableSetOf<String>()

    // ---- quality (see Quality.kt) ----
    private val choices = mutableMapOf<String, Choice>()
    private val sourceBps = mutableMapOf<String, Long?>()
    private var probeBps: Long? = null
    private var meterBps: Long? = null
    private var meterSamples = 0
    /** Best rung allowed right now; raised (made worse) by stalls, relaxed between episodes. */
    private var ceiling = 0
    private var directAllowed = true
    private var lastStallMs = 0L
    private var lastJumpMs = 0L
    private var lastReloadMs = 0L
    private var stallJob: Job? = null
    private var queueJob: Job? = null

    /** Fed by the player's bandwidth meter in PlaybackService. */
    val bandwidthListener = BandwidthMeter.EventListener { _, _, bitrateEstimate ->
        meterSamples++
        meterBps = bitrateEstimate
    }
    private val playSessions = mutableMapOf<String, String>()
    private var retries = 0
    private var startJob: Job? = null
    private var tickerJob: Job? = null

    fun init(context: Context) {
        if (initialized) return
        appContext = context.applicationContext
        prefs = Prefs(appContext)
        client = JellyfinClient(prefs)
        initialized = true
    }

    // ---- service wiring -------------------------------------------------------------

    fun attach(p: ExoPlayer) {
        p.addListener(listener)
        _player.value = p
        if (!playerReady.isCompleted) playerReady.complete(p)
    }

    fun detach(p: ExoPlayer) {
        p.removeListener(listener)
        if (_player.value === p) _player.value = null
        playerReady = CompletableDeferred()
        tickerJob?.cancel()
        if (_state.value.phase == Phase.Playing || _state.value.phase == Phase.Connecting) {
            _state.value = NowState()
        }
    }

    private fun ensureService() {
        if (controllerFuture != null) return
        val token = SessionToken(appContext, ComponentName(appContext, PlaybackService::class.java))
        controllerFuture = MediaController.Builder(appContext, token).buildAsync()
    }

    private fun releaseController() {
        controllerFuture?.let { MediaController.releaseFuture(it) }
        controllerFuture = null
    }

    // ---- starting and stopping ------------------------------------------------------

    fun labelFor(key: String?): String {
        val shows = prefs.shows
        return when {
            key == null -> ""
            key == ALL -> mixLabel(shows)
            else -> shows.firstOrNull { it.id == key }?.name ?: ""
        }
    }

    /** [rememberTimer] = false for one-off timers like "keep watching 15 min". */
    fun start(selectionKey: String, timer: TimerSpec, rememberTimer: Boolean = true) {
        startJob?.cancel()
        tickerJob?.cancel()
        val shows = prefs.shows
        selection = if (selectionKey == ALL) shows else shows.filter { it.id == selectionKey }
        if (selection.isEmpty()) {
            _state.value = NowState(phase = Phase.Error, message = "Pick some shows in Settings first.")
            return
        }
        prefs.lastSelection = selectionKey
        if (rememberTimer) prefs.lastTimer = timer.encode()
        _state.value = NowState(phase = Phase.Connecting, selectionLabel = labelFor(selectionKey))
        ensureService()

        startJob = scope.launch {
            try {
                client.resolveBase(force = true)
                for (show in selection) {
                    val eps = client.episodes(show.id, show.name)
                    pools[show.id] = eps
                    eps.forEach { episodesById[it.id] = it }
                }
                if (selection.all { pools[it.id].isNullOrEmpty() }) {
                    throw JellyfinException("Jellyfin has no episodes for ${labelFor(selectionKey)}.")
                }
                val p = withTimeoutOrNull(10_000L) { playerReady.await() }
                    ?: throw JellyfinException("The player didn't start. Try again.")
                val first = pickNext(emptySet()) ?: throw JellyfinException("Nothing left to shuffle.")
                val second = pickNext(setOf(first.id))
                resetQuality()
                probe()
                decide(first)
                second?.let { decide(it) }
                retries = 0
                p.volume = 1f
                p.setMediaItems(listOfNotNull(first, second).map { buildItem(it) }, 0, 0L)
                p.prepare()
                p.play()
                _state.update { it.copy(phase = Phase.Playing, message = null) }
                onBecameCurrent(first)
                publishQuality()
                applyTimer(timer, remember = false)
                startTicker()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update { it.copy(phase = Phase.Error, message = e.message ?: "Something went wrong.") }
            }
        }
    }

    fun retryLast() {
        start(prefs.lastSelection ?: ALL, TimerSpec.decode(prefs.lastTimer), rememberTimer = false)
    }

    /** After the timer stopped playback: carry on for 15 minutes without changing the usual timer. */
    fun keepWatching() {
        start(prefs.lastSelection ?: ALL, TimerSpec.Minutes(EXTEND_MINUTES), rememberTimer = false)
    }

    /** User left the player. */
    fun stop() {
        startJob?.cancel()
        halt()
        _state.value = NowState()
    }

    /** Sleep timer ran out. */
    private fun finish() {
        halt()
        _state.update { it.copy(phase = Phase.Ended, fade = 1f) }
    }

    private fun halt() {
        tickerJob?.cancel()
        _player.value?.let { p ->
            p.pause()
            p.stop()
            p.clearMediaItems()
            p.volume = 1f
        }
        val sessions = playSessions.values.toList()
        playSessions.clear()
        resetQuality()
        scope.launch { sessions.forEach { client.stopEncoding(it) } }
        releaseController()
    }

    // ---- shuffle queue --------------------------------------------------------------

    private fun queuedIds(): Set<String> {
        val p = _player.value ?: return emptySet()
        return (0 until p.mediaItemCount).mapTo(HashSet()) { p.getMediaItemAt(it).mediaId }
    }

    private fun pickNext(extraExclude: Set<String>): Episode? {
        val banned = prefs.banned.mapTo(HashSet()) { it.id }
        val candidates = selection.filter { !pools[it.id].isNullOrEmpty() }
        if (candidates.isEmpty()) return null
        // "Mix" mode: choose the show first, evenly, then an episode from it.
        val show = candidates.random()
        return Shuffler.pick(
            pool = pools[show.id].orEmpty(),
            banned = banned,
            history = prefs.history,
            window = prefs.recentWindow,
            exclude = queuedIds() + extraExclude,
        )
    }

    private fun resetQuality() {
        mustTranscode.clear()
        choices.clear()
        ceiling = 0
        directAllowed = true
        lastStallMs = 0L
        meterSamples = 0
        meterBps = null
        stallJob?.cancel()
        queueJob?.cancel()
    }

    /**
     * Connection speed. Normally the last speed test, taken while the player wasn't downloading.
     * After a stall ([pessimistic]), the lower of that and the player's live measurement.
     */
    private fun bandwidth(pessimistic: Boolean = false): Long {
        val live = meterBps?.takeIf { meterSamples >= 3 }
        val probe = probeBps
        val bps = when {
            pessimistic && live != null && probe != null -> minOf(live, probe)
            probe != null -> probe
            live != null -> live
            else -> 2_000_000L // no idea: assume a modest connection
        }
        return debugCap()?.let { minOf(it, bps) } ?: bps
    }

    /** Debug builds only: `adb shell setprop debug.sleepshuffle.maxbps 800000` fakes a slow link. */
    private fun debugCap(): Long? {
        if (appContext.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE == 0) return null
        return runCatching {
            val sp = Class.forName("android.os.SystemProperties")
            (sp.getMethod("get", String::class.java).invoke(null, "debug.sleepshuffle.maxbps") as String).toLongOrNull()
        }.getOrNull()?.takeIf { it > 0 }
    }

    /** Speed test, after waiting (up to 45 s) for the player to stop downloading so they don't compete. */
    private suspend fun probe() {
        val p = _player.value
        if (p != null) withTimeoutOrNull(45_000L) { while (p.isLoading) delay(500) }
        client.measureBandwidth()?.let { probeBps = it }
        Log.i(TAG, "speed test: ${probeBps?.let { Quality.mbps(it) }}")
    }

    /** Picks and stores the quality for [ep]. Runs before it's queued. */
    private suspend fun decide(ep: Episode) {
        if (ep.id !in sourceBps) sourceBps[ep.id] = client.sourceBitrate(ep.id)
        val c = Quality.choose(
            bandwidth(),
            sourceBps[ep.id],
            ceiling,
            directAllowed = directAllowed && ep.id !in mustTranscode,
        )
        choices[ep.id] = c
        Log.i(
            TAG,
            "${ep.code}: ${Quality.describe(c)} (link ${Quality.mbps(bandwidth())}, file " +
                "${sourceBps[ep.id]?.let { Quality.mbps(it) } ?: "?"}, ceiling $ceiling, direct $directAllowed)",
        )
    }

    /** The stored choice, pushed down if a stall has since lowered the ceiling. */
    private fun choiceFor(id: String): Choice {
        val c = choices[id] ?: Choice.Transcode(Quality.rungFor(bandwidth(), ceiling))
        val fixed = when (c) {
            Choice.Direct -> if (directAllowed && id !in mustTranscode) c else Choice.Transcode(Quality.rungFor(bandwidth(), ceiling))
            is Choice.Transcode -> if (c.rung < ceiling) Choice.Transcode(ceiling) else c
        }
        choices[id] = fixed
        return fixed
    }

    private fun buildItem(ep: Episode): MediaItem {
        val choice = choiceFor(ep.id)
        val hls = choice is Choice.Transcode
        val uri = if (choice is Choice.Transcode) {
            // A new session per rung, so the server starts a fresh transcode at the new size.
            val old = playSessions[ep.id]
            val session = UUID.randomUUID().toString().replace("-", "")
            playSessions[ep.id] = session
            if (old != null) scope.launch { client.stopEncoding(old) }
            client.hlsUrl(ep, session, Quality.ladder[choice.rung])
        } else {
            playSessions.remove(ep.id)?.let { old -> scope.launch { client.stopEncoding(old) } }
            client.directUrl(ep)
        }
        val meta = MediaMetadata.Builder()
            .setTitle(ep.name)
            .setDisplayTitle(ep.name)
            .setArtist("${ep.seriesName} · ${ep.code}")
            .setArtworkUri(client.artworkUrl(ep.seriesId)?.let { Uri.parse(it) })
            .build()
        val builder = MediaItem.Builder()
            .setMediaId(ep.id)
            .setUri(uri)
            .setMediaMetadata(meta)
        if (hls) builder.setMimeType(MimeTypes.APPLICATION_M3U8)
        return builder.build()
    }

    private fun ensureNextQueued() {
        if (queueJob?.isActive == true) return
        queueJob = scope.launch { queueNext() }
    }

    /**
     * Queues the episode after this one. This is the only place quality can go back up:
     * a fresh speed test, and the stall ceiling eases if things have been smooth for a while.
     */
    private suspend fun queueNext() {
        val p = _player.value ?: return
        if (p.mediaItemCount - p.currentMediaItemIndex >= 2) return
        val next = pickNext(emptySet()) ?: return
        val now = System.currentTimeMillis()
        if (ceiling > 0 && now - lastStallMs > 10 * 60_000L) ceiling--
        if (!directAllowed && now - lastStallMs > 20 * 60_000L) directAllowed = true
        decide(next) // last known speed, so "Next" never waits on a speed test
        val p2 = _player.value ?: return
        if (_state.value.phase != Phase.Playing) return
        if (p2.mediaItemCount - p2.currentMediaItemIndex >= 2) return
        p2.addMediaItem(buildItem(next))
        scope.launch { recheckQueued(next) }
    }

    /** Fresh speed test once the buffer is full; swaps the queued episode's quality if it changed. */
    private suspend fun recheckQueued(ep: Episode) {
        val before = choices[ep.id]
        probe()
        decide(ep)
        if (choices[ep.id] == before) return
        val p = _player.value ?: return
        val idx = (0 until p.mediaItemCount).firstOrNull { p.getMediaItemAt(it).mediaId == ep.id } ?: return
        if (idx <= p.currentMediaItemIndex) return // already playing: leave it alone
        p.replaceMediaItem(idx, buildItem(ep))
    }

    /**
     * Playback stalled: drop quality hard, right away, and keep the position. Original file
     * goes to a transcode at half the measured speed; a transcode drops at least two rungs.
     */
    private fun onStall() {
        val p = _player.value ?: return
        val id = p.currentMediaItem?.mediaId ?: return
        val now = System.currentTimeMillis()
        lastStallMs = now
        val fit = Quality.rungFor(bandwidth(pessimistic = true))
        val next = when (val c = choices[id]) {
            is Choice.Transcode -> maxOf(c.rung + 2, fit)
            else -> {
                directAllowed = false
                var r = maxOf(fit, 1)
                val src = sourceBps[id]
                if (src != null) while (r < Quality.lowest && Quality.ladder[r].totalBps >= src) r++
                r
            }
        }.coerceAtMost(Quality.lowest)
        val current = choices[id]
        if (current is Choice.Transcode && current.rung >= Quality.lowest) return // nothing lower to go to
        ceiling = maxOf(ceiling, next)
        choices[id] = Choice.Transcode(next)
        Log.i(TAG, "stall: now ${Quality.describe(choices[id])} (live ${meterBps?.let { Quality.mbps(it) }})")
        rebuildQueue()
    }

    private fun publishQuality() {
        val id = _player.value?.currentMediaItem?.mediaId
        _state.update { it.copy(quality = Quality.describe(id?.let { choices[it] })) }
    }

    private fun onBecameCurrent(ep: Episode) {
        if (_state.value.episode?.id == ep.id) return
        prefs.addHistory(ep.id)
        _state.update { it.copy(episode = ep, segments = emptyList()) }
        scope.launch {
            val segs = try {
                client.segments(ep.id)
            } catch (e: Exception) {
                emptyList()
            }
            if (_state.value.episode?.id == ep.id) _state.update { it.copy(segments = segs) }
        }
    }

    private val listener = object : Player.Listener {
        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            val p = _player.value ?: return
            val ep = mediaItem?.let { episodesById[it.mediaId] } ?: return
            if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO) {
                val s = _state.value
                if (s.timer is TimerSpec.Episodes) {
                    if (s.episodesLeft <= 1) {
                        finish()
                        return
                    }
                    _state.update { it.copy(episodesLeft = it.episodesLeft - 1) }
                }
            }
            // Drop what's already been played, and stop any transcode it used.
            val idx = p.currentMediaItemIndex
            if (idx > 0) {
                for (i in 0 until idx) {
                    playSessions.remove(p.getMediaItemAt(i).mediaId)?.let { s ->
                        scope.launch { client.stopEncoding(s) }
                    }
                }
                p.removeMediaItems(0, idx)
            }
            retries = 0
            lastJumpMs = System.currentTimeMillis()
            onBecameCurrent(ep)
            publishQuality()
            ensureNextQueued()
        }

        override fun onPositionDiscontinuity(
            oldPosition: Player.PositionInfo,
            newPosition: Player.PositionInfo,
            reason: Int,
        ) {
            lastJumpMs = System.currentTimeMillis()
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            val p = _player.value ?: return
            stallJob?.cancel()
            if (playbackState != Player.STATE_BUFFERING || !p.playWhenReady) return
            if (_state.value.phase != Phase.Playing) return
            val now = System.currentTimeMillis()
            // A mid-episode stall counts after 1.5 s. Loading after a seek, a new episode or a
            // quality change gets longer, since the server may be starting a transcode.
            val grace = when {
                now - lastReloadMs < 20_000L -> 15_000L
                now - lastJumpMs < 5_000L -> 8_000L
                else -> 1_500L
            }
            stallJob = scope.launch {
                delay(grace)
                val q = _player.value ?: return@launch
                if (q.playbackState == Player.STATE_BUFFERING && q.playWhenReady) onStall()
            }
        }

        override fun onTracksChanged(tracks: Tracks) {
            val p = _player.value ?: return
            val id = p.currentMediaItem?.mediaId ?: return
            if (choices[id] is Choice.Transcode) return
            val badAudio = tracks.containsType(C.TRACK_TYPE_AUDIO) && !tracks.isTypeSupported(C.TRACK_TYPE_AUDIO)
            val badVideo = tracks.containsType(C.TRACK_TYPE_VIDEO) && !tracks.isTypeSupported(C.TRACK_TYPE_VIDEO)
            if (badAudio || badVideo) reloadCurrent(useHls = true)
        }

        override fun onPlayerError(error: PlaybackException) {
            handleError(error)
        }
    }

    private val formatErrors = setOf(
        PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
        PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED,
        PlaybackException.ERROR_CODE_DECODING_FAILED,
        PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES,
        PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
        PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
        PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED,
        PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED,
    )

    private fun handleError(error: PlaybackException) {
        if (_state.value.phase != Phase.Playing) return
        retries++
        if (retries > 3) {
            halt()
            _state.update {
                it.copy(phase = Phase.Error, message = "Playback keeps failing (${error.errorCodeName}).")
            }
            return
        }
        if (error.errorCode in formatErrors) {
            reloadCurrent(useHls = true)
        } else if (error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT ||
            error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED
        ) {
            // A connection that times out is treated like a stall: same server, lower quality.
            scope.launch {
                runCatching { client.resolveBase(force = true) }
                onStall()
            }
        } else {
            // Probably the network: maybe we left home Wi-Fi. Re-pick LAN vs Tailscale and resume.
            scope.launch {
                try {
                    client.resolveBase(force = true)
                } catch (e: Exception) {
                    _state.update { it.copy(message = e.message) }
                    delay(4000)
                }
                reloadCurrent(useHls = false)
            }
        }
    }

    private fun reloadCurrent(useHls: Boolean) {
        val p = _player.value ?: return
        val currentId = p.currentMediaItem?.mediaId ?: return
        if (useHls) {
            mustTranscode.add(currentId)
            if (choices[currentId] !is Choice.Transcode) {
                choices[currentId] = Choice.Transcode(Quality.rungFor(bandwidth(), ceiling))
            }
        }
        rebuildQueue()
    }

    /** Rebuilds the queue with the current quality choices, keeping the position. */
    private fun rebuildQueue() {
        val p = _player.value ?: return
        lastReloadMs = System.currentTimeMillis()
        val idx = p.currentMediaItemIndex
        val pos = p.currentPosition
        val rebuilt = (0 until p.mediaItemCount).mapNotNull { i ->
            episodesById[p.getMediaItemAt(i).mediaId]?.let { buildItem(it) }
        }
        if (rebuilt.isEmpty()) return
        p.setMediaItems(rebuilt, idx.coerceAtMost(rebuilt.size - 1), pos)
        p.prepare()
        p.play()
        publishQuality()
    }

    // ---- controls -------------------------------------------------------------------

    fun togglePlay() {
        val p = _player.value ?: return
        if (p.isPlaying) p.pause() else p.play()
    }

    fun seekBy(deltaMs: Long) {
        val p = _player.value ?: return
        val dur = p.duration.takeIf { it != C.TIME_UNSET } ?: Long.MAX_VALUE
        p.seekTo((p.currentPosition + deltaMs).coerceIn(0L, dur))
    }

    fun skipTo(ms: Long) {
        _player.value?.seekTo(ms)
    }

    fun nextRandom() {
        val p = _player.value ?: return
        if (p.hasNextMediaItem()) {
            p.seekToNextMediaItem()
            return
        }
        scope.launch {
            queueJob?.join()
            queueNext()
            _player.value?.let { if (it.hasNextMediaItem()) it.seekToNextMediaItem() }
        }
    }

    fun banCurrent() {
        val ep = _state.value.episode ?: return
        prefs.ban(ep.id, ep.label)
        nextRandom()
    }

    // ---- sleep timer ----------------------------------------------------------------

    fun applyTimer(spec: TimerSpec, remember: Boolean = true) {
        if (remember) prefs.lastTimer = spec.encode()
        val now = System.currentTimeMillis()
        val stopAt = when (spec) {
            is TimerSpec.Minutes -> now + spec.minutes * 60_000L
            is TimerSpec.Clock -> nextClockMs(spec.hour, spec.minute, now)
            else -> null
        }
        val left = (spec as? TimerSpec.Episodes)?.count ?: 0
        _player.value?.volume = 1f
        _state.update { it.copy(timer = spec, stopAtWallMs = stopAt, episodesLeft = left, fade = 0f) }
    }

    /** The big "+15 min" button during the fade. */
    fun extend() {
        applyTimer(TimerSpec.Minutes(EXTEND_MINUTES), remember = false)
    }

    /** Milliseconds until the timer stops playback, or null if no stop is pending. */
    fun remainingMs(s: NowState = _state.value): Long? {
        val p = _player.value ?: return null
        return when (s.timer) {
            is TimerSpec.Minutes, is TimerSpec.Clock -> s.stopAtWallMs?.let { it - System.currentTimeMillis() }
            is TimerSpec.Episodes -> {
                val dur = p.duration
                if (s.episodesLeft <= 1 && dur != C.TIME_UNSET && dur > 0) dur - p.currentPosition else null
            }
            TimerSpec.Off -> null
        }
    }

    private fun startTicker() {
        tickerJob?.cancel()
        tickerJob = scope.launch {
            while (isActive) {
                tick()
                delay(250)
            }
        }
    }

    private fun tick() {
        val p = _player.value ?: return
        val s = _state.value
        if (s.phase != Phase.Playing) return
        val remaining = remainingMs(s)
        if (remaining == null) {
            if (s.fade != 0f) {
                p.volume = 1f
                _state.update { it.copy(fade = 0f) }
            }
            return
        }
        if (remaining <= 0L) {
            finish()
            return
        }
        val fade = if (remaining < FADE_MS) 1f - remaining.toFloat() / FADE_MS else 0f
        val v = 1f - fade
        p.volume = v * v
        if (kotlin.math.abs(fade - s.fade) > 0.004f || (fade == 0f && s.fade != 0f)) {
            _state.update { it.copy(fade = fade) }
        }
    }
}
