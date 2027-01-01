package tide.stream

import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.autoreleasepool
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import platform.Foundation.NSQualityOfServiceUserInitiated
import platform.Foundation.NSThread
import platform.JavaScriptCore.JSContext
import tide.player.JsEngine

/**
 * JavaScriptCore on its own thread. A new context per call has no page, network or files. The thread has
 * a large stack because the player script nests deeply, and an extra thread gets only 512 KB by default.
 */
@OptIn(BetaInteropApi::class)
class JavaScriptCoreEngine : JsEngine {
    private val turn = Mutex()

    override suspend fun evaluate(scripts: List<String>): String = turn.withLock {
        suspendCancellableCoroutine { continuation ->
            val thread = NSThread {
                val result = runCatching { autoreleasepool { run(scripts) } }
                if (continuation.isActive) {
                    result.fold({ continuation.resume(it) }, { continuation.resumeWithException(it) })
                }
            }
            thread.name = "tide-scripts"
            thread.stackSize = STACK_BYTES
            thread.qualityOfService = NSQualityOfServiceUserInitiated
            thread.start()
        }
    }

    private fun run(scripts: List<String>): String {
        val context = JSContext()
        var failed = false
        context.exceptionHandler = { _, _ -> failed = true }
        var text: String? = null
        for (script in scripts) {
            val value = context.evaluateScript(script)
            check(!failed) { "The script failed" }
            text = value?.takeIf { it.isString() }?.toString_()
        }
        return checkNotNull(text) { "The script gave no text" }
    }

    private companion object {
        const val STACK_BYTES = 16uL * 1024uL * 1024uL
    }
}
