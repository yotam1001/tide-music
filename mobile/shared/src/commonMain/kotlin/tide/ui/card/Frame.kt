package tide.ui.card

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import kotlin.math.abs

/** How much larger [cover] is drawn so that a thin frame printed on it falls outside. Its square corners would show inside the card's round ones. */
internal fun pastFrame(cover: Painter): Float {
    val small = ImageBitmap(LOOK, LOOK)
    CanvasDrawScope().draw(Density(1f), LayoutDirection.Ltr, Canvas(small), Size(LOOK.toFloat(), LOOK.toFloat())) { with(cover) { draw(size) } }
    val map = small.toPixelMap()
    return 1f / (1f - 2 * frameOf(LOOK) { x, y -> map[x, y] })
}

/** The part of the side that a plain frame around a picture takes up. 0 when it has none, or so much that it is the picture's own ground. */
internal fun frameOf(side: Int, pixel: (Int, Int) -> Color): Float {
    val ink = pixel(0, 0)
    fun same(x: Int, y: Int) = pixel(x, y).let { abs(it.red - ink.red) < .05f && abs(it.green - ink.green) < .05f && abs(it.blue - ink.blue) < .05f }
    val last = side - 1
    val edges: List<(Int, Int) -> Boolean> = listOf({ n, i -> same(i, n) }, { n, i -> same(i, last - n) }, { n, i -> same(n, i) }, { n, i -> same(last - n, i) })
    val most = side * 8 / 100
    val wide = edges.map { plain -> (0..most).firstOrNull { n -> !(0..last).all { plain(n, it) } } ?: return 0f }
    // One more for the row where frame and picture have run together.
    return if (wide.min() == 0) 0f else (wide.max() + 1f) / side
}

private const val LOOK = 200
