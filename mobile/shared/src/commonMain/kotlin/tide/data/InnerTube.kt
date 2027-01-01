package tide.data

import io.ktor.client.HttpClient
import io.ktor.client.network.sockets.ConnectTimeoutException
import io.ktor.client.network.sockets.SocketTimeoutException
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.content.TextContent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import kotlin.time.Clock

internal const val MUSIC_ORIGIN = "https://music.youtube.com"
internal const val SIGNED_OUT_USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:140.0) Gecko/20100101 Firefox/140.0"

internal class Reply(val status: Int, val json: JsonObject?, val setCookies: List<String>, val retryAfter: Int?, val location: String?) {
    val visitorData: String? get() = json["responseContext"]["visitorData"].string

    /** YouTube's own statement about the session, or null when it says nothing. */
    val loggedIn: Boolean?
        get() = json["responseContext"]["serviceTrackingParams"].items
            .flatMap { it["params"].items }
            .firstOrNull { it["key"].string == "logged_in" }
            ?.let { it["value"].string == "1" }

    val busy: Boolean get() = status == 429 || (status in 300..399 && location?.contains("/sorry/") == true)
}

/** The one place that talks to music.youtube.com. Never follows a redirect, never retries. */
internal class InnerTube(client: HttpClient) {
    private val http = client.config {
        followRedirects = false
        expectSuccess = false
        install(HttpTimeout) {
            connectTimeoutMillis = 10_000
            socketTimeoutMillis = 20_000
            requestTimeoutMillis = 30_000
        }
    }

    /**
     * [auth] holds the session's headers; null sends a signed-out request.
     * [continuation] is an already escaped token for the older `ctoken` style.
     * [write] marks an account change: if its reply never arrives, the outcome is unknown.
     */
    suspend fun post(
        endpoint: String,
        body: JsonObject,
        auth: Map<String, String>?,
        visitorData: String?,
        continuation: String? = null,
        mobile: Boolean = false,
        write: Boolean = false,
    ): Reply {
        val url = buildString {
            append(MUSIC_ORIGIN).append("/youtubei/v1/").append(endpoint).append("?alt=json&prettyPrint=false")
            if (continuation != null) append("&ctoken=").append(continuation).append("&continuation=").append(continuation)
        }
        val payload = JsonObject(body + ("context" to context(auth?.header("X-Goog-PageId"), mobile))).toString()
        try {
            val response = http.post(url) {
                if (auth != null) auth.forEach { (name, value) -> header(name, value) }
                else {
                    header(HttpHeaders.Cookie, "SOCS=CAI")
                    header(HttpHeaders.Origin, MUSIC_ORIGIN)
                    header(HttpHeaders.UserAgent, SIGNED_OUT_USER_AGENT)
                }
                if (visitorData != null && auth?.header("X-Goog-Visitor-Id") == null) header("X-Goog-Visitor-Id", visitorData)
                setBody(TextContent(payload, ContentType.Application.Json))
            }
            val text = response.bodyAsText()
            val json = withContext(Dispatchers.Default) {
                try { LenientJson.parseToJsonElement(text) as? JsonObject } catch (_: IllegalArgumentException) { null }
            }
            return Reply(
                response.status.value, json,
                response.headers.getAll(HttpHeaders.SetCookie).orEmpty(),
                response.headers[HttpHeaders.RetryAfter]?.trim()?.toIntOrNull()?.coerceIn(1, 86_400),
                response.headers[HttpHeaders.Location],
            )
        } catch (error: Throwable) {
            throw networkError(error, write)
        }
    }

    /** Calls an address YouTube gave out, as the listener. Returns the status; the body is of no interest. */
    suspend fun visit(url: String, auth: Map<String, String>): Int = try {
        http.get(url) { auth.forEach { (name, value) -> header(name, value) } }.status.value
    } catch (error: Throwable) {
        throw networkError(error, write = true)
    }

    private fun context(pageId: String?, mobile: Boolean) = buildJsonObject {
        putJsonObject("client") {
            put("clientName", if (mobile) "ANDROID_MUSIC" else "WEB_REMIX")
            put("clientVersion", if (mobile) "7.21.50" else "1.${today()}.01.00")
            put("hl", "en")
        }
        putJsonObject("user") { if (pageId != null) put("onBehalfOfUser", pageId) }
    }

    private fun today() = Clock.System.now().toString().take(10).replace("-", "")
}

internal fun Map<String, String>.header(name: String): String? =
    entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value

/** Maps a transport failure; its own text may hold an address, so it is dropped. */
internal fun networkError(error: Throwable, write: Boolean = false): Throwable = when {
    error is HttpRequestTimeoutException || error is SocketTimeoutException ->
        if (write) MusicError.Unexpected(UNCONFIRMED) else MusicError.Offline()
    error is ConnectTimeoutException -> MusicError.Offline()
    error is CancellationException || error is MusicError || error is Error -> error
    else -> MusicError.Offline()
}

internal const val UNCONFIRMED = "YouTube Music didn't confirm the change"
