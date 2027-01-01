package tide.platform

import kotlinx.cinterop.ExperimentalForeignApi
import platform.Foundation.NSBundle
import platform.UIKit.UIApplication
import platform.UIKit.UIBackgroundTaskInvalid
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_main_queue

/**
 * Asks iOS for a little time while nothing is audible: between songs, or while a download
 * finishes. Without it a backgrounded app can be suspended in the silence.
 */
@OptIn(ExperimentalForeignApi::class)
internal class BackgroundTime(private val name: String) {
    private var wanted = false
    private var task = UIBackgroundTaskInvalid

    fun hold(on: Boolean) {
        // Test programs have no UIApplication.
        if (!NSBundle.mainBundle.bundlePath.endsWith(".app")) return
        dispatch_async(dispatch_get_main_queue()) {
            if (on == wanted) return@dispatch_async
            wanted = on
            if (on) task = UIApplication.sharedApplication.beginBackgroundTaskWithName(name) { end() } else end()
        }
    }

    private fun end() {
        wanted = false
        val ending = task
        task = UIBackgroundTaskInvalid
        if (ending != UIBackgroundTaskInvalid) UIApplication.sharedApplication.endBackgroundTask(ending)
    }
}
