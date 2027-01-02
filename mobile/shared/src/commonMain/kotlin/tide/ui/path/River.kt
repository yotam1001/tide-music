package tide.ui.path

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.hypot
import kotlin.math.sin

/** A winding line through [stops], which go down the page. Places on it are counted in stops and may lie between two. */
internal class River(private val stops: List<Offset>) {
    val last = (stops.size - 1).toFloat()

    fun at(place: Float): Offset {
        val i = place.toInt().coerceIn(0, stops.size - 2)
        val t = (place - i).coerceIn(0f, 1f)
        val a = stops[i]; val b = stops[i + 1]
        // It leaves and reaches each stop going down, and crosses over in between, clear of the words beside the stops.
        // The two large ends have more beside them, so it turns later after the first and earlier before the last.
        val (from, takes) = if (i == 0) .42f to .52f else if (i == stops.size - 2) .06f to .52f else .16f to .68f
        val over = ((t - from) / takes).coerceIn(0f, 1f).let { it * it * it * (it * (it * 6 - 15) + 10) }
        return Offset(a.x + (b.x - a.x) * over, a.y + (b.y - a.y) * t)
    }

    /** One of the strands the water is made of, [aside] from its middle, between two places. */
    fun strand(path: Path, from: Float, to: Float, aside: Float, sway: Float, turn: Float): Path {
        path.rewind()
        if (to <= from) return path
        val steps = ((to - from) * 26).toInt().coerceAtLeast(2)
        for (i in 0..steps) {
            val place = from + (to - from) * i / steps
            val here = at(place); val on = at((place + .02f).coerceAtMost(last)); val back = at((place - .02f).coerceAtLeast(0f))
            val dx = on.x - back.x; val dy = on.y - back.y
            val long = hypot(dx, dy).coerceAtLeast(.001f)
            // The strands draw together at each stop and lie apart between them.
            val open = .45f + .55f * sin((place - place.toInt()) * PI.toFloat())
            val off = aside * open + sin((place * .9f - turn + aside * .02f) * 2 * PI.toFloat()) * sway
            val x = here.x - dy / long * off; val y = here.y + dx / long * off
            if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        return path
    }
}

/** The water between two places: a soft body with Tide's contour lines in it. */
internal fun DrawScope.flow(river: River, path: Path, from: Float, to: Float, ink: Brush, strength: Float, turn: Float, wide: Float = 1f) {
    if (to - from < .01f) return
    drawPath(river.strand(path, from, to, 0f, 1.5.dp.toPx(), turn), ink, .26f * strength, Stroke(30.dp.toPx() * wide, cap = StrokeCap.Round, join = StrokeJoin.Round))
    for (i in -3..3) {
        val main = i == 0
        drawPath(
            river.strand(path, from, to, i * 5f.dp.toPx() * wide, 2.2.dp.toPx(), turn + i * .07f), ink, (if (main) 1f else .74f - kotlin.math.abs(i) * .13f) * strength,
            Stroke((if (main) 4.6f else 1.5f).dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round),
        )
    }
}
