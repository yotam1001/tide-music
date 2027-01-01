package tide.data

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import kotlinx.serialization.json.JsonElement

/** One request as the server saw it. */
internal class Seen(val request: HttpRequestData) {
    val host get() = request.url.host
    val endpoint get() = request.url.encodedPath.removePrefix("/youtubei/v1/")
    val url get() = request.url.toString()
    val body: JsonElement? get() = (request.body as? TextContent)?.let { LenientJson.parseToJsonElement(it.text) }
    val browseId get() = body["browseId"].string
    fun header(name: String) = request.headers[name]
}

/** A stand-in server that records everything it is asked. */
internal class FakeServer(private val answer: suspend MockRequestHandleScope.(Seen) -> HttpResponseData) {
    val seen = mutableListOf<Seen>()
    val client = HttpClient(MockEngine { request ->
        val entry = Seen(request)
        seen += entry
        answer(entry)
    })
}

internal fun MockRequestHandleScope.json(body: String, status: Int = 200, vararg headers: Pair<String, String>) =
    respond(body, HttpStatusCode.fromValue(status), headersOf(*headers.map { it.first to listOf(it.second) }.toTypedArray()))

internal class FakeSession(private val signedIn: Boolean) : SessionHeaders {
    var pageId: String? = null
    var rejections = 0
    val renewals = mutableListOf<String>()
    override suspend fun authenticated(origin: String): Map<String, String>? = if (!signedIn) null else buildMap {
        put("Cookie", "SID=fake; $SIGNING_COOKIE=fake")
        put("Authorization", "SAPISIDHASH 1_fake")
        put("X-Goog-AuthUser", "0")
        pageId?.let { put("X-Goog-PageId", it) }
    }
    override suspend fun visitorData(): String? = "visitor"
    override suspend fun renewed(setCookieHeaders: List<String>, sentWith: Map<String, String>) { if (isCurrent(sentWith)) renewals += setCookieHeaders }
    override suspend fun reportRejected(sentWith: Map<String, String>) { if (isCurrent(sentWith)) rejections++ }
    private suspend fun isCurrent(sentWith: Map<String, String>) = authenticated(MUSIC_ORIGIN)?.let(::sessionIdentity) == sessionIdentity(sentWith)
}

internal class MemorySecrets : SecretStore {
    val values = mutableMapOf<String, ByteArray>()
    var locked = false
    override suspend fun read(key: String): ByteArray? = if (locked) error("locked") else values[key]
    override suspend fun write(key: String, value: ByteArray?) {
        if (locked) error("locked")
        if (value == null) values.remove(key) else values[key] = value
    }
}

internal const val ACCOUNT_MENU = """{"responseContext":{"visitorData":"visitorOne","serviceTrackingParams":[{"params":[{"key":"logged_in","value":"1"}]}]},
"actions":[{"openPopupAction":{"popup":{"multiPageMenuRenderer":{"header":{"activeAccountHeaderRenderer":{
"accountName":{"runs":[{"text":"Example Person"}]},"channelHandle":{"runs":[{"text":"@example"}]},
"accountPhoto":{"thumbnails":[{"url":"https://yt3.ggpht.com/example=s88-c-k","width":88,"height":88}]}}}}}}}]}"""

internal const val ANONYMOUS_MENU = """{"responseContext":{"serviceTrackingParams":[{"params":[{"key":"logged_in","value":"0"}]}]},"actions":[]}"""
