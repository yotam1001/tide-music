package tide.ui

import androidx.compose.runtime.Composable
import coil3.request.ImageRequest
import java.time.LocalTime

internal actual fun ImageRequest.Builder.readable() = this

@Composable internal actual fun systemReducesMotion(): Boolean = false

internal actual fun localHour(): Int = LocalTime.now().hour

@Composable internal actual fun DarkSystemBars(on: Boolean) = Unit
