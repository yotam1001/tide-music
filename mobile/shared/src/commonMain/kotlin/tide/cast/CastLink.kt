package tide.cast

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

internal const val CONNECTION = "urn:x-cast:com.google.cast.tp.connection"
internal const val HEARTBEAT = "urn:x-cast:com.google.cast.tp.heartbeat"
internal const val RECEIVER = "urn:x-cast:com.google.cast.receiver"
internal const val MEDIA = "urn:x-cast:com.google.cast.media"
internal const val DEVICE = "receiver-0"

internal fun JsonObject.text(name: String) = (this[name] as? JsonPrimitive)?.takeIf { it.isString }?.content
internal fun JsonObject.int(name: String) = (this[name] as? JsonPrimitive)?.intOrNull
internal fun JsonObject.number(name: String) = (this[name] as? JsonPrimitive)?.doubleOrNull
internal fun JsonObject.flag(name: String) = (this[name] as? JsonPrimitive)?.booleanOrNull
internal fun JsonObject.child(name: String) = this[name] as? JsonObject
internal fun JsonObject.children(name: String) = (this[name] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }

/**
 * Talks to one device over one connection: sends, matches answers to questions, and notices silence.
 * [scope] must be single-threaded, as everything here is.
 */
internal class CastLink(
    private val wire: CastWire,
    private val scope: CoroutineScope,
    private val silence: Silence = Silence(),
    /** What the device says without being asked, and its answers too, in order. */
    private val onMessage: (from: String, namespace: String, body: JsonObject) -> Unit,
    /** Once, when the connection is gone for whatever reason but [close]. */
    private val onLost: () -> Unit,
) {
    /** After [askMs] without a word from the device it is asked for one; after [giveUpMs] it is gone. */
    class Silence(val askMs: Long = 5_000, val giveUpMs: Long = 15_000)

    private val outgoing = Channel<CastMessage>(Channel.UNLIMITED)
    private val asked = mutableMapOf<Int, CompletableDeferred<JsonObject?>>()
    private var lastId = 0
    private var heard = 0
    private var over = false
    private val work: Job = scope.launch(start = CoroutineStart.LAZY) {
        try {
            coroutineScope {
                launch { for (message in outgoing) wire.write(message.framed()) }
                launch { watch() }
                listen()
                cancel()
            }
        } catch (_: CastTrouble) {
        } finally {
            end(lost = true)
        }
    }

    fun start() { work.start() }

    private suspend fun listen() {
        val frames = CastFrames()
        val bytes = ByteArray(16 * 1024)
        while (true) {
            val count = wire.read(bytes)
            if (count < 0) return
            heard++
            for (message in frames.add(bytes, count)) take(message)
        }
    }

    private fun take(message: CastMessage) {
        val body = try { Json.parseToJsonElement(message.text) as? JsonObject } catch (_: IllegalArgumentException) { null } ?: return
        if (message.namespace == HEARTBEAT) {
            if (body.text("type") == "PING") tell(message.from, HEARTBEAT, "PONG")
            return
        }
        if (over) return
        // Before whoever asked, so that what was said earlier is also known earlier.
        onMessage(message.from, message.namespace, body)
        // Only says that the device is working on it, or that somebody has to allow it there. The answer comes after.
        if (body.text("type") == "LAUNCH_STATUS") return
        body.int("requestId")?.let(asked::remove)?.complete(body)
    }

    private suspend fun watch() {
        var seen = heard
        var quiet = 0L
        val step = silence.askMs
        while (true) {
            delay(step)
            if (heard != seen) { seen = heard; quiet = 0; continue }
            quiet += step
            if (quiet >= silence.giveUpMs) throw CastTrouble("The device stopped answering")
            tell(DEVICE, HEARTBEAT, "PING")
        }
    }

    fun tell(to: String, namespace: String, type: String, more: JsonObjectBuilder.() -> Unit = {}) {
        outgoing.trySend(CastMessage(SENDER, to, namespace, buildJsonObject { put("type", type); more() }.toString()))
    }

    /** The device's answer, whatever it is, or null when none came. */
    suspend fun ask(to: String, namespace: String, type: String, waitMs: Long = ANSWER_MS, more: JsonObjectBuilder.() -> Unit = {}): JsonObject? {
        if (over) return null
        val id = ++lastId
        val answer = CompletableDeferred<JsonObject?>()
        asked[id] = answer
        tell(to, namespace, type) { put("requestId", id); more() }
        return try { withTimeoutOrNull(waitMs) { answer.await() } } finally { asked -= id }
    }

    fun close() = end(lost = false)

    private fun end(lost: Boolean) {
        if (over) return
        over = true
        // First, because a thread may be waiting in it.
        wire.close()
        outgoing.close()
        work.cancel()
        // Before those who wait for an answer, so that they find out why there is none.
        if (lost) onLost()
        asked.values.toList().forEach { it.complete(null) }
        asked.clear()
    }

    companion object {
        const val ANSWER_MS = 10_000L
        /** Devices answer to whatever name was used, so it only has to stay the same. */
        private const val SENDER = "sender-tide"
    }
}

