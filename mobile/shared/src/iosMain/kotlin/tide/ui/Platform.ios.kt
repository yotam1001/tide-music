package tide.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import coil3.request.ImageRequest
import platform.Foundation.NSCalendar
import platform.Foundation.NSCalendarUnitHour
import platform.Foundation.NSDate
import platform.UIKit.UIAccessibilityIsReduceMotionEnabled

internal actual fun ImageRequest.Builder.readable() = this

@Composable internal actual fun systemReducesMotion(): Boolean = remember { UIAccessibilityIsReduceMotionEnabled() }

internal actual fun localHour(): Int = NSCalendar.currentCalendar.component(NSCalendarUnitHour, NSDate()).toInt()

@Composable internal actual fun DarkSystemBars(on: Boolean) = Unit
