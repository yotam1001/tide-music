package tide.player

import kotlinx.cinterop.ExperimentalForeignApi
import okio.FileSystem
import okio.Path.Companion.toPath
import okio.SYSTEM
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
    /** As Tide's crossfade and the song after it, with nothing of Tide's engine. [list] describes the song as a playlist. */
    private fun fades(name: String, list: Boolean) {
        val session = AVAudioSession.sharedInstance()
        val head = FileSystem.SYSTEM.read(file.toPath()) { readByteArray() }.let { it.copyOf(minOf(it.size, 16_384)) }
        repeat((platform.Foundation.NSProcessInfo.processInfo.environment["ROUNDS"] as? String)?.toInt() ?: 6) { round ->
            val server = ToneServer(file); val kept = mutableListOf<Any>()
            fun streamed(id: Int): AVQueuePlayer {
                val url = server.url("song?$id"); val options = mapOf<Any?, Any?>("AVURLAssetHTTPHeaderFieldsKey" to mapOf("X-Tide-Test" to "yes"))
                val asset = if (list) PlaylistInMemory(songPlaylist(head, url)!!).also { kept += it }.asset(options) else AVURLAsset(uRL = NSURL.URLWithString(url)!!, options = options)
                val item = AVPlayerItem(asset = asset)
                val player = AVQueuePlayer(); player.insertItem(item, afterItem = null)
                return player
            }
            fun AVQueuePlayer.seek(ms: Long) { val zero = CMTimeMake(0, 1); var there = false; until { currentItem?.status == AVPlayerItemStatusReadyToPlay }
                currentItem?.seekToTime(CMTimeMake(ms, 1000), toleranceBefore = zero, toleranceAfter = zero) { _ -> there = true }; until { there } }
            session.setCategory(AVAudioSessionCategoryPlayback, null); session.setActive(true, null)
            val a = streamed(1); a.seek(4_000); a.rate = 1f
            until { a.says() }; val first = until { a.at() > 4_030 }
            pump(200); val b = streamed(2); until { b.currentItem?.status == AVPlayerItemStatusReadyToPlay }
            until { a.at() >= 7_000 }; b.volume = 0f; b.rate = 1f
            until { b.says() }; val second = until { b.at() > 30 }
            until { a.at() >= 8_950 || a.at() < 0 }
            for (p in listOf(a, b)) { p.pause(); p.removeAllItems() }
            session.setActive(false, AVAudioSessionSetActiveOptionNotifyOthersOnDeactivation, null); server.stop(); pump(120)
            session.setActive(true, null)
            val c = bare(7_000); c.rate = 1f
            until { c.says() }; val third = until { c.at() > 7_030 }
            pump(1_500); c.pause(); c.removeAllItems()
            session.setActive(false, AVAudioSessionSetActiveOptionNotifyOthersOnDeactivation, null)
            println("STALL $name $round: first $first ms, faded in $second ms, after it $third ms"); pump(120)
        }
    }
    @Test fun bare_list() = fades("bare_list", true)
    @Test fun bare_file() = fades("bare_file", false)

    private fun moved(engine: IosAudioEngine, past: Int) = (engine.probeAt() ?: -1) > past
}
