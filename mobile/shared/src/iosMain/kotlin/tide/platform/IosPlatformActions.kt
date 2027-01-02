package tide.platform

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asSkiaBitmap
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.useContents
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jetbrains.skia.Image
import platform.CoreGraphics.CGRectMake
import platform.Foundation.NSBundle
import platform.Foundation.NSURL
import platform.UIKit.UIActivityViewController
import platform.UIKit.UIApplication
import platform.UIKit.UIApplicationOpenSettingsURLString
import platform.UIKit.UIViewController
import platform.UIKit.UIWindow
import platform.UIKit.UIWindowScene
import platform.UIKit.popoverPresentationController
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_main_queue
import tide.CardShelf
import tide.PlatformActions

/** [openSignIn] shows Google's sign-in window and returns true once the session was adopted. */
class IosPlatformActions(private val cards: CardShelf, private val openSignIn: suspend () -> Boolean) : PlatformActions {
    override suspend fun signIn(): Boolean = openSignIn()

    // A link shared as a link gets a preview and the right apps.
    override fun share(text: String) = offer(if (text.startsWith("https://") && ' ' !in text) NSURL.URLWithString(text) ?: text else text)

    override suspend fun sharePicture(picture: ImageBitmap) {
        val file = withContext(Dispatchers.Default) {
            val png = checkNotNull(Image.makeFromBitmap(picture.asSkiaBitmap()).encodeToData()) { "no picture" }.bytes
            cards.keep { write(png) }
        }
        offer(NSURL.fileURLWithPath(file.toString()))
    }

    @OptIn(ExperimentalForeignApi::class)
    private fun offer(item: Any) = dispatch_async(dispatch_get_main_queue()) {
        val top = topViewController() ?: return@dispatch_async
        val sheet = UIActivityViewController(activityItems = listOf(item), applicationActivities = null)
        // iPad shows a popover, and crashes without an anchor for it.
        sheet.popoverPresentationController?.let { popover ->
            popover.sourceView = top.view
            popover.sourceRect = top.view.bounds.useContents { CGRectMake(size.width / 2, size.height - 1, 1.0, 1.0) }
        }
        top.presentViewController(sheet, animated = true, completion = null)
    }

    override val canOpenSettings = true
    override fun openSettings() {
        val target = NSURL.URLWithString(UIApplicationOpenSettingsURLString) ?: return
        dispatch_async(dispatch_get_main_queue()) { UIApplication.sharedApplication.openURL(target, options = emptyMap<Any?, Any>(), completionHandler = null) }
    }

    override fun openUrl(url: String) {
        val target = NSURL.URLWithString(url)?.takeIf { it.scheme == "https" || it.scheme == "http" } ?: return
        dispatch_async(dispatch_get_main_queue()) {
            UIApplication.sharedApplication.openURL(target, options = emptyMap<Any?, Any>(), completionHandler = null)
        }
    }

    override val system = "iOS ${platform.UIKit.UIDevice.currentDevice.systemVersion}"
    override val versionName: String
        get() = NSBundle.mainBundle.objectForInfoDictionaryKey("CFBundleShortVersionString") as? String ?: ""

    /** AVPlayer's only equaliser hook runs on the real-time audio thread, where Kotlin must not. */
    override val supportsEqualizer = false
    override val supportsSkipSilence = false
    /** AVPlayer keeps what it streams to itself. */
    override val supportsSongCache = false
}

/** The controller on screen, to present from. Call on the main thread. */
fun topViewController(): UIViewController? {
    val windows = UIApplication.sharedApplication.connectedScenes
        .filterIsInstance<UIWindowScene>().flatMap { it.windows }.filterIsInstance<UIWindow>()
    var top = (windows.firstOrNull { it.isKeyWindow() } ?: windows.firstOrNull())?.rootViewController ?: return null
    while (true) top = top.presentedViewController ?: return top
}
