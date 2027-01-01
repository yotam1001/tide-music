package tide.ui.theme

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.Mutex
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.ImageShader
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Paint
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
suspend fun artColor(loader: ImageLoader, context: PlatformContext, url: String): Color? = withContext(artWork) {
    val map = smallCopy(loader, context, url, SIDE)?.toPixelMap() ?: return@withContext null
    mainColor(SIDE * SIDE) { map[it % SIDE, it / SIDE] }
}

/**
 * Small copies of covers, shared by everything that takes colours from them: one load and one decode per
 * cover instead of one for each use. 48 of them weigh about 300 KB.
 */
private val copies = LinkedHashMap<String, ImageBitmap>()
private val copying = Mutex()

/** Where covers are worked on. Renders in tests stay on one thread. */
internal var artWork: CoroutineDispatcher = Dispatchers.Default

private suspend fun smallCopy(loader: ImageLoader, context: PlatformContext, url: String, side: Int): ImageBitmap? {
    val key = "$side $url"
    copying.withLock { copies.remove(key)?.let { copies[key] = it; return it } }
    val request = ImageRequest.Builder(context).data(sizedArt(url, 120)).size(SIDE * 2).readable().build()
    val image = (loader.execute(request) as? SuccessResult)?.image ?: return null
    fun copy(to: Int) = ImageBitmap(to, to).also { bitmap ->
        val painter = image.asPainter(context)
        CanvasDrawScope().draw(Density(1f), LayoutDirection.Ltr, Canvas(bitmap), Size(to.toFloat(), to.toFloat())) { with(painter) { draw(size) } }
    }
    // Both sizes at once: whoever wants a cover's colour usually wants its soft picture next.
    val made = listOf(SIDE, SOFT).associate { "$it $url" to copy(it) }
    copying.withLock { copies += made; while (copies.size > 96) copies.remove(copies.keys.first()) }
    return made[key]
}

private const val SOFT = 24

/**
 * A cover far out of focus, as a tiny picture to be stretched over the screen. Blurring 576 pixels once
 * costs nothing while the player is open, and works on phones without blur effects.
 */
suspend fun softArt(loader: ImageLoader, context: PlatformContext, url: String): ImageBitmap? = withContext(artWork) {
    val map = smallCopy(loader, context, url, SOFT)?.toPixelMap() ?: return@withContext null
    var at = Array(SOFT * SOFT) { map[it % SOFT, it / SOFT].let { c -> floatArrayOf(c.red, c.green, c.blue) } }
    repeat(3) {
        for (down in listOf(false, true)) at = Array(SOFT * SOFT) { i ->
            val x = i % SOFT; val y = i / SOFT
            val sum = FloatArray(3)
            for (step in -3..3) {
                val from = at[if (down) (y + step).coerceIn(0, SOFT - 1) * SOFT + x else y * SOFT + (x + step).coerceIn(0, SOFT - 1)]
                for (k in 0..2) sum[k] += from[k] / 7
            }
            sum
        }
    }
    ImageBitmap(SOFT, SOFT).also { bitmap ->
        val canvas = Canvas(bitmap); val paint = Paint()
        at.forEachIndexed { i, c ->
            val x = (i % SOFT).toFloat(); val y = (i / SOFT).toFloat()
            // Averaging greys colours out; this puts some of it back.
            val grey = (c[0] + c[1] + c[2]) / 3
            fun rich(v: Float) = (grey + (v - grey) * 1.35f).coerceIn(0f, 1f)
            paint.color = Color(rich(c[0]), rich(c[1]), rich(c[2])); canvas.drawRect(x, y, x + 1, y + 1, paint)
        }
    }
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

/** What the lyrics page is lit by: a cover out of focus, whole and as a disc that fades to nothing, and how bright it is. */
class Pool(val sheet: ImageBitmap, val disc: ImageBitmap, val bright: Float)

suspend fun pool(loader: ImageLoader, context: PlatformContext, url: String): Pool? {
    val soft = softArt(loader, context, url) ?: return null
    return withContext(artWork) {
        val side = 96
        fun copy(round: Boolean) = ImageBitmap(side, side).also { bitmap ->
            CanvasDrawScope().draw(Density(1f), LayoutDirection.Ltr, Canvas(bitmap), Size(side.toFloat(), side.toFloat())) {
                drawImage(soft, dstSize = IntSize(side, side), filterQuality = FilterQuality.High)
                if (round) drawRect(Brush.radialGradient(0f to Color.Black, .35f to Color.Black.copy(alpha = .86f), .72f to Color.Black.copy(alpha = .30f), 1f to Color.Transparent, radius = side / 2f), blendMode = BlendMode.DstIn)
            }
        }
        val map = soft.toPixelMap()
        val bright = (0 until SOFT * SOFT).map { map[it % SOFT, it / SOFT] }.map { .2126f * it.red + .7152f * it.green + .0722f * it.blue }.average().toFloat()
        Pool(copy(false), copy(true), bright)
    }
}

private const val TALL = 56

/**
 * A screen-shaped continuation of a cover that sits [top] of the way down and is [tall] of the screen high:
 * its own edge colours carried upwards, and downwards into its main colour, all out of focus.
 * So the artwork seems to fill the screen, and a black cover still gets a page with some colour in it.
 */
suspend fun extendedArt(loader: ImageLoader, context: PlatformContext, url: String, top: Float, tall: Float): ImageBitmap? = withContext(artWork) {
    val map = smallCopy(loader, context, url, SOFT)?.toPixelMap() ?: return@withContext null
    val last = SOFT - 1
    fun at(x: Int, y: Int) = map[x.coerceIn(0, last), y.coerceIn(0, last)].let { floatArrayOf(it.red, it.green, it.blue) }
    fun blend(a: FloatArray, b: FloatArray, t: Float) = FloatArray(3) { a[it] * (1 - t) + b[it] * t }
    val main = mainColor(SOFT * SOFT) { map[it % SOFT, it / SOFT] } ?: Color(.4f, .4f, .42f)
    val deep = floatArrayOf(main.red * .62f, main.green * .62f, main.blue * .62f)
    var rows = Array(SOFT * TALL) { i ->
        val x = i % SOFT
        val here = (i / SOFT + .5f) / TALL
        when {
            here < top -> blend(at(x, 0), at(x, 1), .5f)
            here < top + tall -> at(x, ((here - top) / tall * SOFT).toInt())
            else -> blend(blend(at(x, last), at(x, last - 1), .5f), deep, (.25f + (here - top - tall) / (1f - top - tall).coerceAtLeast(.01f) * 1.1f).coerceAtMost(.88f))
        }
    }
    repeat(2) {
        for (down in listOf(false, true)) rows = Array(SOFT * TALL) { i ->
            val x = i % SOFT; val y = i / SOFT
            val reach = if (down) 2 else 3
            val sum = FloatArray(3)
            for (step in -reach..reach) {
                val from = rows[if (down) (y + step).coerceIn(0, TALL - 1) * SOFT + x else y * SOFT + (x + step).coerceIn(0, last)]
                for (k in 0..2) sum[k] += from[k] / (reach * 2 + 1)
            }
            sum
        }
    }
    ImageBitmap(SOFT, TALL).also { bitmap ->
        val canvas = Canvas(bitmap); val paint = Paint()
        rows.forEachIndexed { i, c ->
            val x = (i % SOFT).toFloat(); val y = (i / SOFT).toFloat()
            // White text has to stand on this, so a white cover turns to a mid grey where it runs on.
            val bright = .2126f * c[0] + .7152f * c[1] + .0722f * c[2]
            val keep = if (bright > .50f) .50f / bright else 1f
            paint.color = Color((c[0] * keep).coerceIn(0f, 1f), (c[1] * keep).coerceIn(0f, 1f), (c[2] * keep).coerceIn(0f, 1f)); canvas.drawRect(x, y, x + 1, y + 1, paint)
        }
    }
}

/**
 * Fine grain, a few levels strong. Slow gradients between dark colours have too few steps on a screen and show
 * as rings; a little noise hides the steps, and gives the page some tooth.
 */
val Grain: Brush by lazy {
    val side = 96
    val bitmap = ImageBitmap(side, side)
    val canvas = Canvas(bitmap); val paint = Paint()
    val random = kotlin.random.Random(7)
    for (y in 0 until side) for (x in 0 until side) {
        val level = random.nextInt(-9, 10)
        paint.color = (if (level < 0) Color.Black else Color.White).copy(alpha = kotlin.math.abs(level) / 255f)
        canvas.drawRect(x.toFloat(), y.toFloat(), x + 1f, y + 1f, paint)
    }
    ShaderBrush(ImageShader(bitmap, TileMode.Repeated, TileMode.Repeated))
}

private val SizeWh = Regex("=w\\d+-h\\d+")
private val SizeS = Regex("=s\\d+")

/** Asks Google's image host for a copy near the size drawn. Few sizes, so copies are shared between screens. [ratio] is width over height. */
fun sizedArt(url: String, px: Int, ratio: Float = 1f): String {
    val side = when { px <= 120 -> 120; px <= 240 -> 240; px <= 544 -> 544; px <= 1080 -> 1080; else -> 1440 }
    return when {
        SizeWh.containsMatchIn(url) -> url.replace(SizeWh, "=w$side-h${(side / ratio).toInt()}")
        "googleusercontent" in url || "ggpht" in url -> url.replace(SizeS, "=s$side")
        else -> url
    }
}

private val VideoStill = Regex("^https://i\\.ytimg\\.com/vi(?:_webp)?/([\\w-]{11})/")

/** The largest still of a music video, for where it is shown large. Not every video has one. */
fun largestStill(url: String): String? = VideoStill.find(url)?.let { "https://i.ytimg.com/vi/${it.groupValues[1]}/maxresdefault.jpg" }
