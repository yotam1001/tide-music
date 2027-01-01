package tide.ui.player

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import coil3.SingletonImageLoader
import coil3.compose.LocalPlatformContext
import kotlinx.coroutines.delay
import tide.ui.theme.Grain
import tide.ui.theme.Pool
import tide.ui.theme.Tide
import tide.ui.theme.pool
import kotlin.math.hypot

/**
 * The cover as coloured light under water: three copies of it, far out of focus, turning slowly over each other
 * while the music plays. Only the layers turn; nothing is drawn again.
 */
@Composable
internal fun Drift(url: String?, moving: Boolean, ground: Color, modifier: Modifier = Modifier) {
    val context = LocalPlatformContext.current
    var pool by remember { mutableStateOf<Pool?>(null) }
    LaunchedEffect(url) { pool = url?.let { pool(SingletonImageLoader.get(context), context, it) } }
    val motion = Tide.motion
    val clock = remember { mutableFloatStateOf(0f) }
    LaunchedEffect(moving && motion) {
        var last = 0L
        if (moving && motion) while (true) {
            withFrameMillis { at -> if (last > 0) clock.floatValue += (at - last).coerceAtMost(90) / 1000f; last = at }
            delay(25)
        }
    }
    BoxWithConstraints(modifier.fillMaxSize().clipToBounds().background(ground)) {
        val width = maxWidth; val height = maxHeight
        val across = hypot(width.value, height.value).dp
        AnimatedContent(pool, Modifier.fillMaxSize(), transitionSpec = { fadeIn(tween(if (motion) 900 else 0)) togetherWith fadeOut(tween(if (motion) 900 else 0)) }) { now ->
            if (now != null) Box(Modifier.fillMaxSize()) {
                Turning(now.sheet, across * 1.06f, 0.dp, 0.dp, 0f, 5.5f, clock)
                Turning(now.disc, across * .86f, width * -.34f, height * -.26f, 140f, -9f, clock)
                Turning(now.disc, across * .74f, width * .38f, height * .24f, 250f, 12f, clock)
                // White words have to stand on any cover, so a bright one is dimmed more.
                val dim = (.16f + now.bright * .62f).coerceIn(.24f, .62f)
                Spacer(Modifier.fillMaxSize().drawBehind {
                    drawRect(Brush.verticalGradient(0f to Color.Black.copy(alpha = dim + .06f), .4f to Color.Black.copy(alpha = dim), 1f to Color.Black.copy(alpha = (dim + .16f).coerceAtMost(.72f))))
                })
            }
        }
        Spacer(Modifier.fillMaxSize().drawBehind { drawRect(Grain) })
    }
}

/** [pace] is in degrees a second. The turn is around a point off its middle, so it also wanders. */
@Composable
private fun BoxScope.Turning(picture: ImageBitmap, side: Dp, x: Dp, y: Dp, from: Float, pace: Float, clock: FloatState) {
    Spacer(
        Modifier.align(Alignment.Center).offset(x, y).requiredSize(side).graphicsLayer { rotationZ = from + clock.floatValue * pace }
            .drawBehind { drawImage(picture, dstSize = IntSize(size.width.toInt(), size.height.toInt()), filterQuality = FilterQuality.High) },
    )
}
