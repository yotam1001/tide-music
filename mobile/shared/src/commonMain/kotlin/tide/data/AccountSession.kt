package tide.data

import io.ktor.client.HttpClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.*
import okio.ByteString.Companion.encodeUtf8
import tide.model.Account
import kotlin.time.Clock

/**
 * The listener's own YouTube Music session.
 *
 * Call [load] once at launch so [account] shows the saved session; every other call loads it if needed.
 * Cookies live in memory and in [secrets] only.
 */
class AccountSession(private val secrets: SecretStore, client: HttpClient) : SessionStore, SessionHeaders {
    @Serializable
    private data class Saved(
        val cookies: Map<String, String>,
        val userAgent: String,
        val authUser: Int = 0,
        val pageId: String? = null,
        val visitorData: String? = null,
        val account: Account,
    ) {
        // A data class would otherwise print the cookies.
        override fun toString() = "Saved session"
    }

    private val tube = InnerTube(client)
    private val lock = Mutex()
    private val visitorLock = Mutex()
    private var loaded = false
    private var saved: Saved? = null
    private var anonymousVisitor: String? = null

    private val accountState = MutableStateFlow<Account?>(null)
    private val rejectedState = MutableStateFlow(false)
    override val account: StateFlow<Account?> = accountState.asStateFlow()
    override val rejected: StateFlow<Boolean> = rejectedState.asStateFlow()

    /** Reads the saved session. Protected storage that is still locked is tried again on the next call. */
    suspend fun load() { lock.withLock { current() } }

    private suspend fun current(): Saved? {
        if (loaded) return saved
        val bytes = try {
            secrets.read(KEY)
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            return null
        }
        saved = bytes?.let {
            try {
                LenientJson.decodeFromString<Saved>(it.decodeToString()).takeIf { s -> SIGNING_COOKIE in s.cookies }
            } catch (_: SerializationException) { null } catch (_: IllegalArgumentException) { null }
        }
        loaded = true
        accountState.value = saved?.account
        return saved
    }

    private suspend fun keep(session: Saved) {
        try {
            secrets.write(KEY, LenientJson.encodeToString(session).encodeToByteArray())
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            throw MusicError.Unexpected("This phone couldn't save the sign-in")
        }
        loaded = true
        saved = session
    }

    private fun headers(session: Saved, origin: String): Map<String, String> {
        val now = Clock.System.now().epochSeconds
        val hash = "$now ${session.cookies.getValue(SIGNING_COOKIE)} $origin".encodeUtf8().sha1().hex()
        return buildMap {
            put("Cookie", cookieHeader(session.cookies))
            put("Authorization", "SAPISIDHASH ${now}_$hash")
            put("X-Goog-AuthUser", session.authUser.toString())
            session.pageId?.let { put("X-Goog-PageId", it) }
            put("Origin", origin)
            put("X-Origin", origin)
            put("User-Agent", session.userAgent)
        }
    }

    override suspend fun authenticated(origin: String): Map<String, String>? =
        lock.withLock { current()?.let { headers(it, origin) } }

    /** The account's visitor id, or an anonymous one kept until the app closes. */
    override suspend fun visitorData(): String? {
        lock.withLock { current()?.let { return it.visitorData } }
        return visitorLock.withLock {
            anonymousVisitor ?: try {
                tube.post("visitor_id", JsonObject(emptyMap()), auth = null, visitorData = null).visitorData
            } catch (_: MusicError) { null }.also { anonymousVisitor = it }
        }
    }

    /** Call with [lock] held, so that the session can't change between this answer and its use. */
    private suspend fun currentIfSentWith(sentWith: Map<String, String>): Saved? =
        current()?.takeIf { sessionIdentity(headers(it, MUSIC_ORIGIN)) == sessionIdentity(sentWith) }

    override suspend fun renewed(setCookieHeaders: List<String>, sentWith: Map<String, String>) {
        if (setCookieHeaders.isEmpty()) return
        lock.withLock {
            val session = currentIfSentWith(sentWith) ?: return
            val cookies = mergeCookies(session.cookies, setCookieHeaders) ?: return
            val next = session.copy(cookies = cookies)
            try { keep(next) } catch (_: MusicError) { saved = next }
        }
    }

    override suspend fun reportRejected(sentWith: Map<String, String>) {
        lock.withLock { if (currentIfSentWith(sentWith) != null) rejectedState.value = true }
    }

    /** Checks the candidate with YouTube Music before replacing anything; a failure leaves the current session as it was. */
    private suspend fun verified(candidate: Saved, fallback: Account?): Saved {
        val reply = tube.post("account/account_menu", JsonObject(emptyMap()), headers(candidate, MUSIC_ORIGIN), candidate.visitorData)
        val identity = accountIdentity(reply)
        if (identity == null) throw when {
            rejectsAccount(reply) -> MusicError.SignedOut()
            reply.busy -> MusicError.RateLimited(reply.retryAfter)
            else -> MusicError.Unexpected("YouTube Music couldn't confirm this account")
        }
        return candidate.copy(
            cookies = mergeCookies(candidate.cookies, reply.setCookies) ?: candidate.cookies,
            visitorData = reply.visitorData ?: candidate.visitorData,
            account = identity.copy(
                index = candidate.authUser, pageId = candidate.pageId,
                handle = identity.handle.ifEmpty { fallback?.handle.orEmpty() },
                avatarUrl = identity.avatarUrl ?: fallback?.avatarUrl,
            ),
        )
    }

    override suspend fun adopt(cookieHeader: String, userAgent: String): Account {
        val cookies = parseCookieHeader(cookieHeader)
        if (cookies == null || SIGNING_COOKIE !in cookies) throw MusicError.Unexpected("The sign-in didn't finish")
        val agent = userAgent.takeIf { it.length in 1..1024 && it.all { c -> c.code in 32..126 } } ?: SIGNED_OUT_USER_AGENT
        val session = verified(Saved(cookies, agent, account = Account("")), null)
        return replace(session)
    }

    private suspend fun replace(session: Saved): Account = lock.withLock {
        keep(session)
        rejectedState.value = false
        accountState.value = session.account
        session.account
    }

    override suspend fun accounts(): List<Account> {
        val session = lock.withLock { current() } ?: throw MusicError.NeedsSignIn()
        val body = buildJsonObject {
            put("requestType", "ACCOUNTS_LIST_REQUEST_TYPE_CHANNEL_SWITCHER")
            put("callCircumstance", "SWITCHING_USERS_FULL")
        }
        // Asked as the Google account itself: a brand account can't list its siblings.
        val reply = tube.post("account/accounts_list", body, headers(session.copy(pageId = null), MUSIC_ORIGIN), session.visitorData)
        if (reply.busy) throw MusicError.RateLimited(reply.retryAfter)
        renewed(reply.setCookies, headers(session, MUSIC_ORIGIN))
        return parseAccounts(reply.json, session.authUser).ifEmpty { listOf(session.account) }
    }

    override suspend fun switchTo(account: Account) {
        val session = lock.withLock { current() } ?: throw MusicError.NeedsSignIn()
        if (account.index !in 0..9 || account.pageId?.let(PAGE_ID::matches) == false) {
            throw MusicError.Unavailable("This account isn't available")
        }
        // The visitor id belongs to the account it was issued for.
        replace(verified(session.copy(authUser = account.index, pageId = account.pageId, visitorData = null), account))
    }

    override suspend fun signOut() {
        lock.withLock {
            loaded = true
            saved = null
            accountState.value = null
            rejectedState.value = false
            try {
                secrets.write(KEY, null)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                throw MusicError.Unexpected("This phone couldn't remove the saved sign-in")
            }
        }
    }

    private companion object { const val KEY = "youtube-session" }
}

/** Which account and channel a request's headers speak for. Holds a cookie, so it must never be shown or kept. */
internal fun sessionIdentity(headers: Map<String, String>): String {
    val cookies = parseCookieHeader(headers.header("Cookie").orEmpty()).orEmpty()
    return listOf(cookies[SIGNING_COOKIE], headers.header("X-Goog-AuthUser"), headers.header("X-Goog-PageId")).joinToString("/")
}

private val PAGE_ID = Regex("[0-9]{1,128}")

/** Only an explicit denial counts. An outage or an unfamiliar reply must not end a working session. */
internal fun rejectsAccount(reply: Reply): Boolean =
    reply.status == 401 || reply.status == 403 || (reply.status == 200 && reply.loggedIn == false)

/** The signed-in account named by an account_menu reply. */
internal fun accountIdentity(reply: Reply): Account? {
    if (reply.status != 200) return null
    val header = reply.json["actions"].first("activeAccountHeaderRenderer") ?: return null
    return Account(
        name = header["accountName"].text ?: return null,
        handle = header["channelHandle"].text.orEmpty(),
        avatarUrl = bestArtwork(header["accountPhoto"]["thumbnails"]),
    )
}

private val AUTH_USER = Regex("[?&]authuser=(\\d)(?:&|$)")
private val SIGN_IN_PAGE = Regex("[?&]pageid=(\\d{1,128})(?:&|$)")

/** Every usable channel in an accounts_list reply, wherever the current layout puts it. */
internal fun parseAccounts(json: JsonElement?, authUser: Int): List<Account> =
    (json.all("accountItem") + json.all("accountItemRenderer")).mapNotNull { item ->
        if (item["isDisabled"].flag == true) return@mapNotNull null
        val name = item["accountName"].text ?: return@mapNotNull null
        val endpoint = item["serviceEndpoint"]
        val signIn = endpoint.first("signinUrl").string.orEmpty()
        Account(
            name = name,
            handle = (item["channelHandle"].text ?: item["accountByline"].text).orEmpty().takeIf { it.startsWith("@") }.orEmpty(),
            avatarUrl = bestArtwork(item["accountPhoto"]["thumbnails"]),
            index = AUTH_USER.find(signIn)?.groupValues?.get(1)?.toInt() ?: authUser,
            pageId = (endpoint.first("pageIdToken")["pageId"].string ?: SIGN_IN_PAGE.find(signIn)?.groupValues?.get(1))
                ?.takeIf(PAGE_ID::matches),
        )
    }.distinctBy { it.index to it.pageId }.toList()
