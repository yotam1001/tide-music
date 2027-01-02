package tide.ui

import tide.ui.theme.isLight
import tide.ui.parts.LocalUi
import androidx.compose.runtime.getValue
import androidx.compose.runtime.collectAsState
import android.provider.Settings
import androidx.activity.compose.LocalActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat
import coil3.request.ImageRequest
import coil3.request.allowHardware
import java.util.Calendar
import java.util.TimeZone

internal actual fun ImageRequest.Builder.readable() = allowHardware(false)

@Composable internal actual fun systemReducesMotion(): Boolean {
    val resolver = LocalContext.current.contentResolver
    return remember { Settings.Global.getFloat(resolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f }
}

internal actual fun localHour(): Int = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)

internal actual fun zoneOffsetMs(at: Long): Long = TimeZone.getDefault().getOffset(at).toLong()

/** How many things on screen want white icons: the open player can lie over a page that does too. */
private var darkPages = 0

@Composable internal actual fun DarkSystemBars(on: Boolean) {
    val view = LocalView.current
    val window = LocalActivity.current?.window ?: return
    val settings by LocalUi.current.graph.settings.settings.collectAsState()
    val light = isLight(settings.theme)
    DisposableEffect(window, on, light) {
        val bars = WindowCompat.getInsetsController(window, view)
        // Worked out each time rather than put back: what was there before may have been set for another page or theme.
        fun apply() { val dark = light && darkPages == 0; bars.isAppearanceLightStatusBars = dark; bars.isAppearanceLightNavigationBars = dark }
        if (on) darkPages++
        apply()
        onDispose { if (on) darkPages--; apply() }
    }
}
