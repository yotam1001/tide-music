package tide.jam

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.client.request.HttpRequestData
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.io.encoding.Base64
import kotlin.test.*

class ProtocolTest {
    private val timeline = Timeline(1, 1, listOf("abcdefghijk"), 0, 1_000, false, false)

    @Test fun endpointsHaveOneSpelling() {
        for (address in listOf(
            "https://example.com:443", "https://EXAMPLE.com", "https://@example.com", "https://example.com:0", "https://example.com/./",
            "https://example.com/a/../", " https://example.com", "https://example.com\n", "https://example.com\\", "https://example.com/%2f",
            "https://example.com?", "https://example.com/#", "https://example.com//", "https://", "https:///", "https://a..b", "https://example.com:", "https://example.com:+80",
            "https://2130706433", "https://127.1", "https://0x7f000001", "https://127.0.0.01", "https://1.2.3.4.5",
            "http://2130706433:8000", "http://127.1:8000", "http://127.0.0.1:08000", "http://127.0.0.1:0", "http://127.0.0.1:80", "http://127.0.0.1", "http://@127.0.0.1:8000",
            "http://192.168.1.5:8000", "http://localhost:8000", "http://127.0.0.1:8000/path", "http://127.0.0.1:8000/?secret=1", "http://example.com", "file:///tmp/relay", "HTTPS://example.com",
        )) assertFailsWith<BadJam>(address) { Endpoint.parse(address, loopback = true) }
        for (address in listOf("https://jam.example.test", "https://jam.example.test/", "https://jam.example.test:8443", "https://127.0.0.1:8443", "http://127.0.0.1:8012"))
            assertEquals(address.removeSuffix("/"), Endpoint.parse(address, loopback = true).url)
        assertFailsWith<BadJam> { Endpoint.parse("http://127.0.0.1:8012") }
        assertTrue(Endpoint.parse(SHARED_RELAY).sleeps)
        assertFalse(Endpoint.parse("https://jam.example.test").sleeps)
    }

    private fun code(json: String) = "tide-jam:v1." + Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT).encode(json.encodeToByteArray())
    private val room = "a".repeat(32)
    private val token = "b".repeat(64)

    @Test fun invitesMatchDesktopAndRefuseExtras() {
        val good = """{"endpoint":"https://jam.example.test","room":"$room","invite":"$token"}"""
        val made = Invite("https://jam.example.test", room, Secret.parse(token)).toCode()
        assertEquals(code(good), made.text)
        val read = Invite.fromCode("  ${made.text}\n")
        assertEquals(room, read.room)
        assertTrue(read.invite.matches(Secret.parse(token)))
        for (text in listOf("$made", "${JamState(invite = made)}", "${read.invite}", "$read")) assertFalse(token in text || made.text in text)
        for (bad in listOf("", "https://example.test/", "tide-jam:v2.e30", "tide-jam:v1.!!!!", "tide-jam:v1.e30", "x".repeat(2049), made.text + "=")) assertFailsWith<BadJam> { Invite.fromCode(bad) }
        for (field in listOf("host", "operator", "cookie")) assertFailsWith<BadJam> { Invite.fromCode(code(good.dropLast(1) + ""","$field":"x"}""")) }
        for (endpoint in listOf("http://example.test", "https://u:p@example.test", "https://example.test/path", "https://EXAMPLE.test", "https://example.test/", "http://127.0.0.1:8765"))
            assertFailsWith<BadJam> { Invite.fromCode(code(good.replace("https://jam.example.test", endpoint))) }
        assertFailsWith<BadJam> { Invite.fromCode(code("""{"endpoint":"http://127.0.0.1:8765","room":"$room","invite":"$token"}""")) }
        Invite.fromCode(code("""{"endpoint":"http://127.0.0.1:8765","room":"$room","invite":"$token"}"""), loopback = true)
    }

    @Test fun readsExactlyWhatTheRelaySends() {
        val wire = timeline.encode()
        assertEquals("""{"revision":1,"play_id":1,"queue":["abcdefghijk"],"index":0,"position_ms":1000,"paused":false,"loading":false}""", wire)
        assertEquals(View(timeline, 5, 1), readView("""{"timeline":$wire,"age_ms":5,"members":1}"""))
        assertEquals(View(null, 0, 0), readView("""{"timeline":null,"age_ms":0,"members":0}"""))
        for (bad in listOf(
            """{"timeline":null,"age_ms":0,"members":0,"cookie":"x"}""", """{"timeline":null,"age_ms":"0","members":0}""", """{"timeline":null,"age_ms":0}""",
            """{"timeline":null,"age_ms":-1,"members":0}""", """{"timeline":null,"age_ms":1.5,"members":0}""", """{"timeline":null,"age_ms":0,"members":9}""",
            """{"timeline":null,"age_ms":7200001,"members":0}""", """{"timeline":null,"age_ms":0,"members":0} x""", "[]", "", "<html>",
            """{"timeline":${wire.replace("abcdefghijk", "https://x/y")},"age_ms":0,"members":0}""",
            """{"timeline":${wire.replace("false", "\"false\"")},"age_ms":0,"members":0}""",
            """{"timeline":${wire.replace("\"index\":0", "\"index\":1")},"age_ms":0,"members":0}""",
        )) assertFailsWith<BadJam>(bad) { readView(bad) }
        for (bad in listOf("""{"members":[0],"open":true}""", """{"members":[1,1],"open":true}""", """{"members":[4294967295],"open":true}""", """{"members":[1,2,3,4,5,6,7,8,9],"open":true}""", """{"members":[1],"open":true,"member":"x"}"""))
            assertFailsWith<BadJam> { readHostView(bad) }
        assertNull(readSkip("null"))
        for (bad in listOf("""{"play_id":0,"video":"abcdefghijk"}""", """{"play_id":1,"video":"../evil.exe"}""", """{"play_id":1,"video":"abcdefghijk","command":"exec"}""")) assertFailsWith<BadJam> { readSkip(bad) }
        assertEquals(2, readRequests("""[{"id":1,"video":"abcdefghijk"},{"id":3,"video":"abcdefghijk"}]""").size)
        assertFailsWith<BadJam> { readRequests("""[{"id":3,"video":"abcdefghijk"},{"id":1,"video":"abcdefghijk"}]""") }
        val long = Timeline(Long.MAX_VALUE, Long.MAX_VALUE, List(MAX_QUEUE) { "abcdefghijk" }, MAX_QUEUE - 1, MAX_POSITION_MS, false, false).validate()
        assertTrue("""{"timeline":${long.encode()},"age_ms":7200000,"members":8}""".length < MAX_BODY)
        assertFailsWith<BadJam> { long.copy(queue = long.queue + "abcdefghijk").validate() }
    }

    private suspend fun asked(status: Int = 200, body: String = "{}", call: suspend HttpRelay.() -> Unit): Pair<HttpRequestData, Failure?> {
        lateinit var seen: HttpRequestData
        val client = HttpClient(MockEngine { seen = it; respond(body, HttpStatusCode.fromValue(status), headersOf("Location", "https://elsewhere.test/")) })
        val failure = withContext(Dispatchers.Default) { try { HttpRelay(client, Endpoint.parse("https://jam.example.test")).call(); null } catch (error: RelayError) { error.failure } }
        return seen to failure
    }

    @Test fun requestsCarryOnlyWhatTheRelayExpects() = runTest {
        val host = Secret.parse(token)
        val (put, failed) = asked(204, "") { publish(room, host, timeline) }
        assertNull(failed)
        assertEquals("https://jam.example.test/v1/rooms/$room/state", put.url.toString())
        assertEquals("1", put.headers["x-tide-jam-protocol"])
        assertEquals("Bearer $token", put.headers["Authorization"])
        assertEquals("application/json", put.body.contentType.toString())
        assertEquals(timeline.encode(), put.body.toByteArray().decodeToString())
        assertNull(put.headers["Cookie"])
        val (create) = asked { create(null) }
        assertNull(create.headers["Authorization"])
        for ((status, failure) in listOf(
            404 to Failure.Unavailable, 401 to Failure.Unavailable, 403 to Failure.Unavailable, 429 to Failure.Limited, 409 to Failure.Limited,
            400 to Failure.Invalid, 405 to Failure.Invalid, 413 to Failure.Invalid, 415 to Failure.Invalid, 422 to Failure.Invalid,
            302 to Failure.Transport, 307 to Failure.Transport, 408 to Failure.Transport, 500 to Failure.Transport, 503 to Failure.Transport,
        )) {
            val (request, got) = asked(status) { poll(room, host) }
            assertEquals(failure, got, "$status")
            assertEquals("jam.example.test", request.url.host) // A redirect goes nowhere.
        }
        assertEquals(Failure.Transport, asked(200, " ".repeat(MAX_BODY + 1)) { poll(room, host) }.second)
        assertEquals(Failure.Invalid, asked(200, """{"room":"$room","host":"$token","invite":"$token"}""") { create(null) }.second)
    }
}
