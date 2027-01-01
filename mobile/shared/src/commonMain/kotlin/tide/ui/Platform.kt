package tide.ui

import androidx.compose.runtime.Composable
import coil3.request.ImageRequest

/** Lets a small copy of a cover be read back for its colour. Android's hardware bitmaps cannot be. */
internal expect fun ImageRequest.Builder.readable(): ImageRequest.Builder

/** The phone's own "reduce motion" switch. */
@Composable internal expect fun systemReducesMotion(): Boolean

/** Hour of the day, 0 to 23, where the listener is. */
internal expect fun localHour(): Int
