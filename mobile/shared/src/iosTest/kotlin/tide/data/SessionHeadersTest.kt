package tide.data

import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import kotlinx.coroutines.runBlocking
import tide.plainClient
import tide.player.ToneServer
import tide.player.toneFile
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** NSURLSession treats some headers as its own. A sign-in only works if ours arrive as they were written. */
class SessionHeadersTest {
    private val server = ToneServer(toneFile(1))
    private val client = plainClient()
    private val sent = mapOf(
        "Cookie" to "SAPISID=made/up; __Secure-3PAPISID=made/up; empty=; eq=a=b",
        "Authorization" to "SAPISIDHASH 1_abc",
        "X-Goog-AuthUser" to "0",
        "Origin" to "https://music.youtube.com",
        "X-Origin" to "https://music.youtube.com",
        "User-Agent" to "Made up/1.0 (Test)",
    )

    @AfterTest fun tearDown() { client.close(); server.stop() }

    private fun post(path: String, follow: Boolean) = runBlocking {
        client.config { followRedirects = follow; expectSuccess = false }
            .post(server.url(path)) { sent.forEach { (name, value) -> header(name, value) }; setBody("{}") }
    }

    private fun arrived(request: List<String>) = sent.keys.associateWith { name ->
        request.filter { it.startsWith("$name:", ignoreCase = true) }.joinToString("|") { it.substringAfter(":").trim() }
    }

    @Test fun every_session_header_arrives_unchanged() {
        repeat(2) { post("echo", follow = false) }
        // The second time too: the cookies the first answer set must not be added to ours.
        server.requests.value.forEach { assertEquals(sent, arrived(it)) }
        assertEquals(2, server.requests.value.size)
    }

    @Test fun a_redirect_is_reported_and_not_followed() {
        assertEquals(302, post("redirect", follow = false).status.value)
        assertEquals(1, server.requests.value.size)
        assertEquals(sent, arrived(server.requests.value.single()))
    }

    @Test fun new_cookies_are_told_apart() {
        val cookies = mergeCookies(mapOf("__Secure-3PAPISID" to "made/up", "a" to "0"), post("echo", follow = false).headers.getAll("Set-Cookie").orEmpty())
        assertEquals(mapOf("__Secure-3PAPISID" to "made/up", "a" to "1", "b" to "2"), cookies)
    }
}
