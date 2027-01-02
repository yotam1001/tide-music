package tide.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.uikit.ComposeUIViewControllerDelegate
import androidx.compose.ui.uikit.LocalUIViewController
import coil3.request.ImageRequest
import platform.Foundation.NSCalendar
import platform.Foundation.NSCalendarUnitHour
import platform.Foundation.NSDate
import platform.Foundation.NSTimeZone
import platform.Foundation.localTimeZone
import platform.UIKit.UIAccessibilityIsReduceMotionEnabled
import platform.UIKit.UIStatusBarStyleLightContent
import platform.UIKit.UIUserInterfaceStyle
import tide.ThemeMode

internal actual fun ImageRequest.Builder.readable() = this

@Composable internal actual fun systemReducesMotion(): Boolean = remember { UIAccessibilityIsReduceMotionEnabled() }

internal actual fun localHour(): Int = NSCalendar.currentCalendar.component(NSCalendarUnitHour, NSDate()).toInt()

internal actual fun zoneOffsetMs(at: Long): Long = offsetMs(NSTimeZone.localTimeZone, at)

/** Apple counts its seconds from 2001. */
internal fun offsetMs(zone: NSTimeZone, at: Long): Long =
    zone.secondsFromGMTForDate(NSDate(timeIntervalSinceReferenceDate = at / 1000.0 - 978_307_200.0)).toLong() * 1000

@Composable internal actual fun DarkSystemBars(on: Boolean) {
    val controller = LocalUIViewController.current
    DisposableEffect(controller, on) {
        if (on) StatusBar.darkPages++
        controller.setNeedsStatusBarAppearanceUpdate()
        onDispose { if (on) StatusBar.darkPages--; controller.setNeedsStatusBarAppearanceUpdate() }
    }
}

/** White status bar text over the player, which is dark in every theme. Otherwise iOS follows [FollowTheme]. */
@Suppress("DEPRECATION") // The suggested parent controller would need the same callback, in Swift.
internal object StatusBar : ComposeUIViewControllerDelegate {
    /** The open player can lie over a page that wants white text too, so they are counted. */
    var darkPages = 0
    override val preferredStatusBarStyle get() = if (darkPages > 0) UIStatusBarStyleLightContent else null
}

/** Gives the status bar, keyboard and system sheets Tide's theme when it differs from the phone's. */
@Composable
internal fun FollowTheme(mode: ThemeMode) {
    val controller = LocalUIViewController.current
    LaunchedEffect(controller, mode) {
        controller.overrideUserInterfaceStyle = when (mode) {
            ThemeMode.Dark -> UIUserInterfaceStyle.UIUserInterfaceStyleDark
            ThemeMode.Light -> UIUserInterfaceStyle.UIUserInterfaceStyleLight
            ThemeMode.System -> UIUserInterfaceStyle.UIUserInterfaceStyleUnspecified
        }
        controller.setNeedsStatusBarAppearanceUpdate()
    }
}
