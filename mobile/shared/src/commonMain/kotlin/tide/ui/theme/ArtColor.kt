package tide.ui.theme

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.compose.asPainter
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import tide.ui.readable
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cbrt
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin

private const val SIDE = 40

/** Loads a small copy of a cover and returns the colour Tide wears for it, or null. */
suspend fun artColor(loader: ImageLoader, context: PlatformContext, url: String): Color? {
    val request = ImageRequest.Builder(context).data(sizedArt(url, 120)).size(SIDE * 2).readable().build()
    val image = (loader.execute(request) as? SuccessResult)?.image ?: return null
    val bitmap = ImageBitmap(SIDE, SIDE)
    val painter = image.asPainter(context)
    CanvasDrawScope().draw(Density(1f), LayoutDirection.Ltr, Canvas(bitmap), Size(SIDE.toFloat(), SIDE.toFloat())) {
        with(painter) { draw(size) }
    }
    val map = bitmap.toPixelMap()
    return mainColor(SIDE * SIDE) { map[it % SIDE, it / SIDE] }
}

/**
 * The hue that fills most of a cover, as strong as it is there, at one set lightness.
 * The same OKLab maths as desktop's `compute_tint_rgb`, so both apps wear one colour for one cover.
 */
fun mainColor(count: Int, pixel: (Int) -> Color): Color? {
    if (count == 0) return null
    val families = Array(36) { DoubleArray(4) }
    var lit = 0
    for (i in 0 until count) {
        val (lightness, a, b) = toOklab(pixel(i))
        if (lightness <= .22) continue // Borders and shadows are on most covers.
        lit++
        val chroma = hypot(a, b)
        if (chroma <= .03) continue
        val weight = min(chroma, .16)
        val family = families[((hue(a, b) / 10).toInt()) % 36]
        family[0] += a * weight; family[1] += b * weight; family[2] += weight; family[3] += 1.0
    }
    fun near(centre: Int, offset: Int) = families[(centre + 36 + offset - 2) % 36]
    val shares = doubleArrayOf(.25, .7, 1.0, .7, .25)
    val best = families.indices.maxBy { centre -> shares.indices.sumOf { near(centre, it)[2] * shares[it] } }
    val sum = DoubleArray(4)
    for (offset in 0 until 5) for (k in 0 until 4) sum[k] += near(best, offset)[k]
    val share = sum[3] / maxOf(lit, 1)
    if (share < .05) return Color(117, 117, 120) // A logo or sticker is not the cover's colour.
    val a = sum[0] / sum[2]; val b = sum[1] / sum[2]
    val chroma = min(hypot(a, b) * 1.3 * min(share / .18, 1.0).pow(.6), .13)
    var hue = hue(a, b)
    // Yellow turns olive when it is dark, so it leans to gold or to green.
    if (hue in 80.0..<114.0) hue = 72 + (hue - 80) * .18 else if (hue in 114.0..<130.0) hue = 130 + (hue - 114) * .4
    val angle = hue * PI / 180
    return fromOklab(.62, chroma * cos(angle), chroma * sin(angle))
}

private fun hue(a: Double, b: Double) = ((atan2(b, a) * 180 / PI) % 360 + 360) % 360

private fun toOklab(c: Color): Triple<Double, Double, Double> {
    fun lin(v: Float) = if (v <= .04045f) v / 12.92 else ((v + .055) / 1.055).pow(2.4)
    val r = lin(c.red); val g = lin(c.green); val b = lin(c.blue)
    val l = cbrt(.4122214708 * r + .5363325363 * g + .0514459929 * b)
    val m = cbrt(.2119034982 * r + .6806995451 * g + .1073969566 * b)
    val s = cbrt(.0883024619 * r + .2817188376 * g + .6299787005 * b)
    return Triple(
        .2104542553 * l + .7936177850 * m - .0040720468 * s,
        1.9779984951 * l - 2.4285922050 * m + .4505937099 * s,
        .0259040371 * l + .7827717662 * m - .8086757660 * s,
    )
}

private fun fromOklab(lightness: Double, a: Double, b: Double): Color {
    val l = (lightness + .3963377774 * a + .2158037573 * b).pow(3)
    val m = (lightness - .1055613458 * a - .0638541728 * b).pow(3)
    val s = (lightness - .0894841775 * a - 1.2914855480 * b).pow(3)
    fun gamma(v: Double) = (if (v <= .0031308) v * 12.92 else 1.055 * v.pow(1 / 2.4) - .055).coerceIn(0.0, 1.0).toFloat()
    return Color(
        gamma(4.0767416621 * l - 3.3077115913 * m + .2309699292 * s),
        gamma(-1.2684380046 * l + 2.6097574011 * m - .3413193965 * s),
        gamma(-.0041960863 * l - .7034186147 * m + 1.7076147010 * s),
    )
}

private val SizeWh = Regex("=w\\d+-h\\d+")
private val SizeS = Regex("=s\\d+")

/** Asks Google's image host for a copy near the size drawn. Few sizes, so copies are shared between screens. */
fun sizedArt(url: String, px: Int): String {
    val side = when { px <= 120 -> 120; px <= 240 -> 240; px <= 544 -> 544; else -> 1080 }
    return when {
        SizeWh.containsMatchIn(url) -> url.replace(SizeWh, "=w$side-h$side")
        "googleusercontent" in url || "ggpht" in url -> url.replace(SizeS, "=s$side")
        else -> url
    }
}
