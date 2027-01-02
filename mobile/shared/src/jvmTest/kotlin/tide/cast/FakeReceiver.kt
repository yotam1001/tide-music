package tide.cast

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URI
import java.security.KeyStore
import java.util.concurrent.CopyOnWriteArrayList
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import kotlin.concurrent.thread

/**
 * A Cast device on this computer: TLS with a certificate of its own, the protocol, and the plain media player with its
 * queue. It fetches the beginning of every song for real. It reads and writes messages in its own way, so that a mistake
 * in Tide's doesn't cancel itself out. Time in a song passes by the clock.
 */
internal class FakeReceiver : AutoCloseable {
    class Item(val id: Int, val media: JsonObject) { val content get() = media["contentId"]!!.jsonPrimitive.content }

    private val server = context.serverSocketFactory.createServerSocket(0, 10, InetAddress.getLoopbackAddress()) as SSLServerSocket
    val device = CastDevice("fake", "Kitchen", "Fake speaker", CastKind.Speaker, "127.0.0.1", server.localPort)
    private val lines = CopyOnWriteArrayList<Line>()
    /** Everything that was asked, by type, in order. Heartbeats aside. */
    val asked = CopyOnWriteArrayList<String>()
    val pings = CopyOnWriteArrayList<String>()
    val fetched = CopyOnWriteArrayList<String>()
    /** Words that were said anywhere on the connection. */
    val said = CopyOnWriteArrayList<String>()

    @Volatile var refuses: (String) -> Boolean = { false }
    @Volatile var knowsQueues = true
    @Volatile var silent = false
    /** Answers before the player is up, as newer devices do. */
    @Volatile var slowStart = false
    @Volatile var closed = false
    @Volatile var app: String? = null
    private var launches = 0
    var volume = .5; private set
    private var mediaSession = 0
    private var lastItem = 0
    var queue = listOf<Item>(); private set
    var current: Item? = null; private set
    var player = "IDLE"; private set
    private var reason: String? = null
    private var base = 0.0
    private var since = 0L
    var rate = 1.0; private set
    val at get() = synchronized(this) { base + if (player == "PLAYING") (System.nanoTime() - since) / 1e9 * rate else 0.0 }

    init {
        thread(isDaemon = true) {
            try { while (true) { val socket = server.accept(); if (closed) socket.close() else Line(DataInputStream(socket.inputStream), DataOutputStream(socket.outputStream), socket::close).also { lines += it; it.start() } } } catch (_: IOException) { }
        }
    }

    inner class Line(private val input: DataInputStream, private val output: DataOutputStream, val drop: () -> Unit) {
        fun start() = thread(isDaemon = true) {
            try {
                while (true) {
                    val body = ByteArray(input.readInt()).also(input::readFully)
                    val fields = HashMap<Int, ByteArray>()
                    var i = 0
                    fun number(): Int { var n = 0; var shift = 0; while (true) { val b = body[i++].toInt(); n = n or ((b and 127) shl shift); shift += 7; if (b >= 0) return n } }
                    while (i < body.size) { val key = number(); if (key and 7 == 0) fields[key shr 3] = byteArrayOf(number().toByte()) else { val n = number(); fields[key shr 3] = body.copyOfRange(i, i + n); i += n } }
                    check(listOf(1, 2, 3, 4, 5).all(fields::containsKey)) { "A required field is missing" }
                    fun text(n: Int) = fields.getValue(n).decodeToString()
                    said += text(6)
                    if (!silent) synchronized(this@FakeReceiver) { answer(text(2), text(3), text(4).substringAfterLast('.'), Json.parseToJsonElement(text(6)).jsonObject) }
                }
            } catch (_: IOException) { } finally { lines -= this; drop() }
        }

        fun send(from: String, to: String, namespace: String, body: JsonObjectBuilder.() -> Unit) {
            val message = ByteArrayOutputStream().apply {
                fun number(n: Int) { var left = n; while (left > 127) { write(left and 127 or 128); left = left shr 7 }; write(left) }
                fun text(field: Int, value: String) { number(field shl 3 or 2); value.encodeToByteArray().let { number(it.size); write(it) } }
                write(8); write(0); text(2, from); text(3, to); text(4, "urn:x-cast:com.google.cast.$namespace"); write(40); write(0); text(6, buildJsonObject(body).toString())
            }.toByteArray()
            try { synchronized(output) { output.writeInt(message.size); output.write(message); output.flush() } } catch (_: IOException) { }
        }

        private fun answer(from: String, to: String, namespace: String, body: JsonObject) {
            val type = body["type"]!!.jsonPrimitive.content
            val id = body["requestId"]?.jsonPrimitive?.content?.toInt() ?: 0
            if (namespace == "heartbeat") { pings += type; if (type == "PING") send(to, from, "tp.heartbeat") { put("type", "PONG") }; return }
            asked += type
            if (namespace == "receiver") {
                when (type) {
                    "LAUNCH" -> if (slowStart) {
                        send("receiver-0", from, "receiver") { put("type", "LAUNCH_STATUS"); put("requestId", id); put("status", "USER_ALLOWED") }
                        send("receiver-0", from, "receiver") { receiver(id) }
                        thread(isDaemon = true) { Thread.sleep(600); app = "session-${++launches}" }
                        return
                    } else { check(body["appId"]!!.jsonPrimitive.content == "CC1AD845"); app = "session-${++launches}"; clear() }
                    "STOP" -> { app = null; clear() }
                    "SET_VOLUME" -> body["volume"]!!.jsonObject["level"]?.let { volume = it.jsonPrimitive.content.toDouble() }
                }
                send("receiver-0", from, "receiver") { receiver(id) }
                if (type != "GET_STATUS") lines.filter { it !== this }.forEach { line -> line.send("receiver-0", "*", "receiver") { receiver(0) } }
            }
            if (namespace == "media") media(from, type, id, body)
        }

        private fun media(from: String, type: String, id: Int, body: JsonObject) {
            fun say(error: String) = send(app ?: "gone", from, "media") { put("type", error); put("requestId", id) }
            if (type !in listOf("LOAD", "GET_STATUS") && body["mediaSessionId"]?.jsonPrimitive?.content?.toInt() != mediaSession) return say("INVALID_REQUEST")
            when (type) {
                "LOAD" -> {
                    val media = body["media"]!!.jsonObject
                    if (!fetch(media)) { clear(); return say("LOAD_FAILED") }
                    mediaSession++
                    val item = Item(++lastItem, media)
                    queue = listOf(item)
                    begin(item, body["currentTime"]!!.jsonPrimitive.content.toDouble(), body["autoplay"]!!.jsonPrimitive.content == "true")
                }
                "PLAY" -> move("PLAYING"); "PAUSE" -> move("PAUSED")
                "SEEK" -> { base = body["currentTime"]!!.jsonPrimitive.content.toDouble(); since = System.nanoTime(); if (body["resumeState"]?.jsonPrimitive?.content == "PLAYBACK_START") player = "PLAYING" }
                "STOP" -> { player = "IDLE"; reason = "CANCELLED"; queue = emptyList() }
                "SET_PLAYBACK_RATE" -> { base = at; since = System.nanoTime(); rate = body["playbackRate"]!!.jsonPrimitive.content.toDouble() }
                "QUEUE_INSERT" -> if (!knowsQueues) return say("INVALID_REQUEST") else queue = queue + body["items"]!!.jsonArray.map { Item(++lastItem, it.jsonObject["media"]!!.jsonObject) }
                "QUEUE_REMOVE" -> body["itemIds"]!!.jsonArray.map { it.jsonPrimitive.content.toInt() }.let { ids -> queue = queue.filter { it.id !in ids } }
            }
            send(app ?: "gone", from, "media") { media(id) }
        }
    }

    private fun move(to: String) { base = at; since = System.nanoTime(); player = to }
    private fun clear() { player = "IDLE"; reason = null; queue = emptyList(); current = null; base = 0.0 }
    private fun begin(item: Item, from: Double, play: Boolean) { current = item; base = from; since = System.nanoTime(); rate = 1.0; reason = null; player = if (play) "PLAYING" else "PAUSED" }

    /** As the player in a real device begins: with a range, from a page on another site. */
    private fun fetch(media: JsonObject): Boolean {
        val url = media["contentId"]!!.jsonPrimitive.content
        if (refuses(url)) return false
        val line = URI(url).toURL().openConnection() as HttpURLConnection
        return try {
            line.setRequestProperty("Range", "bytes=0-99")
            (line.responseCode == 206 && line.inputStream.readBytes().size == 100 && line.contentType == media["contentType"]!!.jsonPrimitive.content &&
                line.getHeaderField("Access-Control-Allow-Origin") == "*" && line.getHeaderField("Content-Range").startsWith("bytes 0-99/")).also { fetched += url }
        } catch (_: IOException) { false }
    }

    private fun JsonObjectBuilder.receiver(id: Int) {
        put("type", "RECEIVER_STATUS"); put("requestId", id)
        putJsonObject("status") {
            putJsonArray("applications") { app?.let { addJsonObject { put("appId", if (it.startsWith("session")) "CC1AD845" else "OTHER"); put("displayName", "x"); put("sessionId", it); put("transportId", it) } } }
            putJsonObject("volume") { put("level", volume); put("muted", false); put("controlType", "attenuation") }
        }
    }

    private fun JsonObjectBuilder.media(id: Int) {
        put("type", "MEDIA_STATUS"); put("requestId", id)
        putJsonArray("status") {
            val item = current
            if (item != null) addJsonObject {
                put("mediaSessionId", mediaSession); put("playbackRate", rate); put("playerState", player); put("currentTime", at); put("supportedMediaCommands", 274_447 or 8192)
                put("currentItemId", item.id); put("media", item.media)
                reason?.let { put("idleReason", it) }
                putJsonArray("items") { queue.forEach { addJsonObject { put("itemId", it.id); put("media", it.media) } } }
            }
        }
    }

    fun tell() = lines.forEach { line -> app?.let { app -> line.send(app, "*", "media") { media(0) } } }

    // What happens in the room

    /** The song is over: the next one begins, or the player rests. */
    fun finish() = synchronized(this) {
        val following = queue.getOrNull(queue.indexOfFirst { it.id == current?.id } + 1)
        if (following != null && fetch(following.media)) begin(following, 0.0, true) else { player = "IDLE"; reason = if (following == null) "FINISHED" else { current = following; "ERROR" } }
        tell()
    }
    fun breakDown() = synchronized(this) { base = at; player = "IDLE"; reason = "ERROR"; tell() }
    fun pauseThere() = synchronized(this) { move("PAUSED"); tell() }
    /** Somebody starts another app. */
    fun take() = synchronized(this) { app = "other"; clear(); lines.forEach { line -> line.send("receiver-0", "*", "receiver") { receiver(0) } } }
    fun dropAll() = lines.forEach { it.drop() }
    override fun close() { server.close(); dropAll() }

    companion object {
        /** Made anew for each run, so that no key has to be kept anywhere. */
        private val context by lazy {
            val file = File.createTempFile("tide-cast", ".p12").apply { delete(); deleteOnExit() }
            val made = ProcessBuilder(
                File(System.getProperty("java.home"), "bin/keytool").path, "-genkeypair", "-alias", "fake", "-keyalg", "RSA", "-keysize", "2048", "-dname", "CN=fake-device",
                "-storetype", "PKCS12", "-keystore", file.path, "-storepass", "only-for-this-test", "-validity", "2",
            ).redirectErrorStream(true).start()
            check(made.inputStream.readBytes().decodeToString().let { made.waitFor() == 0 }) { "keytool failed" }
            val keys = KeyStore.getInstance("PKCS12").apply { file.inputStream().use { load(it, "only-for-this-test".toCharArray()) } }
            val managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(keys, "only-for-this-test".toCharArray()) }
            SSLContext.getInstance("TLS").apply { init(managers.keyManagers, null, null) }
        }
    }
}
