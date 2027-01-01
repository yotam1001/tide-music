package tide.stream

/**
 * A cookie header pasted by the listener, cleaned up; null when it doesn't hold a signed-in session.
 * Accepts the bare value or a whole `Cookie:` line.
 */
fun signedInCookies(pasted: String): String? {
    val text = pasted.trim().let { if (it.startsWith("cookie:", ignoreCase = true)) it.substring(7) else it }
    if (text.any { it.code < 32 && it !in "\r\n\t" } || text.any { it.code > 126 }) return null
    val cookies = text.split(';', '\n').map(String::trim).filter { it.indexOf('=') > 0 }
    val signedIn = cookies.any { cookie ->
        SESSION_COOKIES.any { cookie.startsWith("$it=") && cookie.length > it.length + 1 }
    }
    return cookies.joinToString("; ").takeIf { signedIn && '\r' !in it && '\t' !in it }
}

/** True once Google finished signing in and handed the session to YouTube. */
fun hasSession(cookieHeader: String?): Boolean =
    cookieHeader.orEmpty().split(';').any { it.trim().startsWith("__Secure-3PAPISID=") }

/** Hosts whose links YouTube's own phone apps claim. */
fun opensYouTubeApp(host: String?): Boolean = host?.lowercase() in setOf("music.youtube.com", "www.youtube.com", "m.youtube.com", "youtube.com", "youtu.be")

/** Google shows such a page when it won't accept a password in an app's window. */
fun isRefusedByGoogle(url: String): Boolean =
    url.startsWith("https://accounts.google.") && ("/rejected" in url.substringBefore('?') || "disallowed_useragent" in url)

const val SIGN_IN_URL = "https://accounts.google.com/ServiceLogin?continue=https%3A%2F%2Fmusic.youtube.com%2F"
const val SIGN_IN_REFUSED_TEXT =
    "Google didn't allow signing in from this window. You can try again, or paste the cookie header from a browser where you're signed in to YouTube Music."
const val SIGN_IN_PASTE_TEXT =
    "For advanced users. On a computer, open music.youtube.com while signed in, open the developer tools, and copy the Cookie request header. It gives full access to your YouTube account, so don't share it. Tide keeps it encrypted on this phone."

private val SESSION_COOKIES = listOf("__Secure-3PAPISID", "SAPISID")
