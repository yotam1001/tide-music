package tide.data

import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement
import tide.model.LyricLine
import tide.model.Lyrics
import tide.model.Track
import kotlin.math.abs
import kotlin.time.Clock

/**
 * LRCLIB's public lyrics. Requests carry the song's title, artist and length and nothing else:
 * this class is never given the session, so it cannot leak it.
 */
internal class Lrclib(client: HttpClient) {
    private val http = client.config {
        followRedirects = false
        expectSuccess = false
        install(HttpTimeout) {
            connectTimeoutMillis = 4_000
            requestTimeoutMillis = 6_000
        }
    }
    private var pausedUntil = 0L

    /** Null when nothing matches or LRCLIB is unavailable; lyrics are optional, so this never fails. */
    suspend fun find(track: Track): Lyrics? {
        val duration = track.durationSeconds ?: return null
        if (track.title.isEmpty() || track.artist.isEmpty() || duration !in 1..3600) return null
        if (Clock.System.now().epochSeconds < pausedUntil) return null
        return try {
            val lines = lookup("get", track, duration)?.let { matched(it, track, duration) }
                ?: lookup("search", track, null).items.take(20).firstNotNullOfOrNull { matched(it, track, duration) }
                ?: unversioned(track)?.let { plainer -> lookup("search", plainer, null).items.take(20).firstNotNullOfOrNull { matched(it, plainer, duration, within = 1) } }
            lines?.let { Lyrics(it, synced = true, source = "Source: LRCLIB") }
        } catch (_: Busy) {
            null
        } catch (error: Exception) {
            // Timeouts arrive as ordinary failures; only our own cancellation goes on.
            currentCoroutineContext().ensureActive()
            null
        }
    }

    private class Busy : Exception()

    private suspend fun lookup(endpoint: String, track: Track, duration: Int?): JsonElement? {
        val response: HttpResponse = http.get("https://lrclib.net/api/$endpoint") {
            parameter("track_name", track.title)
            parameter("artist_name", track.artist)
            if (duration != null) parameter("duration", duration)
            header(HttpHeaders.UserAgent, "Tide (https://github.com/yotam1001/tide-music)")
        }
        val status = response.status.value
        if (status == 429 || status == 503) {
            val wait = response.headers[HttpHeaders.RetryAfter]?.trim()?.toLongOrNull() ?: 60
            pausedUntil = Clock.System.now().epochSeconds + wait.coerceIn(1, 86_400)
            throw Busy()
        }
        if (status == 404) return null
        if (status != 200) throw Busy()
        val text = response.bodyAsText()
        if (text.length > 1_000_000) return null
        return withContext(Dispatchers.Default) { LenientJson.parseToJsonElement(text) }
    }

    /** Same title, same artist, and within two seconds of the same length, or [within]. */
    private fun matched(record: JsonElement, track: Track, duration: Int, within: Int = 2): List<LyricLine>? {
        if (plain(record["trackName"].string) != plain(track.title) || plain(record["artistName"].string) != plain(track.artist)) return null
        val length = record["duration"].double ?: return null
        if (abs(length - duration) > within) return null
        val words = if (record["hasWordSync"].flag == true) wordTimedLines(record["lyricsfile"].string, duration) else null
        val lines = words ?: lrcLines(record["syncedLyrics"].string, duration)
        return lines?.takeIf { list -> list.any { it.text.isNotEmpty() } }
    }

    private fun plain(value: String?) = value.orEmpty().lowercase().filter(Char::isLetterOrDigit)
}

private val VERSION = Regex("\\b(feat|ft|featuring|with|remix|mix|remaster(ed)?|version|edit|live|mono|stereo|explicit|clean|bonus|deluxe|official|video|audio|from)\\b", RegexOption.IGNORE_CASE)
private val TAIL = Regex("\\s*(\\([^()]*\\)|\\[[^\\[\\]]*]|\\s[-–]\\s[^-–]*)\\s*$")

/**
 * "Song (Extended Remix)" by "A & B" as "Song" by "A", or null when nothing comes off. Listeners often file lyrics under
 * the plain title; the same length to the second then says that it is the same recording.
 */
internal fun unversioned(track: Track): Track? {
    var title = track.title
    while (true) {
        val tail = TAIL.find(title) ?: break
        if (tail.range.first == 0 || !VERSION.containsMatchIn(tail.value)) break
        title = title.substring(0, tail.range.first)
    }
    val artist = track.artists.firstOrNull()?.name?.takeIf { it.isNotBlank() } ?: track.artist
    return if (title == track.title && artist == track.artist) null else track.copy(title = title, artist = artist)
}

/** Timed lyrics from the mobile reply, or plain text from either reply. */
internal fun parseNativeLyrics(reply: JsonElement?): Lyrics? {
    val timed = reply["contents"]
        .path("elementRenderer", "newElement", "type", "componentType", "model", "timedLyricsModel", "lyricsData")
    val rows = timed["timedLyricsData"].items
    if (rows.isNotEmpty()) {
        val source = timed["sourceMessage"].string?.let { clean(it, 120) }.orEmpty()
        val synced = rows.all { it["cueRange"]["startTimeMilliseconds"].long != null }
        val lines = rows.take(1000).map { row ->
            val text = clean(row["lyricLine"].string.orEmpty().replace('\n', ' '), 500)
            if (synced) LyricLine(text, row["cueRange"]["startTimeMilliseconds"].long, row["cueRange"]["endTimeMilliseconds"].long)
            else LyricLine(text)
        }
        if (lines.none { it.text.isNotEmpty() }) return null
        val ordered = lines.zipWithNext().all { (a, b) -> (a.startMs ?: 0) <= (b.startMs ?: 0) }
        return if (synced && ordered) Lyrics(lines, true, source) else Lyrics(lines.map { LyricLine(it.text) }, false, source)
    }
    val shelf = reply.path("contents", "sectionListRenderer")["contents"].items.firstNotNullOfOrNull { it["musicDescriptionShelfRenderer"] }
    val text = shelf["description"]["runs"].items.joinToString("") { it["text"].string.orEmpty() }
    val lines = text.lineSequence().map { clean(it, 500) }.filter { it.isNotEmpty() }.take(1000).map { LyricLine(it) }.toList()
    if (lines.isEmpty()) return null
    return Lyrics(lines, synced = false, source = clean(shelf["footer"].text.orEmpty(), 120))
}
