package tide.ui.stats

import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import tide.data.Bar
import tide.data.Known

/**
 * Slopes for a smooth line through [levels] that never passes them: a crest or a trough lies exactly on its day, and
 * between two days the water only rises or only falls. (Fritsch and Carlson's monotone cubic, for even steps.)
 */
internal fun slopes(levels: List<Float>): List<Float> {
    val rise = levels.zipWithNext { a, b -> b - a }
    return levels.indices.map { i ->
        val a = rise.getOrNull(i - 1); val b = rise.getOrNull(i)
        // Flat at the ends, where nothing says how it went on.
        if (a == null || b == null || a * b <= 0f) 0f else 2 * a * b / (a + b)
    }
}

/** The height of the line through [levels] at [at], which counts in days and may lie between two. */
internal fun heightAt(levels: List<Float>, slopes: List<Float>, at: Float): Float {
    val i = at.toInt().coerceIn(0, (levels.size - 2).coerceAtLeast(0))
    if (levels.size < 2) return levels.firstOrNull() ?: 0f
    val t = (at - i).coerceIn(0f, 1f); val u = 1 - t
    val a = levels[i]; val b = levels[i + 1]
    return u * u * u * a + 3 * u * u * t * (a + slopes[i] / 3) + 3 * u * t * t * (b - slopes[i + 1] / 3) + t * t * t * b
}

private const val POINTS = 180

/**
 * The listening of a span as a line of [POINTS] heights, whatever number of days it has, so that one span's water can
 * turn into another's. It begins at [from], a part of the width: before that nothing is known, and nothing is drawn.
 */
internal class Swell(val heights: FloatArray, val from: Float) {
    fun at(part: Float) = heights[(part * POINTS).toInt().coerceIn(0, POINTS)]

    /** [part] of the way from this to [to]. */
    fun towards(to: Swell, part: Float) = if (part >= 1f) to else Swell(FloatArray(POINTS + 1) { heights[it] + (to.heights[it] - heights[it]) * part }, from + (to.from - from) * part)

    fun path(x: (Float) -> Float, y: (Float) -> Float, end: Float = 1f): Path = Path().apply {
        val first = (from * POINTS).toInt()
        moveTo(x(from), y(heights[first]))
        for (i in first + 1..(POINTS * end).toInt()) lineTo(x(i / POINTS.toFloat()), y(heights[i]))
    }

    companion object {
        val Flat = Swell(FloatArray(POINTS + 1), 0f)
    }
}

internal fun swellOf(bars: List<Bar>): Swell {
    val first = bars.indexOfFirst { it.known != Known.No }.coerceAtLeast(0)
    val highest = bars.maxOf { it.seconds }.coerceAtLeast(1).toFloat()
    // What isn't known takes the first known height, so the line starts level instead of climbing out of nothing.
    // And what isn't known in the middle lies between its neighbours: it was no silence.
    val levels = bars.indices.map { i ->
        val left = (i downTo first).firstOrNull { bars[it].known != Known.No }
        val right = (i..bars.lastIndex).firstOrNull { bars[it].known != Known.No }
        val a = bars[left ?: right ?: i].seconds; val b = bars[right ?: left ?: i].seconds
        (if (left == null || right == null || left == right) a.toFloat() else a + (b - a) * (i - left) / (right - left).toFloat()) / highest
    }
    val slopes = slopes(levels)
    return Swell(FloatArray(POINTS + 1) { heightAt(levels, slopes, it / POINTS.toFloat() * (bars.size - 1)) }, first / (bars.size - 1).coerceAtLeast(1).toFloat())
}

/** Water with contour lines under its surface, each calmer than the one above, as on Tide's covers. All of them come down to [floor], which is nothing at all. */
internal fun DrawScope.water(swell: Swell, x: (Float) -> Float, top: Float, floor: Float, ink: Color, fill: Color, lines: Int, line: Float, hair: Float) {
    val room = floor - top
    drawPath(swell.path(x, { floor - room * it }).apply { lineTo(x(1f), floor); lineTo(x(swell.from), floor); close() }, Brush.verticalGradient(listOf(fill, fill.copy(alpha = 0f)), startY = top, endY = floor))
    for (i in lines - 1 downTo 0) {
        val t = i / lines.toFloat()
        drawPath(swell.path(x, { floor - room * it * (1 - t) }), ink.copy(alpha = ink.alpha * if (i == 0) 1f else .62f * (1f - t * .88f)), style = Stroke(if (i == 0) line else hair, cap = StrokeCap.Round, join = StrokeJoin.Round))
    }
}
