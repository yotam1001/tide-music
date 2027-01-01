package tide.stream

import android.annotation.SuppressLint
import android.content.Context
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import java.io.ByteArrayInputStream
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import tide.player.JsEngine

/**
 * Runs scripts in a WebView that is never shown and has no network, files, storage or bridge to the app.
 * The work happens in WebView's own process, so the interface stays smooth. Freed after [idleMs] unused.
 */
class WebViewJsEngine(context: Context, private val idleMs: Long = 60_000) : JsEngine {
    private val context = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val turn = Mutex()

    // Main thread only.
    private var view: WebView? = null
    private var loaded: CompletableDeferred<Unit>? = null
    private var answer: CompletableDeferred<String>? = null
    private var idle: Job? = null

    override suspend fun evaluate(scripts: List<String>): String = turn.withLock {
        withContext(Dispatchers.Main) {
            idle?.cancel()
            var finished = false
            try {
                withTimeout(TIMEOUT_MS) {
                    val page = view ?: create().also { view = it }
                    // A new document is a clean context.
                    val ready = CompletableDeferred<Unit>()
                    loaded = ready
                    page.loadUrl("about:blank")
                    ready.await()
                    var result = "null"
                    for (script in scripts) {
                        val pending = CompletableDeferred<String>()
                        answer = pending
                        page.evaluateJavascript(script) { pending.complete(it ?: "null") }
                        result = pending.await()
                    }
                    withContext(Dispatchers.Default) { Json.decodeFromString<String?>(result) }
                        ?: error("The script gave no text")
                }.also { finished = true }
            } finally {
                loaded = null
                answer = null
                // A script that is still running would block the next one.
                if (finished) idle = scope.launch { delay(idleMs); free() } else free()
            }
        }
    }

    private fun free() {
        view?.destroy()
        view = null
    }

    @SuppressLint("SetJavaScriptEnabled") // Running scripts is its whole purpose.
    private fun create() = WebView(context).apply {
        settings.apply {
            javaScriptEnabled = true
            blockNetworkLoads = true
            allowFileAccess = false
            allowContentAccess = false
            domStorageEnabled = false
            cacheMode = WebSettings.LOAD_NO_CACHE
            javaScriptCanOpenWindowsAutomatically = false
            setGeolocationEnabled(false)
        }
        webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView, url: String) {
                loaded?.complete(Unit)
            }

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = true

            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
                if (request.url.scheme == "about") null
                else WebResourceResponse("text/plain", "utf-8", 403, "Blocked", emptyMap(), ByteArrayInputStream(ByteArray(0)))

            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                val error = IllegalStateException("The script process ended")
                loaded?.completeExceptionally(error)
                answer?.completeExceptionally(error)
                if (this@WebViewJsEngine.view === view) free()
                return true
            }
        }
    }

    private companion object {
        /** Preparing a player for the first time takes seconds on a slow phone. */
        const val TIMEOUT_MS = 90_000L
    }
}
