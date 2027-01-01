package tide.data

import kotlinx.coroutines.test.runTest
import okio.ByteString.Companion.encodeUtf8
import tide.model.Account
import kotlin.test.*

private const val COOKIES = "SID=one; $SIGNING_COOKIE=signing; PREF=a=b"

class AccountSessionTest {
    private val menu = FakeServer { json(ACCOUNT_MENU) }

    @Test fun signsRequestsWithTheSecureCookie() = runTest {
        val session = AccountSession(MemorySecrets(), menu.client)
        val account = session.adopt(COOKIES, "Phone/1")
        assertEquals("Example Person", account.name)
        assertEquals("@example", account.handle)
        assertEquals("https://yt3.ggpht.com/example=s544-c-k", account.avatarUrl)
        val headers = assertNotNull(session.authenticated("https://www.youtube.com"))
        val (time, hash) = headers.getValue("Authorization").removePrefix("SAPISIDHASH ").split("_")
        assertEquals("$time signing https://www.youtube.com".encodeUtf8().sha1().hex(), hash)
        assertEquals(COOKIES, headers["Cookie"])
        assertEquals("0", headers["X-Goog-AuthUser"])
        assertEquals("Phone/1", headers["User-Agent"])
        assertNull(headers["X-Goog-PageId"])
        assertEquals("visitorOne", session.visitorData())
        assertEquals("account/account_menu", menu.seen.single().endpoint)
    }

    @Test fun restoresTheSavedSession() = runTest {
        val secrets = MemorySecrets()
        AccountSession(secrets, menu.client).adopt(COOKIES, "Phone/1")
        val restored = AccountSession(secrets, menu.client)
        assertNull(restored.account.value)
        secrets.locked = true
        restored.load()
        assertNull(restored.account.value)
        secrets.locked = false
        restored.load()
        assertEquals("Example Person", restored.account.value?.name)
        assertFalse(restored.rejected.value)
        restored.signOut()
        assertNull(restored.authenticated(MUSIC_ORIGIN))
        assertTrue(secrets.values.isEmpty())
    }

    @Test fun aFailedSignInKeepsTheWorkingSession() = runTest {
        var reply = ACCOUNT_MENU
        var status = 200
        val server = FakeServer { json(reply, status) }
        val session = AccountSession(MemorySecrets(), server.client)
        session.adopt(COOKIES, "Phone/1")
        reply = ANONYMOUS_MENU
        assertFailsWith<MusicError.SignedOut> { session.adopt("$SIGNING_COOKIE=other", "Phone/1") }
        reply = "<html>"
        assertFailsWith<MusicError.Unexpected> { session.adopt("$SIGNING_COOKIE=other", "Phone/1") }
        status = 429
        assertFailsWith<MusicError.RateLimited> { session.adopt("$SIGNING_COOKIE=other", "Phone/1") }
        assertFailsWith<MusicError.Unexpected> { session.adopt("SID=only", "Phone/1") }
        assertTrue("signing" in session.authenticated(MUSIC_ORIGIN)!!.getValue("Cookie"))
        assertEquals("Example Person", session.account.value?.name)
    }

    @Test fun mergesRenewedCookiesAndKeepsThem() = runTest {
        val secrets = MemorySecrets()
        val session = AccountSession(secrets, menu.client)
        session.adopt(COOKIES, "Phone/1")
        val sent = session.authenticated(MUSIC_ORIGIN)!!
        session.renewed(listOf(
            "SIDCC=fresh; Expires=Wed, 21 Oct 2099 07:28:00 GMT; Domain=.youtube.com; Path=/, PREF=; Expires=Thu, 01-Jan-1970 00:00:10 GMT; Domain=.youtube.com; Path=/",
            "NID=elsewhere; Domain=.google.com",
        ), sent)
        val expected = "SID=one; $SIGNING_COOKIE=signing; SIDCC=fresh"
        assertEquals(expected, session.authenticated(MUSIC_ORIGIN)!!["Cookie"])
        assertEquals(expected, AccountSession(secrets, menu.client).authenticated(MUSIC_ORIGIN)!!["Cookie"])
    }

    @Test fun aLateReplyNeverTouchesTheNextAccount() = runTest {
        val session = AccountSession(MemorySecrets(), menu.client)
        session.adopt(COOKIES, "Phone/1")
        val old = session.authenticated("https://www.youtube.com")!!
        session.adopt("SID=two; $SIGNING_COOKIE=second", "Phone/1")
        session.renewed(listOf("SIDCC=old; Domain=.youtube.com; Path=/"), old)
        session.reportRejected(old)
        assertEquals("SID=two; $SIGNING_COOKIE=second", session.authenticated(MUSIC_ORIGIN)!!["Cookie"])
        assertFalse(session.rejected.value)
        // Another channel of the same Google account is another listener too.
        val first = session.authenticated(MUSIC_ORIGIN)!!
        session.switchTo(Account("Band", index = 0, pageId = "123"))
        session.reportRejected(first)
        assertFalse(session.rejected.value)
        // The origin and the time of signing don't matter.
        session.reportRejected(session.authenticated("https://www.youtube.com")!!)
        assertTrue(session.rejected.value)
        session.signOut()
        session.reportRejected(first)
        assertFalse(session.rejected.value)
    }

    @Test fun cookieRules() {
        val current = mapOf(SIGNING_COOKIE to "a", "SID" to "s")
        assertNull(mergeCookies(current, listOf("SID=s")))
        assertNull(mergeCookies(current, listOf("$SIGNING_COOKIE=; Max-Age=0")), "the signing cookie never goes away by itself")
        assertNull(mergeCookies(current, listOf("SID=x; Domain=.youtube.com", "SID=y; Domain=.youtube.com")), "two accounts in one reply")
        assertNull(mergeCookies(current, listOf("A=1; Path=/other")))
        assertEquals(1_445_412_480, cookieDate("Wed, 21 Oct 2015 07:28:00 GMT"))
        assertEquals(951_782_400, cookieDate("Tue, 29-Feb-2000 00:00:00 GMT"))
        assertNull(parseCookieHeader("SID=a; SID=b"))
        assertEquals(mapOf("PREF" to "a"), parseCookieHeader("PREF=a; PREF=b; bad name=1; =x"))
    }

    @Test fun listsAndSwitchesToABrandAccount() = runTest {
        val list = """{"contents":[{"accountSectionListRenderer":{"contents":[{"accountItemSectionRenderer":{"contents":[
            {"accountItem":{"accountName":{"simpleText":"Example Person"},"isSelected":true,"channelHandle":{"simpleText":"@example"},
              "serviceEndpoint":{"selectActiveIdentityEndpoint":{"supportedTokens":[{"accountSigninToken":{"signinUrl":"/signin?action_handle_signin=true&authuser=0&next=%2F"}}]}}}},
            {"accountItem":{"accountName":{"simpleText":"Example Band"},"accountByline":{"simpleText":"No subscribers"},
              "serviceEndpoint":{"selectActiveIdentityEndpoint":{"supportedTokens":[{"pageIdToken":{"pageId":"123456"}},{"accountSigninToken":{"signinUrl":"/signin?authuser=0&pageid=123456"}}]}}}},
            {"accountItem":{"accountName":{"simpleText":"Gone"},"isDisabled":true}},
            {"somethingNew":{}}]}}]}}]}"""
        val server = FakeServer { if (it.endpoint == "account/accounts_list") json(list) else json(ACCOUNT_MENU) }
        val session = AccountSession(MemorySecrets(), server.client)
        session.adopt(COOKIES, "Phone/1")
        val accounts = session.accounts()
        assertEquals(listOf("Example Person" to null, "Example Band" to "123456"), accounts.map { it.name to it.pageId })
        session.switchTo(accounts[1])
        assertEquals("123456", session.authenticated(MUSIC_ORIGIN)!!["X-Goog-PageId"])
        val check = server.seen.last()
        assertEquals("123456", check.header("X-Goog-PageId"))
        assertEquals("123456", check.body["context"]["user"]["onBehalfOfUser"].string)
        assertEquals("123456", session.account.value?.pageId)
        assertFailsWith<MusicError.Unavailable> { session.switchTo(Account("x", index = 0, pageId = "../")) }
    }

    @Test fun anonymousVisitorIsFetchedOnce() = runTest {
        val server = FakeServer { json("""{"responseContext":{"visitorData":"anon"}}""") }
        val session = AccountSession(MemorySecrets(), server.client)
        assertEquals("anon", session.visitorData())
        assertEquals("anon", session.visitorData())
        assertEquals("visitor_id", server.seen.single().endpoint)
        assertNull(server.seen.single().header("Authorization"))
    }
}
