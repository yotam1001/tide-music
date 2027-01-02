package tide.ui.stats

import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke

/**
 * Slopes for a smooth line through [levels] that never passes them: a crest or a trough lies exactly on its day, and
 * between two days the water only rises or only falls. (Fritsch and Carlson's monotone cubic, for even steps.)
 */
internal fun slopes(levels: List<Float>): List<Float> {
    val rise = levels.zipWithNext { a, b -> b - a }
    return levels.indices.map { i ->
        val a = rise.getOrNull(i - 1); val b = rise.getOrNull(i)
        // Flat at the ends, so the water runs on level where nothing is known.
        if (a == null || b == null || a * b <= 0f) 0f else 2 * a * b / (a + b)
    }
}

/** The surface over evenly spaced days: [x] is where a day stands, [y] how high its [levels] value is on the page. */
internal fun surface(levels: List<Float>, slopes: List<Float>, x: (Float) -> Float, y: (Float) -> Float, from: Float, to: Float): Path = Path().apply {
    moveTo(from, y(levels.first()))
    lineTo(x(0f), y(levels.first()))
    for (i in 1..levels.lastIndex) cubicTo(
        x(i - 2 / 3f), y(levels[i - 1] + slopes[i - 1] / 3), x(i - 1 / 3f), y(levels[i] - slopes[i] / 3), x(i.toFloat()), y(levels[i]),
    )
    lineTo(to, y(levels.last()))
}

/** Water with contour lines under its surface, each calmer than the one above, as on Tide's covers. */
internal fun DrawScope.water(levels: List<Float>, x: (Float) -> Float, top: Float, room: Float, spread: Float, ink: Color, fill: Color, lines: Int, line: Float, hair: Float, from: Float = 0f, to: Float = size.width) {
    val slopes = slopes(levels)
    fun at(t: Float) = surface(levels, slopes, x, { top + room * (1 - it * (1 - t)) + spread * t }, from, to)
    val under = at(0f).apply { lineTo(to, top + room + spread); lineTo(from, top + room + spread); close() }
    drawPath(under, Brush.verticalGradient(listOf(fill, fill.copy(alpha = 0f)), startY = top, endY = top + room + spread))
    for (i in lines - 1 downTo 0) {
        val t = i / (lines - 1f)
        drawPath(at(t), ink.copy(alpha = ink.alpha * if (i == 0) 1f else .62f * (1f - t * .88f)), style = Stroke(if (i == 0) line else hair, join = StrokeJoin.Round))
    }
}
