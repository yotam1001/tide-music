package tide.ui.path

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.hypot
import kotlin.math.sqrt

/**
 * A smooth way through any [points]: Tide's own bends, or the shape of a real road. Between them runs a true curve
 * (centripetal Catmull-Rom, which never loops), cut into even steps, so that a part of its length is a part of the way.
 * [soft] is how far, in pixels, corners are rounded: what is drawn beside the line must fit inside its bends.
 */
internal class Course(points: List<Offset>, soft: Float) {
    private val xs = FloatArray(STEPS + 1)
    private val ys = FloatArray(STEPS + 1)
    /** How sharply it bends at each step: one over the radius, positive to the right of the way. */
    private val bend = FloatArray(STEPS + 1)
    val length: Float

    init {
        val clean = points.filterIndexed { i, p -> i == 0 || (p - points[i - 1]).getDistance() > .01f }
        require(clean.size >= 2) { "A way needs two places" }
        even(curve(clean))
        // Rounding pulls a bend inwards a little and leaves the ends where they are.
        val step = measured() / STEPS
        val reach = ceil(soft / step).toInt().coerceIn(0, STEPS / 8)
        if (reach > 0) repeat(3) { blur(xs, reach); blur(ys, reach) }
        even(List(STEPS + 1) { Offset(xs[it], ys[it]) })
        length = measured()
        for (i in 1 until STEPS) {
            val ax = xs[i] - xs[i - 1]; val ay = ys[i] - ys[i - 1]; val bx = xs[i + 1] - xs[i]; val by = ys[i + 1] - ys[i]
            bend[i] = (ax * by - ay * bx) / (hypot(ax, ay) * hypot(bx, by) * (length / STEPS)).coerceAtLeast(1e-6f)
        }
        bend[0] = bend[1]; bend[STEPS] = bend[STEPS - 1]
        blur(bend, 6)
    }

    private fun measured(): Float { var sum = 0f; for (i in 1..STEPS) sum += hypot(xs[i] - xs[i - 1], ys[i] - ys[i - 1]); return sum }

    private fun curve(points: List<Offset>): List<Offset> = buildList {
        for (i in 0 until points.lastIndex) {
            val b = points[i]; val c = points[i + 1]
            val a = points.getOrElse(i - 1) { b + (b - c) }; val d = points.getOrElse(i + 2) { c + (c - b) }
            val t1 = sqrt((b - a).getDistance()); val t2 = t1 + sqrt((c - b).getDistance()); val t3 = t2 + sqrt((d - c).getDistance())
            val cuts = (STEPS / points.lastIndex).coerceIn(6, 120)
            for (k in 0 until cuts) {
                val t = t1 + (t2 - t1) * k / cuts
                fun mix(p: Offset, q: Offset, from: Float, to: Float) = if (to - from < 1e-4f) p else p * ((to - t) / (to - from)) + q * ((t - from) / (to - from))
                val ab = mix(a, b, 0f, t1); val bc = mix(b, c, t1, t2); val cd = mix(c, d, t2, t3)
                add(mix(mix(ab, bc, 0f, t2), mix(bc, cd, t1, t3), t1, t2))
            }
        }
        add(points.last())
    }

    /** Puts [STEPS] places on [line], all equally far apart. */
    private fun even(line: List<Offset>) {
        val far = FloatArray(line.size)
        for (i in 1 until line.size) far[i] = far[i - 1] + (line[i] - line[i - 1]).getDistance()
        var at = 0
        for (i in 0..STEPS) {
            val want = far.last() * i / STEPS
            while (at < line.size - 2 && far[at + 1] < want) at++
            val t = ((want - far[at]) / (far[at + 1] - far[at]).coerceAtLeast(1e-6f)).coerceIn(0f, 1f)
            xs[i] = line[at].x + (line[at + 1].x - line[at].x) * t; ys[i] = line[at].y + (line[at + 1].y - line[at].y) * t
        }
    }

    /** A running mean that grows shorter towards the ends, which so stay in place. */
    private fun blur(values: FloatArray, reach: Int) {
        val sum = FloatArray(values.size + 1)
        for (i in values.indices) sum[i + 1] = sum[i] + values[i]
        for (i in values.indices) { val r = minOf(reach, i, values.lastIndex - i); values[i] = (sum[i + r + 1] - sum[i - r]) / (2 * r + 1) }
    }

    private fun read(values: FloatArray, part: Float): Float {
        val at = part.coerceIn(0f, 1f) * STEPS; val i = at.toInt().coerceAtMost(STEPS - 1)
        return values[i] + (values[i + 1] - values[i]) * (at - i)
    }

    /** The place [part] of the way along, or [aside] to the right of it, but never past the middle of a bend. */
    fun at(part: Float, aside: Float = 0f): Offset {
        val here = Offset(read(xs, part), read(ys, part))
        if (aside == 0f) return here
        val way = heading(part)
        val sharp = read(bend, part)
        // Screens count downwards, so a turn to the right has its middle on the right, where [aside] is positive.
        val out = if (sharp * aside > 0f) (.92f / abs(sharp)).let { most -> val far = abs(aside) / most; (if (far < .6f) far else .6f + .4f * (1 - kotlin.math.exp(-(far - .6f) / .4f))) * most } * (if (aside < 0) -1 else 1) else aside
        return Offset(here.x - way.y * out, here.y + way.x * out)
    }

    /** Which way it goes there, as a step of length one. */
    fun heading(part: Float): Offset {
        val i = (part.coerceIn(0f, 1f) * STEPS).toInt()
        val a = (i - 2).coerceAtLeast(0); val b = (i + 2).coerceAtMost(STEPS)
        val dx = xs[b] - xs[a]; val dy = ys[b] - ys[a]; val long = hypot(dx, dy).coerceAtLeast(1e-6f)
        return Offset(dx / long, dy / long)
    }

    /** Draws along the way from [from] to [to], [aside] of its middle. Smooth through every step, never a corner. */
    fun strand(path: Path, from: Float, to: Float, join: Boolean = false, aside: (Float) -> Float) {
        val count = ceil(abs(to - from) * STEPS / 2).toInt().coerceAtLeast(3)
        var before = at(from, aside(from))
        if (join) path.lineTo(before.x, before.y) else path.moveTo(before.x, before.y)
        for (i in 1..count) {
            val part = from + (to - from) * i / count
            val next = at(part, aside(part))
            path.quadraticTo(before.x, before.y, (before.x + next.x) / 2, (before.y + next.y) / 2)
            before = next
        }
        path.lineTo(before.x, before.y)
    }

    /** The whole body of a river between two parts of the way; [half] is half its width there. */
    fun body(path: Path, from: Float, to: Float, half: (Float) -> Float) {
        path.rewind()
        if (to <= from) return
        strand(path, from, to) { half(it) }
        strand(path, to, from, join = true) { -half(it) }
        path.close()
    }

    /** The part of the way nearest to [finger]. */
    fun nearest(finger: Offset): Float {
        var best = 0; var least = Float.MAX_VALUE
        for (i in 0..STEPS) { val dx = xs[i] - finger.x; val dy = ys[i] - finger.y; val far = dx * dx + dy * dy; if (far < least) { least = far; best = i } }
        return best / STEPS.toFloat()
    }

    companion object { private const val STEPS = 480 }
}
