package tide.player

import kotlinx.cinterop.ExperimentalForeignApi
import platform.AVFAudio.AVAudioSession
import platform.AVFAudio.AVAudioSessionCategoryPlayback
import platform.AVFAudio.AVAudioSessionSetActiveOptionNotifyOthersOnDeactivation
import platform.AVFAudio.setActive
import platform.AVFoundation.*
import platform.CoreFoundation.CFRunLoopRunInMode
import platform.CoreFoundation.kCFRunLoopDefaultMode
import platform.CoreMedia.CMTimeGetSeconds
import platform.CoreMedia.CMTimeMake
import platform.Foundation.NSURL
import tide.data.MusicError
import tide.model.Track
import tide.platform.NetworkWatch
import kotlin.test.Test

/** How long a player that says it plays stands still: Apple's alone, and Tide's, many songs in one process. */
@OptIn(ExperimentalForeignApi::class)
class StallProbe {
    private val file by lazy { countedTwice(toneFile(9)) }
    private fun pump(ms: Long) { val end = nowMs() + ms; do CFRunLoopRunInMode(kCFRunLoopDefaultMode, 0.01, false) while (nowMs() < end) }
    private fun until(done: () -> Boolean): Long { val from = nowMs(); while (!done() && nowMs() - from < 8_000) pump(10); return nowMs() - from }
    private fun AVPlayer.at() = (CMTimeGetSeconds(currentTime()) * 1000).let { if (it.isNaN()) -1L else it.toLong() }
    private fun AVPlayer.says() = timeControlStatus == AVPlayerTimeControlStatusPlaying

    private fun bare(from: Int): AVQueuePlayer {
        val item = AVPlayerItem(asset = AVURLAsset(uRL = NSURL.fileURLWithPath(file), options = null))
        val player = AVQueuePlayer()
        player.insertItem(item, afterItem = null)
        until { item.status == AVPlayerItemStatusReadyToPlay }
        if (from > 0) {
            val zero = CMTimeMake(0, 1); var there = false
            item.seekToTime(CMTimeMake(from.toLong(), 1000), toleranceBefore = zero, toleranceAfter = zero) { _ -> there = true }
            until { there }
        }
        return player
    }

    @Test fun apple() {
        val session = AVAudioSession.sharedInstance()
        repeat(14) { round ->
            session.setCategory(AVAudioSessionCategoryPlayback, null); session.setActive(true, null)
            val a = bare(5_000); a.rate = 1f
            until { a.says() }; val first = until { a.at() > 5_030 }
            pump(1_000)
            val b = bare(0); b.rate = 1f
            until { b.says() }; val second = until { b.at() > 30 }
            pump(700)
            for (p in listOf(a, b)) { p.pause(); p.removeAllItems() }
            session.setActive(false, AVAudioSessionSetActiveOptionNotifyOthersOnDeactivation, null)
            println("STALL apple $round: first $first ms, second $second ms")
            pump(150)
        }
    }

    @Test fun tide() {
        repeat(14) { round ->
            val engine = IosAudioEngine(object : StreamResolver {
                override suspend fun resolve(videoId: String, quality: AudioQuality, containers: Set<String>, fresh: Boolean): StreamInfo = throw MusicError.Offline()
            }, NetworkWatch()) { LocalAudio(file, null) }
            engine.load(Track("a", "a", "a", durationSeconds = 9), startAtMs = 5_000)
            until { engine.state.value.let { it.playing && !it.buffering } }; val first = until { moved(engine, 5_030) }
            pump(1_000)
            engine.load(Track("b", "b", "b", durationSeconds = 9))
            until { engine.state.value.let { it.videoId == "b" && it.playing && !it.buffering } }; val second = until { moved(engine, 30) }
            pump(700)
            engine.close()
            println("STALL tide $round: first $first ms, second $second ms")
            pump(150)
        }
    }
    private fun moved(engine: IosAudioEngine, past: Int) = (engine.probeAt() ?: -1) > past
}
