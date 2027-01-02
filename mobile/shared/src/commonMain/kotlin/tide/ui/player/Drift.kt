package tide.ui.player

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import coil3.SingletonImageLoader
import coil3.compose.LocalPlatformContext
import kotlinx.coroutines.delay
import tide.ui.parts.patiently
import tide.ui.theme.Grain
import tide.ui.theme.Pool
import tide.ui.theme.Tide
import tide.ui.theme.pool
import kotlin.math.hypot

private const val WIDE = 60
private const val TALL = 130
private const val FADE_MS = 900f

/**
 * The cover as coloured light under water: three copies of it, far out of focus, turning slowly over each other
 * while the music plays. They are mixed on a picture of a few thousand pixels, which is then stretched over the page
 * once: nothing in it is sharp, and the phone fills the screen once instead of five times.
 */
@Composable
internal fun Drift(url: String?, moving: Boolean, ground: Color, modifier: Modifier = Modifier) {
    val context = LocalPlatformContext.current
    val motion = Tide.motion
    val water = remember { Water() }
    val latest by rememberUpdatedState(ground)
    LaunchedEffect(url) {
        water.show(url?.let { patiently { pool(SingletonImageLoader.get(context), context, it) } }, motion)
        // One picture at once, and the whole change of colours even while the music rests.
        water.mix(latest)
        while (water.changing) { val from = withFrameMillis { it }; delay(25); withFrameMillis { water.pass(it - from, turns = false) }; water.mix(latest) }
    }
    LaunchedEffect(moving && motion) {
        var last = 0L
        if (moving && motion) while (true) {
            withFrameMillis { at -> if (last > 0) water.pass(at - last, turns = true); last = at; water.mix(latest) }
            // Nothing in it is sharp and it turns a few degrees a second, so it moves with the seek line and never in frames of its own.
            delay(toBeat(last))
        }
    }
    Spacer(modifier.fillMaxSize().drawBehind {
        val picture = water.picture.value
        if (picture == null) drawRect(ground) else drawImage(picture, dstSize = IntSize(size.width.toInt() + 1, size.height.toInt() + 1), filterQuality = FilterQuality.High)
        drawRect(Grain)
    })
}

private class Water {
    // Three in turn, so the one on screen is never the one being painted.
    private val sheets = List(3) { ImageBitmap(WIDE, TALL) }
    private val canvases = sheets.map(::Canvas)
    private val scope = CanvasDrawScope()
    private var turn = 0
    private var clock = 0f
    private var now: Pool? = null
    private var before: Pool? = null
    private var fade = 1f
    val picture = mutableStateOf<ImageBitmap?>(null, neverEqualPolicy())
    val changing get() = fade < 1f

    fun show(pool: Pool?, slowly: Boolean) { before = now; now = pool; fade = if (slowly && before != null) 0f else 1f }

    fun pass(ms: Long, turns: Boolean) {
        val step = ms.coerceIn(0, 90)
        if (turns) clock += step / 1000f
        else fade = (fade + step / FADE_MS).coerceAtMost(1f)
    }

    fun mix(ground: Color) {
        turn = (turn + 1) % sheets.size
        scope.draw(Density(1f), LayoutDirection.Ltr, canvases[turn], Size(WIDE.toFloat(), TALL.toFloat())) {
            drawRect(ground)
            if (fade < 1f) before?.let { paint(it, 1f, clock) }
            now?.let { paint(it, fade, clock) }
        }
        picture.value = sheets[turn]
    }
}

/** [wash] brings the mixture back to the cover's one colour, which three layers over each other can turn to brown. */
private fun DrawScope.paint(pool: Pool, strength: Float, clock: Float, wash: Color = Color.Transparent, shadow: Float = 1f) {
    val across = hypot(size.width, size.height)
    turned(pool.sheet, across * 1.06f, 0f, 0f, clock * 5.5f, strength)
    turned(pool.disc, across * .86f, size.width * -.34f, size.height * -.26f, 140f - clock * 9f, strength)
    turned(pool.disc, across * .74f, size.width * .38f, size.height * .24f, 250f + clock * 12f, strength)
    if (wash.alpha > 0f) drawRect(wash)
    // White words have to stand on any cover, so a bright one is dimmed more.
    val dim = (.16f + pool.bright * .62f).coerceIn(.24f, .62f) * shadow
    fun shade(by: Float) = Color.Black.copy(alpha = by.coerceAtMost(.72f) * strength)
    drawRect(Brush.verticalGradient(0f to shade(dim + .06f), .4f to shade(dim), 1f to shade(dim + .16f)))
}

private fun DrawScope.turned(picture: ImageBitmap, side: Float, x: Float, y: Float, degrees: Float, strength: Float) = withTransform({
    translate(size.width / 2 + x, size.height / 2 + y); rotate(degrees, androidx.compose.ui.geometry.Offset.Zero)
}) { drawImage(picture, dstOffset = IntOffset((-side / 2).toInt(), (-side / 2).toInt()), dstSize = IntSize(side.toInt(), side.toInt()), alpha = strength, filterQuality = FilterQuality.Medium) }

/** One moment of the same water, for a picture that stays still. Small, to be stretched as [Drift] is. */
internal fun stillWater(pool: Pool, ground: Color, colour: Color?, wide: Int, tall: Int): ImageBitmap = ImageBitmap(wide, tall).also { sheet ->
    CanvasDrawScope().draw(Density(1f), LayoutDirection.Ltr, Canvas(sheet), Size(wide.toFloat(), tall.toFloat())) { drawRect(ground); paint(pool, 1f, clock = 0f, (colour ?: ground).copy(alpha = .38f), shadow = .70f) }
}
