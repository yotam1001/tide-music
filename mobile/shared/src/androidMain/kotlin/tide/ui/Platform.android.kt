package tide.ui

import android.provider.Settings
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import coil3.request.ImageRequest
import coil3.request.allowHardware
import java.util.Calendar

internal actual fun ImageRequest.Builder.readable() = allowHardware(false)

@Composable internal actual fun systemReducesMotion(): Boolean {
    val resolver = LocalContext.current.contentResolver
    return remember { Settings.Global.getFloat(resolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f }
}

internal actual fun localHour(): Int = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
