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

    fun apple() {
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
    fun bare_list() = fades("bare_list", true)
    fun bare_file() = fades("bare_file", false)

    private fun with(name: String) = name in with || "EVERY" in with
    private val with by lazy { (platform.Foundation.NSProcessInfo.processInfo.environment["WITH"] as? String ?: "").split(",").toSet() }

    /** One crossfade by bare players, with the parts of Tide's player that WITH names. */
    @Test fun bare_with() {
        val session = AVAudioSession.sharedInstance()
        val keep = mutableListOf<Any>()
        if (with("NET")) keep += NetworkWatch()
        if (with("REMOTE")) keep += NowPlaying({}, {}, {}, {}, {}, {})
        val zero = CMTimeMake(0, 1)
        fun streamed(server: ToneServer, head: ByteArray?, id: Int): AVQueuePlayer {
            val url = server.url("song?$id"); val options = mapOf<Any?, Any?>("AVURLAssetHTTPHeaderFieldsKey" to mapOf("X-Tide-Test" to "yes"))
            val list = head?.let { songPlaylist(it, url) }
            val asset = if (list != null) PlaylistInMemory(list).also { keep += it }.asset(options) else AVURLAsset(uRL = NSURL.URLWithString(url)!!, options = options)
            val item = AVPlayerItem(asset = asset)
            if (with("OBS")) for (name in listOf(AVPlayerItemDidPlayToEndTimeNotification, AVPlayerItemFailedToPlayToEndTimeNotification))
                keep += platform.Foundation.NSNotificationCenter.defaultCenter.addObserverForName(name, item, platform.Foundation.NSOperationQueue.mainQueue) { _ -> }
            return AVQueuePlayer().apply { insertItem(item, afterItem = null); if (with("END")) actionAtItemEnd = AVPlayerActionAtItemEndPause }
        }
        fun AVQueuePlayer.seek(ms: Long) { var there = false; until { currentItem?.status == AVPlayerItemStatusReadyToPlay }
            currentItem?.seekToTime(CMTimeMake(ms, 1000), toleranceBefore = zero, toleranceAfter = zero) { _ -> there = true }; until { there } }
        fun activate() { session.setCategory(AVAudioSessionCategoryPlayback, null); session.setActive(true, null) }
        fun letGo() { session.setActive(false, AVAudioSessionSetActiveOptionNotifyOthersOnDeactivation, null) }

        if (with("GAP")) {
            // As the test before it: two songs in one queue, then the end of the second one, then its start again.
            val tone = toneFile(9); val server = ToneServer(tone); activate()
            val queue = streamed(server, null, 1); queue.actionAtItemEnd = AVPlayerActionAtItemEndAdvance
            queue.seek(5_000); queue.rate = 1f; pump(300)
            val first = queue.currentItem
            queue.insertItem(AVPlayerItem(asset = AVURLAsset(uRL = NSURL.URLWithString(server.url("song?2"))!!, options = mapOf<Any?, Any?>("AVURLAssetHTTPHeaderFieldsKey" to mapOf("X-Tide-Test" to "yes")))), afterItem = null)
            until { queue.currentItem !== first && queue.at() > 500 }
            queue.actionAtItemEnd = AVPlayerActionAtItemEndPause
            queue.seek(8_300); until { queue.at() >= 8_990 || !queue.says() }; queue.rate = 0f
            queue.seek(0); queue.rate = 1f; until { queue.at() > 200 }
            queue.pause(); queue.removeAllItems(); letGo(); server.stop(); pump(50)
        }
        val head = FileSystem.SYSTEM.read(file.toPath()) { readByteArray() }.let { it.copyOf(minOf(it.size, 16_384)) }
        val server = ToneServer(file); activate()
        val a = streamed(server, head, 1); a.seek(4_000); a.rate = 1f
        if (!with("EARLY")) { until { a.at() > 4_030 }; pump(200) }
        val b = streamed(server, head, 2); until { b.currentItem?.status == AVPlayerItemStatusReadyToPlay }
        until { a.at() >= 6_000 }
        (platform.Foundation.NSProcessInfo.processInfo.environment["MARK"] as? String)?.let { platform.posix.fclose(platform.posix.fopen(it, "w")) }
        until { a.at() >= 7_000 }
        if (with("END")) b.actionAtItemEnd = AVPlayerActionAtItemEndPause
        b.volume = 0f; b.rate = 1f
        if (with("LEAVING")) a.rate = 1f
        var still = 0L; var last = 0L; var moved = 0L; val end = nowMs() + 1_900; var ramp = 0L
        while (nowMs() < end) {
            pump(20); val at = b.at(); val now = nowMs()
            if (!b.says() || at != last || moved == 0L) { last = at; moved = now } else still = maxOf(still, now - moved)
            if (with("RAMP") && now - ramp >= 40) {
                ramp = now; val along = (at / 2000.0).coerceIn(0.0, 1.0) * kotlin.math.PI / 2
                a.volume = kotlin.math.cos(along).toFloat(); b.volume = kotlin.math.sin(along).toFloat()
                listOf(a, b).forEach { it.currentItem?.loadedTimeRanges; it.at() }
            }
        }
        for (p in listOf(a, b)) { p.pause(); p.removeAllItems() }
        letGo(); server.stop()
        println("STALL clock still $still ms, bare with $with (${keep.size})")
    }
}
