package tide.stream

import android.content.Context
import androidx.javascriptengine.EvaluationFailedException
import androidx.javascriptengine.IsolateStartupParameters
import androidx.javascriptengine.JavaScriptIsolate
import androidx.javascriptengine.JavaScriptSandbox
import com.google.common.util.concurrent.ListenableFuture
import java.util.concurrent.ExecutionException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import tide.player.JsEngine

/**
 * Runs scripts in Android's own sandboxed process, which has no network, files or page. Nothing of it touches the main
 * thread: starting a WebView there stops the screen for a third of a second, just when a listener begins to scroll.
 * Phones whose WebView can't do this use [fallback]. Freed after [idleMs] unused.
 */
class SandboxJsEngine(context: Context, private val fallback: JsEngine, private val idleMs: Long = 60_000) : JsEngine {
    private val context = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val turn = Mutex()

    // Only under [turn].
    private var useless = false
    private var sandbox: JavaScriptSandbox? = null
    /** A clean context that already knows the scripts which come first every time; reading those takes longest. */
    private var ready: Pair<List<String>, JavaScriptIsolate>? = null
    private var idle: Job? = null

    override suspend fun evaluate(scripts: List<String>): String {
        val answer = turn.withLock {
            idle?.cancel()
            if (useless) null else withContext(Dispatchers.IO) {
                // Android may end the sandbox at any time to get its memory back. That says nothing about the next one.
                (attempt(scripts) ?: if (useless) null else attempt(scripts)).also { said ->
                    if (said == null) useless = true
                    else idle = scope.launch { prepare(scripts.dropLast(1)); delay(idleMs); turn.withLock { free() } }
                }
            }
        }
        return answer ?: fallback.evaluate(scripts)
    }

    /** Null when the sandbox failed, and not the script. */
    private suspend fun attempt(scripts: List<String>): String? = try {
        withTimeoutOrNull(TIMEOUT_MS) { inSandbox(scripts) }.also { if (it == null) { free(); useless = true } }
    } catch (error: EvaluationFailedException) {
        // It would fail anywhere.
        throw error
    } catch (error: CancellationException) {
        free()
        throw error
    } catch (_: UnsupportedOperationException) {
        free()
        useless = true
        null
    } catch (_: Exception) {
        free()
        null
    }

    private suspend fun inSandbox(scripts: List<String>): String {
        val first = scripts.dropLast(1)
        val kept = ready
        ready = null
        val isolate = if (kept?.first == first) kept.second else { kept?.second?.close(); context(first) }
        return isolate.use { it.evaluateJavaScriptAsync(scripts.last()).await() }
    }

    private suspend fun context(first: List<String>): JavaScriptIsolate {
        val box = sandbox ?: JavaScriptSandbox.createConnectedInstanceAsync(context).await().also { sandbox = it }
        // A player script is far larger than what fits into one ordinary message between processes.
        if (!box.isFeatureSupported(JavaScriptSandbox.JS_FEATURE_EVALUATE_WITHOUT_TRANSACTION_LIMIT)) throw UnsupportedOperationException()
        val isolate = box.createIsolate(IsolateStartupParameters())
        try {
            for (script in first) isolate.evaluateJavaScriptAsync(script).await()
        } catch (error: Throwable) {
            isolate.close()
            throw error
        }
        return isolate
    }

    private suspend fun prepare(first: List<String>) = turn.withLock {
        if (useless || ready != null) return@withLock
        // Only a head start: without it the next song makes its own.
        try { ready = first to context(first) } catch (error: CancellationException) { throw error } catch (_: Exception) { free() }
    }

    private fun free() {
        ready?.second?.close()
        ready = null
        sandbox?.close()
        sandbox = null
    }

    private suspend fun <T> ListenableFuture<T>.await(): T = suspendCancellableCoroutine { waiting ->
        addListener({
            try { waiting.resume(get()) } catch (error: ExecutionException) { waiting.resumeWithException(error.cause ?: error) } catch (error: java.util.concurrent.CancellationException) { waiting.cancel(error) }
        }, Runnable::run)
        waiting.invokeOnCancellation { cancel(true) }
    }

    private companion object {
        /** Preparing a player for the first time takes seconds on a slow phone. */
        const val TIMEOUT_MS = 90_000L
    }
}
