package tide.player

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okio.FileSystem
import okio.Path.Companion.toPath
import okio.SYSTEM
import platform.AVFAudio.AVAudioSession
import platform.AVFAudio.AVAudioSessionInterruptionNotification
import platform.AVFAudio.AVAudioSessionInterruptionOptionKey
import platform.AVFAudio.AVAudioSessionInterruptionReasonKey
import platform.AVFAudio.AVAudioSessionInterruptionTypeKey
import platform.AVFAudio.AVAudioSessionRouteChangeNotification
import platform.AVFAudio.AVAudioSessionRouteChangeReasonKey
import platform.AVFoundation.AVURLAsset
import platform.CoreFoundation.CFRunLoopRunInMode
import platform.CoreFoundation.kCFRunLoopDefaultMode
import platform.CoreMedia.CMTimeGetSeconds
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSURL
import platform.Foundation.NSURLIsExcludedFromBackupKey
import platform.Foundation.NSUUID
import platform.MediaPlayer.MPMediaItemPropertyTitle
import platform.MediaPlayer.MPNowPlayingInfoCenter
import platform.MediaPlayer.MPNowPlayingInfoPropertyPlaybackRate
import tide.Settings
import tide.SettingsStore
import tide.data.LyricsStore
import tide.data.MusicError
import tide.model.LyricLine
import tide.model.Lyrics
import tide.model.Track
import tide.platform.NetworkWatch
import kotlin.math.abs
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Real AVFoundation playback of a generated tone. Needs a booted simulator, never the internet. */
@OptIn(ExperimentalForeignApi::class)
class IosPlaybackTest {
    private val server = ToneServer(tone)
    private val resolver = FakeResolver(server)
    private val network = NetworkWatch()
    private val watching = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val events = mutableListOf<EngineEvent>()
    private val engine = IosAudioEngine(resolver, network).also { engine ->
        watching.launch { engine.events.collect { events += it } }
        pump(0.05)
    }

    @AfterTest fun tearDown() {
        engine.close()
        watching.cancel()
        server.stop()
        pump(0.1)
    }

    @Test fun plays_pauses_and_seeks_with_the_stream_headers() {
        engine.load(track("a"))
        until("sound") { state.playing && !state.buffering && state.positionMs > 500 }
        assertTrue(server.served.value > 0)
        assertEquals(0, server.refused.value, "AVPlayer left out the stream's headers")
        assertTrue(abs(state.durationMs - TONE_SECONDS * 1000) < 200, "duration ${state.durationMs}")
        assertEquals(setOf("audio/mp4"), resolver.containers)
        val shown = MPNowPlayingInfoCenter.defaultCenter().nowPlayingInfo
        assertEquals("Song a", shown?.get(MPMediaItemPropertyTitle))

        engine.pause()
        assertFalse(state.playing, "a Jam reads the state right after pausing")
        val held = state.positionMs
        pump(0.6)
        engine.seekTo(4_000)
        assertTrue(held < 3_000)
        until("seek while paused") { !state.buffering && abs(state.positionMs - 4_000) < 50 }
        pump(0.6)
        assertTrue(abs(state.positionMs - 4_000) < 50, "moved while paused: ${state.positionMs}")

        engine.play()
        until("resume after the seek") { !state.buffering && state.positionMs > 4_300 }
        engine.seekTo(1_000)
        until("seek while playing") { !state.buffering && state.positionMs in 1_000..3_000 }
    }

    @Test fun starts_part_way_without_playing() {
        engine.load(track("a"), startAtMs = 3_000, play = false)
        pump(0.02)
        assertTrue(state.buffering && !state.playing, "a Jam would take an unopened song as ready")
        until("prepared") { !state.playing && !state.buffering && server.served.value > 0 }
        pump(1.0)
        assertTrue(abs(state.positionMs - 3_000) < 50, "at ${state.positionMs}")
        engine.play()
        until("sound") { !state.buffering && state.positionMs > 3_300 }
    }

    @Test fun next_song_follows_without_a_gap() = nextSongFollows()

    @Test fun a_length_read_twice_still_ends_on_time() {
        assertTrue(CMTimeGetSeconds(AVURLAsset(uRL = NSURL.fileURLWithPath(twice), options = null).duration) > TONE_SECONDS * 1.9, "the file no longer shows the mistake")
        withDoubledFile {
            nextSongFollows()
            assertTrue(abs(state.durationMs - TONE_SECONDS * 1000) < 200, "duration ${state.durationMs}")
        }
    }

    @Test fun a_length_read_twice_still_crossfades() = withDoubledFile { crossfades() }

    @Test fun a_download_read_twice_still_ends_on_time() {
        val offline = IosAudioEngine(resolver, network) { LocalAudio(twice, null) }
        val heard = mutableListOf<EngineEvent>()
        watching.launch { offline.events.collect { heard += it } }
        // Only the song list knows its length.
        offline.load(track("a").copy(durationSeconds = TONE_SECONDS), startAtMs = (TONE_SECONDS - 2) * 1000L)
        until("sound") { offline.state.value.let { it.playing && !it.buffering } }
        val from = nowMs()
        until("end") { heard.isNotEmpty() }
        assertEquals(listOf<EngineEvent>(EngineEvent.Ended("a")), heard)
        assertTrue(nowMs() - from < 2_600, "ended after ${nowMs() - from} ms")
        offline.close()
    }

    /** A four-minute song over a phone's network: 150 ms to an answer, 4 Mbit/s, and half a second to find the address. */
    @Test fun sound_comes_soon_on_a_phone_network() {
        val phone = ToneServer(countedTwice(toneFile(240)))
        phone.delayMs = 150; phone.bytesPerSecond = 500_000
        resolver.server = phone; resolver.delayMs = 500; resolver.durationMs = 240_000
        fun heard(what: String, id: String, from: Long = 0, act: () -> Unit): Long {
            val asked = nowMs()
            act()
            until(what) { state.videoId == id && state.playing && !state.buffering && state.positionMs > from + 50 }
            return (state.positionAtEpochMs - (state.positionMs - from) - asked).also { println("MEASURED $what: $it ms, ${phone.served.value} requests, ${phone.sent.value / 1024} KB so far") }
        }
        try {
            engine.soon(track("a"))
            pump(4.0)
            val first = heard("first play after opening", "a") { engine.load(track("a")) }
            val new = heard("a new song", "b") { engine.load(track("b")) }
            engine.setNext(track("c"))
            pump(6.0)
            val next = heard("Next", "c") { engine.load(track("c")) }
            engine.setNext(track("d"))
            heard("seek", "c", 120_000) { engine.seekTo(120_000) }
            assertTrue(events.isEmpty(), "$events")
            assertTrue(new < 4_000 && next < 1_000 && first < 1_000, "a new song $new ms, Next $next ms, first play $first ms")
        } finally { engine.stop(); phone.stop() }
    }

    @Test fun an_address_that_stops_working_half_way_is_replaced() {
        val phone = ToneServer(countedTwice(toneFile(240)))
        phone.bytesPerSecond = 200_000
        resolver.server = phone; resolver.durationMs = 240_000
        try {
            engine.load(track("a"))
            until("sound") { state.playing && !state.buffering && state.positionMs > 500 }
            phone.gone = "song?1 "
            engine.seekTo(200_000)
            until("sound from the new address", 40) { state.playing && !state.buffering && state.positionMs in 200_500..215_000 }
            assertEquals(listOf(false, true), resolver.asked)
            assertTrue(events.isEmpty(), "$events")
            assertTrue(abs(state.durationMs - 240_000) < 200, "duration ${state.durationMs}")
        } finally { engine.stop(); phone.stop() }
    }

    @Test fun two_quick_seeks_end_at_the_last_one() = quickSeeks(2)

    @Test fun five_quick_seeks_end_at_the_last_one() = quickSeeks(5)

    /** Scrubbing, or tapping one lyric line after another, to places that are still far from loaded. */
    private fun quickSeeks(count: Int) {
        val phone = ToneServer(countedTwice(toneFile(240)))
        phone.delayMs = 300; phone.bytesPerSecond = 120_000
        resolver.server = phone; resolver.durationMs = 240_000
        try {
            engine.load(track("a"))
            until("sound") { state.playing && !state.buffering && state.positionMs > 300 }
            var target = 0L
            repeat(count) { i ->
                target = 200_000L - i * 35_000
                engine.seekTo(target)
                // Long enough for the cancelled one to report, and for the timer to come round.
                repeat(4) { pump(0.06); assertTrue(state.positionMs in target..target + 1_500, "at ${state.positionMs} after asking for $target") }
            }
            val asked = nowMs()
            until("sound from the last place", 30) {
                assertTrue(state.positionMs in target..target + 5_000, "at ${state.positionMs} after asking for $target")
                state.playing && !state.buffering && state.positionMs > target + 300
            }
            println("MEASURED $count quick seeks: sound after ${nowMs() - asked} ms")
            assertEquals(count, engine.seeks, "seeks that cut each other off")
            assertTrue(events.isEmpty(), "$events")
        } finally { engine.stop(); phone.stop() }
    }

    @Test fun a_restored_song_that_fails_is_let_go() {
        for (place in listOf(3_000L, 0L)) {
            resolver.expired = Int.MAX_VALUE
            engine.soon(track("a"), place)
            assertTrue(engine.preparing)
            until("the failed song to go") { !engine.preparing }
            assertTrue(events.isEmpty(), "$events")
            resolver.expired = 0
            engine.load(track("a"), place)
            until("sound") { state.playing && !state.buffering && state.positionMs > place + 300 }
            engine.stop()
        }
    }

    @Test fun a_file_without_a_table_is_played_as_it_is() = withDoubledFile(untold) {
        nextSongFollows()
        assertTrue(abs(state.durationMs - TONE_SECONDS * 1000) < 200, "duration ${state.durationMs}")
    }

    @Test fun a_file_without_a_table_still_crossfades() = withDoubledFile(untold) { crossfades() }

    @Test fun the_table_of_fragments_becomes_a_playlist() {
        val file = FileSystem.SYSTEM.read(twice.toPath()) { readByteArray() }
        val head = file.copyOf(minOf(file.size, 16_384))
        val lines = songPlaylist(head, "https://a/b?c=1")!!.lines()
        val parts = lines.filter { it.startsWith("#EXT-X-BYTERANGE:") }.map { it.substringAfter(":").split("@").map(String::toInt) }
        assertEquals(file.size, parts.last().sum(), "the fragments reach the end of the file")
        parts.zipWithNext { a, b -> assertEquals(a.sum(), b[1]) }
        parts.forEach { assertEquals("moof", file.decodeToString(it[1] + 4, it[1] + 8)) }
        val seconds = lines.filter { it.startsWith("#EXTINF:") }.sumOf { it.substringAfter(":").removeSuffix(",").toDouble() }
        assertTrue(abs(seconds - TONE_SECONDS) < 0.2, "$seconds s")

        assertEquals(null, songPlaylist(head, "https://a/\"b"))
        val plain = FileSystem.SYSTEM.read(untold.toPath()) { readByteArray() }
        assertEquals(null, songPlaylist(plain.copyOf(600), "https://a/b"))
        assertEquals(null, songPlaylist(plain, "https://a/b"))
        // Cut off or damaged anywhere, it says nothing rather than something wrong, and never throws.
        val end = parts.first()[1]
        repeat(end) { assertEquals(null, songPlaylist(head.copyOf(it), "https://a/b"), "cut at $it") }
        repeat(end) { songPlaylist(head.copyOf().also { bytes -> bytes[it] = -1 }, "https://a/b") }
    }

    private fun withDoubledFile(file: String = twice, test: () -> Unit) {
        val other = ToneServer(file)
        resolver.server = other
        probeHead = FileSystem.SYSTEM.read(file.toPath()) { readByteArray() }.let { it.copyOf(minOf(it.size, 16_384)) }
        resolver.durationMs = TONE_SECONDS * 1000L
        try { test() } finally { engine.stop(); other.stop() }
    }

    private fun nextSongFollows() {
        engine.load(track("a"), startAtMs = (TONE_SECONDS - 4) * 1000L)
        engine.setNext(track("b"))
        until("sound") { !state.buffering && state.playing && state.videoId == "a" && state.positionMs > 4_300 }
        val startedAt = nowMs()
        val before = state
        val left = state.durationMs - state.positionMs
        until("next song") { state.videoId == "b" && !state.buffering && state.positionMs > 500 }
        val gap = (nowMs() - startedAt) - left - state.positionMs
        println("MEASURED gap between songs: $gap ms (includes up to 250 ms of polling)")
        println("MEASURED exact gap: ${(state.positionAtEpochMs - state.positionMs) - (before.positionAtEpochMs - before.positionMs + before.durationMs)} ms")
        assertTrue(gap < 400, "gap of $gap ms")
        assertEquals(listOf<EngineEvent>(EngineEvent.AdvancedToNext("b")), events)

        engine.seekTo(TONE_SECONDS * 1000L - 700)
        until("end") { events.lastOrNull() == EngineEvent.Ended("b") }
        assertFalse(state.playing)
        engine.play()
        until("play again from the start") { state.playing && !state.buffering && state.positionMs in 200..3_000 }
    }

    @Test fun crossfade_overlaps_both_songs_at_equal_power() = crossfades()

    private fun crossfades() {
        still = 0; hole = 0; moved.clear()
        engine.apply(AudioSettings(crossfadeSeconds = 2))
        engine.load(track("a"), startAtMs = (TONE_SECONDS - 5) * 1000L)
        engine.setNext(track("b"))
        var both = 0
        var lowest = Float.MAX_VALUE
        var highest = 0f
        until("crossfade to finish") {
            val volumes = engine.volumes()
            if (volumes.size == 2) {
                both++
                val power = volumes[0] * volumes[0] + volumes[1] * volumes[1]
                lowest = minOf(lowest, power)
                highest = maxOf(highest, power)
            }
            state.videoId == "b" && volumes == listOf(1f) && both > 0
        }
        // The state is a snapshot; carry it forward as the interface does.
        val position = state.positionMs + nowMs() - state.positionAtEpochMs
        println("STALL clock still $still ms, main thread held $hole ms")
        println("MEASURED crossfade: $both samples, power $lowest to $highest, over at $position ms")
        assertTrue(both > 20 && lowest > 0.95f && highest < 1.05f)
        assertTrue(position in 1_700..2_600, "faded until $position")
        assertEquals(listOf<EngineEvent>(EngineEvent.AdvancedToNext("b")), events)
    }

    @Test fun an_expired_address_is_replaced_once() {
        resolver.expired = 1
        engine.load(track("a"))
        until("sound after a new address") { !state.buffering && state.positionMs > 300 }
        assertEquals(listOf(false, true), resolver.asked)
        assertTrue(events.isEmpty())
    }

    @Test fun a_second_failure_is_reported_without_the_address() {
        resolver.expired = Int.MAX_VALUE
        engine.load(track("a"))
        until("failure") { events.isNotEmpty() }
        assertEquals(listOf(false, true), resolver.asked)
        val failed = assertIs<EngineEvent.Failed>(events.single())
        println("MEASURED failure text: ${failed.error.message}")
        assertFalse("127.0.0.1" in failed.error.toString())
        assertFalse(state.playing)
        resolver.expired = 0
        engine.play()
        until("recovery when asked again") { !state.buffering && state.positionMs > 300 }
    }

    @Test fun signed_out_is_not_retried() {
        resolver.error = MusicError.NeedsSignIn()
        engine.load(track("a"))
        until("failure") { events.isNotEmpty() }
        assertEquals(1, resolver.asked.size)
        assertFalse(state.buffering || state.playing)
        assertIs<MusicError.NeedsSignIn>(assertIs<EngineEvent.Failed>(events.single()).error)
    }

    @Test fun a_refused_lookup_is_not_repeated() {
        for (error in listOf(MusicError.RateLimited(5), MusicError.Unexpected("no address"), IllegalStateException())) {
            events.clear()
            resolver.asked.clear()
            resolver.error = error
            engine.load(track("a"))
            until("failure") { events.isNotEmpty() }
            pump(0.5)
            assertEquals(listOf(false), resolver.asked, "$error")
            val reported = assertIs<EngineEvent.Failed>(events.single()).error
            if (error is MusicError) assertEquals<Throwable>(error, reported)
        }
    }

    @Test fun play_outside_the_app_reaches_the_queue_after_a_stop() {
        fun shown() = MPNowPlayingInfoCenter.defaultCenter().nowPlayingInfo
        engine.playFromOutside()
        until("play handed on") { events == listOf<EngineEvent>(EngineEvent.Play) }
        events.clear()
        engine.load(track("a"))
        until("sound") { !state.buffering && state.positionMs > 300 }
        engine.rest(track("b"), 0)
        assertEquals("Song a", shown()?.get(MPMediaItemPropertyTitle), "a loaded song was replaced")
        engine.stop()
        assertEquals(EngineState(), state)
        assertEquals("Song a", shown()?.get(MPMediaItemPropertyTitle))
        assertEquals(0.0, shown()?.get(MPNowPlayingInfoPropertyPlaybackRate))
        engine.playFromOutside()
        until("play handed on again") { events == listOf<EngineEvent>(EngineEvent.Play) }
        assertEquals(EngineState(), state)
        engine.rest(track("b"), 2_000)
        assertEquals("Song b", shown()?.get(MPMediaItemPropertyTitle))
        engine.rest(null, 0)
        assertEquals(null, shown()?.get(MPMediaItemPropertyTitle))
    }

    @Test fun a_call_pauses_and_playback_returns_after_it() {
        engine.load(track("a"))
        until("sound") { !state.buffering && state.positionMs > 300 }
        interruption(mapOf(AVAudioSessionInterruptionTypeKey to 1uL))
        until("pause for the call") { !state.playing }
        assertEquals(0.0, MPNowPlayingInfoCenter.defaultCenter().nowPlayingInfo?.get(MPNowPlayingInfoPropertyPlaybackRate))
        interruption(mapOf(AVAudioSessionInterruptionTypeKey to 0uL, AVAudioSessionInterruptionOptionKey to 1uL))
        until("sound after the call") { state.playing && !state.buffering }

        engine.pause()
        interruption(mapOf(AVAudioSessionInterruptionTypeKey to 1uL))
        interruption(mapOf(AVAudioSessionInterruptionTypeKey to 0uL, AVAudioSessionInterruptionOptionKey to 1uL))
        pump(0.5)
        assertFalse(state.playing, "a call restarted music that was paused")
    }

    @Test fun unplugging_headphones_pauses() {
        engine.load(track("a"))
        until("sound") { !state.buffering && state.positionMs > 300 }
        post(AVAudioSessionRouteChangeNotification, mapOf(AVAudioSessionRouteChangeReasonKey to 2uL))
        until("pause") { !state.playing }
    }

    @Test fun a_car_that_drove_off_does_not_restart_the_music() {
        engine.load(track("a"))
        until("sound") { !state.buffering && state.positionMs > 300 }
        interruption(mapOf(AVAudioSessionInterruptionTypeKey to 1uL, AVAudioSessionInterruptionReasonKey to 4uL))
        until("pause") { !state.playing }
        interruption(mapOf(AVAudioSessionInterruptionTypeKey to 0uL, AVAudioSessionInterruptionOptionKey to 1uL))
        pump(0.5)
        assertFalse(state.playing)
    }

    @Test fun loudness_and_speed_are_applied() {
        resolver.gainDb = -6f
        engine.apply(AudioSettings(speed = 2f))
        engine.load(track("a"))
        until("sound") { !state.buffering && state.positionMs > 300 }
        assertTrue(abs(engine.volumes().single() - 0.501f) < 0.01f)
        val from = state
        pump(1.5)
        until("fresh position") { state.positionAtEpochMs > from.positionAtEpochMs + 900 }
        val speed = (state.positionMs - from.positionMs).toDouble() / (state.positionAtEpochMs - from.positionAtEpochMs)
        println("MEASURED speed at 2x: $speed")
        assertTrue(speed in 1.8..2.2)
        engine.apply(AudioSettings(normalizeVolume = false))
        pump(0.1)
        assertEquals(listOf(1f), engine.volumes())
        engine.setVolume(0.25f)
        pump(0.1)
        assertEquals(listOf(0.25f), engine.volumes())
    }

    @Test fun a_download_survives_a_restart_and_plays_offline() {
        val folder = "${NSTemporaryDirectory()}tide-downloads-${NSUUID().UUIDString}".toPath()
        val settings = FakeSettings()
        resolver.gainDb = -6f
        resolver.expired = 1
        // Cut the first song off after two pieces.
        server.refuseAfter = 2
        val piece = server.size / 4L + 1
        val first = IosDownloads(resolver, settings, network, directory = folder, pieceBytes = piece)
        first.add(listOf(track("a"), track("b")))
        until("refusal") { first.items.value.let { it.size == 2 && it.all { song -> song.status == DownloadStatus.Failed } } }
        assertTrue(first.items.value[0].progress in 0.45f..0.55f, "progress ${first.items.value[0].progress}")
        first.close()
        assertEquals(listOf("a", "b"), first.items.value.map { it.track.videoId })

        server.refuseAfter = Int.MAX_VALUE
        val second = IosDownloads(resolver, settings, network, directory = folder, pieceBytes = piece)
        assertEquals(2, second.items.value.size, "the list was lost")
        second.add(listOf(track("a"), track("b")))
        until("downloads") { second.items.value.size == 2 && second.items.value.all { it.status == DownloadStatus.Done && it.progress == 1f } }
        assertEquals(8, server.served.value, "finished pieces were fetched again")
        val local = assertNotNull(second.localAudio("a"))
        assertEquals(server.size.toLong(), FileSystem.SYSTEM.metadata(local.path.toPath()).size)
        assertEquals(-6f, local.loudnessGainDb)
        assertTrue(runBlocking { second.usage() }.first >= server.size * 2L)
        val values = NSURL.fileURLWithPath(folder.toString()).resourceValuesForKeys(listOf(NSURLIsExcludedFromBackupKey), null)
        assertEquals(true, values?.get(NSURLIsExcludedFromBackupKey), "would be backed up to iCloud")
        assertFalse("127.0.0.1" in FileSystem.SYSTEM.read(folder / "index.json") { readUtf8() })

        server.stop()
        resolver.error = MusicError.Offline()
        val offline = IosAudioEngine(resolver, network, second::localAudio)
        offline.load(track("a"))
        until("offline sound") { offline.state.value.let { it.playing && !it.buffering && it.positionMs > 300 } }
        offline.close()

        second.remove(setOf("a"))
        until("removal") { second.items.value.size == 1 && !FileSystem.SYSTEM.exists(local.path.toPath()) }
        second.close()
        FileSystem.SYSTEM.deleteRecursively(folder)
    }

    @Test fun the_old_list_is_taken_over_and_lyrics_come_and_go_with_a_song() {
        val files = FileSystem.SYSTEM
        val folder = "${NSTemporaryDirectory()}tide-downloads-${NSUUID().UUIDString}".toPath()
        files.createDirectories(folder)
        files.write(folder / "old00000001.m4a") { writeUtf8("whole") }
        files.write(folder / "downloads.json") {
            writeUtf8("""[{"track":{"videoId":"old00000001","title":"Old","artist":"Tide"},"status":"Done","totalBytes":5,"loudnessGainDb":-3.0}]""")
        }
        val store = LyricsStore(files, folder)
        val downloads = IosDownloads(resolver, FakeSettings(), network, store, { Lyrics(listOf(LyricLine("la")), false, "test") }, folder)
        assertEquals(-3f, assertNotNull(downloads.localAudio("old00000001")).loudnessGainDb)
        downloads.add(listOf(track("new00000001")))
        until("download and lyrics") { files.exists(folder / "new00000001.lyrics") && downloads.items.value.all { it.status == DownloadStatus.Done } }
        until("the new list") { !files.exists(folder / "downloads.json") }
        downloads.close()

        val again = IosDownloads(resolver, FakeSettings(), network, store, { null }, folder)
        assertEquals(listOf("old00000001", "new00000001"), again.items.value.filter { it.status == DownloadStatus.Done }.map { it.track.videoId })
        again.remove(setOf("new00000001"))
        until("removal") { !files.exists(folder / "new00000001.lyrics") && !files.exists(folder / "new00000001.m4a") }
        again.close()
        files.deleteRecursively(folder)
    }

    @Test fun lost_headphones_and_a_failure_while_paused_are_told_apart() {
        var gone = 0
        engine.onOutputGone = { gone++ }
        post(AVAudioSessionRouteChangeNotification, mapOf(AVAudioSessionRouteChangeReasonKey to 2))
        assertEquals(1, gone)
        resolver.error = MusicError.Offline()
        engine.load(track("a"), play = false)
        until("failure") { events.any { it is EngineEvent.Failed } }
        assertFalse(events.filterIsInstance<EngineEvent.Failed>().single().wanted)
    }

    /** An exception outside a download's own handler ends the whole test program, as it would the app. */
    @Test fun a_full_disk_fails_the_download_and_not_the_app() {
        val files = FileSystem.SYSTEM
        val folder = "${NSTemporaryDirectory()}tide-downloads-${NSUUID().UUIDString}".toPath()
        // Folders where the files should go: every write is refused.
        files.createDirectories(folder / "index.json.new")
        files.createDirectories(folder / "a.part" / "in the way")
        repeat(2) {
            val downloads = IosDownloads(resolver, FakeSettings(), network, directory = folder)
            downloads.add(listOf(track("a")))
            until("failure") { downloads.items.value.singleOrNull()?.status == DownloadStatus.Failed }
            downloads.remove(setOf("a"))
            until("removal") { downloads.items.value.isEmpty() }
            pump(0.2)
            downloads.close()
        }
        files.deleteRecursively(folder)
    }

    private val state get() = engine.state.value

    private fun interruption(info: Map<String?, Any>) = post(AVAudioSessionInterruptionNotification, info)

    private fun post(name: String?, info: Map<String?, Any>) {
        NSNotificationCenter.defaultCenter.postNotificationName(name, AVAudioSession.sharedInstance(), info.mapKeys { it.key })
        pump(0.05)
    }

    private fun until(what: String, seconds: Int = 15, done: () -> Boolean) {
        val end = nowMs() + seconds * 1000
        while (!done()) {
            check(nowMs() < end) { "Timed out waiting for $what. State: ${engine.state.value}. Events: $events" }
            val from = nowMs(); pump(0.02); look(nowMs() - from)
        }
    }

    private val moved = mutableMapOf<String, Pair<Long, Long>>()
    private var still = 0L; private var hole = 0L; private var marked = false
    private fun look(took: Long) {
        hole = maxOf(hole, took)
        engine.clocks().forEach { (id, playing, at) ->
            val last = moved[id]
            if (!playing || last == null || last.second != at) moved[id] = nowMs() to at else still = maxOf(still, nowMs() - last.first)
            if (id == "a" && at > 6_000 && !marked) { marked = true; (platform.Foundation.NSProcessInfo.processInfo.environment["MARK"] as? String)?.let { platform.posix.fclose(platform.posix.fopen(it, "w")) } }
        }
    }

    private class FakeResolver(var server: ToneServer) : StreamResolver {
        var expired = 0
        var error: Throwable? = null
        var gainDb: Float? = null
        var durationMs: Long? = null
        var delayMs = 0L
        private val known = mutableSetOf<String>()
        var containers: Set<String>? = null
        val asked = mutableListOf<Boolean>()

        override suspend fun resolve(videoId: String, quality: AudioQuality, containers: Set<String>, fresh: Boolean): StreamInfo {
            asked += fresh
            this.containers = containers
            error?.let { throw it }
            // As the real one, it remembers an address.
            if (known.add(videoId) || fresh) delay(delayMs)
            val path = if (expired > 0) "expired".also { expired-- } else "song?${asked.size}"
            return StreamInfo(
                server.url(path), mapOf("X-Tide-Test" to "yes"), "audio/mp4", 128_000,
                server.size.toLong(), gainDb, nowMs() + 3_600_000, durationMs,
            )
        }
    }

    private class FakeSettings : SettingsStore {
        override val settings = MutableStateFlow(Settings(downloadOnWifiOnly = false))
        override fun update(change: (Settings) -> Settings) = settings.update(change)
    }

    private companion object {
        const val TONE_SECONDS = 9
        val tone by lazy { toneFile(TONE_SECONDS) }
        val twice by lazy { countedTwice(tone) }
        /** The same without the table of its fragments. */
        val untold by lazy { countedTwice(tone, index = false) }
        fun track(id: String) = Track(id, "Song $id", "Tide")
    }
}

/** Tests own the main thread, so the main queue only moves when it is run here. */
@OptIn(ExperimentalForeignApi::class)
private fun pump(seconds: Double) {
    val end = nowMs() + (seconds * 1000).toLong()
    do CFRunLoopRunInMode(kCFRunLoopDefaultMode, 0.01, false) while (nowMs() < end)
}
