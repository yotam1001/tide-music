package tide.ui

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

internal actual fun ImageRequest.Builder.readable() = allowHardware(false)

@Composable internal actual fun systemReducesMotion(): Boolean {
    val resolver = LocalContext.current.contentResolver
    return remember { Settings.Global.getFloat(resolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f }
}

internal actual fun localHour(): Int = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)

@Composable internal actual fun DarkSystemBars(on: Boolean) {
    val view = LocalView.current
    val window = LocalActivity.current?.window ?: return
    DisposableEffect(window, on) {
        val bars = WindowCompat.getInsetsController(window, view)
        val before = bars.isAppearanceLightStatusBars to bars.isAppearanceLightNavigationBars
        if (on) { bars.isAppearanceLightStatusBars = false; bars.isAppearanceLightNavigationBars = false }
        onDispose { if (on) { bars.isAppearanceLightStatusBars = before.first; bars.isAppearanceLightNavigationBars = before.second } }
    }
}
