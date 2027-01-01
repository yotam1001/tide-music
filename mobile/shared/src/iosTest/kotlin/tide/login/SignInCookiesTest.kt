package tide.login

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import platform.CoreFoundation.CFRunLoopRunInMode
import platform.CoreFoundation.kCFRunLoopDefaultMode
import platform.Foundation.NSDate
import platform.Foundation.NSHTTPCookie
import platform.Foundation.NSHTTPCookieDomain
import platform.Foundation.NSHTTPCookieExpires
import platform.Foundation.NSHTTPCookieName
import platform.Foundation.NSHTTPCookiePath
import platform.Foundation.NSHTTPCookieSecure
import platform.Foundation.NSHTTPCookieValue
import platform.Foundation.dateByAddingTimeInterval
import platform.WebKit.WKWebsiteDataStore
import tide.stream.hasSession
import tide.stream.signedInCookies
import kotlin.coroutines.resume
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** The web view's own store, with made-up cookies shaped like those Google sets. */
@OptIn(ExperimentalForeignApi::class)
class SignInCookiesTest {
    private fun cookie(name: String, domain: String, path: String = "/") = NSHTTPCookie.cookieWithProperties(
        mapOf<Any?, Any?>(
            NSHTTPCookieName to name, NSHTTPCookieValue to "made/up-$name", NSHTTPCookieDomain to domain, NSHTTPCookiePath to path,
            NSHTTPCookieSecure to "TRUE", NSHTTPCookieExpires to NSDate().dateByAddingTimeInterval(3600.0),
        ),
    )!!

    @Test fun only_what_youtube_music_would_get_is_taken() {
        val store = WKWebsiteDataStore.nonPersistentDataStore().httpCookieStore
        var header: String? = null
        val scope = MainScope()
        scope.launch {
            listOf(
                cookie("__Secure-3PAPISID", ".youtube.com"), cookie("SAPISID", ".youtube.com"), cookie("LOGIN_INFO", ".youtube.com"),
                cookie("own", "music.youtube.com"), cookie("google", ".google.com"), cookie("accounts", "accounts.youtube.com"),
                cookie("deep", ".youtube.com", "/deep"),
            ).forEach { made -> suspendCancellableCoroutine { done -> store.setCookie(made) { done.resume(Unit) } } }
            header = musicCookies(store)
        }
        repeat(200) { if (header == null) CFRunLoopRunInMode(kCFRunLoopDefaultMode, 0.05, false) }
        scope.cancel()
        val found = assertNotNull(header, "WebKit didn't answer")
        assertEquals(setOf("__Secure-3PAPISID", "SAPISID", "LOGIN_INFO", "own"), found.split("; ").map { it.substringBefore('=') }.toSet())
        assertTrue(hasSession(found) && signedInCookies(found) == found)
    }
}
