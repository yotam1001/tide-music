package tide.stream

import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsBytes
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.FileSystem
import okio.Path.Companion.toOkioPath
import tide.player.AudioQuality

/**
 * Uses real player scripts, which are YouTube's and stay out of the repository. Put `tv.js` and `tcl.js`
 * (see [ScriptVariant]) in the folder named by TIDE_PLAYER_SCRIPTS; TIDE_LIVE=1 also plays a song.
 */
class SolverTest {
    private val scripts = System.getenv("TIDE_PLAYER_SCRIPTS")?.let(::File)?.takeIf(File::isDirectory)

    @Test
    fun refusesAFileThatIsNotAPlayer() = runBlocking {
        val error = assertFailsWith<SolverException> { ChallengeSolver(NodeJsEngine()).preprocess("not a player") }
        assertEquals("The solver failed", error.message)
    }

    @Test
    fun solvesTheRealPlayer() = runBlocking {
        val folder = scripts ?: return@runBlocking println("SKIPPED: no TIDE_PLAYER_SCRIPTS")
        for (name in listOf("tv", "tcl")) {
            val source = File(folder, "$name.js").readText()
            assertNotNull(PlayerScripts.signatureTimestamp(source))
            val solver = ChallengeSolver(NodeJsEngine())
            val preprocessed = solver.preprocess(source)
            val signature = (0 until 104).map { '0' + it % 75 }.joinToString("")
            val first = solver.solve(preprocessed, "4GMrWHyKI5cEvhDO", signature)
            val again = solver.solve(preprocessed, "4GMrWHyKI5cEvhDO", signature)
            assertEquals(first.n to first.signature, again.n to again.signature)
            assertNotEquals("4GMrWHyKI5cEvhDO", first.n)
            // Signatures are a shuffle of the original with a few characters dropped.
            assertTrue(first.signature!!.length in 90..104 && first.signature != signature)
            println("$name: solved, ${preprocessed.length} characters kept")
        }
    }

    /** Five requests, seconds apart. The session has no cookies, so YouTube answers as it would to anyone. */
    @Test
    fun playsARealSong() = runBlocking {
        if (System.getenv("TIDE_LIVE") != "1") return@runBlocking println("SKIPPED: TIDE_LIVE is not 1")
        val http = HttpClient(OkHttp) {
            engine {
                addInterceptor { chain ->
                    // YouTube Music's client needs a real account, so this stands in for its refusal.
                    if (chain.request().url.host == "music.youtube.com") return@addInterceptor Response.Builder()
                        .request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                        .body("""{"playabilityStatus":{"status":"UNPLAYABLE"}}""".toResponseBody()).build()
                    Thread.sleep(4000)
                    println("GET ${chain.request().url.encodedPath.take(60)}")
                    chain.proceed(chain.request())
                }
            }
        }
        val cache = PlayerScriptCache(FileSystem.SYSTEM, File(scripts ?: error("TIDE_PLAYER_SCRIPTS"), "cache").toOkioPath())
        val session = FakeSession(headers = emptyMap(), visitor = null)
        val resolver = TideStreamResolver(http, session, NodeJsEngine(), cache, clock = System::currentTimeMillis)
        val stream = resolver.resolve("dQw4w9WgXcQ", AudioQuality.High, setOf("audio/webm", "audio/mp4"))
        println("${stream.mimeType} ${stream.bitrate} gain=${stream.loudnessGainDb} agent=${stream.headers}")
        delay(3000)
        val last = stream.contentLength!! - 1
        val tail = http.get(stream.url) {
            stream.headers.forEach { (name, value) -> headers[name] = value }
            headers["Range"] = "bytes=${last - 99_999}-$last"
        }
        assertEquals(206, tail.status.value)
        assertEquals(100_000, tail.bodyAsBytes().size)
    }
}
