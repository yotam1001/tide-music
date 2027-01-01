package tide.data

import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement

class AppUpdate(val version: String, val page: String)

/**
 * Looks for a newer Tide for phones among the project's public releases. Nothing else tells someone who installed
 * the app by hand that it is out of date. It never downloads or installs anything, and says nothing about the listener.
 */
class Updates(client: HttpClient) {
    private val http = client.config {
        expectSuccess = false
        install(HttpTimeout) { requestTimeoutMillis = 10_000 }
    }

    /** Null when there is none, or when nobody can say. */
    suspend fun newerThan(installed: String): AppUpdate? = try {
        val reply = http.get("https://api.github.com/repos/yotam1001/tide-music/releases?per_page=40") {
            header(HttpHeaders.Accept, "application/vnd.github+json")
            header(HttpHeaders.UserAgent, "Tide")
        }
        if (reply.status.value == 200) newest(LenientJson.parseToJsonElement(reply.bodyAsText()), installed) else null
    } catch (error: CancellationException) {
        throw error
    } catch (_: Exception) {
        null
    }
}

/** Desktop and phone releases share one page; the phone's are tagged `phone-v1.2.3`. */
private const val TAG = "phone-v"
private val VERSION = Regex("\\d{1,4}(\\.\\d{1,4}){1,3}")

internal fun newest(releases: JsonElement, installed: String): AppUpdate? {
    val mine = parts(installed) ?: return null
    return (releases as? JsonArray).orEmpty()
        .filter { it["draft"].flag != true && it["prerelease"].flag != true }
        .mapNotNull { it["tag_name"].string?.takeIf { tag -> tag.startsWith(TAG) }?.removePrefix(TAG) }
        .mapNotNull { version -> parts(version)?.let { version to it } }
        .filter { compare(it.second, mine) > 0 }
        .maxWithOrNull { a, b -> compare(a.second, b.second) }
        // The address is put together here, so that a reply can't send anyone elsewhere.
        ?.let { AppUpdate(it.first, "https://github.com/yotam1001/tide-music/releases/tag/$TAG${it.first}") }
}

private fun parts(version: String): List<Int>? = version.takeIf(VERSION::matches)?.split('.')?.map(String::toInt)
private fun compare(a: List<Int>, b: List<Int>): Int =
    (0 until maxOf(a.size, b.size)).map { (a.getOrElse(it) { 0 }).compareTo(b.getOrElse(it) { 0 }) }.firstOrNull { it != 0 } ?: 0
