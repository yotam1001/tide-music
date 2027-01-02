package tide.player

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.set
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import okio.Buffer
import okio.FileSystem
import okio.Path.Companion.toPath
import okio.SYSTEM
import platform.AVFAudio.AVAudioFile
import platform.AVFAudio.AVAudioPCMBuffer
import platform.AVFAudio.AVEncoderBitRateKey
import platform.AVFAudio.AVFormatIDKey
import platform.AVFAudio.AVNumberOfChannelsKey
import platform.AVFAudio.AVSampleRateKey
import platform.CoreAudioTypes.kAudioFormatMPEG4AAC
import platform.CoreFoundation.CFRunLoopRunInMode
import platform.CoreFoundation.kCFRunLoopDefaultMode
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSURL
import platform.Foundation.NSUUID
import platform.posix.AF_INET
import platform.posix.SOCK_STREAM
import platform.posix.SOL_SOCKET
import platform.posix.SO_NOSIGPIPE
import platform.posix.SO_REUSEADDR
import platform.posix.accept
import platform.posix.bind
import platform.posix.close
import platform.posix.getsockname
import platform.posix.listen
import platform.posix.recv
import platform.posix.send
import platform.posix.setsockopt
import platform.posix.sockaddr_in
import platform.posix.socket
import platform.posix.socklen_tVar
import platform.posix.usleep
import kotlin.concurrent.AtomicInt
import kotlin.concurrent.AtomicReference
import kotlin.concurrent.Volatile
import kotlin.math.PI
import kotlin.math.sin
import kotlin.native.runtime.GC
import kotlin.native.runtime.NativeRuntimeApi

/** A quiet sine tone as AAC in an .m4a, like the songs Tide plays. */
@OptIn(ExperimentalForeignApi::class, NativeRuntimeApi::class)
internal fun toneFile(seconds: Int, hertz: Double = 440.0): String {
    val path = "${NSTemporaryDirectory()}tide-tone-${NSUUID().UUIDString}.m4a"
    writeTone(path, seconds, hertz)
    // AVAudioFile completes the file only when it is freed.
    GC.collect()
    // Once a test has run the main loop, that freeing waits for the loop too.
    CFRunLoopRunInMode(kCFRunLoopDefaultMode, 0.2, false)
    return path
}

@OptIn(ExperimentalForeignApi::class)
private fun writeTone(path: String, seconds: Int, hertz: Double) {
    val settings = mapOf<Any?, Any?>(
        AVFormatIDKey to kAudioFormatMPEG4AAC, AVSampleRateKey to 44_100.0,
        AVNumberOfChannelsKey to 2, AVEncoderBitRateKey to 128_000,
    )
    val file = AVAudioFile(forWriting = NSURL.fileURLWithPath(path), settings = settings, error = null)
    val frames = 44_100 * seconds
    val buffer = AVAudioPCMBuffer(pCMFormat = file.processingFormat, frameCapacity = frames.convert())
    buffer.frameLength = frames.convert()
    repeat(2) { channel ->
        val samples = buffer.floatChannelData!![channel]!!
        repeat(frames) { samples[it] = (0.02 * sin(2 * PI * hertz * it / 44_100)).toFloat() }
    }
    check(file.writeFromBuffer(buffer, error = null)) { "Could not write the tone" }
}

/**
 * The tone in [path] laid out as YouTube does: the sound in ten-second fragments, and its length in the header as well.
 * AVFoundation adds the two up and reads twice the length.
 */
internal fun countedTwice(path: String, index: Boolean = true): String {
    val old = FileSystem.SYSTEM.read(path.toPath()) { readByteArray() }
    fun int(at: Int) = (0..3).fold(0) { sum, i -> sum shl 8 or (old[at + i].toInt() and 0xff) }
    fun box(type: String, vararg parts: ByteArray) = Buffer().writeInt(8 + parts.sumOf { it.size }).writeUtf8(type).apply { parts.forEach { write(it) } }.readByteArray()
    fun ints(vararg values: Int) = Buffer().apply { values.forEach { writeInt(it) } }.readByteArray()
    var sizes = IntArray(0)
    var sound = 0
    fun boxes(from: Int, to: Int): List<ByteArray> = buildList {
        var at = from
        while (at < to) {
            val end = at + int(at)
            when (val type = old.decodeToString(at + 4, at + 8)) {
                "ftyp" -> add(old.copyOfRange(at, end))
                // One track, 1024 samples a packet.
                "moov" -> add(box(type, *boxes(at + 8, end).toTypedArray(), box("mvex", box("trex", ints(0, 1, 1, 1024, 0, 0)))))
                "trak", "mdia", "minf", "stbl" -> add(box(type, *boxes(at + 8, end).toTypedArray()))
                "mvhd", "tkhd", "mdhd", "hdlr", "smhd", "dinf", "stsd" -> add(old.copyOfRange(at, end))
                "stts", "stsc" -> add(box(type, ints(0, 0)))
                "stsz" -> { sizes = IntArray(int(at + 16)) { i -> int(at + 20 + 4 * i) }; add(box(type, ints(0, 0, 0))) }
                "stco" -> { sound = int(at + 16); add(box(type, ints(0, 0))) }
            }
            at = end
        }
    }
    val header = boxes(0, old.size)
    val fragments = sizes.toList().chunked(430).mapIndexed { i, packets ->
        fun head(offset: Int) = box(
            "moof", box("mfhd", ints(0, i + 1)),
            box("traf", box("tfhd", ints(0x020000, 1)), box("tfdt", ints(0, i * 430 * 1024)), box("trun", ints(0x000201, packets.size, offset), ints(*packets.toIntArray()))),
        )
        val from = sound.also { sound += packets.sum() }
        packets.size to head(head(0).size + 8) + box("mdat", old.copyOfRange(from, sound))
    }
    val table = box("sidx", ints(0, 1, 44_100, 0, 0, fragments.size), *fragments.map { (count, bytes) -> ints(bytes.size, count * 1024, 0x90000000.toInt()) }.toTypedArray())
    val twice = "$path.twice.$index.m4a"
    FileSystem.SYSTEM.write(twice.toPath()) {
        header.forEach { write(it) }
        if (index) write(table)
        fragments.forEach { write(it.second) }
    }
    return twice
}

/**
 * Serves one file on this device only. `/song` needs the test header, as the real servers need
 * theirs; `/expired` always answers 403.
 */
@OptIn(ExperimentalForeignApi::class)
internal class ToneServer(path: String) {
    private val body = FileSystem.SYSTEM.read(path.toPath()) { readByteArray() }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val listener = socket(AF_INET, SOCK_STREAM, 0)
    @Volatile private var open = true
    val size get() = body.size
    val served = AtomicInt(0)
    val refused = AtomicInt(0)
    /** Bytes handed out, and what imitates a phone's network: how long each answer takes to begin, and its speed. */
    val sent = AtomicInt(0)
    @Volatile var delayMs = 0
    @Volatile var bytesPerSecond = 0
    /** Answer this many good requests, then refuse everything. */
    @Volatile var refuseAfter = Int.MAX_VALUE
    /** A word in the addresses that stopped working. */
    @Volatile var gone = "/expired"
    /** The requests for /echo and /redirect, as they arrived. */
    val requests = AtomicReference<List<List<String>>>(emptyList())
    val port: Int

    init {
        port = memScoped {
            val on = alloc<kotlinx.cinterop.IntVar>().apply { value = 1 }
            setsockopt(listener, SOL_SOCKET, SO_REUSEADDR, on.ptr, sizeOf<kotlinx.cinterop.IntVar>().convert())
            val address = alloc<sockaddr_in>()
            address.sin_len = sizeOf<sockaddr_in>().convert()
            address.sin_family = AF_INET.convert()
            address.sin_port = 0u
            address.sin_addr.s_addr = 0x0100007Fu // 127.0.0.1
            check(bind(listener, address.ptr.reinterpret(), sizeOf<sockaddr_in>().convert()) == 0) { "bind failed" }
            val length = alloc<socklen_tVar>().apply { value = sizeOf<sockaddr_in>().convert() }
            getsockname(listener, address.ptr.reinterpret(), length.ptr)
            val raw = address.sin_port.toInt()
            ((raw and 0xFF) shl 8) or (raw shr 8)
        }
        listen(listener, 16)
        scope.launch {
            while (open) {
                val client = accept(listener, null, null)
                if (client >= 0) launch { answer(client) }
            }
        }
    }

    fun url(path: String = "song") = "http://127.0.0.1:$port/$path"

    fun stop() {
        open = false
        close(listener)
    }

    private fun answer(client: Int) {
        memScoped {
            val on = alloc<kotlinx.cinterop.IntVar>().apply { value = 1 }
            setsockopt(client, SOL_SOCKET, SO_NOSIGPIPE, on.ptr, sizeOf<kotlinx.cinterop.IntVar>().convert())
        }
        val request = StringBuilder()
        val chunk = ByteArray(4096)
        while ("\r\n\r\n" !in request) {
            val count = chunk.usePinned { recv(client, it.addressOf(0), 4096.convert(), 0) }.toInt()
            if (count <= 0) { close(client); return }
            request.append(chunk.decodeToString(0, count))
        }
        val lines = request.lines()
        if ("/echo" in lines[0] || "/redirect" in lines[0]) {
            while (true) { val before = requests.value; if (requests.compareAndSet(before, before + listOf(lines.takeWhile { it.isNotEmpty() }))) break }
            val answer = if ("/redirect" in lines[0]) "302 Found\r\nLocation: ${url("echo")}" else
                "200 OK\r\nSet-Cookie: a=1; Path=/; Expires=Fri, 01 Jan 2038 00:00:00 GMT\r\nSet-Cookie: b=2; Path=/; Secure"
            write(client, "HTTP/1.1 $answer\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".encodeToByteArray())
            close(client)
            return
        }
        if (delayMs > 0) usleep((delayMs * 1000).convert())
        val allowed = lines.any { it.equals("X-Tide-Test: yes", ignoreCase = true) }
        if (!allowed || gone in lines[0] || served.value >= refuseAfter) {
            refused.incrementAndGet()
            write(client, "HTTP/1.1 403 Forbidden\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".encodeToByteArray())
        } else {
            served.incrementAndGet()
            val range = lines.firstOrNull { it.startsWith("Range:", ignoreCase = true) }
                ?.let { Regex("bytes=(\\d+)-(\\d*)").find(it) }?.groupValues
            val from = range?.get(1)?.toInt() ?: 0
            val to = (range?.get(2)?.toLongOrNull() ?: Long.MAX_VALUE).coerceAtMost(body.size - 1L).toInt()
            val status = if (range == null) "200 OK" else "206 Partial Content\r\nContent-Range: bytes $from-$to/${body.size}"
            val head = "HTTP/1.1 $status\r\nContent-Type: audio/mp4\r\nAccept-Ranges: bytes\r\n" +
                "Content-Length: ${to - from + 1}\r\nConnection: close\r\n\r\n"
            if (write(client, head.encodeToByteArray()) && !lines[0].startsWith("HEAD")) write(client, body.copyOfRange(from, to + 1))
        }
        close(client)
    }

    private fun write(client: Int, bytes: ByteArray): Boolean {
        var done = 0
        while (done < bytes.size) {
            val piece = if (bytesPerSecond > 0) minOf(bytes.size - done, bytesPerSecond / 50) else bytes.size - done
            val count = bytes.usePinned { send(client, it.addressOf(done), piece.convert(), 0) }.toInt()
            if (count <= 0) return false
            done += count
            sent.addAndGet(count)
            if (bytesPerSecond > 0) usleep(20_000u)
        }
        return true
    }
}
