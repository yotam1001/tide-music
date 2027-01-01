package tide.jam

import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import kotlinx.coroutines.*
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.abs
import kotlin.test.*

/**
 * Phones and desktop's own Jam code in one room, in real time, through the real relay on loopback.
 * Runs only when TIDE_JAM_PEER names the built desktop peer; see desktop-peer/Cargo.toml.
 */
class InteropTest {
    private val program = System.getenv("TIDE_JAM_PEER")
    private val running = mutableListOf<Process>()

    private inner class Peer(vararg arguments: String) {
        private val process = ProcessBuilder(program, *arguments).redirectErrorStream(true).start().also { running += it }
        val lines = CopyOnWriteArrayList<String>()
        init {
            Thread { process.inputStream.bufferedReader().forEachLine { lines += it } }.apply { isDaemon = true }.start()
        }
        fun say(text: String) { process.outputStream.apply { write("$text\n".toByteArray()); flush() } }
        fun last(word: String) = lines.lastOrNull { it.startsWith("$word ") }?.removePrefix("$word ")
        val state get() = last("state")?.split(' ')
        val video get() = state?.get(1)
        val playing get() = state?.let { it[4] == "true" && it[5] == "true" } == true
        val queue get() = state?.get(6)?.toInt()
        val people get() = state?.get(7)?.toInt()
        /** Where its music is now, from when it last said so. */
        val position get() = state!!.let { it[3].toLong() + if (playing) System.currentTimeMillis() - it[0].toLong() else 0 }
    }

    private class Phone(val http: HttpClient, scope: CoroutineScope) {
        val sound = SilentEngine(scope, System::currentTimeMillis)
        val gate = JamEngine(sound, scope)
        val own = SmallPlayer(gate, scope, System::currentTimeMillis)
        val jams = JamController(own, gate, scope, null, { "Title of $it" }, SystemJamClock(), true) { HttpRelay(http, it) }
        val player get() = jams.player
        val jam get() = jams.state.value
        val video get() = sound.state.value.videoId
        val playing get() = sound.state.value.playing
        val position get() = sound.positionMs
    }

    @AfterTest fun stop() = running.forEach { it.destroy(); it.waitFor() }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun live(test: suspend CoroutineScope.() -> Unit) {
        if (program == null) return
        runBlocking(Dispatchers.Default.limitedParallelism(1)) {
            test()
            coroutineContext.cancelChildren()
        }
    }

    private suspend fun until(what: String, seconds: Int = 12, ready: () -> Boolean) {
        val end = System.currentTimeMillis() + seconds * 1000
        while (!ready()) {
            check(System.currentTimeMillis() < end) { "never happened: $what" }
            delay(50)
        }
    }

    private suspend fun relay(kind: String) = Peer(kind).let { until("the relay starts") { it.last("port") != null }; it.last("port")!!.toInt() }

    private suspend fun near(what: String, difference: () -> Long) {
        until("$what in step") { abs(difference()) < 400 }
        delay(1_500)
        val samples = List(10) { delay(100); abs(difference()) }
        println("interop: $what, ${samples.min()} to ${samples.max()} ms apart")
        assertTrue(samples.max() < 600, "$what: $samples")
    }

    @Test fun phonesTogether() = live {
        val address = "http://127.0.0.1:${relay("relay")}"
        HttpClient(OkHttp).use { http ->
            val host = Phone(http, this); val guest = Phone(http, this)
            host.player.play(songs("one", "two"))
            host.jams.start(address)
            until("an invite") { host.jam.invite != null }
            guest.jams.join(host.jam.invite!!.text)
            until("the song") { guest.playing && guest.video == host.video }
            near("phone with phone") { host.position - guest.position }
            guest.player.addToQueue(songs("three"))
            until("the request") { host.own.state.value.queue.size == 3 && guest.player.state.value.queue.size == 3 }
            guest.player.next()
            until("the skip") { guest.video == song("two").videoId && guest.playing }
            guest.jams.leave()
            until("the guest gone") { host.jam.listeners.isEmpty() }
            guest.jams.join(host.jam.invite!!.text)
            until("the guest back") { guest.jam.number == 2 }
            host.jams.leave()
            until("the room closed") { guest.jam.phase == JamPhase.Ended && !guest.playing }
            guest.jams.leave()
            delay(500)
        }
    }

    @Test fun phoneFollowsDesktop() = live {
        val address = "http://127.0.0.1:${relay("relay")}"
        val desktop = Peer("host", address, song("one").videoId, song("two").videoId)
        until("an invite") { desktop.last("code") != null }
        HttpClient(OkHttp).use { http ->
            val phone = Phone(http, this)
            phone.jams.join(desktop.last("code")!!)
            until("the song") { phone.playing && phone.video == desktop.video }
            near("phone behind desktop") { desktop.position - phone.position }
            desktop.say("pause")
            until("the pause") { !phone.playing }
            desktop.say("seek 120000")
            until("the seek") { abs(phone.position - 120_000) < 400 }
            desktop.say("resume")
            until("the resume") { phone.playing }
            near("after a seek") { desktop.position - phone.position }
            phone.player.addToQueue(songs("three"))
            until("the request") { desktop.queue == 3 && phone.player.state.value.queue.size == 3 }
            assertEquals("Song sent to the shared queue", phone.jam.notice)
            phone.player.next()
            until("the skip") { desktop.video == song("two").videoId && phone.video == desktop.video && phone.playing }
            near("after a skip") { desktop.position - phone.position }
            desktop.say("remove 1")
            until("the removal") { phone.jam.phase == JamPhase.Ended && !phone.playing }
            phone.jams.leave()
            delay(500)
        }
        desktop.say("quit")
        until("desktop leaves") { "done" in desktop.lines }
    }

    @Test fun desktopFollowsPhone() = live {
        val address = "http://127.0.0.1:${relay("relay")}"
        HttpClient(OkHttp).use { http ->
            val phone = Phone(http, this)
            phone.player.play(songs("one", "two"))
            phone.jams.start(address)
            until("an invite") { phone.jam.invite != null }
            val desktop = Peer("guest").apply { say(phone.jam.invite!!.text) }
            until("the song") { desktop.playing && desktop.video == phone.video }
            near("desktop behind phone") { desktop.position - phone.position }
            phone.player.togglePlay()
            until("the pause") { !desktop.playing }
            phone.player.seekTo(120_000)
            until("the seek") { abs(desktop.position - 120_000) < 400 }
            phone.player.togglePlay()
            until("the resume") { desktop.playing }
            near("after a seek") { desktop.position - phone.position }
            desktop.say("song ${song("three").videoId}")
            until("the request") { phone.own.state.value.queue.size == 3 && desktop.queue == 3 }
            assertEquals("Title of ${song("three").videoId}", phone.own.state.value.queue.last().title)
            desktop.say("skip")
            until("the skip") { phone.video == song("two").videoId && desktop.video == phone.video && desktop.playing }
            near("after a skip") { desktop.position - phone.position }
            assertEquals(listOf(1), phone.jam.listeners)
            desktop.say("quit")
            until("desktop leaves") { "done" in desktop.lines && phone.jam.listeners.isEmpty() }
            phone.jams.leave()
            delay(500)
            assertTrue(desktop.lines.none { it.startsWith("problem") }, desktop.lines.filter { it.startsWith("problem") }.toString())
        }
    }

    /** The public relay's mode, run here: every request is sent to loopback, in the place of its TLS proxy. */
    @Test fun fourLettersOnTheSharedRelay() = live {
        val port = relay("shared-relay")
        val client = HttpClient(OkHttp) {
            engine {
                addInterceptor { chain ->
                    val asked = chain.request()
                    check(asked.url.host == "tide-jam-trial.onrender.com" && asked.header("Cookie") == null)
                    if (asked.url.encodedPath == "/healthz") return@addInterceptor okhttp3.Response.Builder().request(asked).protocol(okhttp3.Protocol.HTTP_1_1)
                        .code(200).message("OK").body(okhttp3.ResponseBody.create(null, "tide-jam-ready-v1")).build()
                    chain.proceed(
                        asked.newBuilder().url(asked.url.newBuilder().scheme("http").host("127.0.0.1").port(port).build())
                            .header("Host", asked.url.host).header("x-tide-jam-peer", "203.0.113.7").build(),
                    )
                }
            }
        }
        client.use { http ->
            val host = Phone(http, this); val guest = Phone(http, this)
            host.player.play(songs("one", "two"))
            host.jams.start()
            until("a short code") { host.jam.invite?.text?.length == 4 }
            val old = host.jam.invite!!.text
            guest.jams.join(old.lowercase())
            until("the song") { guest.playing && guest.video == host.video }
            near("phones on the shared relay") { host.position - guest.position }
            host.jams.replaceInvite()
            until("a new code") { host.jam.invite.let { it != null && it.text != old } }
            host.jams.setOpen(false)
            until("the lock") { !host.jam.open }
            assertTrue(guest.playing)
            guest.jams.leave(); host.jams.leave()
            delay(700)
        }
    }
}
