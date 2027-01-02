package tide.stream

import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.autoreleasepool
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSQualityOfServiceUserInitiated
import platform.Foundation.NSThread
import platform.JavaScriptCore.JSContext
import platform.UIKit.UIApplicationDidEnterBackgroundNotification
import platform.UIKit.UIApplicationDidReceiveMemoryWarningNotification
import tide.player.JsEngine

/**
 * JavaScriptCore on its own thread. A context has no page, network or files. The thread has a large stack because the
 * player script nests deeply, and an extra thread gets only 512 KB by default.
 *
 * Apps get no compiler for their scripts, so reading the player script takes longer than running it. The context that
 * has read it stays for the next song, until memory is short or Tide leaves the screen.
 */
@OptIn(BetaInteropApi::class)
class JavaScriptCoreEngine : JsEngine {
    private val turn = Mutex()
    /** What a context has already read. Touched only while holding [turn]. */
    private var ready: Pair<List<String>, JSContext>? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    init {
        for (name in listOf(UIApplicationDidReceiveMemoryWarningNotification, UIApplicationDidEnterBackgroundNotification)) {
            NSNotificationCenter.defaultCenter.addObserverForName(name, null, null) { _ -> scope.launch { turn.withLock { ready = null } } }
        }
    }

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
        val first = scripts.dropLast(1)
        val context = ready?.takeIf { it.first == first }?.second ?: JSContext().also { new -> first.forEach { read(new, it) } }
        // Only an answer shows that it is still good.
        ready = null
        val text = checkNotNull(read(context, scripts.last())) { "The script gave no text" }
        ready = first to context
        return text
    }

    private fun read(context: JSContext, script: String): String? {
        var failed = false
        context.exceptionHandler = { _, _ -> failed = true }
        val value = context.evaluateScript(script)
        check(!failed) { "The script failed" }
        return value?.takeIf { it.isString() }?.toString_()
    }

    private companion object {
        const val STACK_BYTES = 16uL * 1024uL * 1024uL
    }
}
