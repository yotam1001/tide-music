package tide.jam

import io.ktor.client.HttpClient
import io.ktor.client.request.parameter
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Names a song the relay knows only by id. Null when it cannot. */
internal fun interface Titles {
    suspend fun title(videoId: String): String?
}

/** YouTube's public oEmbed reply, asked signed out, as desktop does. The relay never sees titles. */
internal class PublicTitles(client: HttpClient) : Titles {
    private val http = client.config {
        followRedirects = false
        expectSuccess = false
    }

    override suspend fun title(videoId: String): String? = try {
        withTimeout(3_000) {
            http.prepareGet("https://www.youtube.com/oembed") {
                parameter("url", "https://www.youtube.com/watch?v=$videoId")
                parameter("format", "json")
            }.execute { response ->
                if (response.status.value !in 200..299) return@execute null
                val buffer = ByteArray(16 * 1024)
                val channel = response.bodyAsChannel()
                var size = 0
                while (size < buffer.size) {
                    val read = channel.readAvailable(buffer, size, buffer.size - size)
                    if (read < 0) break
                    size += read
                }
                val json = Json.parseToJsonElement(buffer.decodeToString(0, size)) as? JsonObject
                (json?.get("title") as? JsonPrimitive)?.takeIf { it.isString }?.content
                    ?.filterNot(Char::isISOControl)?.take(300)?.trim()?.ifEmpty { null }
            }
        }
    } catch (_: Exception) {
        currentCoroutineContext().ensureActive()
        null
    }
}
