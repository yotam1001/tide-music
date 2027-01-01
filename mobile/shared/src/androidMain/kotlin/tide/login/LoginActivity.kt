package tide.login

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import tide.data.MusicError
import tide.data.SessionStore
import tide.stream.DESKTOP_USER_AGENT
import tide.stream.SIGN_IN_PASTE_TEXT
import tide.stream.SIGN_IN_REFUSED_TEXT
import tide.stream.SIGN_IN_URL
import tide.stream.hasSession
import tide.stream.isRefusedByGoogle
import tide.stream.signedInCookies

private class LoginRequest(val session: SessionStore) {
    val done = CompletableDeferred<Boolean>()
}

private val current = AtomicReference<LoginRequest?>()

/** Opens Google's own sign-in page. True once [session] adopted the account; false when cancelled. */
suspend fun signIn(context: Context, session: SessionStore): Boolean {
    val request = LoginRequest(session)
    current.getAndSet(request)?.done?.complete(false)
    return try {
        withContext(Dispatchers.Main) {
            context.startActivity(
                Intent(context, LoginActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            )
        }
        request.done.await()
    } finally {
        request.done.complete(false)
        current.compareAndSet(request, null)
    }
}

/**
 * Google's page in a WebView, unchanged: nothing is injected and no field is read. When YouTube Music opens
 * signed in, its cookies go to [SessionStore] and are wiped from the WebView.
 */
class LoginActivity : ComponentActivity() {
    private val scope = MainScope()
    private var request: LoginRequest? = null
    private var web by mutableStateOf<WebView?>(null)

    private var address by mutableStateOf("accounts.google.com")
    private var busy by mutableStateOf(true)
    private var screen by mutableStateOf(Screen.Page)
    private var problem by mutableStateOf<String?>(null)
    private var adopting = false

    private enum class Screen { Page, Paste, Problem }

    override fun onCreate(savedInstanceState: Bundle?) {
        window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        // Android restarted the app behind this window; nobody is waiting for it any more.
        val request = current.get() ?: return finish()
        this.request = request
        scope.launch {
            request.done.join()
            finish()
        }
        forgetWebSession { if (!isDestroyed) open() }
        setContent {
            MaterialTheme(darkColorScheme()) {
                Surface(Modifier.fillMaxSize()) { Window() }
            }
        }
    }

    override fun onDestroy() {
        // Rotation is handled in place, so this is the end of the sign-in.
        if (request != null) {
            web?.destroy()
            web = null
            forgetWebSession()
            request?.done?.complete(false)
        }
        scope.cancel()
        super.onDestroy()
    }

    @Composable
    private fun Window() {
        BackHandler {
            when {
                screen == Screen.Paste -> screen = if (web == null) Screen.Problem else Screen.Page
                web?.canGoBack() == true -> web?.goBack()
                else -> finish()
            }
        }
        Column(Modifier.safeDrawingPadding()) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = ::finish) { Text("Cancel") }
                Text(
                    if (screen == Screen.Page) address else "Sign in",
                    Modifier.weight(1f).padding(horizontal = 8.dp),
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 1,
                    // The end of a host name is the part that identifies it.
                    overflow = TextOverflow.StartEllipsis,
                )
                if (screen == Screen.Page) TextButton(onClick = { screen = Screen.Paste }) { Text("Other way") }
            }
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            when (screen) {
                Screen.Page -> Box(Modifier.fillMaxSize()) {
                    web?.let { page ->
                        key(page) {
                            AndroidView(
                                factory = { page.also { (it.parent as? ViewGroup)?.removeView(it) } },
                                modifier = Modifier.fillMaxSize(),
                            )
                        }
                    }
                }
                Screen.Paste -> Paste()
                Screen.Problem -> Explanation {
                    Text(problem.orEmpty())
                    Button(onClick = { problem = null; open() }) { Text("Try again") }
                    TextButton(onClick = { screen = Screen.Paste }) { Text("Paste a cookie header") }
                }
            }
        }
    }

    @Composable
    private fun Paste() = Explanation {
        var text by remember { mutableStateOf("") }
        var invalid by remember { mutableStateOf(false) }
        Text("Paste a cookie header", style = MaterialTheme.typography.titleMedium)
        Text(SIGN_IN_PASTE_TEXT)
        OutlinedTextField(
            text,
            { text = it; invalid = false },
            Modifier.fillMaxWidth(),
            label = { Text("Cookie") },
            singleLine = true,
            isError = invalid,
            visualTransformation = PasswordVisualTransformation(),
            supportingText = { if (invalid) Text("This isn't a signed-in YouTube cookie header") },
        )
        Button(enabled = text.isNotBlank() && !busy, onClick = {
            val cookies = signedInCookies(text)
            if (cookies == null) invalid = true else adopt(cookies, DESKTOP_USER_AGENT)
        }) { Text("Sign in") }
    }

    @Composable
    private fun Explanation(content: @Composable () -> Unit) = Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
        Arrangement.spacedBy(16.dp),
    ) { content() }

    @SuppressLint("SetJavaScriptEnabled") // Google's page needs it.
    private fun open() {
        web?.destroy()
        busy = true
        screen = Screen.Page
        web = WebView(this).apply {
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                allowFileAccess = false
                allowContentAccess = false
                mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                setGeolocationEnabled(false)
            }
            webViewClient = Page()
            loadUrl(SIGN_IN_URL)
        }
    }

    private inner class Page : WebViewClient() {
        /** A school or company may sign in on its own site, so any secure page is allowed and its host shown. */
        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = request.url.scheme != "https"

        override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
            address = android.net.Uri.parse(url).host ?: url
            busy = true
        }

        override fun doUpdateVisitedHistory(view: WebView, url: String, isReload: Boolean) {
            if (isRefusedByGoogle(url)) fail(SIGN_IN_REFUSED_TEXT)
        }

        override fun onPageFinished(view: WebView, url: String) {
            if (view !== web) return
            busy = false
            if (isRefusedByGoogle(url)) return fail(SIGN_IN_REFUSED_TEXT)
            val page = android.net.Uri.parse(url)
            if (page.scheme != "https" || page.host != "music.youtube.com") return
            val cookies = CookieManager.getInstance().getCookie("https://music.youtube.com/")
            if (hasSession(cookies)) adopt(cookies, view.settings.userAgentString)
        }

        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
            if (view === web) fail("The sign-in page stopped. Try again.")
            return true
        }
    }

    private fun adopt(cookies: String, userAgent: String) {
        val request = request ?: return
        if (adopting) return
        adopting = true
        busy = true
        // The page would keep renewing the session it no longer owns.
        closePage()
        forgetWebSession()
        scope.launch {
            try {
                request.session.adopt(cookies, userAgent)
                request.done.complete(true)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                fail((error as? MusicError)?.message?.let { "Sign-in didn't finish: $it." } ?: "Sign-in didn't finish. Try again.")
            } finally {
                adopting = false
            }
        }
    }

    private fun fail(text: String) {
        problem = text
        closePage()
        busy = false
        screen = Screen.Problem
    }

    private fun closePage() {
        val page = web ?: return
        web = null
        page.stopLoading()
        (page.parent as? ViewGroup)?.removeView(page)
        // Destroying a WebView inside its own callback crashes some versions.
        window.decorView.post { page.destroy() }
    }

    private fun forgetWebSession(then: () -> Unit = {}) {
        WebStorage.getInstance().deleteAllData()
        CookieManager.getInstance().run {
            removeAllCookies {
                flush()
                then()
            }
        }
    }
}
