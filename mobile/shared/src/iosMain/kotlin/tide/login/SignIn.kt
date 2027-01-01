package tide.login

import kotlin.coroutines.resume
import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.ObjCAction
import kotlinx.cinterop.ObjCSignatureOverride
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import platform.Foundation.NSError
import platform.Foundation.NSHTTPCookie
import platform.Foundation.NSSelectorFromString
import platform.Foundation.NSURL
import platform.Foundation.NSURLErrorCancelled
import platform.Foundation.NSURLErrorDomain
import platform.Foundation.HTTPMethod
import platform.Foundation.NSURLRequest
import platform.UIKit.NSLineBreakByTruncatingHead
import platform.UIKit.UIAlertAction
import platform.UIKit.UIAlertActionStyleCancel
import platform.UIKit.UIAlertActionStyleDefault
import platform.UIKit.UIAlertController
import platform.UIKit.UIAlertControllerStyleAlert
import platform.UIKit.UIBarButtonItem
import platform.UIKit.UIBarButtonItemStyle
import platform.UIKit.UIBarButtonSystemItem
import platform.UIKit.UIColor
import platform.UIKit.UILabel
import platform.UIKit.UINavigationBarAppearance
import platform.UIKit.UINavigationController
import platform.UIKit.UITextField
import platform.UIKit.UIUserInterfaceStyle
import platform.UIKit.UIViewAutoresizingFlexibleHeight
import platform.UIKit.UIViewAutoresizingFlexibleWidth
import platform.UIKit.UIViewController
import platform.UIKit.modalInPresentation
import platform.UIKit.navigationItem
import platform.WebKit.WKHTTPCookieStore
import platform.WebKit.WKNavigation
import platform.WebKit.WKNavigationAction
import platform.WebKit.WKNavigationActionPolicy
import platform.WebKit.WKNavigationDelegateProtocol
import platform.WebKit.WKWebView
import platform.WebKit.WKWebViewConfiguration
import platform.WebKit.WKWebsiteDataStore
import platform.darwin.NSObject
import tide.data.MusicError
import tide.data.SessionStore
import tide.stream.DESKTOP_USER_AGENT
import tide.stream.SIGN_IN_PASTE_TEXT
import tide.stream.SIGN_IN_REFUSED_TEXT
import tide.stream.SIGN_IN_URL
import tide.stream.hasSession
import tide.stream.isRefusedByGoogle
import tide.stream.opensYouTubeApp
import tide.stream.signedInCookies

private const val MUSIC_HOST = "music.youtube.com"

/** Opens Google's own sign-in page over [presenter]. True once [session] adopted the account; false when cancelled. */
suspend fun signIn(presenter: UIViewController, session: SessionStore): Boolean = withContext(Dispatchers.Main) {
    val login = LoginController(session)
    val window = UINavigationController(rootViewController = login)
    // Swiping down would close it without telling anyone.
    window.modalInPresentation = true
    // Always the same bar: a clear one takes the page's colour, and the address would vanish into it.
    window.navigationBar.apply {
        overrideUserInterfaceStyle = UIUserInterfaceStyle.UIUserInterfaceStyleDark
        val solid = UINavigationBarAppearance().apply { configureWithOpaqueBackground(); backgroundColor = UIColor.blackColor }
        standardAppearance = solid
        scrollEdgeAppearance = solid
    }
    presenter.presentViewController(window, animated = true, completion = null)
    try {
        login.done.await()
    } finally {
        login.close()
        presenter.dismissViewControllerAnimated(true, completion = null)
    }
}

/**
 * Google's page in a web view, unchanged: nothing is injected and no field is read. Its data store lives in
 * memory, so nothing of the session stays behind once [SessionStore] has the cookies.
 */
@OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
private class LoginController(private val session: SessionStore) : UIViewController(nibName = null, bundle = null) {
    val done = CompletableDeferred<Boolean>()
    private val scope = MainScope()
    private val host = UILabel()
    private var web: WKWebView? = null
    private var userAgent: String? = null
    private var adopting = false
    /** The view keeps only a weak reference to its delegate. */
    private var delegate: Navigation? = null

    override fun viewDidLoad() {
        super.viewDidLoad()
        view.backgroundColor = UIColor.blackColor
        host.lineBreakMode = NSLineBreakByTruncatingHead
        host.textColor = UIColor.whiteColor
        navigationItem.titleView = host
        navigationItem.leftBarButtonItem = UIBarButtonItem(
            UIBarButtonSystemItem.UIBarButtonSystemItemCancel, this, NSSelectorFromString("cancel"),
        )
        navigationItem.rightBarButtonItem = UIBarButtonItem(
            "Other way", UIBarButtonItemStyle.UIBarButtonItemStylePlain, this, NSSelectorFromString("paste"),
        )
        open()
    }

    @ObjCAction
    fun cancel() {
        done.complete(false)
    }

    @ObjCAction
    fun paste() {
        val alert = UIAlertController.alertControllerWithTitle("Paste a cookie header", SIGN_IN_PASTE_TEXT, UIAlertControllerStyleAlert)
        alert.addTextFieldWithConfigurationHandler { it?.secureTextEntry = true }
        alert.addAction(UIAlertAction.actionWithTitle("Cancel", UIAlertActionStyleCancel) { if (web == null) open() })
        alert.addAction(
            UIAlertAction.actionWithTitle("Sign in", UIAlertActionStyleDefault) {
                val text = (alert.textFields?.firstOrNull() as? UITextField)?.text.orEmpty()
                val cookies = signedInCookies(text)
                if (cookies == null) explain("This isn't a signed-in YouTube cookie header.")
                else adopt(cookies, DESKTOP_USER_AGENT)
            },
        )
        presentViewController(alert, animated = true, completion = null)
    }

    fun close() {
        closePage()
        scope.cancel()
    }

    private fun open() {
        closePage()
        val configuration = WKWebViewConfiguration()
        configuration.websiteDataStore = WKWebsiteDataStore.nonPersistentDataStore()
        val page = WKWebView(frame = view.bounds, configuration = configuration)
        page.autoresizingMask = UIViewAutoresizingFlexibleWidth or UIViewAutoresizingFlexibleHeight
        delegate = Navigation()
        page.navigationDelegate = delegate
        view.addSubview(page)
        web = page
        showHost("accounts.google.com")
        watch(page)
        // Asked of the still empty view, before any page is open.
        page.evaluateJavaScript("navigator.userAgent") { agent, _ ->
            userAgent = agent as? String
            if (web === page) page.loadRequest(NSURLRequest(NSURL(string = SIGN_IN_URL)))
        }
    }

    /**
     * Google sets YouTube's cookies before it sends the page on, and that last step can go wrong: another app may take
     * the link, or the page may never finish. So the cookies themselves decide. A few seconds let the page add its own.
     */
    private fun watch(page: WKWebView) = scope.launch {
        var seen = 0
        while (web === page) {
            delay(1000)
            if (web !== page || !hasSession(musicCookies(page.configuration.websiteDataStore.httpCookieStore))) continue
            if (seen++ == 0) note("session cookies are there, page is ${page.URL?.host}")
            if (seen >= 5) take(page)
        }
    }

    private suspend fun take(page: WKWebView) {
        val cookies = musicCookies(page.configuration.websiteDataStore.httpCookieStore)
        if (web === page && hasSession(cookies)) adopt(cookies, userAgent ?: DESKTOP_USER_AGENT)
    }

    /** For finding out on a phone why a sign-in stopped. Hosts and outcomes only: never an address, a cookie or a name. */
    private fun note(text: String) = println("Tide sign-in: $text")

    private fun closePage() {
        web?.run {
            navigationDelegate = null
            stopLoading()
            removeFromSuperview()
        }
        web = null
        delegate = null
    }

    private fun showHost(name: String) {
        host.text = name
        host.sizeToFit()
    }

    private inner class Navigation : NSObject(), WKNavigationDelegateProtocol {
        /** The address Tide itself is opening, which is let through. */
        private var opened: String? = null

        /** A school or company may sign in on its own site, so any secure page is allowed and its host shown. */
        override fun webView(
            webView: WKWebView,
            decidePolicyForNavigationAction: WKNavigationAction,
            decisionHandler: (WKNavigationActionPolicy) -> Unit,
        ) {
            val scheme = decidePolicyForNavigationAction.request.URL?.scheme
            val inFrame = decidePolicyForNavigationAction.targetFrame?.mainFrame == false
            val request = decidePolicyForNavigationAction.request
            val address = request.URL?.absoluteString
            // A phone with YouTube's own apps hands these links to them, and Google's page then waits here for ever.
            // Only links followed by the page are handed over, so the same address is opened by Tide instead.
            if (!inFrame && scheme == "https" && address != null && request.HTTPMethod.orEmpty() in setOf("", "GET") && opensYouTubeApp(request.URL?.host)) {
                if (address == opened) opened = null
                else {
                    opened = address
                    note("opening ${request.URL?.host} here instead of in its app")
                    decisionHandler(WKNavigationActionPolicy.WKNavigationActionPolicyCancel)
                    request.URL?.let { webView.loadRequest(NSURLRequest(it)) }
                    return
                }
            }
            decisionHandler(
                if (scheme == "https" || inFrame) WKNavigationActionPolicy.WKNavigationActionPolicyAllow
                else WKNavigationActionPolicy.WKNavigationActionPolicyCancel,
            )
        }

        @ObjCSignatureOverride
        override fun webView(webView: WKWebView, didCommitNavigation: WKNavigation?) {
            showHost(webView.URL?.host.orEmpty())
            note("at ${webView.URL?.host}")
            // YouTube Music is a heavy page and may take long to finish, but its cookies are there from the start.
            if (webView.URL?.host == MUSIC_HOST) scope.launch {
                repeat(20) { delay(700); if (webView !== web || webView.URL?.host != MUSIC_HOST) return@launch; take(webView) }
            }
        }

        @ObjCSignatureOverride
        override fun webView(webView: WKWebView, didFinishNavigation: WKNavigation?) {
            val address = webView.URL ?: return
            if (isRefusedByGoogle(address.absoluteString.orEmpty())) {
                closePage()
                explain(SIGN_IN_REFUSED_TEXT)
            } else if (address.scheme == "https" && address.host == MUSIC_HOST) scope.launch { take(webView) }
        }

        @ObjCSignatureOverride
        override fun webView(webView: WKWebView, didFailProvisionalNavigation: WKNavigation?, withError: NSError) {
            note("page failed, ${withError.domain} ${withError.code}")
            if (webView !== web || replaced(withError)) return
            scope.launch {
                // With the cookies already there, [watch] finishes without this page.
                if (webView === web && !hasSession(musicCookies(webView.configuration.websiteDataStore.httpCookieStore))) {
                    explain("The sign-in page didn't open. Check your connection and try again.")
                }
            }
        }

        override fun webViewWebContentProcessDidTerminate(webView: WKWebView) {
            closePage()
            explain("The sign-in page stopped.")
        }
    }

    private fun adopt(cookies: String, agent: String) {
        if (adopting) return
        adopting = true
        // The page would keep renewing the session it no longer owns.
        closePage()
        showHost("Signing in")
        scope.launch {
            try {
                note("asking YouTube Music about the account")
                session.adopt(cookies, agent)
                note("done")
                done.complete(true)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                note("refused: ${error::class.simpleName} ${(error as? MusicError)?.message.orEmpty()}")
                explain((error as? MusicError)?.message?.let { "Sign-in didn't finish: $it." } ?: "Sign-in didn't finish.")
            } finally {
                adopting = false
            }
        }
    }

    private fun explain(text: String) {
        val alert = UIAlertController.alertControllerWithTitle("Sign in", text, UIAlertControllerStyleAlert)
        alert.addAction(UIAlertAction.actionWithTitle("Try again", UIAlertActionStyleDefault) { open() })
        alert.addAction(UIAlertAction.actionWithTitle("Paste a cookie header", UIAlertActionStyleDefault) { paste() })
        alert.addAction(UIAlertAction.actionWithTitle("Cancel", UIAlertActionStyleCancel) { done.complete(false) })
        presentViewController(alert, animated = true, completion = null)
    }
}

/** Not a failure: the page went on to another address, or Tide opens this one itself. */
internal fun replaced(error: NSError) =
    error.domain == NSURLErrorDomain && error.code == NSURLErrorCancelled || error.domain == "WebKitErrorDomain" && error.code == 102L

/** The header a browser would send to music.youtube.com. */
internal suspend fun musicCookies(store: WKHTTPCookieStore): String = suspendCancellableCoroutine { continuation ->
    store.getAllCookies { all ->
        continuation.resume(
            all.orEmpty().filterIsInstance<NSHTTPCookie>()
                .filter { it.path == "/" && (it.domain == ".youtube.com" || it.domain.removePrefix(".") == MUSIC_HOST) }
                .joinToString("; ") { "${it.name}=${it.value}" },
        )
    }
}
