package tide.jam

import kotlinx.serialization.json.*
import kotlin.io.encoding.Base64

/*
 * The Jam wire format, kept equal to experiments/jam/src/protocol.rs and endpoint.rs.
 * Phones and desktops join the same rooms, so a change here needs the same change there.
 */

const val SHARED_RELAY = "https://tide-jam-trial.onrender.com"

internal const val MAX_QUEUE = 2000
internal const val MAX_BODY = 32 * 1024
internal const val MAX_REQUESTS = 32
internal const val MAX_MEMBERS = 8
internal const val MAX_POSITION_MS = 24 * 60 * 60 * 1000L
internal const val STALE_MS = 6_000L
private const val MAX_AGE_MS = 2 * 60 * 60 * 1000L
private const val INVITE_PREFIX = "tide-jam:v1."
private const val MAX_INVITE = 2048

/** Input that breaks the protocol. The message is fit to show and never quotes the input. */
internal class BadJam(message: String) : Exception(message)

private fun bad(message: String = "Jam protocol validation failed"): Nothing = throw BadJam(message)

internal fun isVideoId(value: String) =
    value.length == 11 && value.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '_' || it == '-' }

internal fun isHex(value: String, length: Int) = value.length == length && value.all { it in '0'..'9' || it in 'a'..'f' }

internal fun isShortCode(value: String) = value.length == 4 && value.all { it in 'A'..'Z' }

/** A room capability. Memory only: never saved, logged or part of any text. */
internal class Secret private constructor(private val value: String) {
    fun expose() = value

    /** Takes the same time wherever the difference is. */
    fun matches(other: Secret): Boolean {
        var difference = 0
        for (i in value.indices) difference = difference or (value[i].code xor other.value[i].code)
        return difference == 0
    }

    override fun toString() = "[room capability redacted]"

    companion object {
        fun parse(value: String) = if (isHex(value, 64)) Secret(value) else bad("Invalid room capability")
    }
}

/** What friends paste to join. Anyone holding it can enter the room, so its text is asked for by name. */
class InviteCode internal constructor(val text: String) {
    override fun equals(other: Any?) = other is InviteCode && other.text == text
    override fun hashCode() = text.hashCode()
    override fun toString() = "[invite redacted]"
}

/**
 * A relay address in its one accepted spelling. Anything a URL parser would repair is refused:
 * capital letters, spaces, user names, paths, a written-out default port, odd IPv4 notation.
 * Stricter than desktop in one way: IPv6 literals are not accepted.
 */
internal class Endpoint private constructor(val url: String, val authority: String, val remote: Boolean) {
    /** Render's free service sleeps when unused. */
    val sleeps get() = remote && authority.endsWith(".onrender.com")

    companion object {
        /** [loopback] also allows http://127.0.0.1:port, for tests on one computer. */
        fun parse(input: String, loopback: Boolean = false): Endpoint {
            val remote = input.startsWith("https://")
            if (input.length > 2048 || !(remote || (loopback && input.startsWith("http://")))) bad()
            val url = input.removeSuffix("/")
            val authority = url.substringAfter("://")
            val host = authority.substringBefore(':')
            val port = if (':' in authority) authority.substringAfter(':') else null
            if (port != null) {
                val number = port.toIntOrNull()
                if (number == null || number !in 1..65535 || number.toString() != port || number == (if (remote) 443 else 80)) bad()
            }
            if (!remote && (host != "127.0.0.1" || port == null)) bad()
            if (!isHost(host)) bad()
            return Endpoint(url, authority, remote)
        }

        private fun isHost(host: String): Boolean {
            val labels = host.split('.')
            if (host.length > 253 || labels.any { it.isEmpty() || it.length > 63 }) return false
            if (!host.all { it in 'a'..'z' || it in '0'..'9' || it == '-' || it == '_' || it == '.' }) return false
            // URL parsers read a name ending in a number as IPv4, in several notations. Only the plain one passes.
            val last = labels.last()
            if (!last.all(Char::isDigit) && !Regex("0x[0-9a-f]*").matches(last)) return true
            return labels.size == 4 && labels.all { part -> part.toIntOrNull()?.let { it in 0..255 && it.toString() == part } == true }
        }
    }
}

internal data class Timeline(
    val revision: Long,
    val playId: Long,
    val queue: List<String>,
    val index: Int,
    val positionMs: Long,
    val paused: Boolean,
    val loading: Boolean,
) {
    fun validate(): Timeline {
        if (queue.isEmpty() || queue.size > MAX_QUEUE || index !in queue.indices || positionMs !in 0..MAX_POSITION_MS || revision <= 0 || playId <= 0) bad("Invalid Jam timeline")
        return this
    }

    fun encode() = buildJsonObject {
        put("revision", revision)
        put("play_id", playId)
        putJsonArray("queue") { queue.forEach(::add) }
        put("index", index)
        put("position_ms", positionMs)
        put("paused", paused)
        put("loading", loading)
    }.toString()
}

/** What a guest reads: the host's last word, and how old it is by the relay's clock. */
internal data class View(val timeline: Timeline?, val ageMs: Long, val members: Int) {
    fun validate(): View {
        if (members !in 0..MAX_MEMBERS || ageMs !in 0..MAX_AGE_MS) bad("Invalid Jam room state")
        timeline?.validate()
        return this
    }
}

/** Asks to skip one exact play, so a late request cannot skip the next song too. */
internal data class Skip(val playId: Long, val video: String) {
    fun matches(timeline: Timeline) = playId != 0L && playId == timeline.playId && timeline.queue.getOrNull(timeline.index) == video
    fun encode() = buildJsonObject { put("play_id", playId); put("video", video) }.toString()
}

internal data class SongRequest(val id: Long, val video: String)
internal class Created(val room: String, val host: Secret, val invite: Secret)
internal class Joined(val room: String, val member: Secret)
internal data class HostView(val members: List<Int>, val open: Boolean)

internal class Invite(val endpoint: String, val room: String, val invite: Secret) {
    fun toCode(loopback: Boolean = false): InviteCode {
        if (!isHex(room, 32) || endpoint.length > 512 || Endpoint.parse(endpoint, loopback).url != endpoint) bad("Invalid Jam invite")
        val json = buildJsonObject { put("endpoint", endpoint); put("room", room); put("invite", invite.expose()) }.toString()
        val code = INVITE_PREFIX + base64.encode(json.encodeToByteArray())
        if (code.length > MAX_INVITE) bad("Jam invite is too long")
        return InviteCode(code)
    }

    companion object {
        private val base64 = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT)

        fun fromCode(code: String, loopback: Boolean = false): Invite {
            if (code.length > MAX_INVITE) bad("Jam invite is too long")
            val text = code.trim()
            if (!text.startsWith(INVITE_PREFIX)) bad("Paste a Tide Jam invite code")
            return try {
                val fields = parseJson(base64.decode(text.removePrefix(INVITE_PREFIX)).decodeToString(throwOnInvalidSequence = true)).fields("endpoint", "room", "invite")
                Invite(fields.text("endpoint"), fields.text("room"), fields.secret("invite")).also { it.toCode(loopback) }
            } catch (_: Exception) {
                // The original error can quote the code.
                bad("Invalid Jam invite code")
            }
        }
    }
}

// Reading. Unknown fields, quoted numbers and missing fields are all refused, as the relay does.

internal fun parseJson(text: String): JsonElement = try { Json.parseToJsonElement(text) } catch (_: IllegalArgumentException) { bad() }

internal fun JsonElement.fields(vararg names: String): Map<String, JsonElement> {
    val fields = this as? JsonObject ?: bad()
    if (fields.keys.any { it !in names }) bad()
    return fields
}

private fun JsonElement.asText() = (this as? JsonPrimitive)?.takeIf { it.isString }?.content ?: bad()
private fun JsonElement.asVideo() = asText().also { if (!isVideoId(it)) bad() }
private fun JsonElement.asNumber(): Long {
    val text = (this as? JsonPrimitive)?.takeIf { !it.isString }?.content ?: bad()
    if (!text.all { it in '0'..'9' }) bad()
    return text.toLongOrNull() ?: bad()
}
private fun JsonElement.asList() = this as? JsonArray ?: bad()

internal fun Map<String, JsonElement>.text(name: String) = (this[name] ?: bad()).asText()
private fun Map<String, JsonElement>.number(name: String) = (this[name] ?: bad()).asNumber()
private fun Map<String, JsonElement>.small(name: String) = number(name).let { if (it > Int.MAX_VALUE) bad() else it.toInt() }
private fun Map<String, JsonElement>.flag(name: String) = when ((this[name] as? JsonPrimitive)?.takeIf { !it.isString }?.content) {
    "true" -> true
    "false" -> false
    else -> bad()
}
internal fun Map<String, JsonElement>.secret(name: String) = Secret.parse(text(name))
private fun Map<String, JsonElement>.room() = text("room").also { if (!isHex(it, 32)) bad() }

internal fun readTimeline(json: JsonElement): Timeline {
    val it = json.fields("revision", "play_id", "queue", "index", "position_ms", "paused", "loading")
    return Timeline(
        it.number("revision"), it.number("play_id"), (it["queue"] ?: bad()).asList().map { id -> id.asVideo() },
        it.small("index"), it.number("position_ms"), it.flag("paused"), it.flag("loading"),
    )
}

internal fun readView(text: String): View {
    val it = parseJson(text).fields("timeline", "age_ms", "members")
    return View(it["timeline"]?.takeIf { value -> value !is JsonNull }?.let(::readTimeline), it.number("age_ms"), it.small("members")).validate()
}

internal fun readCreated(text: String): Created {
    val it = parseJson(text).fields("room", "host", "invite")
    return Created(it.room(), it.secret("host"), it.secret("invite")).also { made -> if (made.host.matches(made.invite)) bad() }
}

internal fun readJoined(text: String, room: String) = Joined(room, parseJson(text).fields("member").secret("member"))

internal fun readCodeJoined(text: String): Joined {
    val it = parseJson(text).fields("room", "member")
    return Joined(it.room(), it.secret("member"))
}

internal fun readShortCode(text: String) = parseJson(text).fields("code").text("code").also { if (!isShortCode(it)) bad() }

internal fun readHostView(text: String): HostView {
    val it = parseJson(text).fields("members", "open")
    val members = (it["members"] ?: bad()).asList().map { id -> id.asNumber().also { n -> if (n !in 1..Int.MAX_VALUE) bad() }.toInt() }
    if (members.size > MAX_MEMBERS || members.toSet().size != members.size) bad("Invalid Jam participants")
    return HostView(members, it.flag("open"))
}

internal fun readSkip(text: String): Skip? {
    val json = parseJson(text)
    if (json is JsonNull) return null
    val it = json.fields("play_id", "video")
    return Skip(it.number("play_id"), (it["video"] ?: bad()).asVideo()).also { skip -> if (skip.playId == 0L) bad() }
}

internal fun readRequests(text: String): List<SongRequest> {
    val requests = parseJson(text).asList().map { entry ->
        val it = entry.fields("id", "video")
        SongRequest(it.number("id"), (it["video"] ?: bad()).asVideo())
    }
    // Rising ids are what stops one delivery from being added twice.
    if (requests.size > MAX_REQUESTS || requests.any { it.id == 0L } || requests.zipWithNext().any { (a, b) -> a.id >= b.id }) bad()
    return requests
}

internal fun readListener(text: String) = parseJson(text).fields("id").small("id").also { if (it == 0) bad() }

internal fun readInvite(text: String, host: Secret) = parseJson(text).fields("invite").secret("invite").also { if (it.matches(host)) bad() }
