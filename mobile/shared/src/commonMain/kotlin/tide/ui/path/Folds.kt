package tide.ui.path

import androidx.compose.ui.graphics.Color
import kotlin.math.pow

internal fun between(a: Float, b: Float, part: Float) = a + (b - a) * part

/**
 * Where everything stands between folded (0) and unfolded (1), in pixels: the first cover above, one band for each song
 * under it, and the last cover below. Each edge goes straight from its one place to its other, so the bands always
 * touch, and wherever the movement is stopped the screen is whole.
 */
internal class Folds(
    val high: Float,
    /** One song folded, and the least it needs unfolded. */
    val stripe: Float, private val least: Float, private val most: Float,
    /** What the two covers keep when everything is unfolded. */
    private val head: Float, private val foot: Float,
    val count: Int,
) {
    private val room = high - head - foot
    /** One song unfolded: all of them fit while there is enough room for a name and a finger. */
    val band = if (count == 0) least else if (room / count >= least) (room / count).coerceAtMost(most) else {
        // Where they don't all fit, half of one shows that there is more.
        val whole = kotlin.math.floor(room / least - .5f).coerceAtLeast(0f)
        maxOf(least, room / (whole + .5f))
    }
    /** How far the bands can be scrolled where they don't all fit. */
    val spare = (band * count - room).coerceAtLeast(0f)
    private val left = (room - band * count).coerceAtLeast(0f)
    val openTop = head + left * .45f
    val openBottom = high - foot - left * .55f

    /** The middle of the folded stripes is a little above the middle of the screen: the last cover also carries the button. */
    private val centre = high * .468f

    /** [there] is how much of each band is there yet; [slack] is empty room in the middle, before the band at [split]. */
    fun top(part: Float, there: Float, slack: Float) = between(centre - (there * stripe + slack) / 2, openTop, part)
    fun bottom(part: Float, there: Float, slack: Float) = between(centre + (there * stripe + slack) / 2, openBottom, part)

    /** The upper edge of a band with [before] bands above it, out of [there]. */
    fun edge(part: Float, before: Float, there: Float, slack: Float, late: Boolean, scrolled: Float) =
        between(centre - (there * stripe + slack) / 2 + before * stripe + if (late) slack else 0f, openTop + before * band - scrolled, part)

    fun tall(part: Float, there: Float) = between(stripe, band, part) * there

    /** How far a finger goes for the whole way: about as far as the edge it pulls. */
    val travel = ((openBottom - openTop - count * stripe) / 2).coerceAtLeast(stripe * 4)
}

private fun linear(v: Float): Double = if (v <= .04045f) v / 12.92 else ((v + .055) / 1.055).pow(2.4)
internal fun light(c: Color) = .2126 * linear(c.red) + .7152 * linear(c.green) + .0722 * linear(c.blue)

/** As little black over [picture] as white letters need on its lightest part. */
internal fun dimFor(picture: List<Color>, contrast: Double = 3.4): Float {
    val lightest = picture.maxByOrNull(::light) ?: return 0f
    var dim = 0f
    // Without more being asked 3.4 to 1: large bold letters need 3.
    while (dim < .8f && 1.05 / (light(Color(lightest.red * (1 - dim), lightest.green * (1 - dim), lightest.blue * (1 - dim))) + .05) < contrast) dim += .02f
    return dim
}
