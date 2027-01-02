package tide.cast

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsBytes
import io.ktor.http.HttpHeaders
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okio.FileHandle
import okio.FileSystem
import okio.Path
import tide.data.MusicError
import tide.model.Track
import tide.player.AudioQuality
import tide.player.StreamInfo
import tide.player.StreamResolver

/** A song a device can be given: [direct] to fetch by itself, or through the phone, piece by piece with [read]. */
internal class CastSong(
    val type: String,
    val length: Long,
    val durationMs: Long?,
    val direct: String?,
    /** At most this many bytes from there on; fewer only at the end. */
    val read: suspend (from: Long, count: Int) -> ByteArray,
)

internal fun interface CastSongs {
    /** [fresh] when what was found before didn't play. Failures are a [MusicError]. */
    suspend fun find(track: Track, fresh: Boolean): CastSong
}

/** Downloaded songs from their files, and all others from YouTube as the phone would play them. */
internal class PhoneSongs(
    private val resolver: StreamResolver,
    private val files: FileSystem,
    http: () -> HttpClient,
    private val quality: () -> AudioQuality,
    private val saved: (videoId: String) -> Path?,
) : CastSongs {
    private val http by lazy(http)

    override suspend fun find(track: Track, fresh: Boolean): CastSong {
        // A download that would not play is tried again from the network.
        if (!fresh) saved(track.videoId)?.let { path -> withContext(Dispatchers.Default) { file(path) }?.let { return it } }
        // Every Cast device plays AAC; not every one plays what else YouTube has.
        var info = resolver.resolve(track.videoId, quality(), CONTAINERS, fresh)
        val length = info.contentLength?.takeIf { it > 0 } ?: piece(info, 0, 1).second
            ?: throw MusicError.Unexpected("YouTube didn't say how long the song is")
        val renewing = Mutex()
        return CastSong(info.mimeType.substringBefore(';').trim(), length, info.durationMs, info.url.takeIf(::reachesHome)) { from, count ->
            val asked = info
            try { piece(asked, from, count).first } catch (_: Refused) {
                // Too old, or the phone is on another network by now. Another encoding would play as noise.
                val next = renewing.withLock { if (info === asked) info = resolver.resolve(track.videoId, quality(), CONTAINERS, fresh = true); info }
                if (next.contentLength != asked.contentLength || next.mimeType != asked.mimeType) throw MusicError.Unexpected("The song's format changed")
                try { piece(next, from, count).first } catch (_: Refused) { throw MusicError.Unavailable("YouTube refused to send it") }
            }
        }
    }

    private fun file(path: Path): CastSong? = try {
        val length = files.metadata(path).size ?: 0
        val head = open(path) { file -> ByteArray(12).also { file.read(0, it, 0, it.size) } }
        songType(head)?.let { type ->
            CastSong(type, length, null, null) { from, count ->
                try {
                    open(path) { file ->
                        val bytes = ByteArray(count)
                        var got = 0
                        while (got < count) { val more = file.read(from + got, bytes, got, count - got); if (more < 0) break; got += more }
                        if (got == count) bytes else bytes.copyOf(got)
                    }
                } catch (_: okio.IOException) { throw MusicError.Unavailable("The download can't be read") }
            }
        }
    } catch (_: okio.IOException) { null }

    private inline fun <T> open(path: Path, work: (FileHandle) -> T): T {
        val file = files.openReadOnly(path)
        try { return work(file) } finally { file.close() }
    }

    private class Refused : Exception()

    /** Some bytes of a song, and its whole length when the answer says so. */
    private suspend fun piece(info: StreamInfo, from: Long, count: Int): Pair<ByteArray, Long?> {
        try {
            return withTimeoutOrNull(20_000) {
                val answer = http.get(info.url) {
                    info.headers.forEach { (name, value) -> header(name, value) }
                    header(HttpHeaders.Range, "bytes=$from-${from + count - 1}")
                }
                when (answer.status.value) {
                    206 -> answer.bodyAsBytes() to answer.headers[HttpHeaders.ContentRange]?.substringAfterLast('/')?.toLongOrNull()
                    401, 403, 404, 410 -> throw Refused()
                    429 -> throw MusicError.RateLimited(null)
                    else -> throw MusicError.ServerTrouble()
                }
            } ?: throw MusicError.Offline()
        } catch (error: CancellationException) {
            throw error
        } catch (error: MusicError) {
            throw error
        } catch (error: Refused) {
            throw error
        } catch (_: Exception) {
            // The original message can hold the address.
            throw MusicError.Offline()
        }
    }

    private companion object { val CONTAINERS = setOf("audio/mp4") }
}

/** What a downloaded file holds. Its name doesn't tell. */
internal fun songType(head: ByteArray): String? = when {
    head.size >= 8 && head.decodeToString(4, 8) == "ftyp" -> "audio/mp4"
    head.size >= 4 && head[0] == 0x1A.toByte() && head[1] == 0x45.toByte() && head[2] == 0xDF.toByte() && head[3] == 0xA3.toByte() -> "audio/webm"
    else -> null
}

/**
 * Whether a device at home may fetch [url] itself. YouTube binds an address to whoever asked for it. Over IPv4 a whole
 * home shares one address, but over IPv6 every device has its own, and a phone on mobile data has another altogether.
 * That last one can't be seen here: the device is then refused, and the phone takes over.
 */
internal fun reachesHome(url: String): Boolean {
    val owner = Regex("[?&/]ip[=/]([^&/]+)").find(url)?.groupValues?.get(1) ?: return false
    return Regex("\\d{1,3}(\\.\\d{1,3}){3}").matches(owner)
}
