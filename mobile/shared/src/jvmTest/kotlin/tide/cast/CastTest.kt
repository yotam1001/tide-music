package tide.cast

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okio.Path.Companion.toPath
import okio.fakefilesystem.FakeFileSystem
import tide.data.MusicError
import tide.jam.JamEngine
import tide.model.Track
import tide.player.*
import java.net.HttpURLConnection
import java.net.URI
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** The whole way from the queue to a device and back, over real sockets on this computer and in real time. */
class CastTest {
    private val bytes = ByteArray(300_000) { (it * 31).toByte() }

    private inner class Room(val scope: CoroutineScope, val receiver: FakeReceiver, files: FakeFileSystem = FakeFileSystem(), val queue: MemoryStorage = MemoryStorage()) {
        var searches = 0
        val around = MutableStateFlow(CastFound(listOf(receiver.device)))
        private val finder = object : CastFinder { override fun search(): Flow<CastFound> = around.onStart { searches++ }.onCompletion { searches-- } }
        /** Plays the part of YouTube's server, which lets the device in or not. */
        var direct: (Track) -> String? = { null }
        val found = mutableListOf<Pair<String, Boolean>>()
        var missing: (Track) -> MusicError? = { null }
        private val songs = CastSongs { track, fresh ->
            found += track.videoId to fresh
            missing(track)?.let { throw it }
            CastSong("audio/mp4", bytes.size.toLong(), null, direct(track)) { from, count -> bytes.copyOfRange(from.toInt(), from.toInt() + count) }
        }
        val awake = mutableListOf<Boolean>()
        val phone = FakeEngine(System::currentTimeMillis)
        val cast = CastController(
            phone, JavaCastNetwork(), finder, songs, object : CastAwake { override fun hold(on: Boolean) { awake += on } }, scope, System::currentTimeMillis,
            JsonFile(files, "/cast.json".toPath(), SavedCast.serializer()),
            CastSession.Timing(CastLink.Silence(300, 900), listOf(50, 100, 200, 300, 300), 300),
        )
        val jam = JamEngine(cast.engine, scope).also(cast::stayHereDuring)
        val settings = FakeSettings()
        val player = TidePlayerController(jam, FakeMusic(), settings, queue, scope, System::currentTimeMillis)
        val notices = mutableListOf<String>()
        val now get() = player.state.value
        val state get() = cast.state.value
        val playing get() = receiver.current?.media?.get("metadata").toString()

        init { scope.launch { cast.notices.collect { notices += it } } }

        fun start(vararg ids: String, at: Long = 30_000) { player.setAutoplay(false); player.play(tracks(*ids)); phone.playedTo(at) }
        suspend fun there() { cast.playOn(receiver.device); until("on the device") { state.phase == CastPhase.There && receiver.player == "PLAYING" && !now.engine.buffering } }
        suspend fun queued(id: String) = until("$id is queued there") { receiver.queue.any { "Song $id\"" in it.media.toString() } }
    }

    private fun room(files: FakeFileSystem = FakeFileSystem(), story: suspend Room.() -> Unit) = runBlocking {
        FakeReceiver().use { receiver ->
            val life = CoroutineScope(coroutineContext + Job(coroutineContext[Job]))
            try { Room(life, receiver, files).story() } finally { life.cancel() }
        }
    }

    @Test fun theWholeStory() = room {
        cast.look(true)
        until("found") { state.devices == listOf(receiver.device) }
        cast.look(false)
        until("search over") { searches == 0 }
        start("a", "b", "c")
        there()
        // From the same second, and the phone is quiet.
        assertTrue("Song a" in playing); near(30.0, receiver.at)
        assertEquals(null, phone.state.value.videoId)
        assertEquals("a", now.current?.videoId); assertTrue(now.engine.playing)
        near(.5, state.volume!!.toDouble())
        queued("b")

        player.seekTo(90_000)
        until("seek") { receiver.at > 89 }
        near(90.0, receiver.at); until("settled") { !now.engine.buffering }; near(90.0, now.engine.positionMs / 1000.0)
        player.togglePlay(); until("paused") { receiver.player == "PAUSED" }; assertTrue(!now.engine.playing)
        player.togglePlay(); until("playing") { receiver.player == "PLAYING" }; assertTrue(now.engine.playing)

        player.next()
        until("next") { "Song b" in playing && !now.engine.buffering }
        near(0.0, receiver.at); queued("c")
        for (i in 1..20) cast.setVolume(i / 20f * .8f)
        until("volume") { abs(receiver.volume - .8) < .01 }; near(.8, state.volume!!.toDouble())
        assertTrue(receiver.asked.count { it == "SET_VOLUME" } < 10, "A dragged slider sends too much")

        // The device goes on by itself, and the queue follows.
        receiver.finish()
        until("the queue follows") { now.current?.videoId == "c" }
        assertTrue("Song c" in playing); assertEquals(2, now.index)
        assertEquals(2, receiver.asked.count { it == "LOAD" })

        player.seekTo(42_000); until("seek") { receiver.at > 41 && !now.engine.buffering }
        cast.playHere()
        assertEquals("c", phone.state.value.videoId); near(42.0, phone.state.value.positionMs / 1000.0); assertTrue(phone.state.value.playing)
        assertEquals(CastPhase.Here, state.phase)
        until("the device is left alone") { receiver.app == null }
        assertTrue(receiver.pings.isNotEmpty())
        assertTrue(notices.isEmpty(), "$notices")
        // Nothing but the song, where it is and what it is called.
        assertTrue(receiver.said.none { "cookie" in it.lowercase() || "SAPISID" in it })
    }

    @Test fun theEndOfTheQueue() = room {
        start("a"); there()
        receiver.finish()
        until("stopped") { !now.engine.playing }
        assertEquals("a", now.current?.videoId); assertEquals(0, now.engine.positionMs)
        player.togglePlay()
        until("again") { receiver.player == "PLAYING" && now.engine.playing }
    }

    @Test fun withoutAQueueOnTheDevice() = room {
        receiver.knowsQueues = false
        start("a", "b"); there()
        until("refused") { "QUEUE_INSERT" in receiver.asked }; delay(100)
        receiver.finish()
        until("b") { "Song b" in playing && now.current?.videoId == "b" && !now.engine.buffering }
    }

    @Test fun theQueueChanges() = room {
        start("a", "b", "c"); there(); queued("b")
        player.removeAt(1)
        queued("c"); assertEquals(2, receiver.queue.size)
        player.sleepAfterTrack(true)
        until("nothing follows") { receiver.queue.size == 1 }
        receiver.finish()
        until("asleep") { !now.engine.playing }
        assertEquals("c", now.current?.videoId)
    }

    @Test fun theDevicesOwnWayFirst() = room {
        direct = { "http://127.0.0.1:1/song-${it.videoId}" }
        receiver.refuses = { "song-" in it }
        start("a", "b"); there()
        // Refused once, it isn't tried again for the next song.
        assertTrue("/song-" !in receiver.current!!.content)
        queued("b"); assertTrue(receiver.queue.none { "/song-" in it.content })
        assertEquals(2, receiver.asked.count { it == "LOAD" })
    }

    @Test fun aSongThatBreaks() = room {
        start("a", "b"); there()
        val first = receiver.current!!.content
        receiver.breakDown()
        until("found again") { receiver.player == "PLAYING" && receiver.current!!.content != first && !now.engine.buffering }
        near(30.0, receiver.at); assertEquals("a" to true, found.last { it.first == "a" })
        // Not for ever.
        receiver.refuses = { true }
        receiver.breakDown()
        until("given up") { now.error != null }
    }

    @Test fun aSongYouTubeDoesNotGive() = room {
        missing = { if (it.videoId == "b") MusicError.Unavailable("This song is private") else null }
        start("a", "b", "c"); there()
        player.next()
        until("skipped") { now.current?.videoId == "c" && receiver.player == "PLAYING" }
        assertTrue("private" in now.error.orEmpty())
    }

    @Test fun theConnectionBreaks() = room {
        start("a", "b", "c"); there(); queued("b")
        receiver.closed = true; receiver.dropAll()
        until("noticed") { state.phase == CastPhase.Returning }
        assertTrue(now.engine.playing && now.engine.buffering)
        // Meanwhile the music goes on, and somebody presses pause here.
        receiver.finish()
        receiver.closed = false
        until("back") { state.phase == CastPhase.There && now.current?.videoId == "b" && !now.engine.buffering }
        assertTrue(now.engine.playing); assertEquals(1, receiver.asked.count { it == "LAUNCH" })
        assertTrue(notices.isEmpty())
    }

    @Test fun pausedWhileTheConnectionWasGone() = room {
        start("a"); there()
        receiver.closed = true; receiver.dropAll()
        until("noticed") { state.phase == CastPhase.Returning }
        player.togglePlay(); receiver.closed = false
        until("paused after all") { receiver.player == "PAUSED" && !now.engine.playing }
    }

    @Test fun theDeviceIsGone() = room {
        start("a", "b"); there()
        receiver.close()
        until("given up") { state.phase == CastPhase.Here }
        // The phone takes the song over, but doesn't burst into sound.
        assertEquals("a", phone.state.value.videoId); assertTrue(!phone.state.value.playing); near(30.0, phone.state.value.positionMs / 1000.0)
        assertTrue("Lost the connection to Kitchen" in notices.single())
        player.togglePlay(); assertTrue(phone.state.value.playing)
    }

    @Test fun aSilentDeviceIsGoneToo() = room {
        start("a"); there()
        receiver.silent = true
        until("noticed") { state.phase == CastPhase.Returning }
        receiver.silent = false
        until("back") { state.phase == CastPhase.There }
    }

    @Test fun somebodyElseTakesTheDevice() = room {
        start("a"); there()
        receiver.take()
        until("let go") { state.phase == CastPhase.Here }
        assertTrue(!phone.state.value.playing); assertEquals("a", phone.state.value.videoId)
        assertTrue("closed on Kitchen" in notices.single())
        // And doesn't end what plays there now.
        delay(200); assertEquals("other", receiver.app)
    }

    @Test fun pausedOnTheDevice() = room {
        start("a"); there()
        receiver.pauseThere()
        until("paused here too") { !now.engine.playing }
        near(30.0, now.engine.positionMs / 1000.0)
        cast.playHere(); assertTrue(!phone.state.value.playing)
    }

    @Test fun nobodyAnswers() = room {
        start("a")
        receiver.close()
        cast.playOn(receiver.device)
        until("told") { notices.isNotEmpty() }
        assertEquals(CastPhase.Here, state.phase); assertTrue(state.problem != null)
        // The music never stopped.
        assertEquals(1, phone.loads.size); assertTrue(phone.state.value.playing)
    }

    @Test fun changedItsMind() = room {
        start("a")
        cast.playOn(receiver.device); delay(1); assertEquals(CastPhase.Connecting, state.phase)
        cast.playHere(); delay(500)
        assertEquals(CastPhase.Here, state.phase); assertTrue(phone.state.value.playing); assertEquals(1, phone.loads.size)
    }

    @Test fun nothingPlaysYet() = room {
        player.setAutoplay(false)
        cast.playOn(receiver.device); until("there") { state.phase == CastPhase.There }
        player.play(tracks("a")); until("plays") { receiver.player == "PLAYING" && "Song a" in playing }
        assertTrue(phone.loads.isEmpty())
    }

    @Test fun aGuestInAJamListensHere() = room {
        start("a"); there()
        jam.follow()
        until("back here") { state.phase == CastPhase.Here }
        cast.playOn(receiver.device)
        until("told") { state.problem != null }; assertEquals(CastPhase.Here, state.phase)
        assertTrue("Jam" in state.problem!!)
    }

    @Test fun speedGoesAlong() = room {
        settings.update { it.copy(audio = it.audio.copy(speed = 1.5f)) }
        start("a"); there()
        until("faster") { receiver.rate == 1.5 }
    }

    @Test fun theSleepTimerStopsTheDevice() = room {
        start("a"); there()
        // Its end, without waiting for it: the timer fades the phone alone and then pauses whatever plays.
        jam.setVolume(.2f); jam.pause()
        until("asleep") { receiver.player == "PAUSED" }
        near(.5, receiver.volume); assertTrue("SET_VOLUME" !in receiver.asked)
    }

    @Test fun aDeviceThatTakesItsTime() = room {
        receiver.slowStart = true
        start("a"); there()
        near(30.0, receiver.at)
    }

    @Test fun twoDevices() = room {
        FakeReceiver().use { other ->
            start("a", "b"); there()
            val second = other.device.copy(id = "second", name = "Bath")
            cast.playOn(second)
            until("moved") { other.player == "PLAYING" && state.device?.name == "Bath" && state.phase == CastPhase.There }
            near(30.0, other.at)
            until("the first is left alone") { receiver.app == null }
            assertEquals(1, phone.loads.size)
            cast.playHere(); assertTrue(phone.state.value.playing)
        }
    }

    @Test fun afterTideWasClosed() = runBlocking {
        val files = FakeFileSystem()
        FakeReceiver().use { receiver ->
            val before = CoroutineScope(coroutineContext + Job())
            val first = Room(before, receiver, files)
            first.start("a", "b", "c"); first.there(); first.queued("b"); delay(200)
            assertTrue("http" !in files.read("/cast.json".toPath()) { readUtf8() }, "An address was saved")
            before.coroutineContext[Job]!!.cancelAndJoin(); receiver.dropAll()

            val after = CoroutineScope(coroutineContext + Job())
            val second = Room(after, receiver, files, first.queue)
            // The songs came from the phone, which is gone: what the device has in its buffer plays on.
            second.cast.lookBack()
            until("found again") { second.state.phase == CastPhase.There && second.now.engine.playing }
            assertEquals("a", second.now.current?.videoId); assertEquals(1, receiver.asked.count { it == "LOAD" }); assertTrue(second.phone.loads.isEmpty())
            second.player.togglePlay(); until("still obeys") { receiver.player == "PAUSED" }
            after.coroutineContext[Job]!!.cancelAndJoin()
        }
    }

    @Test fun staysAwakeOnlyWhileItIsNeeded() = room {
        start("a"); assertEquals(false, awake.lastOrNull() ?: false)
        there(); until("awake") { awake.last() }
        cast.playHere(); until("asleep") { !awake.last() }
    }

    // The phone's own server

    @Test fun theServerAnswersOnlyWhatItKnows() = runBlocking {
        val server = CastServer(JavaCastNetwork().listen("127.0.0.1"), "127.0.0.1")
        try {
            val (url, _) = server.offer(CastSong("audio/mp4", bytes.size.toLong(), null, null) { from, count -> bytes.copyOfRange(from.toInt(), from.toInt() + count) })
            fun ask(url: String, method: String = "GET", range: String? = null) = (URI(url).toURL().openConnection() as HttpURLConnection).apply { requestMethod = method; if (range != null) setRequestProperty("Range", range) }
            ask(url).run { assertEquals(200, responseCode); assertContentEquals(bytes, inputStream.readBytes()); assertEquals("audio/mp4", contentType) }
            ask(url, range = "bytes=200000-").run { assertEquals(206, responseCode); assertEquals("bytes 200000-299999/300000", getHeaderField("Content-Range")); assertContentEquals(bytes.copyOfRange(200_000, 300_000), inputStream.readBytes()) }
            ask(url, range = "bytes=300000-").run { assertEquals(416, responseCode) }
            ask(url, "HEAD").run { assertEquals(200, responseCode); assertEquals(300_000, contentLength) }
            ask(url, "OPTIONS").run { assertEquals(204, responseCode); assertEquals("*", getHeaderField("Access-Control-Allow-Origin")) }
            val root = url.substringBeforeLast('/')
            for (path in listOf("/", "/cast.json", "/../secret", "/" + "0".repeat(32))) assertEquals(404, ask(root + path).responseCode, path)
            ask(url, "DELETE").run { assertEquals(405, responseCode) }
            assertNotEquals(url, server.offer(CastSong("audio/mp4", 1, null, null) { _, _ -> ByteArray(1) }).first)
            server.withdraw(url); assertEquals(404, ask(url).responseCode)
        } finally { server.close() }
    }

    @Test fun songsFromYouTubeAndFromFiles() = runBlocking {
        val files = FakeFileSystem()
        val saved = "\u0000\u0000\u0000\u0018ftypdash and then the sound".encodeToByteArray()
        files.write("/a.audio".toPath()) { write(saved) }
        var old = false
        val ranges = mutableListOf<String>()
        val resolved = mutableListOf<Boolean>()
        val resolver = object : StreamResolver {
            override suspend fun resolve(videoId: String, quality: AudioQuality, containers: Set<String>, fresh: Boolean): StreamInfo {
                resolved += fresh; assertEquals(setOf("audio/mp4"), containers)
                return StreamInfo("https://media.example/${if (fresh) "new" else "old"}?ip=203.0.113.7", mapOf("User-Agent" to "x"), "audio/mp4; codecs=\"mp4a.40.2\"", 128_000, bytes.size.toLong(), null, Long.MAX_VALUE, 9_000)
            }
        }
        val http = HttpClient(MockEngine { request ->
            ranges += request.headers[HttpHeaders.Range].orEmpty(); assertEquals("x", request.headers[HttpHeaders.UserAgent])
            if (old && "old" in request.url.toString()) respond("", HttpStatusCode.Forbidden) else respond(bytes.copyOfRange(0, 10), HttpStatusCode.PartialContent, headersOf(HttpHeaders.ContentRange, "bytes 0-9/300000"))
        })
        val songs = PhoneSongs(resolver, files, { http }, { AudioQuality.High }) { if (it == "a") "/a.audio".toPath() else null }
        songs.find(track("a"), fresh = false).run { assertEquals("audio/mp4", type); assertEquals(null, direct); assertContentEquals(saved.copyOfRange(4, 12), read(4, 8)); assertEquals(3, read(saved.size - 3L, 50).size) }
        assertTrue(resolved.isEmpty())
        val song = songs.find(track("b"), fresh = false)
        assertEquals("audio/mp4", song.type); assertEquals(9_000, song.durationMs); assertTrue(song.direct!!.startsWith("https://media.example/old"))
        assertEquals(10, song.read(0, 10).size); assertEquals("bytes=0-9", ranges.last())
        // Too old in the middle of the song: a new address, without the device noticing.
        old = true
        assertEquals(10, song.read(0, 10).size); assertEquals(listOf(false, true), resolved)
        http.close()
    }

    private fun near(wanted: Double, got: Double) = assertTrue(abs(wanted - got) < 2.5, "About $wanted was expected, not $got")

    private suspend fun until(what: String, happened: () -> Boolean) {
        val end = System.nanoTime() + 15_000_000_000
        while (!happened()) { check(System.nanoTime() < end) { "Never happened: $what" }; delay(10) }
    }
}
