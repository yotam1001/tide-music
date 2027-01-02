package tide.stream

import io.ktor.client.HttpClient
import io.ktor.client.plugins.expectSuccess
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.content.TextContent
import io.ktor.http.decodeURLQueryComponent
import io.ktor.http.encodeURLParameter
import io.ktor.http.parseQueryString
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.IOException
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import okio.ByteString.Companion.encodeUtf8
import tide.data.MusicError
import tide.data.SessionHeaders
import tide.player.AudioQuality
import tide.player.JsEngine
import tide.player.StreamInfo
import tide.player.StreamResolver

/**
 * Finds playable addresses the way desktop Tide does: as the signed-in listener first, and with
 * YouTube's cookie-less client when signed out or when nothing else worked. It never forges tokens;
 * a bot check while signed out asks the listener to sign in.
 *
 * Requests to YouTube run one at a time. Addresses stay in memory and are tied to the account.
 */
class TideStreamResolver(
    private val client: HttpClient,
    private val session: SessionHeaders,
    js: JsEngine,
    cache: PlayerScriptCache,
    /** Told which server a song will come from while its address is still being worked out, so a connection can be ready. */
    private val approach: (origin: String) -> Unit = {},
    private val timing: (what: String, ms: Long) -> Unit = { _, _ -> },
    private val clock: () -> Long,
) : StreamResolver {
    private val solver = ChallengeSolver(js)
    private val scripts = PlayerScripts(::downloadText, solver, cache, clock)
    private val requests = Mutex()
    private val perVideo = Array(16) { Mutex() }
    private val resolved = MutableStateFlow<Map<Key, Entry>>(emptyMap())
    private val tiers = MutableStateFlow<Map<String, Tier>>(emptyMap())

    private data class Key(val videoId: String, val quality: AudioQuality, val containers: Set<String>, val account: String?)
    private class Entry(val info: StreamInfo, val client: StreamClient, val resolvedAt: Long)
    private class Tier(val premium: Boolean, val seenAt: Long)

    override suspend fun resolve(
        videoId: String,
        quality: AudioQuality,
        containers: Set<String>,
        fresh: Boolean,
    ): StreamInfo {
        val before = resolved.value
        return perVideo[videoId.hashCode().and(Int.MAX_VALUE) % perVideo.size].withLock {
            val account = session.authenticated(MUSIC_ORIGIN)?.let(::accountKey)
            val key = Key(videoId, quality, containers, account)
            val known = resolved.value[key]
            // A caller that waited for the same song takes that result, even when it asked for a fresh one.
            val current = known != null && (!fresh || known !== before[key])
            if (current && known.info.expiresAtEpochMs - clock() > EXPIRY_MARGIN_MS) return known.info

            resolved.update { it - key }
            var refused: StreamClient? = null
            if (fresh && known != null) {
                // Refused straight away: that client's addresses don't work here. Later on, the address just
                // expired or the phone changed networks, and the same client is still the best one.
                if (clock() - known.resolvedAt < REFUSED_WITHIN_MS) refused = known.client
                if (known.client.script != null) scripts.refresh()
            }
            val entry = find(key, refused)
            resolved.update { all ->
                (if (all.size >= MAX_CACHED) all.entries.sortedBy { it.value.resolvedAt }.drop(all.size - MAX_CACHED + 1)
                    .associate { it.toPair() } else all) + (key to entry)
            }
            entry.info
        }
    }

    /** Downloads and prepares the player script, so that the first song doesn't wait. No-op when signed out. */
    suspend fun warmUp() {
        val account = session.authenticated(MUSIC_ORIGIN)?.let(::accountKey) ?: return
        try {
            solver.warmUp(scripts.get(clientsFor(account, null).first().script ?: return).preprocessed)
        } catch (_: MusicError) {
        } catch (_: SolverException) {
        }
    }

    private fun clientsFor(account: String?, refused: StreamClient?): List<StreamClient> {
        if (account == null) return listOf(StreamClient.Vision)
        val tier = tiers.value[account]
        val skipMusic = tier != null && !tier.premium && clock() - tier.seenAt < TIER_TTL_MS
        val order = if (skipMusic) listOf(StreamClient.Tv, StreamClient.Vision) else StreamClient.entries
        return if (refused == null) order else order - refused + refused
    }

    private suspend fun find(key: Key, refused: StreamClient?): Entry {
        val failures = mutableListOf<MusicError>()
        // Addresses that only a Premium listener can fetch, kept until nothing else worked.
        var unproven: Entry? = null
        for (streamClient in clientsFor(key.account, refused)) {
            try {
                val (response, entry) = request(streamClient, key)
                if (streamClient == StreamClient.Music && !isPremium(key.account!!, response)) {
                    unproven = entry
                    continue
                }
                return entry
            } catch (error: MusicError) {
                when (error) {
                    is MusicError.Offline, is MusicError.SignedOut -> throw error
                    // The cookie-less client is the first to be doubted. What YouTube said to the account about
                    // this song counts for more.
                    is MusicError.RateLimited -> if (streamClient.usesSession) throw error else failures += error
                    else -> failures += error
                }
            }
        }
        unproven?.let { return it }
        throw failures.firstOrNull { it is MusicError.NeedsSignIn || it is MusicError.Unavailable }
            ?: failures.firstOrNull { it is MusicError.RateLimited || it is MusicError.ServerTrouble }
            ?: failures.firstOrNull() ?: MusicError.Unavailable("This song can't be played")
    }

    /** yt-dlp skips `web_music` formats for listeners without Premium, because YouTube refuses them. */
    private fun isPremium(account: String, response: PlayerResponse): Boolean {
        if (response.hasPremiumAudio) tiers.update { it + (account to Tier(true, clock())) }
        // Uploads and videos may lack the Premium formats for everyone; album tracks don't.
        else if (tiers.value[account]?.premium != true && response.videoDetails?.musicVideoType == "MUSIC_VIDEO_TYPE_ATV") {
            tiers.update { it + (account to Tier(false, clock())) }
        }
        return tiers.value[account]?.premium == true
    }

    private suspend fun request(streamClient: StreamClient, key: Key): Pair<PlayerResponse, Entry> {
        var retried = false
        while (true) {
            val script = try {
                streamClient.script?.let { scripts.get(it) }
            } catch (_: SolverException) {
                throw MusicError.Unexpected("YouTube's player changed. Tide may need an update")
            }
            val (response, userAgent, auth) = timed("answer") { player(streamClient, key, script?.signatureTimestamp) }
            check(streamClient, key, response, auth)
            val format = chooseFormat(response.streamingData?.adaptiveFormats.orEmpty(), key.quality, key.containers)
                ?: throw MusicError.Unavailable("This song has no audio this phone can play")
            val url = try {
                playableUrl(format, script)
            } catch (_: SolverException) {
                script?.let { scripts.discard(it, forGood = retried) }
                if (retried) throw MusicError.Unexpected("YouTube's player changed. Tide may need an update")
                retried = true
                scripts.refresh()
                continue
            }
            val info = StreamInfo(
                url = url,
                // Cookies belong to youtube.com; the media server needs only the client's user agent.
                headers = mapOf(HttpHeaders.UserAgent to userAgent),
                mimeType = format.mimeType,
                bitrate = format.averageBitrate ?: format.bitrate,
                contentLength = format.contentLength?.toLongOrNull(),
                loudnessGainDb = loudnessGain(format, response.playerConfig?.audioConfig),
                expiresAtEpochMs = queryValue(url, "expire")?.toLongOrNull()?.times(1000)
                    ?: (clock() + (response.streamingData?.expiresInSeconds?.toLongOrNull() ?: DEFAULT_LIFETIME_S) * 1000),
                durationMs = format.approxDurationMs?.toLongOrNull(),
            )
            return response to Entry(info, streamClient, clock())
        }
    }

    private suspend fun <T> timed(what: String, work: suspend () -> T): T { val from = clock(); return work().also { timing(what, clock() - from) } }

    private suspend fun playableUrl(format: Format, script: PlayerScript?): String {
        val cipher = if (format.url == null) parseQueryString(format.signatureCipher.orEmpty()) else null
        val address = format.url ?: cipher?.get("url") ?: throw MusicError.Unexpected("YouTube sent no address")
        if (!address.startsWith("https://")) throw MusicError.Unexpected("YouTube sent an unusable address")
        // The cookie-less client hands out finished addresses.
        if (script == null) return address
        approach("https://" + address.removePrefix("https://").substringBefore('/'))
        val n = queryValue(address, "n")
        val signature = cipher?.let { it["s"] ?: throw MusicError.Unexpected("YouTube sent no address") }
        val solution = timed("solve") { solver.solve(script.preprocessed, n, signature) }
        var url = address
        solution.n?.let { solved -> url = url.replace(Regex("([?&]n=)[^&]*")) { it.groupValues[1] + solved.encodeURLParameter() } }
        solution.signature?.let { url += "&${cipher?.get("sp") ?: "signature"}=${it.encodeURLParameter()}" }
        return url
    }

    private suspend fun check(streamClient: StreamClient, key: Key, response: PlayerResponse, auth: Map<String, String>) {
        val status = response.playabilityStatus?.status
        val reason = response.playabilityStatus?.reason.orEmpty().lowercase()
        if (status == "LOGIN_REQUIRED") {
            if (key.account == null) throw MusicError.NeedsSignIn()
            if (streamClient == StreamClient.Music && response.responseContext?.mainAppWebResponseContext?.loggedOut == true) {
                session.reportRejected(auth)
                throw MusicError.SignedOut()
            }
            throw when {
                // About this connection, not about the song: the next one would be refused too.
                "bot" in reason -> MusicError.RateLimited(null)
                "age" in reason -> MusicError.Unavailable("YouTube needs to confirm your age for this song")
                "private" in reason -> MusicError.Unavailable("This song is private")
                else -> MusicError.Unavailable("This song isn't available to your account")
            }
        }
        if (status != "OK") throw MusicError.Unavailable(
            when {
                "premium" in reason || "member" in reason -> "This song needs a YouTube membership"
                "country" in reason || "region" in reason -> "This song isn't available in your country"
                "private" in reason -> "This song is private"
                "removed" in reason || "terminated" in reason -> "This song was removed from YouTube"
                else -> "This song isn't available"
            },
        )
        // YouTube sometimes answers with another video.
        if (response.videoDetails?.videoId.let { it != null && it != key.videoId }) {
            throw MusicError.Unexpected("YouTube answered with another song")
        }
    }

    /** The response, and the user agent and session headers it was asked with. */
    private suspend fun player(
        streamClient: StreamClient,
        key: Key,
        signatureTimestamp: Int?,
    ): Triple<PlayerResponse, String, Map<String, String>> {
        val visitor = session.visitorData()
        val auth = if (streamClient.usesSession) session.authenticated(streamClient.origin) ?: throw MusicError.SignedOut() else emptyMap()
        val userAgent = streamClient.userAgent
            ?: auth.entries.firstOrNull { it.key.equals(HttpHeaders.UserAgent, true) }?.value ?: DESKTOP_USER_AGENT
        val (status, headers, text) = send("${streamClient.origin}/youtubei/v1/player?prettyPrint=false", API_TIMEOUT_MS) {
            method = HttpMethod.Post
            with(headers) {
                auth.forEach { (name, value) -> set(name, value) }
                set("X-YouTube-Client-Name", streamClient.clientId.toString())
                set("X-YouTube-Client-Version", streamClient.version)
                set(HttpHeaders.Origin, streamClient.origin)
                set(HttpHeaders.UserAgent, userAgent)
                visitor?.let { set("X-Goog-Visitor-Id", it) }
                remove(HttpHeaders.ContentType)
            }
            setBody(TextContent(streamClient.body(key.videoId, visitor, signatureTimestamp).toString(), ContentType.Application.Json))
        }
        if (streamClient.usesSession) headers.getAll(HttpHeaders.SetCookie)?.let { session.renewed(it, auth) }
        if (status == 401 && streamClient.usesSession) {
            session.reportRejected(auth)
            throw MusicError.SignedOut()
        }
        checkStatus(status, headers)
        return try {
            Triple(JSON.decodeFromString<PlayerResponse>(text), userAgent, auth)
        } catch (_: SerializationException) {
            throw MusicError.Unexpected("YouTube's answer couldn't be read")
        }
    }

    private suspend fun downloadText(url: String): String {
        val (status, headers, text) = send(url, SCRIPT_TIMEOUT_MS) { headers[HttpHeaders.UserAgent] = DESKTOP_USER_AGENT }
        checkStatus(status, headers)
        return text
    }

    private fun checkStatus(status: Int, headers: Headers) {
        if (status == 429) throw MusicError.RateLimited(headers[HttpHeaders.RetryAfter]?.trim()?.toIntOrNull()?.coerceIn(1, 86_400))
        if (status >= 500) throw MusicError.ServerTrouble()
        if (status !in 200..299) throw MusicError.Unexpected("YouTube answered with error $status")
    }

    private suspend fun send(
        url: String,
        timeoutMs: Long,
        configure: HttpRequestBuilder.() -> Unit,
    ): Triple<Int, Headers, String> = requests.withLock {
        try {
            withTimeoutOrNull(timeoutMs) {
                val response = client.request(url) {
                    expectSuccess = false
                    configure()
                }
                // Google's "unusual traffic" page is a refusal, whether it was followed or not.
                val sorry = "/sorry/" in response.call.request.url.encodedPath ||
                    response.status.value in 300..399 && response.headers[HttpHeaders.Location]?.contains("/sorry/") == true
                Triple(if (sorry) 429 else response.status.value, response.headers, response.bodyAsText())
            }
        } catch (error: CancellationException) {
            throw error
        } catch (_: IOException) {
            null
        } catch (_: Exception) {
            // The original message can hold the address.
            throw MusicError.Unexpected("The request to YouTube failed")
        } ?: throw MusicError.Offline()
    }

    /** Tells accounts apart without keeping a cookie as a key. */
    private fun accountKey(headers: Map<String, String>): String {
        fun header(name: String) = headers.entries.firstOrNull { it.key.equals(name, true) }?.value.orEmpty()
        val sid = header("Cookie").split(';').map(String::trim)
            .firstOrNull { it.startsWith("__Secure-3PAPISID=") || it.startsWith("SAPISID=") }.orEmpty()
        return "${header("X-Goog-AuthUser")}|${header("X-Goog-PageId")}|$sid".encodeUtf8().sha256().hex()
    }

    private companion object {
        val JSON = Json { ignoreUnknownKeys = true; coerceInputValues = true }
        /** Long enough to start any normal song; the player asks again on a refusal. */
        const val EXPIRY_MARGIN_MS = 15 * 60 * 1000L
        const val DEFAULT_LIFETIME_S = 5 * 60 * 60L
        const val REFUSED_WITHIN_MS = 60 * 1000L
        const val TIER_TTL_MS = 60 * 60 * 1000L
        const val API_TIMEOUT_MS = 20_000L
        const val SCRIPT_TIMEOUT_MS = 60_000L
        const val MAX_CACHED = 64

        fun queryValue(url: String, name: String): String? =
            Regex("[?&]$name=([^&]*)").find(url)?.groupValues?.get(1)?.decodeURLQueryComponent()?.takeIf(String::isNotEmpty)
    }
}
