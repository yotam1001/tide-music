package tide.jam

import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.prepareRequest
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.content.OutgoingContent
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal enum class Failure(val text: String) {
    Unavailable("Jam room or membership is unavailable"),
    Invalid("Jam protocol validation failed"),
    Transport("Jam relay did not respond safely"),
    Limited("Jam server capacity or request limit reached"),
}

internal class RelayError(val failure: Failure) : Exception(failure.text)

/** One relay's operations. Every call ends within three seconds and throws only [RelayError]. */
internal interface Relay {
    val endpoint: Endpoint
    suspend fun ready()
    /** [operator] is the key some private relays ask of hosts. Used for this call only. */
    suspend fun create(operator: Secret?): Created
    suspend fun roomCode(room: String, host: Secret): String
    suspend fun join(invite: Invite): Joined
    suspend fun joinCode(code: String): Joined
    suspend fun publish(room: String, host: Secret, timeline: Timeline)
    suspend fun poll(room: String, token: Secret): View
    suspend fun hostView(room: String, host: Secret): HostView
    suspend fun enqueue(room: String, member: Secret, video: String)
    suspend fun requestSkip(room: String, member: Secret, skip: Skip)
    suspend fun skipRequest(room: String, host: Secret): Skip?
    suspend fun requests(room: String, host: Secret): List<SongRequest>
    suspend fun acknowledge(room: String, host: Secret, id: Long)
    suspend fun listenerId(room: String, member: Secret): Int
    suspend fun setOpen(room: String, host: Secret, open: Boolean)
    suspend fun rotateInvite(room: String, host: Secret): Secret
    suspend fun remove(room: String, host: Secret, member: Int): Secret
    suspend fun close(room: String, host: Secret)
    suspend fun leave(room: String, member: Secret)
}

/** [client] must be plain: no cookies, logging or default headers. It never carries the Google account. */
internal class HttpRelay(client: HttpClient, override val endpoint: Endpoint) : Relay {
    private val http = client.config {
        followRedirects = false
        expectSuccess = false
    }

    private suspend fun send(method: HttpMethod, path: String, auth: Secret? = null, body: String? = null): String {
        val bytes = body?.encodeToByteArray()
        if (bytes != null && bytes.size > MAX_BODY) throw RelayError(Failure.Invalid)
        try {
            return withTimeout(3_000) {
                http.prepareRequest(endpoint.url + path) {
                    this.method = method
                    header("x-tide-jam-protocol", "1")
                    if (auth != null) header(HttpHeaders.Authorization, "Bearer ${auth.expose()}")
                    if (bytes != null) setBody(Once(bytes))
                }.execute { response ->
                    when (response.status.value) {
                        in 200..299 -> Unit
                        401, 403, 404 -> throw RelayError(Failure.Unavailable)
                        409, 429 -> throw RelayError(Failure.Limited)
                        // The relay understood and refused: asking again cannot help.
                        400, 405, 413, 415, 422 -> throw RelayError(Failure.Invalid)
                        else -> throw RelayError(Failure.Transport)
                    }
                    response.bodyAsChannel().readBounded()
                }
            }
        } catch (error: RelayError) {
            throw error
        } catch (_: TimeoutCancellationException) {
            throw RelayError(Failure.Transport)
        } catch (error: CancellationException) {
            currentCoroutineContext().ensureActive()
            throw RelayError(Failure.Transport)
        } catch (_: Exception) {
            // The original text can hold the address and room.
            throw RelayError(Failure.Transport)
        }
    }

    private suspend fun ByteReadChannel.readBounded(): String {
        val buffer = ByteArray(MAX_BODY + 1)
        var size = 0
        while (size < buffer.size) {
            val read = readAvailable(buffer, size, buffer.size - size)
            if (read < 0) break
            size += read
        }
        if (size > MAX_BODY) throw RelayError(Failure.Transport)
        return buffer.decodeToString(0, size)
    }

    private inline fun <T> read(text: String, reader: (String) -> T): T = try { reader(text) } catch (_: BadJam) { throw RelayError(Failure.Invalid) }

    private fun check(ok: Boolean) { if (!ok) throw RelayError(Failure.Invalid) }

    private fun at(room: String, suffix: String = ""): String {
        check(isHex(room, 32))
        return "/v1/rooms/$room$suffix"
    }

    override suspend fun ready() = check(send(HttpMethod.Get, "/healthz") == "tide-jam-ready-v1")

    override suspend fun create(operator: Secret?) = read(send(HttpMethod.Post, "/v1/rooms", operator, "{}"), ::readCreated)

    override suspend fun roomCode(room: String, host: Secret) = read(send(HttpMethod.Get, at(room, "/code"), host), ::readShortCode)

    override suspend fun join(invite: Invite): Joined {
        check(invite.endpoint == endpoint.url)
        return read(send(HttpMethod.Post, at(invite.room, "/join"), invite.invite, "{}")) { readJoined(it, invite.room) }
    }

    override suspend fun joinCode(code: String): Joined {
        check(isShortCode(code))
        return read(send(HttpMethod.Post, "/v1/join-code", body = buildJsonObject { put("code", code) }.toString()), ::readCodeJoined)
    }

    override suspend fun publish(room: String, host: Secret, timeline: Timeline) {
        read("") { timeline.validate() }
        send(HttpMethod.Put, at(room, "/state"), host, timeline.encode())
    }

    override suspend fun poll(room: String, token: Secret) = read(send(HttpMethod.Get, at(room, "/state"), token), ::readView)

    override suspend fun hostView(room: String, host: Secret) = read(send(HttpMethod.Get, at(room, "/members"), host), ::readHostView)

    override suspend fun enqueue(room: String, member: Secret, video: String) {
        check(isVideoId(video))
        send(HttpMethod.Post, at(room, "/requests"), member, buildJsonObject { put("video", video) }.toString())
    }

    override suspend fun requestSkip(room: String, member: Secret, skip: Skip) {
        check(skip.playId != 0L && isVideoId(skip.video))
        send(HttpMethod.Post, at(room, "/skip"), member, skip.encode())
    }

    override suspend fun skipRequest(room: String, host: Secret) = read(send(HttpMethod.Get, at(room, "/skip"), host), ::readSkip)

    override suspend fun requests(room: String, host: Secret) = read(send(HttpMethod.Get, at(room, "/requests"), host), ::readRequests)

    override suspend fun acknowledge(room: String, host: Secret, id: Long) {
        check(id > 0)
        send(HttpMethod.Delete, at(room, "/requests/$id"), host)
    }

    override suspend fun listenerId(room: String, member: Secret) = read(send(HttpMethod.Get, at(room, "/members/self"), member), ::readListener)

    override suspend fun setOpen(room: String, host: Secret, open: Boolean) {
        send(HttpMethod.Put, at(room, "/admission"), host, buildJsonObject { put("open", open) }.toString())
    }

    override suspend fun rotateInvite(room: String, host: Secret) = read(send(HttpMethod.Post, at(room, "/invite"), host, "{}")) { readInvite(it, host) }

    override suspend fun remove(room: String, host: Secret, member: Int): Secret {
        check(member > 0)
        return try {
            read(send(HttpMethod.Delete, at(room, "/members/$member"), host)) { readInvite(it, host) }
        } catch (error: RelayError) {
            // An earlier removal may have worked with its reply lost; the room still needs a fresh invite.
            if (error.failure == Failure.Unavailable) rotateInvite(room, host) else throw error
        }
    }

    override suspend fun close(room: String, host: Secret) { send(HttpMethod.Delete, at(room), host) }

    override suspend fun leave(room: String, member: Secret) { send(HttpMethod.Delete, at(room, "/members/self"), member) }

    /** A body that can be read once, so the HTTP library cannot quietly send a request a second time. */
    private class Once(private val bytes: ByteArray) : OutgoingContent.ReadChannelContent() {
        override val contentLength = bytes.size.toLong()
        override val contentType = ContentType.Application.Json
        override fun readFrom() = ByteReadChannel(bytes)
    }
}
