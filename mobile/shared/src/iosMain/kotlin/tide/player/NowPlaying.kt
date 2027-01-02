package tide.player

import kotlinx.cinterop.ExperimentalForeignApi
import platform.Foundation.NSURL
import platform.Foundation.NSURLSession
import platform.Foundation.NSURLSessionConfiguration
import platform.Foundation.NSURLSessionDataTask
import platform.Foundation.dataTaskWithURL
import platform.MediaPlayer.MPChangePlaybackPositionCommandEvent
import platform.MediaPlayer.MPMediaItemArtwork
import platform.MediaPlayer.MPMediaItemPropertyAlbumTitle
import platform.MediaPlayer.MPMediaItemPropertyArtist
import platform.MediaPlayer.MPMediaItemPropertyArtwork
import platform.MediaPlayer.MPMediaItemPropertyPlaybackDuration
import platform.MediaPlayer.MPMediaItemPropertyTitle
import platform.MediaPlayer.MPNowPlayingInfoCenter
import platform.MediaPlayer.MPNowPlayingInfoMediaTypeAudio
import platform.MediaPlayer.MPNowPlayingInfoPropertyDefaultPlaybackRate
import platform.MediaPlayer.MPNowPlayingInfoPropertyElapsedPlaybackTime
import platform.MediaPlayer.MPNowPlayingInfoPropertyMediaType
import platform.MediaPlayer.MPNowPlayingInfoPropertyPlaybackRate
import platform.MediaPlayer.MPRemoteCommand
import platform.MediaPlayer.MPRemoteCommandCenter
import platform.MediaPlayer.MPRemoteCommandEvent
import platform.MediaPlayer.MPRemoteCommandHandlerStatusSuccess
import platform.UIKit.UIImage
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_main_queue
import tide.model.Track

/** The lock screen, Control Center, headset and car. Main thread only. */
@OptIn(ExperimentalForeignApi::class)
internal class NowPlaying(
    onPlay: () -> Unit,
    onPause: () -> Unit,
    onToggle: () -> Unit,
    onNext: () -> Unit,
    onPrevious: () -> Unit,
    onSeek: (Long) -> Unit,
) {
    private val info = MPNowPlayingInfoCenter.defaultCenter()
    private val session = NSURLSession.sessionWithConfiguration(
        NSURLSessionConfiguration.ephemeralSessionConfiguration.apply { HTTPShouldSetCookies = false; HTTPCookieStorage = null },
    )
    private val targets = mutableListOf<Pair<MPRemoteCommand, Any>>()
    private var track: Track? = null
    private var artwork: MPMediaItemArtwork? = null
    private var loading: NSURLSessionDataTask? = null

    init { if (on("REMOTE")) {
        val center = MPRemoteCommandCenter.sharedCommandCenter()
        fun on(command: MPRemoteCommand, action: (MPRemoteCommandEvent?) -> Unit) {
            command.enabled = true
            targets += command to command.addTargetWithHandler { action(it); MPRemoteCommandHandlerStatusSuccess }
        }
        on(center.playCommand) { onPlay() }
        on(center.pauseCommand) { onPause() }
        on(center.togglePlayPauseCommand) { onToggle() }
        on(center.nextTrackCommand) { onNext() }
        on(center.previousTrackCommand) { onPrevious() }
        on(center.changePlaybackPositionCommand) { event ->
            (event as? MPChangePlaybackPositionCommandEvent)?.let { onSeek((it.positionTime * 1000).toLong()) }
        }
    } }

    fun show(next: Track) {
        if (!on("SHOWN")) return
        if (next.artworkUrl != track?.artworkUrl || artwork == null) {
            artwork = null
            loading?.cancel()
            loading = next.artworkUrl?.let { NSURL.URLWithString(artworkAt(it, 600)) }?.let { url ->
                session.dataTaskWithURL(url) { data, _, _ ->
                    val image = data?.let { UIImage(data = it) } ?: return@dataTaskWithURL
                    dispatch_async(dispatch_get_main_queue()) {
                        if (track?.artworkUrl != next.artworkUrl) return@dispatch_async
                        artwork = MPMediaItemArtwork(boundsSize = image.size) { image }
                        info.nowPlayingInfo = info.nowPlayingInfo.orEmpty() + (MPMediaItemPropertyArtwork to artwork)
                    }
                }.also { it.resume() }
            }
        }
        track = next
    }

    fun update(state: EngineState, speed: Float) {
        val shown = track ?: return
        timed("shown") { info.nowPlayingInfo = buildMap<Any?, Any?> {
            put(MPMediaItemPropertyTitle, shown.title)
            put(MPMediaItemPropertyArtist, shown.artist)
            if (shown.album.isNotEmpty()) put(MPMediaItemPropertyAlbumTitle, shown.album)
            if (state.durationMs > 0) put(MPMediaItemPropertyPlaybackDuration, state.durationMs / 1000.0)
            put(MPNowPlayingInfoPropertyElapsedPlaybackTime, state.positionMs / 1000.0)
            put(MPNowPlayingInfoPropertyPlaybackRate, if (state.playing && !state.buffering) speed.toDouble() else 0.0)
            put(MPNowPlayingInfoPropertyDefaultPlaybackRate, speed.toDouble())
            put(MPNowPlayingInfoPropertyMediaType, MPNowPlayingInfoMediaTypeAudio)
            artwork?.let { put(MPMediaItemPropertyArtwork, it) }
        } }
    }

    fun clear() {
        loading?.cancel()
        track = null
        artwork = null
        if (on("SHOWN")) info.nowPlayingInfo = null
    }

    fun close() {
        clear()
        targets.forEach { (command, target) -> command.removeTarget(target) }
        targets.clear()
        session.invalidateAndCancel()
    }
}

/** Google serves any size asked for in the address; list rows ask for thumbnails. */
internal fun artworkAt(url: String, side: Int): String =
    url.replace(Regex("=w\\d+-h\\d+"), "=w$side-h$side").replace(Regex("=s\\d+"), "=s$side")
