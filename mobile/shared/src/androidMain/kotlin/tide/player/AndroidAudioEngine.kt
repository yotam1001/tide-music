@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package tide.player

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.util.Log
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlaybackException
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.RenderersFactory
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.MediaCodecAudioRenderer
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy.LoadErrorInfo
import java.io.File
import java.util.concurrent.Executors
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import tide.data.MusicError
import tide.model.Track

internal class LocalSong(val file: File, val gainDb: Float?)

/**
 * Media3 playback. Main thread only.
 *
 * Without crossfade one player holds the current and the next song and joins them without a gap.
 * With crossfade the next song waits in a second player; both sound while their volumes cross, and
 * then the second becomes the main one. [EngineEvent.AdvancedToNext] comes when the fade is over:
 * until then the next song can still be changed, which cancels the fade.
 */
class AndroidAudioEngine internal constructor(
    private val context: Context,
    private val store: AudioStore,
    private val saved: (videoId: String) -> LocalSong?,
) : AudioEngine {
    private inner class Deck : Player.Listener {
        val tone = ToneProcessor(store::gainDb).also { it.settings = settings }
        val player: ExoPlayer = ExoPlayer.Builder(context, audioOnly(tone), DefaultMediaSourceFactory(store.playback).setLoadErrorHandlingPolicy(patience))
            // Half a second of music is enough to begin with; after a real gap it waits for more.
            // And it loads in gulps with long rests between them, so that the phone's radio can sleep instead of sipping all the time.
            .setLoadControl(DefaultLoadControl.Builder().setBufferDurationsMs(50_000, 150_000, 500, 1_500).build())
            .setLooper(Looper.getMainLooper())
            .setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build(), false)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .build()

        init {
            player.addListener(this)
            tune()
        }

        fun tune() {
            tone.settings = settings
            player.playbackParameters = PlaybackParameters(settings.speed)
            player.skipSilenceEnabled = settings.skipSilence
        }

        fun clear() {
            player.stop()
            player.clearMediaItems()
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            if (this !== main) return
            if (playbackState == Player.STATE_ENDED) onSongEnded() else {
                if (playbackState == Player.STATE_READY) stage()
                publish()
            }
        }

        /** Wi-Fi is only kept wide awake for songs that come over it, not for downloaded ones. */
        override fun onTimelineChanged(timeline: Timeline, reason: Int) {
            val streams = (0 until player.mediaItemCount).any { player.getMediaItemAt(it).localConfiguration?.uri?.scheme == SongKey.SCHEME }
            player.setWakeMode(if (streams) C.WAKE_MODE_NETWORK else C.WAKE_MODE_LOCAL)
        }

        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            if (this === main && reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO) onJoined(mediaItem?.mediaId)
        }

        override fun onPositionDiscontinuity(old: Player.PositionInfo, new: Player.PositionInfo, reason: Int) {
            if (this === main) publish()
        }

        override fun onPlayerError(error: PlaybackException) {
            if (this === main) onMainError(error) else {
                // Left for the moment it is due; then it loads in the main player and explains itself.
                standbyBroken = true
                endFade()
                clear()
            }
        }
    }

    private var settings = AudioSettings()
    private val handler = Handler(Looper.getMainLooper())
    private val disk = Executors.newSingleThreadExecutor()
    private val patience = Patience()
    private var main = Deck()
    private var standby: Deck? = null

    private var current: Track? = null
    private var next: Track? = null
    private var standbyBroken = false
    private var fading = false
    private var fadeFromMs = 0L
    private var fadeMs = 0L
    private var repaired = false

    /** The listener wants sound; [interrupted] is a call or another app in the way. */
    private var wanted = false
    private var interrupted = false
    private var claims = 0
    private var volume = 1f
    private var publishedAt = 0L

    private val focus = AudioFocus(context, onPause = ::pause, onInterrupted = { interrupted = true; drive() }, onReturned = { interrupted = false; drive() })
    private val _state = MutableStateFlow(EngineState())
    override val state: StateFlow<EngineState> = _state.asStateFlow()
    private val _events = MutableSharedFlow<EngineEvent>(extraBufferCapacity = 64)
    override val events: SharedFlow<EngineEvent> = _events.asSharedFlow()

    private val ticker = object : Runnable {
        override fun run() {
            if (!sounding()) return
            followFade()
            lookAhead()
            if (SystemClock.elapsedRealtime() - publishedAt >= 900) publish()
            handler.postDelayed(this, restMs())
        }
    }

    /** Since when the song has gone on without anything happening to it. */
    private var steadyFrom = 0L

    /**
     * Everyone who shows the position counts on from the last one reported, and the player tells of every change by
     * itself. So a song that simply plays is looked at rarely, for hours with the screen off. Skipped silence can't
     * be counted on from anywhere.
     */
    private fun restMs(): Long {
        if (fading) return 25
        val player = main.player
        val fetched = next.let { it == null || it.videoId == early }
        val steady = fetched && !settings.skipSilence && player.playbackState == Player.STATE_READY && SystemClock.elapsedRealtime() - steadyFrom > 10_000
        val left = if (player.duration == C.TIME_UNSET) null else player.duration - player.currentPosition
        return fadeRestMs(left, settings.crossfadeSeconds * 1000L, PRELOAD_MS, settings.speed, if (steady) 4_000 else 1_000)
    }

    /** After a change, which may bring something to do while the ticker rests. */
    private fun lookSoon() {
        steadyFrom = SystemClock.elapsedRealtime()
        if (fading || !sounding()) return
        handler.removeCallbacks(ticker)
        handler.postDelayed(ticker, 200)
    }

    /** The song whose beginning was last fetched early. */
    private var early: String? = null

    /** Fetches the beginning of the next song once this one has enough to go on, so that skipping to it is heard at once. */
    private fun lookAhead() {
        val following = next ?: return
        val player = main.player
        if (following.videoId == early || player.playbackState != Player.STATE_READY) return
        val whole = player.duration != C.TIME_UNSET && player.bufferedPosition >= player.duration
        if (whole || player.totalBufferedDuration >= 10_000) soon(following)
    }

    override fun soon(track: Track, atMs: Long) {
        early = track.videoId
        if (saved(track.videoId) == null) store.fetchStart(key(track.videoId))
    }

    override fun load(track: Track, startAtMs: Long, play: Boolean) {
        store.stopFetching(track.videoId)
        endFade()
        standby?.clear()
        current = track
        next = null
        repaired = false
        main.player.setMediaItem(item(track), startAtMs)
        main.player.prepare()
        if (play) play() else pause()
    }

    override fun setNext(track: Track?) {
        if (track?.videoId == next?.videoId && !standbyBroken) {
            next = track
            return
        }
        endFade()
        standby?.clear()
        standbyBroken = false
        next = track
        unjoin()
        stage()
        lookSoon()
    }

    override fun play() {
        if (current == null) return
        wanted = true
        claims = 0
        claim()
    }

    /**
     * Since Android 15 only a foreground service may take the sound, and one started by a headset
     * button needs a moment to become that. A phone call refuses for longer than this waits.
     */
    private fun claim() {
        handler.removeCallbacks(claimAgain)
        when (focus.claim()) {
            AudioFocus.Answer.Granted -> interrupted = false
            AudioFocus.Answer.Later -> interrupted = true
            AudioFocus.Answer.Refused -> if (claims++ < 12) {
                publish(waiting = true)
                handler.postDelayed(claimAgain, 250)
                return
            } else wanted = false
        }
        drive()
    }

    private val claimAgain = Runnable { if (wanted) claim() }

    override fun pause() {
        wanted = false
        interrupted = false
        handler.removeCallbacks(claimAgain)
        drive()
    }

    override fun seekTo(ms: Long) {
        if (current == null) return
        endFade()
        main.player.seekTo(ms)
        publish()
        lookSoon()
    }

    override fun stop() {
        pause()
        endFade()
        main.clear()
        standby?.clear()
        current = null
        next = null
        focus.release()
        publish()
    }

    override fun apply(settings: AudioSettings) {
        val fadeChanged = settings.crossfadeSeconds != this.settings.crossfadeSeconds
        this.settings = settings
        main.tune()
        standby?.tune()
        lookSoon()
        if (!fadeChanged) return
        endFade()
        standbyBroken = false
        if (settings.crossfadeSeconds == 0) {
            standby?.player?.release()
            standby = null
        } else standby?.clear()
        stage()
    }

    override fun setVolume(volume: Float) {
        this.volume = volume.coerceIn(0f, 1f)
        mix()
    }

    private fun sounding() = wanted && !interrupted && current != null

    private fun drive() {
        val on = sounding()
        steadyFrom = SystemClock.elapsedRealtime()
        main.player.playWhenReady = on
        standby?.player?.playWhenReady = on && fading
        handler.removeCallbacks(ticker)
        if (on) handler.post(ticker)
        publish()
    }

    // Joining

    private fun fadeLength(): Long {
        val length = settings.crossfadeSeconds * 1000L
        val duration = main.player.duration
        val following = next?.durationSeconds?.times(1000L)
        return if (length == 0L || duration == C.TIME_UNSET || duration < length * 2 || (following != null && following < length * 2)) 0 else length
    }

    /** Puts the next song where it will start from: behind this one, or later in the second player. */
    private fun stage() {
        val following = next ?: return
        if (settings.crossfadeSeconds > 0 && main.player.duration == C.TIME_UNSET) return
        if (fadeLength() > 0) unjoin()
        else if (main.player.mediaItemCount > 0 && !main.player.hasNextMediaItem()) main.player.addMediaItem(item(following))
    }

    private fun unjoin() {
        val after = main.player.currentMediaItemIndex + 1
        if (main.player.mediaItemCount > after) main.player.removeMediaItems(after, main.player.mediaItemCount)
    }

    private fun onJoined(videoId: String?) {
        val arrived = next?.takeIf { it.videoId == videoId } ?: return
        if (main.player.currentMediaItemIndex > 0) main.player.removeMediaItems(0, main.player.currentMediaItemIndex)
        arrive(arrived)
    }

    private fun arrive(track: Track) {
        current = track
        next = null
        repaired = false
        standbyBroken = false
        publish()
        lookSoon()
        _events.tryEmit(EngineEvent.AdvancedToNext(track.videoId))
    }

    private fun followFade() {
        val following = next ?: return
        val player = main.player
        if (fading) {
            mix()
            return
        }
        val length = fadeLength()
        if (length == 0L || standbyBroken) return
        val left = player.duration - player.currentPosition
        if (left > length + PRELOAD_MS * settings.speed) return
        val deck = standby ?: Deck().also { standby = it }
        if (deck.player.mediaItemCount == 0) {
            deck.player.volume = 0f
            deck.player.playWhenReady = false
            deck.player.setMediaItem(item(following))
            deck.player.prepare()
        }
        // A late song still gets what is left of the fade; under a second would sound like a cut.
        if (left in 1_000..length && deck.player.playbackState == Player.STATE_READY) {
            fading = true
            fadeFromMs = player.currentPosition
            fadeMs = left
            mix()
            deck.player.playWhenReady = true
        }
    }

    private fun mix() {
        if (fading) {
            val (out, into) = crossfadeGains((main.player.currentPosition - fadeFromMs).toFloat() / fadeMs)
            main.player.volume = out * volume
            standby?.player?.volume = into * volume
        } else main.player.volume = volume
    }

    /** Back to the current song alone. */
    private fun endFade() {
        if (fading) {
            fading = false
            standby?.clear()
        }
        mix()
    }

    private fun onSongEnded() {
        val following = next
        val deck = standby
        if (following == null) {
            wanted = false
            val ended = current ?: return
            drive()
            focus.release()
            _events.tryEmit(EngineEvent.Ended(ended.videoId))
        } else if (deck != null && deck.player.mediaItemCount > 0 && !standbyBroken) {
            val old = main
            main = deck
            standby = old
            fading = false
            old.clear()
            mix()
            arrive(following)
            drive()
        } else {
            moveTo(following)
            main.player.prepare()
            drive()
        }
    }

    /** Makes [track] the current song without having joined it. It still has to be prepared. */
    private fun moveTo(track: Track) {
        main.player.setMediaItem(item(track))
        arrive(track)
    }

    // Trouble

    private fun onMainError(error: PlaybackException) {
        val known = error.musicError()
        val following = next
        if (following != null && atBoundary(error)) {
            // It is the next song that failed, perhaps long ago, and this one is over.
            moveTo(following)
            if (known == null || known is MusicError.Offline || known is MusicError.ServerTrouble) {
                main.player.prepare()
                drive()
                return
            }
        }
        val track = current ?: return
        if (known == null && !repaired) {
            // A damaged or mixed cached copy, or a decoder that gave up: start once more from the network.
            repaired = true
            val at = main.player.currentPosition
            val keys = AudioQuality.entries.map { SongKey(track.videoId, it) }
            disk.execute {
                keys.forEach(store::forget)
                handler.post {
                    if (current !== track || main.player.playbackState != Player.STATE_IDLE) return@post
                    main.player.seekTo(at)
                    main.player.prepare()
                    drive()
                }
            }
            publish(waiting = true)
            return
        }
        val missed = wanted
        wanted = false
        endFade()
        drive()
        focus.release()
        // The original error can name addresses, so it goes no further.
        _events.tryEmit(EngineEvent.Failed(track.videoId, known ?: MusicError.Unexpected("It couldn't be decoded"), missed))
    }

    /** Media3 reports a joined song's loading error when the one before it has been read, just before its end. */
    private fun atBoundary(error: PlaybackException): Boolean {
        val player = main.player
        val left = player.duration - player.currentPosition
        return (error as? ExoPlaybackException)?.type == ExoPlaybackException.TYPE_SOURCE && player.hasNextMediaItem() &&
            player.duration != C.TIME_UNSET && left < BOUNDARY_MS * settings.speed
    }

    private class Patience : DefaultLoadErrorHandlingPolicy(6) {
        override fun getRetryDelayMsFor(loadErrorInfo: LoadErrorInfo): Long {
            val causes = loadErrorInfo.exception.causes()
            causes.firstNotNullOfOrNull { it as? MusicError }?.let { return retryDelayMs(it, loadErrorInfo.errorCount) ?: C.TIME_UNSET }
            val hopeless = causes.any { it is StreamChanged || it is HttpDataSource.InvalidResponseCodeException && it.responseCode in 400..499 }
            return if (hopeless) C.TIME_UNSET else super.getRetryDelayMsFor(loadErrorInfo)
        }
    }

    // Songs

    private fun item(track: Track): MediaItem {
        val local = saved(track.videoId)
        if (local != null) store.setGain(track.videoId, local.gainDb)
        return MediaItem.Builder().setMediaId(track.videoId).setUri(local?.let { Uri.fromFile(it.file) } ?: key(track.videoId).uri).build()
    }

    /** A whole cached copy beats the network, at the chosen quality or better; offline, at any. */
    private fun key(videoId: String): SongKey {
        val network = context.getSystemService(ConnectivityManager::class.java).let { it.getNetworkCapabilities(it.activeNetwork) }
        val metered = network?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) == false
        val chosen = if (metered) settings.cellularQuality else settings.quality
        val usable = AudioQuality.entries.filter { it >= chosen || network == null }.sortedBy { it != chosen }
        return usable.map { SongKey(videoId, it) }.firstOrNull(store::isComplete) ?: SongKey(videoId, chosen)
    }

    private fun publish(waiting: Boolean = false) {
        publishedAt = SystemClock.elapsedRealtime()
        val track = current
        _state.value = if (track == null) EngineState() else EngineState(
            videoId = track.videoId,
            playing = sounding(),
            buffering = waiting || main.player.playbackState == Player.STATE_BUFFERING,
            positionMs = main.player.currentPosition.coerceAtLeast(0),
            positionAtEpochMs = System.currentTimeMillis(),
            durationMs = main.player.duration.takeIf { it != C.TIME_UNSET } ?: ((track.durationSeconds ?: 0) * 1000L),
        )
    }

    private fun audioOnly(tone: ToneProcessor) = RenderersFactory { handler, _, listener, _, _ ->
        val sink = DefaultAudioSink.Builder(context).setAudioProcessors(arrayOf(tone)).build()
        arrayOf<Renderer>(MediaCodecAudioRenderer(context, MediaCodecSelector.DEFAULT, handler, listener, sink))
    }

    private companion object {
        /** Long enough to find the address and fill a buffer on a slow connection. */
        const val PRELOAD_MS = 15_000L
        /** More than the sound that can still be waiting in the output when the last byte has been read. */
        const val BOUNDARY_MS = 2_000L

        // Media3's own log lines can carry host names and addresses.
        init { Log.setLogLevel(Log.LOG_LEVEL_OFF) }
    }
}
