package tide.player

import kotlinx.cinterop.CValue
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.readValue
import kotlinx.cinterop.useContents
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import platform.AVFAudio.AVAudioSession
import platform.AVFAudio.AVAudioSessionCategoryPlayback
import platform.AVFAudio.AVAudioSessionInterruptionNotification
import platform.AVFAudio.AVAudioSessionInterruptionOptionKey
import platform.AVFAudio.AVAudioSessionInterruptionReasonKey
import platform.AVFAudio.AVAudioSessionInterruptionOptionShouldResume
import platform.AVFAudio.AVAudioSessionInterruptionTypeBegan
import platform.AVFAudio.AVAudioSessionInterruptionTypeKey
import platform.AVFAudio.AVAudioSessionMediaServicesWereResetNotification
import platform.AVFAudio.AVAudioSessionRouteChangeNotification
import platform.AVFAudio.AVAudioSessionRouteChangeReasonKey
import platform.AVFAudio.AVAudioSessionRouteChangeReasonOldDeviceUnavailable
import platform.AVFAudio.AVAudioSessionSetActiveOptionNotifyOthersOnDeactivation
import platform.AVFAudio.setActive
import platform.AVFoundation.AVAudioTimePitchAlgorithmTimeDomain
import platform.AVFoundation.allowsExternalPlayback
import platform.AVFoundation.AVPlayerActionAtItemEndAdvance
import platform.AVFoundation.AVPlayerActionAtItemEndPause
import platform.AVFoundation.AVPlayerItem
import platform.AVFoundation.CMTimeRangeValue
import platform.AVFoundation.AVPlayerItemDidPlayToEndTimeNotification
import platform.AVFoundation.AVPlayerItemFailedToPlayToEndTimeErrorKey
import platform.AVFoundation.AVPlayerItemFailedToPlayToEndTimeNotification
import platform.AVFoundation.AVPlayerItemStatusFailed
import platform.AVFoundation.AVPlayerItemStatusReadyToPlay
import platform.AVFoundation.AVPlayerTimeControlStatusPlaying
import platform.AVFoundation.AVQueuePlayer
import platform.AVFoundation.AVURLAsset
import platform.AVFoundation.actionAtItemEnd
import platform.AVFoundation.audioTimePitchAlgorithm
import platform.AVFoundation.currentTime
import platform.AVFoundation.duration
import platform.AVFoundation.forwardPlaybackEndTime
import platform.AVFoundation.loadedTimeRanges
import platform.AVFoundation.pause
import platform.AVFoundation.playImmediatelyAtRate
import platform.AVFoundation.preferredForwardBufferDuration
import platform.AVFoundation.rate
import platform.AVFoundation.seekToTime
import platform.AVFoundation.timeControlStatus
import platform.AVFoundation.volume
import platform.CoreMedia.CMTime
import platform.CoreMedia.CMTimeGetSeconds
import platform.CoreMedia.CMTimeMake
import platform.Foundation.NSDate
import platform.Foundation.NSError
import platform.Foundation.NSNotification
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSNumber
import platform.Foundation.NSOperationQueue
import platform.Foundation.NSURL
import platform.Foundation.NSValue
import platform.Foundation.timeIntervalSince1970
import tide.data.MusicError
import tide.model.Track
import tide.platform.BackgroundTime
import tide.platform.NetworkWatch
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin

/** A downloaded song. */
class LocalAudio(val path: String, val loudnessGainDb: Float?)

/**
 * Plays with AVFoundation. Everything runs on the main thread; callers may use any.
 *
 * Gapless songs share one AVQueuePlayer, which preloads and joins them itself. A crossfade
 * needs two songs audible at once, so the next one then gets a player of its own.
 *
 * In [state], `playing` means the listener wants sound. While `buffering` is true the song is not
 * ready and the position is standing still.
 */
@OptIn(ExperimentalForeignApi::class)
class IosAudioEngine(
    private val resolver: StreamResolver,
    private val network: NetworkWatch,
    private val localAudio: (videoId: String) -> LocalAudio? = { null },
) : AudioEngine {
    private class Source(val url: NSURL, val headers: Map<String, String>, val gainDb: Float?, val expiresAt: Long, val lengthMs: Long? = null, val playlist: String? = null)

    private class Song(val track: Track) {
        var source: Source? = null
        var resolving: Job? = null
        var player: AVQueuePlayer? = null
        var item: AVPlayerItem? = null
        /** The item's asset does not keep it. */
        var playlist: PlaylistInMemory? = null
        val observers = mutableListOf<Any>()
        /** Where to continue once the item can seek. Shown as the position until then. */
        var seekTarget: Long? = null
        var seeking = false
        /** How many were asked for. Only the latest one's answer counts. */
        var seeks = 0
        var missedSeeks = 0
        /** The one fresh address was used; earned back by playing on past [trustedAt]. */
        var refreshed = false
        var trustedAt = Long.MAX_VALUE
        var ended = false
        /** Told to start on what had arrived. Once for each start, so that a stall still waits for more. */
        var hurried = false
        /** Failed while it was made ready early. It is tried again when it is nearly due. */
        var later = false

        val ready get() = item?.status == AVPlayerItemStatusReadyToPlay
        val positionMs get() = seekTarget ?: item?.currentTime()?.ms() ?: 0
        private val knownMs get() = source?.lengthMs ?: track.durationSeconds?.times(1000L)
        val durationMs get() = item?.takeIf { ready }?.duration?.ms()?.let { trueLength(it, knownMs) } ?: knownMs ?: 0
        private var trimmed: AVPlayerItem? = null

        /** Ends the song where its sound does, when the file claims to be longer. */
        fun trim() {
            val item = item?.takeIf { ready && it !== trimmed } ?: return
            val told = item.duration.ms() ?: return
            trimmed = item
            if (durationMs < told) item.forwardPlaybackEndTime = CMTimeMake(durationMs, 1000)
        }
        val remainingMs get() = durationMs - positionMs
        /** How much sound has arrived past the position. */
        val aheadMs: Long get() {
            if (!on("RANGES")) return if (ready) 60_000 else 0
            val item = item ?: return 0
            val at = item.currentTime().ms() ?: return 0
            return item.loadedTimeRanges.maxOfOrNull { range ->
                val (from, length) = (range as NSValue).CMTimeRangeValue.useContents { CMTimeGetSeconds(start.readValue()) * 1000 to CMTimeGetSeconds(duration.readValue()) * 1000 }
                if (at + 100 >= from) (from + length - at).toLong() else 0
            } ?: 0
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mutableState = MutableStateFlow(EngineState())
    private val mutableEvents = MutableSharedFlow<EngineEvent>(extraBufferCapacity = 64)
    override val state: StateFlow<EngineState> = mutableState.asStateFlow()
    override val events: Flow<EngineEvent> = mutableEvents.asSharedFlow()

    private var settings = AudioSettings()
    private var current: Song? = null
    private var next: Song? = null
    /** After opening the app: the song play would continue with, silent until then. */
    private var waiting: Song? = null
    /** The song a crossfade is leaving. */
    private var leaving: Song? = null
    private var fadeMs = 0L
    private var master = 1f
    private var wanted = false
    private var resumeAfterInterruption = false
    private var ticker: Job? = null
    private var waitingSince = 0L
    private val awake = BackgroundTime("Next song")
    /** The ticker is in its long pause, which a change may cut short. */
    private var resting = false
    /** What the lock screen was last told. It counts on from there by itself. */
    private var told = EngineState()
    /** Headphones, a speaker or the car went away. */
    var onOutputGone: () -> Unit = {}
    private val sessionObservers = mutableListOf<Any>()

    private val nowPlaying = NowPlaying(
        onPlay = ::playFromOutside,
        onPause = ::pause,
        onToggle = { if (wanted) pause() else playFromOutside() },
        onNext = { emit(EngineEvent.SkipNext) },
        onPrevious = { emit(EngineEvent.SkipPrevious) },
        onSeek = ::seekTo,
    )

    init {
        observe(AVAudioSessionInterruptionNotification, null, sessionObservers) { onInterruption(it) }
        observe(AVAudioSessionRouteChangeNotification, null, sessionObservers) { note ->
            val reason = note.number(AVAudioSessionRouteChangeReasonKey)
            if (reason == AVAudioSessionRouteChangeReasonOldDeviceUnavailable.toLong()) { pause(); onOutputGone() }
        }
        // The audio service crashed: every player made before this is dead.
        observe(AVAudioSessionMediaServicesWereResetNotification, null, sessionObservers) {
            endFade()
            detachNext()
            current?.let { if (it.item != null) reopen(it) }
            if (wanted) activateSession()
        }
    }

    // Transport

    override fun load(track: Track, startAtMs: Long, play: Boolean) = onMain {
        val same = (next ?: waiting)?.takeIf { it.track.videoId == track.videoId }
        endFade()
        val usable = same?.item != null && same.item?.status != AVPlayerItemStatusFailed && same.source?.expired == false
        // One that is still being looked up goes on from there.
        if (same != null && (usable || same.item == null && same.resolving?.isActive == true)) {
            resumeAfterInterruption = false
            wanted = play && activateSession()
            if (abs(same.positionMs - startAtMs) > 300) { same.seekTarget = startAtMs; same.seeking = false }
            return@onMain change(same)
        }
        val prepared = same?.source
        clearWaiting()
        clearNext()
        current?.let(::release)
        resumeAfterInterruption = false
        wanted = play && activateSession()
        current = Song(track).apply {
            source = prepared
            if (startAtMs > 0) seekTarget = startAtMs
        }.also(::open)
        nowPlaying.show(track)
        publish()
    }

    override fun setNext(track: Track?) = onMain {
        if (track == null || next?.track?.videoId != track.videoId) clearNext()
        // Its address is fetched from tick(), once the current song has its own.
        if (track != null && next == null) next = Song(track)
        keepTicking()
    }

    override fun soon(track: Track, atMs: Long) = onMain {
        if (current != null || waiting?.track?.videoId == track.videoId) return@onMain
        clearWaiting()
        // A failure explains itself when the song is played.
        val song = Song(track).apply { if (atMs > 0) seekTarget = atMs }
        waiting = song
        open(song)
        scope.launch {
            // What comes after the place it was left at has to be fetched, not the beginning.
            while (song === waiting && !song.ready) {
                // Nothing would wake it again. Play then starts over, with a new address if need be.
                if (song.item?.status == AVPlayerItemStatusFailed) return@launch clearWaiting()
                delay(100)
            }
            if (song === waiting && song.seekTarget != null && !song.seeking) seek(song)
        }
    }

    override fun play() = onMain {
        val song = current ?: return@onMain
        resumeAfterInterruption = false
        wanted = activateSession()
        if (song.ended) {
            song.ended = false
            song.seekTarget = 0
            if (song.ready) seek(song)
        }
        when {
            song.item == null && song.resolving?.isActive != true -> open(song)
            // Paused for hours: the address is dead, so don't wait for it to fail.
            song.source?.expired == true -> { song.refreshed = true; reopen(song, fresh = true) }
        }
        applyRate()
        publish()
    }

    override fun pause() = onMain {
        resumeAfterInterruption = false
        halt()
    }

    override fun seekTo(ms: Long) = onMain {
        val song = current ?: return@onMain
        endFade()
        song.ended = false
        song.seekTarget = ms.coerceIn(0, song.durationMs.takeIf { it > 0 } ?: Long.MAX_VALUE)
        song.missedSeeks = 0
        if (song.ready) seek(song)
        keepTicking()
        publish()
    }

    /** Stays on the lock screen, paused, until [rest] says otherwise. */
    override fun stop() = onMain {
        halt()
        resumeAfterInterruption = false
        endFade()
        clearNext()
        clearWaiting()
        current?.let(::release)
        current = null
        ticker?.cancel()
        mutableState.value = EngineState()
        awake.hold(false)
        if (on("SESSION")) AVAudioSession.sharedInstance()
            .setActive(false, AVAudioSessionSetActiveOptionNotifyOthersOnDeactivation, null)
    }

    override fun apply(settings: AudioSettings) = onMain {
        val before = this.settings
        this.settings = settings
        // The two kinds of transition prepare the next song in different players.
        if ((before.crossfadeSeconds > 0) != (settings.crossfadeSeconds > 0)) detachNext()
        if (settings.crossfadeSeconds == 0) endFade()
        if (before.speed != settings.speed) applyRate()
        applyVolume()
        publish()
    }

    override fun setVolume(volume: Float) = onMain {
        master = volume.coerceIn(0f, 1f)
        applyVolume()
    }

    /**
     * What the lock screen shows while nothing is loaded: the song play would continue, or nothing
     * once the queue is empty. Ignored while a song is loaded.
     */
    fun rest(track: Track?, positionMs: Long) = onMain {
        if (current != null) return@onMain
        if (track == null) return@onMain nowPlaying.clear()
        nowPlaying.show(track)
        nowPlaying.update(EngineState(track.videoId, positionMs = positionMs, durationMs = (track.durationSeconds ?: 0) * 1000L), settings.speed)
    }

    /** Play from the lock screen, headset or car. With nothing loaded, only the queue knows what to play. */
    internal fun playFromOutside() = onMain { if (current == null) emit(EngineEvent.Play) else play() }

    /** Lets go of everything. Only tests need it: the app keeps one engine for its lifetime. */
    internal fun close() {
        stop()
        sessionObservers.forEach(NSNotificationCenter.defaultCenter::removeObserver)
        nowPlaying.close()
        scope.cancel()
    }

    /** Volumes of the players in use, current song first. For tests. */
    internal fun volumes(): List<Float> = listOfNotNull(current?.player?.volume, leaving?.player?.volume)

    internal fun clocks() = listOfNotNull(current, leaving).filter { it.item != null }.map { Triple(it.track.videoId, it.player?.timeControlStatus == AVPlayerTimeControlStatusPlaying, it.item?.currentTime()?.ms() ?: 0) }

    /** How often the current song's player was asked to seek. For tests. */
    internal val seeks get() = current?.seeks ?: 0

    /** A song is being made ready for after the app opened. For tests. */
    internal val preparing get() = waiting != null

    // Opening songs

    private fun open(song: Song) = open(song, fresh = false)

    private fun open(song: Song, fresh: Boolean) {
        song.resolving?.cancel()
        launchKept({ song.resolving = it }) {
            try {
                if (fresh || song.source == null || song.source?.expired == true) song.source = resolve(song, fresh)
                if (song === current) attach(song, newPlayer()) else if (song === waiting) attach(song, newPlayer(), early = true)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                // No address at all: asking again at once would only add requests. A new one is for
                // addresses that were given but would not play.
                giveUp(song, e)
            }
        }
        keepTicking()
    }

    private suspend fun resolve(song: Song, fresh: Boolean): Source {
        val id = song.track.videoId
        // A download that would not play is retried from the network.
        if (!fresh) localAudio(id)?.let {
            return Source(NSURL.fileURLWithPath(it.path), emptyMap(), it.loudnessGainDb, Long.MAX_VALUE)
        }
        val quality = if (network.state.value.cellular) settings.cellularQuality else settings.quality
        val info = resolver.resolve(id, quality, setOf("audio/mp4"), fresh)
        val url = NSURL.URLWithString(info.url) ?: throw MusicError.Unexpected("Unusable stream address")
        // Without a playlist the file is played as it is, only later. That also answers a refused address.
        val playlist = (if (on("HEAD")) fileHead(url, info.headers) else probeHead)?.let { songPlaylist(it, info.url) }
        return Source(url, info.headers, info.loudnessGainDb, info.expiresAtEpochMs, info.durationMs, playlist)
    }

    /** Puts the song's source in [player], after whatever it already plays. [early] fetches only its beginning. */
    private fun attach(song: Song, player: AVQueuePlayer, early: Boolean = false) {
        val source = song.source ?: return
        // Not in Apple's headers, but the only way to send more than cookies and a user agent.
        val options = source.headers.takeIf { it.isNotEmpty() }?.let { mapOf<Any?, Any?>("AVURLAssetHTTPHeaderFieldsKey" to it) }
        song.playlist = source.playlist?.let(::PlaylistInMemory)
        val item = AVPlayerItem(asset = song.playlist?.asset(options) ?: AVURLAsset(uRL = source.url, options = options))
        if (on("PITCH")) item.audioTimePitchAlgorithm = AVAudioTimePitchAlgorithmTimeDomain
        if (on("BUFFER")) item.preferredForwardBufferDuration = if (early) EARLY_SECONDS else AHEAD_SECONDS
        if (on("ITEMOBS")) observe(AVPlayerItemDidPlayToEndTimeNotification, item, song.observers) { onEnd(song) }
        if (on("ITEMOBS")) observe(AVPlayerItemFailedToPlayToEndTimeNotification, item, song.observers) { note ->
            val error = note.userInfo?.get(AVPlayerItemFailedToPlayToEndTimeErrorKey) as? NSError
            retry(song, error.toMusicError("Playback failed"))
        }
        song.item = item
        song.player = player
        player.insertItem(item, afterItem = null)
        if (on("END") || song === next && player === current?.player) player.actionAtItemEnd =
            if (song === next && player === current?.player) AVPlayerActionAtItemEndAdvance else AVPlayerActionAtItemEndPause
        applyVolume()
        if (song === current) applyRate()
    }

    /** Over AirPlay the phone sends sound. A receiver that fetched the song itself could not: it has neither the playlist nor the headers. */
    private fun newPlayer() = AVQueuePlayer().apply { if (on("AIRPLAY")) allowsExternalPlayback = false }

    /** Takes the song out of its player and forgets that player. Keeps the source. */
    private fun detach(song: Song) {
        song.observers.forEach(NSNotificationCenter.defaultCenter::removeObserver)
        song.observers.clear()
        val player = song.player
        val shared = player != null && listOfNotNull(current, next, leaving).any { it !== song && it.player === player }
        if (shared) {
            song.item?.let { player.removeItem(it) }
            player.actionAtItemEnd = AVPlayerActionAtItemEndPause
        } else {
            player?.pause()
            player?.removeAllItems()
        }
        song.item = null
        song.playlist = null
        song.player = null
        song.seeking = false
        song.missedSeeks = 0
        song.hurried = false
    }

    private fun release(song: Song) {
        song.resolving?.cancel()
        detach(song)
    }

    private fun detachNext() { next?.takeIf { it.item != null }?.let(::detach) }

    private fun clearNext() {
        next?.let(::release)
        next = null
    }

    private fun clearWaiting() {
        waiting?.let(::release)
        waiting = null
    }

    private fun reopen(song: Song, fresh: Boolean = false) {
        if (!song.ended) song.seekTarget = song.positionMs
        // The next song may be waiting in the player that is about to go.
        if (next?.player === song.player) detachNext()
        detach(song)
        open(song, fresh)
    }

    // Failure

    private fun retry(song: Song, error: Throwable) {
        if (song !== current && song !== next) return
        if (song.refreshed) return giveUp(song, error)
        song.refreshed = true
        song.trustedAt = Long.MAX_VALUE
        if (song === current) {
            endFade()
            reopen(song, fresh = true)
            publish()
        } else {
            detach(song)
            open(song, fresh = true)
        }
    }

    private fun giveUp(song: Song, error: Throwable) {
        // Not worth a message yet: when its turn comes, the controller loads it normally.
        if (song === next) return clearNext()
        if (song === waiting) return clearWaiting()
        if (song !== current) return
        song.seekTarget = song.positionMs
        val wasWanted = wanted
        wanted = false
        endFade()
        detachNext()
        detach(song)
        song.resolving = null
        // A later play() starts over with a new address.
        song.source = null
        song.refreshed = false
        publish()
        emit(EngineEvent.Failed(song.track.videoId, error.toMusicError("Playback failed"), wasWanted))
    }

    // Moving on

    private fun onEnd(song: Song) {
        if (song === leaving) return endFade()
        if (song !== current) return
        if (next?.item != null) return advance()
        song.ended = true
        wanted = false
        publish()
        // The controller needs a moment to load another song, perhaps in the background.
        awake.hold(true)
        emit(EngineEvent.Ended(song.track.videoId))
    }

    /** Makes the prepared song current; [fadeOver] keeps the old one audible that long. */
    private fun advance(fadeOver: Long = 0) {
        val new = next ?: return
        change(new, fadeOver)
        emit(EngineEvent.AdvancedToNext(new.track.videoId))
    }

    /** [new] is already in a player; whatever else was ready is let go. */
    private fun change(new: Song, fadeOver: Long = 0) {
        val old = current
        current = new
        if (next === new) next = null else clearNext()
        if (waiting === new) waiting = null else clearWaiting()
        if (fadeOver > 0) {
            leaving = old
            fadeMs = fadeOver
        } else {
            old?.let(::release)
        }
        if (on("END")) timed("atEnd") { new.player?.actionAtItemEnd = AVPlayerActionAtItemEndPause }
        if (on("BUFFER")) timed("buffer") { new.item?.preferredForwardBufferDuration = AHEAD_SECONDS }
        applyVolume()
        applyRate()
        nowPlaying.show(new.track)
        publish()
    }

    private fun endFade() {
        val old = leaving ?: return
        leaving = null
        release(old)
        applyVolume()
    }

    /** Status, position and fades are read on a timer, so there is no key-value observer to leak. */
    private fun keepTicking() {
        if (ticker?.isActive == true && !resting) return
        val woken = resting
        resting = false
        ticker?.cancel()
        launchKept({ ticker = it }) {
            // Whoever woke it is not done yet.
            if (woken) delay(20)
            while (current != null) {
                if (!tick()) break
                val pause = pauseMs()
                resting = pause == REST_MS
                delay(pause)
                resting = false
            }
        }
    }

    /** Fades need many steps. Otherwise only a song that is opening, seeking or stuck has news more than once a second. */
    private fun pauseMs(): Long {
        val song = current ?: return 200
        val crossfade = settings.crossfadeSeconds * 1000L
        // One rest lasts up to two seconds of a song at double speed.
        if (leaving != null || crossfade > 0 && song.remainingMs < crossfade + 2 * REST_MS + 500) return if (on("OFTEN")) 40 else 250
        val steady = song.ready && song.seekTarget == null && song.player?.timeControlStatus == AVPlayerTimeControlStatusPlaying &&
            next?.resolving?.isActive != true
        // Sound may start as soon as a little of it is there.
        return if (steady) REST_MS else if (waitingSince != 0L && nowMs() - waitingSince < 10_000) 50 else 200
    }

    /** Returns false once nothing can change without another call. */
    private fun tick(): Boolean {
        val song = current ?: return false
        if (song.item?.status == AVPlayerItemStatusFailed) {
            retry(song, song.item?.error.toMusicError("Playback failed"))
            return current != null
        }
        song.trim()
        next?.trim()
        if (song.ready && song.seekTarget != null && !song.seeking) seek(song)
        if (song.refreshed && song.ready && song.seekTarget == null) {
            if (song.trustedAt == Long.MAX_VALUE) song.trustedAt = song.positionMs + 10_000
            if (song.positionMs > song.trustedAt) { song.refreshed = false; song.trustedAt = Long.MAX_VALUE }
        }
        watchForStall(song)
        if (current !== song) return true
        hurry(song)
        if (leaving != null) {
            if (song.positionMs >= fadeMs) endFade() else applyVolume()
        }
        if (wanted && song.ready) prepareNext(song)
        publish(onlyIfChanged = true)
        return wanted || song.ended.not() && (song.item == null && song.resolving?.isActive == true ||
            song.item != null && (!song.ready || song.seekTarget != null))
    }

    private fun prepareNext(song: Song) {
        val following = next ?: return
        val crossfade = (settings.crossfadeSeconds * 1000L).coerceAtMost(song.durationMs / 2)
        val due = song.remainingMs < PREPARE_MS + crossfade
        if (following.item?.status == AVPlayerItemStatusFailed) {
            if (due) return retry(following, following.item?.error.toMusicError("Playback failed"))
            detach(following)
            following.later = true
        }
        if (following.resolving?.isActive == true) return
        if (following.source == null) return open(following)
        // A queue player skips to the next item when one fails, so it joins that one only near the end. Until then
        // the beginning waits in a player of its own, for whoever presses Next.
        val shared = song.player.takeIf { crossfade == 0L && due }
        if (shared != null && following.item != null && following.player !== shared) detach(following)
        if (following.item == null && (due || !following.later && song.settled) && (on("EARLY") || crossfade == 0L || song.remainingMs < 4_000)) {
            if (following.source?.expired == true) return open(following, fresh = true)
            attach(following, shared ?: newPlayer(), early = shared == null)
        }
        if (crossfade > 0 && leaving == null && following.ready && song.seekTarget == null &&
            song.durationMs > 0 && song.remainingMs <= crossfade
        ) advance(fadeOver = song.remainingMs.coerceAtLeast(1))
    }

    /** The song has what it needs for a while, so fetching something else can't make it stall. */
    private val Song.settled get() = seekTarget == null && (aheadMs >= 30_000 || positionMs + aheadMs >= durationMs - 500)

    /** AVPlayer calls a song ready only with its second fragment there, and likes to gather more. Half a second is enough to begin with. */
    private fun hurry(song: Song) {
        if (song.hurried || !wanted || song.item == null || song.seekTarget != null || song.ended) return
        val player = song.player ?: return
        if (player.timeControlStatus == AVPlayerTimeControlStatusPlaying) song.hurried = true
        else if (song.aheadMs >= START_MS) { song.hurried = true; if (on("HURRY")) timed("immediately") { player.playImmediatelyAtRate(settings.speed.coerceIn(0.5f, 2f)) } }
    }

    private fun watchForStall(song: Song) {
        val waiting = wanted && song.item != null && !song.ended && song.player?.timeControlStatus != AVPlayerTimeControlStatusPlaying
        val now = nowMs()
        if (!waiting) waitingSince = 0
        else if (waitingSince == 0L) waitingSince = now
        else if (now - waitingSince > STALL_MS) {
            waitingSince = 0
            retry(song, MusicError.Offline())
        }
    }

    // Applying state to the players

    private fun halt() {
        wanted = false
        applyRate()
        publish()
    }

    private fun applyRate() {
        val song = current ?: return
        // A song that resumes part-way stays silent until it gets there.
        val starting = song.seekTarget != null && song.player?.rate == 0f
        val rate = if (wanted && !starting && !song.ended) settings.speed.coerceIn(0.5f, 2f) else 0f
        timed("rate") { song.player?.let { if (it.rate != rate) it.rate = rate } }
        if (on("LEAVING")) timed("old rate") { leaving?.player?.rate = if (wanted) rate else 0f }
        keepTicking()
    }

    private fun applyVolume() {
        val song = current ?: return
        val along = if (leaving == null) 1.0 else (song.positionMs.toDouble() / fadeMs).coerceIn(0.0, 1.0)
        // Equal power: the pair sounds equally loud all the way through.
        if (!on("VOLUME")) return
        timed("volume") { song.player?.volume = master * gain(song) * sin(along * PI / 2).toFloat() }
        timed("old volume") { leaving?.let { it.player?.volume = master * gain(it) * cos(along * PI / 2).toFloat() } }
    }

    /** AVPlayer only turns down, so quiet songs stay as they are. */
    private fun gain(song: Song): Float {
        val db = song.source?.gainDb?.takeIf { settings.normalizeVolume } ?: return 1f
        return 10f.pow(db / 20).coerceIn(0f, 1f)
    }

    private fun seek(song: Song) {
        val item = song.item ?: return
        val target = song.seekTarget ?: return
        song.seeking = true
        song.hurried = false
        val number = ++song.seeks
        val zero = CMTimeMake(0, 1)
        item.seekToTime(CMTimeMake(target, 1000), toleranceBefore = zero, toleranceAfter = zero) { done ->
            onMain {
                // Dragging sends many, and each new one ends the one before it. That says nothing about the latest.
                if (song.item !== item || number != song.seeks) return@onMain
                if (song.seekTarget == target) {
                    // The place could not be fetched. The song is about to fail and has to go on from there, so it is
                    // kept for a moment; the next tick asks again.
                    if (!done && song.missedSeeks++ < 5) { song.seeking = false; return@onMain }
                    song.missedSeeks = 0
                    song.seekTarget = null
                    song.seeking = false
                    if (song === current) { applyRate(); publish() }
                } else if (song.seekTarget != null) {
                    // Another place was chosen without asking the player yet.
                    seek(song)
                }
            }
        }
    }

    // Reporting

    private fun publish(onlyIfChanged: Boolean = false) {
        val song = current ?: return
        // Also true for a paused song that is still opening: a Jam waits for it before starting together.
        val opening = if (song.item == null) song.resolving?.isActive == true else !song.ready || song.seekTarget != null
        val buffering = !song.ended &&
            (opening || wanted && song.player?.timeControlStatus != AVPlayerTimeControlStatusPlaying)
        val new = EngineState(song.track.videoId, wanted, buffering, song.positionMs, nowMs(), song.durationMs)
        val old = mutableState.value
        val same = old.videoId == new.videoId && old.playing == new.playing && old.buffering == new.buffering &&
            old.durationMs == new.durationMs
        if (onlyIfChanged && same && new.positionAtEpochMs - old.positionAtEpochMs < 1000) return
        mutableState.value = new
        if (!onlyIfChanged || !same || abs(new.positionMs - expected(new.positionAtEpochMs)) > 1500) {
            told = new
            nowPlaying.update(new, settings.speed)
        }
        awake.hold(wanted && buffering)
    }

    private fun expected(at: Long): Long =
        told.positionMs + if (told.playing && !told.buffering) ((at - told.positionAtEpochMs) * settings.speed).toLong() else 0

    private fun emit(event: EngineEvent) { mutableEvents.tryEmit(event) }

    // The audio session

    private fun activateSession(): Boolean {
        if (!on("SESSION") && probeActive) return true
        probeActive = true
        val session = AVAudioSession.sharedInstance()
        session.setCategory(AVAudioSessionCategoryPlayback, null)
        // Refused during a phone call; playing would only be silence.
        return session.setActive(true, null)
    }

    private fun onInterruption(note: NSNotification) {
        if (note.number(AVAudioSessionInterruptionTypeKey) == AVAudioSessionInterruptionTypeBegan.toLong()) {
            val playing = wanted
            halt()
            // A car or headset that went away must not start the music again by itself. iOS 17 and later say so.
            val gone = note.number(AVAudioSessionInterruptionReasonKey) == ROUTE_DISCONNECTED
            resumeAfterInterruption = playing && !gone
            if (gone) onOutputGone()
        } else {
            val options = note.number(AVAudioSessionInterruptionOptionKey) ?: 0
            val mayResume = options and AVAudioSessionInterruptionOptionShouldResume.toLong() != 0L
            if (resumeAfterInterruption && mayResume) play()
            resumeAfterInterruption = false
        }
    }

    private fun observe(name: String?, source: Any?, into: MutableList<Any>, action: (NSNotification) -> Unit) {
        into += NSNotificationCenter.defaultCenter.addObserverForName(name, source, NSOperationQueue.mainQueue) { note ->
            if (note != null) action(note)
        }
    }

    /** Stores the job before it runs: on the main thread it starts at once and may look for itself. */
    private fun launchKept(keep: (Job) -> Unit, work: suspend CoroutineScope.() -> Unit) {
        val job = scope.launch(start = CoroutineStart.LAZY, block = work)
        keep(job)
        job.start()
    }

    private fun onMain(action: () -> Unit) { scope.launch { action() } }

    private val Source.expired get() = expiresAt < nowMs() + 10_000

    private companion object {
        /** How long before the end the next song starts loading. */
        const val PREPARE_MS = 45_000L
        const val STALL_MS = 30_000L
        /** How much of a song that may be played soon is fetched. */
        const val EARLY_SECONDS = 10.0
        /** And of the song that plays. Left to itself AVPlayer stops at about forty seconds, too little for a tunnel. */
        const val AHEAD_SECONDS = 180.0
        /** This much sound is enough to start on. */
        const val START_MS = 500L
        /** Between two looks at a song that simply plays. */
        const val REST_MS = 1_000L
        /** AVAudioSessionInterruptionReasonRouteDisconnected, newer than the oldest iOS Tide runs on. */
        const val ROUTE_DISCONNECTED = 4L
    }
}

internal fun nowMs(): Long = (NSDate().timeIntervalSince1970 * 1000).toLong()

@OptIn(ExperimentalForeignApi::class)
private fun CValue<CMTime>.ms(): Long? = CMTimeGetSeconds(this).takeIf { it.isFinite() }?.let { (it * 1000).toLong() }

private fun NSNotification.number(key: String?): Long? = (userInfo?.get(key) as? NSNumber)?.longLongValue

/** Probe only: what is left out, by name, and how long one call held the main thread. */
internal val probeOff: Set<String> by lazy { (platform.Foundation.NSProcessInfo.processInfo.environment["OFF"] as? String ?: "").split(",").toSet() }
internal fun on(name: String) = name !in probeOff && "ALL" !in probeOff
internal var probeHead: ByteArray? = null
internal inline fun <T> timed(name: String, act: () -> T): T { val from = nowMs(); val out = act(); val took = nowMs() - from; if (took > 40) println("HELD $name $took ms"); return out }
private var probeActive = false
