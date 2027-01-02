package tide.stream

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okio.FileSystem
import okio.Path.Companion.toOkioPath
import tide.data.MusicError
import tide.data.SessionHeaders
import tide.player.AudioQuality
import tide.player.JsEngine
import java.io.IOException

internal class FakeSession(var signedIn: Boolean = true, private val headers: Map<String, String>? = null, private val visitor: String? = "visitor") : SessionHeaders {
    var rejections = 0
    val renewals = mutableListOf<String>()
    override suspend fun authenticated(origin: String) = if (!signedIn) null else headers ?: mapOf(
        "Cookie" to "__Secure-3PAPISID=fake; other=1", "Authorization" to "SAPISIDHASH fake", "X-Goog-AuthUser" to "0",
        "user-agent" to "Session agent",
    )
    override suspend fun visitorData() = visitor
    val sentWith = mutableListOf<Map<String, String>>()
    override suspend fun renewed(setCookieHeaders: List<String>, sentWith: Map<String, String>) { renewals += setCookieHeaders; this.sentWith += sentWith }
    override suspend fun reportRejected(sentWith: Map<String, String>) { rejections++; this.sentWith += sentWith }
}

/** Solves every challenge by reversing it. */
private class FakeJs(var broken: Boolean = false) : JsEngine {
    var preprocessed = 0
    override suspend fun evaluate(scripts: List<String>): String {
        if (broken) return """{"type":"error","error":"unexpected structure"}"""
        val input = Json.parseToJsonElement(
            scripts.last().removePrefix("tideSolve(lib,tideCore,").removePrefix("Object.assign(").removeSuffix(")").substringBefore(",{preprocessed_player:"),
        ).jsonObject
        val responses = input.getValue("requests").jsonArray.joinToString(",") { request ->
            request.jsonObject.getValue("challenges").jsonArray.joinToString(",", """{"type":"result","data":{""", "}}") {
                val challenge = it.jsonPrimitive.content
                "${Json.encodeToString(challenge)}:${Json.encodeToString(challenge.reversed())}"
            }
        }
        val first = input.getValue("type").jsonPrimitive.content == "player"
        if (first) preprocessed++
        return """{"type":"result","responses":[$responses]${if (first) ""","preprocessed_player":"ready"""" else ""}}"""
    }
}

private const val SORRY = "sorry"
private const val SORRY_PAGE = "https://www.google.com/sorry/index?continue=x"

class ResolverTest {
    private val directory = Files.createTempDirectory("tide-stream-test").toFile().apply { deleteOnExit() }.toOkioPath()
    private var now = 1_000_000_000_000L
    private val calls = mutableListOf<HttpRequestData>()
    private val approached = mutableListOf<String>()
    private val session = FakeSession()
    private val js = FakeJs()
    private var playerId = "aaaaaaaa"
    /** While set, no answer comes before it completes. */
    private var hold: CompletableDeferred<Unit>? = null
    private val mp4 = setOf("audio/mp4")

    private val HttpRequestData.client get() = headers["X-YouTube-Client-Name"]
    private fun clients() = calls.mapNotNull { it.client }

    private fun format(itag: Int, kbps: Int, type: String = "audio/mp4; codecs=\\\"mp4a.40.2\\\"", ciphered: Boolean = true): String {
        val address = "https://media.test/$itag?expire=${now / 1000 + 21_600}&n=abc&itag=$itag"
        val source = if (ciphered) """"signatureCipher":"s=S%3D1&sp=sig&url=${java.net.URLEncoder.encode(address, "UTF-8")}"""" else """"url":"$address""""
        return """{"itag":$itag,"mimeType":"$type","bitrate":${kbps * 1000},"contentLength":"1000","trackAbsoluteLoudnessLkfs":-9.5,$source}"""
    }

    private fun ok(vararg formats: String, kind: String = "MUSIC_VIDEO_TYPE_ATV") =
        """{"playabilityStatus":{"status":"OK"},"videoDetails":{"videoId":"song","musicVideoType":"$kind"},
           "streamingData":{"expiresInSeconds":"21540","adaptiveFormats":[${formats.joinToString(",")}]}}"""

    private fun refusal(status: String, reason: String, loggedOut: Boolean = false) =
        """{"responseContext":{"mainAppWebResponseContext":{"loggedOut":$loggedOut}},"playabilityStatus":{"status":"$status","reason":"$reason"}}"""

    private fun resolver(answers: (client: String) -> Any): TideStreamResolver {
        val engine = MockEngine { request ->
            calls += request
            hold?.await()
            val path = request.url.encodedPath
            when {
                path == "/iframe_api" -> respond("""var scriptUrl = 'https:\/\/www.youtube.com\/s\/player\/$playerId\/www-widgetapi.vflset\/www-widgetapi.js';""")
                path.startsWith("/s/player/") -> respond("a.sts=1;b={signatureTimestamp:${if ("tcl" in path) 20802001 else 20802}}")
                else -> when (val answer = answers(request.client!!)) {
                    SORRY -> respond("", HttpStatusCode.Found, headersOf("Location", SORRY_PAGE))
                    is HttpStatusCode -> respond("no", answer, headersOf("Retry-After", "7"))
                    is Exception -> throw answer
                    else -> respond(answer as String, headers = headersOf("Set-Cookie", "SIDCC=new; Path=/"))
                }
            }
        }
        return TideStreamResolver(HttpClient(engine), session, js, PlayerScriptCache(FileSystem.SYSTEM, directory), approach = { approached += it }) { now }
    }

    private suspend fun TideStreamResolver.song(fresh: Boolean = false, quality: AudioQuality = AudioQuality.High) =
        resolve("song", quality, mp4, fresh)

    @Test
    fun premiumListenerPlaysAsYouTubeMusic() = runBlocking<Unit> {
        val stream = resolver { ok(format(140, 128), format(141, 256)) }.song()
        assertEquals(listOf("67"), clients())
        assertTrue("n=cba" in stream.url && stream.url.endsWith("&sig=1%3DS"), stream.url)
        assertEquals(256_000, stream.bitrate)
        assertEquals(1000L, stream.contentLength)
        assertEquals(listOf("https://media.test"), approached, "only the server, never the address")
        assertEquals(-4.5f, stream.loudnessGainDb)
        assertEquals((now / 1000 + 21_600) * 1000, stream.expiresAtEpochMs)
        // The session stays with YouTube.
        assertEquals(mapOf("User-Agent" to "Session agent"), stream.headers)
        val request = calls.last()
        assertEquals("music.youtube.com", request.url.host)
        assertEquals("Session agent", request.headers["User-Agent"])
        assertEquals("visitor", request.headers["X-Goog-Visitor-Id"])
        assertNotNull(request.headers["Cookie"])
        assertTrue("\"signatureTimestamp\":20802}" in (request.body as TextContent).text)
        assertEquals(listOf("SIDCC=new; Path=/"), session.renewals)
        assertEquals(request.headers["Cookie"], session.sentWith.single()["Cookie"])
        // Scripts are fetched without the session.
        assertTrue(calls.dropLast(1).all { it.headers["Cookie"] == null })
    }

    @Test
    fun listenerWithoutPremiumPlaysAsTelevision() = runBlocking<Unit> {
        val resolver = resolver { ok(format(140, 128)) }
        val stream = resolver.song()
        assertEquals(listOf("67", "7"), clients())
        assertEquals("Mozilla/5.0 (ChromiumStylePlatform) Cobalt/Version", stream.headers["User-Agent"])
        assertTrue("\"signatureTimestamp\":20802001}" in (calls.last().body as TextContent).text)
        // Known from now on: the next song asks once.
        calls.clear()
        resolver.song(quality = AudioQuality.Low)
        assertEquals(listOf("7"), clients())
    }

    @Test
    fun fallsBackToTheCookielessClientWithoutTheSession() = runBlocking<Unit> {
        val stream = resolver {
            if (it == "101") ok(format(140, 128, ciphered = false)) else refusal("UNPLAYABLE", "Video unavailable")
        }.song()
        assertEquals(listOf("67", "7", "101"), clients())
        assertTrue("n=abc" in stream.url)
        assertNull(calls.last().headers["Cookie"])
        assertNull(calls.last().headers["Authorization"])
    }

    @Test
    fun signedOutUsesOneDirectClientAndNoScript() = runBlocking<Unit> {
        session.signedIn = false
        val resolver = resolver { ok(format(140, 128, ciphered = false)) }
        resolver.warmUp()
        resolver.song()
        assertEquals(listOf("101"), calls.map { it.client })
    }

    @Test
    fun botCheckAsksToSignInOnlyWhenSignedOut() = runBlocking<Unit> {
        val bot = refusal("LOGIN_REQUIRED", "Sign in to confirm you’re not a bot", loggedOut = false)
        session.signedIn = false
        assertFailsWith<MusicError.NeedsSignIn> { resolver { bot }.song() }
        session.signedIn = true
        calls.clear()
        assertFailsWith<MusicError.RateLimited> { resolver { bot }.song() }
        assertEquals(listOf("67"), clients(), "one refusal is enough")
        assertEquals(0, session.rejections)
    }

    @Test
    fun aDoubtedCookielessClientDoesNotHideWhyTheSongIsUnavailable() = runBlocking<Unit> {
        assertFailsWith<MusicError.Unavailable> {
            resolver { if (it == "101") refusal("LOGIN_REQUIRED", "Sign in to confirm you’re not a bot") else refusal("UNPLAYABLE", "Video unavailable") }.song()
        }
    }

    @Test
    fun theUnusualTrafficPageIsARateLimit() = runBlocking<Unit> {
        assertFailsWith<MusicError.RateLimited> { resolver { SORRY }.song() }
        assertEquals(1, clients().size)
        // The same page, reached by following a redirect while fetching the player.
        val engine = MockEngine { request ->
            if (request.url.host == "www.google.com") respond("<html>") else respond("", HttpStatusCode.Found, headersOf("Location", SORRY_PAGE))
        }
        val empty = Files.createTempDirectory("tide-stream-test").toFile().apply { deleteOnExit() }.toOkioPath()
        val resolver = TideStreamResolver(HttpClient(engine), session, js, PlayerScriptCache(FileSystem.SYSTEM, empty)) { now }
        assertFailsWith<MusicError.RateLimited> { resolver.song() }
    }

    @Test
    fun onlyTheServiceEndsASession() = runBlocking<Unit> {
        assertFailsWith<MusicError.ServerTrouble> { resolver { HttpStatusCode.InternalServerError }.song() }
        assertFailsWith<MusicError.Offline> { resolver { IOException("https://secret.test") }.song() }
        assertEquals(0, session.rejections)
        assertFailsWith<MusicError.SignedOut> { resolver { HttpStatusCode.Unauthorized }.song() }
        assertFailsWith<MusicError.SignedOut> { resolver { refusal("LOGIN_REQUIRED", "Please sign in", true) }.song() }
        assertEquals(2, session.rejections)
    }

    @Test
    fun rateLimitStopsAtOnce() = runBlocking<Unit> {
        val error = assertFailsWith<MusicError.RateLimited> { resolver { HttpStatusCode.TooManyRequests }.song() }
        assertEquals(7, error.retryAfterSeconds)
        assertEquals(1, clients().size)
    }

    @Test
    fun explainsUnavailableSongsWithoutRepeatingTheAnswer() = runBlocking<Unit> {
        val error = assertFailsWith<MusicError.Unavailable> {
            resolver { refusal("UNPLAYABLE", "Not made available in your country <secret>") }.song()
        }
        assertEquals("This song isn't available in your country", error.message)
    }

    @Test
    fun addressesAreReusedUntilTheyAreAboutToExpire() = runBlocking<Unit> {
        val resolver = resolver { ok(format(141, 256)) }
        resolver.song()
        now += 5 * 60 * 60 * 1000
        resolver.song()
        assertEquals(1, clients().size)
        now += 50 * 60 * 1000
        resolver.song()
        assertEquals(2, clients().size)
    }

    @Test
    fun anotherAccountNeverGetsTheseAddresses() = runBlocking<Unit> {
        val resolver = resolver { ok(format(141, 256)) }
        resolver.song()
        session.signedIn = false
        runCatching { resolver.song() }
        assertEquals(listOf("67", "101"), clients())
    }

    @Test
    fun simultaneousRequestsAskOnce() = runBlocking<Unit> {
        val resolver = resolver { ok(format(141, 256)) }
        // A quick answer could otherwise arrive before the others have asked.
        suspend fun together(fresh: Boolean) {
            val answers = CompletableDeferred<Unit>().also { hold = it }
            val songs = List(5) { async { resolver.song(fresh) } }
            yield()
            answers.complete(Unit)
            songs.awaitAll()
        }
        together(fresh = false)
        assertEquals(1, clients().size)
        together(fresh = true)
        assertEquals(2, clients().size)
    }

    @Test
    fun aRefusedAddressTriesAnotherClientAndAnExpiredOneDoesNot() = runBlocking<Unit> {
        val resolver = resolver { ok(format(141, 256)) }
        resolver.song()
        resolver.song(fresh = true)
        assertEquals(listOf("67", "7"), clients())
        calls.clear()
        now += 60 * 60 * 1000
        resolver.song(fresh = true)
        assertEquals(listOf("67"), clients())
    }

    @Test
    fun aNewPlayerIsPreparedOncePerVersionAndKeptOnDisk() = runBlocking<Unit> {
        resolver { ok(format(141, 256)) }.song()
        assertEquals(1, js.preprocessed)
        // Another launch.
        calls.clear()
        val resolver = resolver { ok(format(141, 256)) }
        resolver.song()
        assertEquals(1, js.preprocessed)
        assertEquals(1, calls.size)
        // YouTube changed the player; the refusal finds out.
        playerId = "bbbbbbbb"
        now += 60 * 60 * 1000
        resolver.song(fresh = true)
        assertEquals(2, js.preprocessed)
        assertTrue(FileSystem.SYSTEM.list(directory).none { "media.test" in FileSystem.SYSTEM.read(it) { readUtf8() } })
    }

    @Test
    fun anUnreadablePlayerIsNotDownloadedForEverySong() = runBlocking<Unit> {
        js.broken = true
        val resolver = resolver { ok(format(140, 128, ciphered = false)) }
        // The cookie-less client still works.
        resolver.song()
        assertEquals(listOf("101"), clients())
        calls.clear()
        resolver.song(quality = AudioQuality.Low)
        assertEquals(listOf("101"), calls.map { it.client })
    }

    @Test
    fun choosesByQualityAndContainer() {
        fun f(itag: Int, type: String, kbps: Int, drc: Boolean = false, default: Boolean? = null) = Format(
            itag, url = "https://x", mimeType = type, bitrate = kbps * 1000, isDrc = drc, audioTrack = default?.let(::AudioTrack),
        )
        val aac = "audio/mp4; codecs=\"mp4a.40.2\""
        val opus = "audio/webm; codecs=\"opus\""
        val all = listOf(
            f(139, "audio/mp4; codecs=\"mp4a.40.5\"", 48), f(140, aac, 128), f(141, aac, 256), f(249, opus, 50),
            f(250, opus, 70), f(251, opus, 150), f(774, opus, 260), f(327, "audio/mp4; codecs=\"ec-3\"", 384), f(137, "video/mp4", 4000),
        )
        val both = setOf("audio/mp4", "audio/webm")
        assertEquals(listOf(250, 251, 774), AudioQuality.entries.map { chooseFormat(all, it, both)?.itag })
        assertEquals(listOf(139, 140, 141), AudioQuality.entries.map { chooseFormat(all, it, mp4)?.itag })
        assertEquals(140, chooseFormat(listOf(f(140, aac, 128)), AudioQuality.Low, mp4)?.itag)
        assertEquals(1, chooseFormat(listOf(f(1, aac, 128), f(2, aac, 129, drc = true), f(3, aac, 130, default = false)), AudioQuality.High, mp4)?.itag)
        assertNull(chooseFormat(listOf(f(251, opus, 150)), AudioQuality.High, mp4))
        assertNull(chooseFormat(listOf(f(140, aac, 128).copy(url = null)), AudioQuality.High, mp4))
    }

    @Test
    fun loudSongsAreTurnedDownAndQuietOnesLeftAlone() {
        val format = Format()
        assertEquals(-4.5f, loudnessGain(format.copy(trackAbsoluteLoudnessLkfs = -9.5f), AudioConfig(loudnessDb = 1f)))
        assertEquals(-3f, loudnessGain(format.copy(loudnessDb = 3f), null))
        assertEquals(-2f, loudnessGain(format, AudioConfig(loudnessDb = 2f)))
        assertEquals(-1f, loudnessGain(format, AudioConfig(perceptualLoudnessDb = -13f)))
        assertEquals(0f, loudnessGain(format.copy(trackAbsoluteLoudnessLkfs = -20f), null))
        assertNull(loudnessGain(format, null))
    }

    @Test
    fun readsPastedCookieHeaders() {
        assertEquals("SAPISID=x; a=1", signedInCookies("Cookie: SAPISID=x; a=1\r\n"))
        assertNull(signedInCookies("a=1; b=2"))
        assertNull(signedInCookies("SAPISID="))
        assertTrue(hasSession("a=1; __Secure-3PAPISID=x"))
        assertFalse(hasSession(null))
        assertTrue(isRefusedByGoogle("https://accounts.google.com/v3/signin/rejected?x=1"))
        assertFalse(isRefusedByGoogle("https://music.youtube.com/"))
        assertTrue(opensYouTubeApp("music.youtube.com"))
        // Google's own steps, which no app claims and which must run untouched.
        assertFalse(opensYouTubeApp("accounts.google.com"))
        assertFalse(opensYouTubeApp("accounts.youtube.com"))
        assertFalse(opensYouTubeApp(null))
    }
}
