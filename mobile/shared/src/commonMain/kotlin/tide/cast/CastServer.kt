package tide.cast

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import okio.Buffer
import tide.data.MusicError
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

/**
 * Hands songs to the device while casting, and only then: it listens on the phone's address on the local network, and
 * answers only for the songs it was told about, each under a name nobody can guess.
 */
internal class CastServer(private val port: CastPort, address: String, dispatcher: CoroutineDispatcher = Dispatchers.Default) {
    class Offer(val song: CastSong) {
        /** Why the device last got less than it asked for. */
        val trouble = MutableStateFlow<MusicError?>(null)
    }

    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val offers = MutableStateFlow<Map<String, Offer>>(emptyMap())
    private val open = MutableStateFlow<Set<CastWire>>(emptySet())
    val number get() = port.port
    private val host = address.substringBefore('%').let { if (':' in it) "[$it]" else it }

    init {
        scope.launch {
            while (true) {
                val wire = try { port.accept() } catch (_: CastTrouble) { break }
                // A device uses one or two at a time.
                if (open.value.size >= MOST) { wire.close(); continue }
                open.update { it + wire }
                launch {
                    try { serve(wire) } catch (_: CastTrouble) { } finally { wire.close(); open.update { it - wire } }
                }
            }
        }
    }

    /** The address under which the device finds [song]. */
    @OptIn(ExperimentalUuidApi::class)
    fun offer(song: CastSong): Pair<String, Offer> {
        // Drawn from the system's secure random numbers.
        val name = "/" + Uuid.random().toHexString()
        val offer = Offer(song)
        offers.update { it + (name to offer) }
        return "http://$host:$number$name" to offer
    }

    fun withdraw(url: String) = offers.update { it - ("/" + url.substringAfterLast('/')) }

    fun close() {
        offers.value = emptyMap()
        port.close()
        open.value.forEach { it.close() }
        scope.cancel()
    }

    private suspend fun serve(wire: CastWire) {
        val request = withTimeoutOrNull(10_000) { head(wire) } ?: return
        val first = request.first().split(' ')
        if (first.size != 3) return wire.say("400 Bad Request")
        val offer = offers.value[first[1]] ?: return wire.say("404 Not Found")
        val headers = request.drop(1).associate { it.substringBefore(':').trim().lowercase() to it.substringAfter(':').trim() }
        val whole = offer.song.length
        when (first[0]) {
            "OPTIONS" -> return wire.say("204 No Content", "Access-Control-Allow-Methods: GET, HEAD, OPTIONS\r\nAccess-Control-Allow-Headers: Range, Content-Type\r\n")
            "GET", "HEAD" -> Unit
            else -> return wire.say("405 Method Not Allowed")
        }
        val asked = headers["range"]
        val range = if (asked == null) 0 until whole else byteRange(asked, whole)
            ?: return wire.say("416 Range Not Satisfiable", "Content-Range: bytes */$whole\r\n")
        wire.send(
            "HTTP/1.1 ${if (asked == null) "200 OK" else "206 Partial Content"}\r\n" +
                "Content-Type: ${offer.song.type}\r\nContent-Length: ${range.last - range.first + 1}\r\nAccept-Ranges: bytes\r\n" +
                (if (asked == null) "" else "Content-Range: bytes ${range.first}-${range.last}/$whole\r\n") + EVERY,
        )
        if (first[0] == "HEAD") return
        var at = range.first
        // The first piece is small, so that the sound begins soon.
        var size = 128 * 1024
        while (at <= range.last) {
            val piece = try { offer.song.read(at, minOf(size.toLong(), range.last - at + 1).toInt()) } catch (error: MusicError) { offer.trouble.value = error; return }
            if (piece.isEmpty()) return
            offer.trouble.value = null
            wire.write(piece)
            at += piece.size
            size = 1024 * 1024
        }
    }

    /** The lines before the empty one. Null for anything longer than a player would send. */
    private suspend fun head(wire: CastWire): List<String>? {
        val heard = Buffer()
        val bytes = ByteArray(2048)
        while (heard.size < 8 * 1024) {
            val count = wire.read(bytes)
            if (count < 0) return null
            heard.write(bytes, 0, count)
            val text = heard.copy().readUtf8()
            val end = text.indexOf("\r\n\r\n")
            if (end >= 0) return text.take(end).split("\r\n")
        }
        return null
    }

    private suspend fun CastWire.send(text: String) = write(text.encodeToByteArray())
    private suspend fun CastWire.say(status: String, more: String = "") = send("HTTP/1.1 $status\r\nContent-Length: 0\r\n$more$EVERY")

    private companion object {
        const val MOST = 8
        /** The receiver is a web page from Google, which may only read what allows it to. */
        const val EVERY = "Access-Control-Allow-Origin: *\r\nAccess-Control-Expose-Headers: Content-Length, Content-Range, Accept-Ranges\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n"
    }
}

/** The one range in a Range header, or null when the song has no such bytes. */
internal fun byteRange(header: String, length: Long): LongRange? {
    val (from, to) = Regex("bytes=(\\d{0,18})-(\\d{0,18})").matchEntire(header.replace(" ", ""))?.destructured ?: return null
    val range = when {
        from.isNotEmpty() -> from.toLong()..minOf(to.toLongOrNull() ?: Long.MAX_VALUE, length - 1)
        to.isNotEmpty() -> (length - to.toLong()).coerceAtLeast(0) until length
        else -> return null
    }
    return range.takeIf { it.first < length && !it.isEmpty() }
}
