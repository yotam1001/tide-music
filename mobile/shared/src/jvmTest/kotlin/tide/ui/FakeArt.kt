package tide.ui

import androidx.compose.ui.graphics.asSkiaBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import coil3.Image
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.SingletonImageLoader
import coil3.Uri
import coil3.annotation.DelicateCoilApi
import coil3.asImage
import coil3.decode.DataSource
import coil3.fetch.Fetcher
import coil3.fetch.ImageFetchResult
import kotlinx.coroutines.Dispatchers
import java.awt.BasicStroke
import java.awt.Color
import java.awt.GradientPaint
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.geom.Ellipse2D
import java.awt.geom.Path2D
import java.awt.image.BufferedImage
import java.awt.image.ConvolveOp
import java.awt.image.Kernel
import java.util.Random
import kotlin.math.sin

/** Covers drawn in code for renders: hills, water, blurred light and plain shapes. No real album art. */
object FakeArt {
    private val made = HashMap<Int, Image>()

    @OptIn(DelicateCoilApi::class)
    fun install() = SingletonImageLoader.setUnsafe(
        ImageLoader.Builder(PlatformContext.INSTANCE).coroutineContext(Dispatchers.Unconfined).components {
            add(Fetcher.Factory<Uri> { data, _, _ ->
                if (data.scheme != "art") null
                else if (data.authority == "broken") Fetcher { error("offline") }
                else Fetcher { ImageFetchResult(image(data.authority!!.toInt()), false, DataSource.MEMORY) }
            })
        }.build(),
    )

    private fun image(n: Int): Image = made.getOrPut(n) { draw(n).toComposeImageBitmap().asSkiaBitmap().asImage() }

    private val palettes = listOf(
        listOf(0xF2C38B, 0xC9704A, 0x5B2E3A, 0x1E1626), listOf(0xBFD7E0, 0x6C93A8, 0x2E4C60, 0x12202B), listOf(0xF6E3C3, 0xE0A15A, 0x9C4B30, 0x2E1917),
        listOf(0xCBE0C4, 0x6FA37E, 0x2C5B4B, 0x0F2522), listOf(0xE8C9DA, 0xB86C95, 0x5A2F5E, 0x1C1230), listOf(0xE6E3DD, 0xA7A39C, 0x56534F, 0x1A1918),
        listOf(0xFBD98A, 0xEE8A4A, 0xB0413E, 0x31152A), listOf(0xA9D9DF, 0x3E9AA8, 0x1B5566, 0x0B2230),
    )

    private fun draw(n: Int): BufferedImage {
        val s = 640
        val random = Random(n * 7919L + 13)
        val p = palettes[n % palettes.size].map(::Color)
        var image = BufferedImage(s, s, BufferedImage.TYPE_INT_RGB)
        val g = image.createGraphics().apply { setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON) }
        g.paint = GradientPaint(0f, 0f, p[0], s * .3f, s.toFloat(), p[1]); g.fillRect(0, 0, s, s)
        when (n % 4) {
            0 -> {
                g.color = Color(255, 244, 226, 210); val r = 60 + random.nextInt(50); g.fill(Ellipse2D.Double(120.0 + random.nextInt(320), 90.0 + random.nextInt(90), r * 2.0, r * 2.0))
                for (layer in 0..4) ridge(g, s, .42f + layer * .12f, 70f - layer * 8, mix(p[1], p[3], layer / 4f), random)
            }
            1 -> { repeat(9) { g.color = alpha(p[random.nextInt(4)], 150); val r = 120 + random.nextInt(220); g.fill(Ellipse2D.Double(random.nextInt(s) - r / 2.0, random.nextInt(s) - r / 2.0, r * 1.0, r * 1.0)) }; repeat(5) { image = blur(image) } }
            2 -> {
                g.color = p[2]; g.fillRect(0, (s * .58).toInt(), s, s)
                for (i in 0..26) { g.color = alpha(p[if (i % 3 == 0) 0 else 1], 120); g.stroke = BasicStroke(1.5f + i * .18f); val y = s * .6 + i * i * .42 + 4; g.drawLine(random.nextInt(s / 2), y.toInt(), s / 2 + random.nextInt(s / 2), y.toInt()) }
                g.color = p[3]; val x = 150 + random.nextInt(300); g.fillRect(x, 190, 46, (s * .58).toInt() - 190); g.fillRect(x + 62, 260, 90, (s * .58).toInt() - 260)
            }
            else -> {
                g.color = p[2]; g.fill(Ellipse2D.Double(90.0, 90.0, 460.0, 460.0)); g.color = p[0]; g.fill(Ellipse2D.Double(200.0 + random.nextInt(80), 150.0, 270.0, 270.0))
                g.color = p[3]; g.fillRect(0, 430 + random.nextInt(60), s, s)
            }
        }
        for (i in 0 until 52000) { val x = random.nextInt(s); val y = random.nextInt(s); val d = random.nextInt(25) - 12; val c = Color(image.getRGB(x, y)); image.setRGB(x, y, Color((c.red + d).coerceIn(0, 255), (c.green + d).coerceIn(0, 255), (c.blue + d).coerceIn(0, 255)).rgb) }
        return image
    }

    private fun ridge(g: Graphics2D, s: Int, height: Float, swing: Float, color: Color, random: Random) {
        val a = random.nextDouble() * 6; val b = 1.2 + random.nextDouble() * 2
        val path = Path2D.Double().apply { moveTo(0.0, s.toDouble()); for (x in 0..s step 8) lineTo(x.toDouble(), s * height + swing * (sin(a + b * x / 130.0) * .6 + sin(a * 2 + x / 47.0) * .25 + random.nextDouble() * .06)); lineTo(s.toDouble(), s.toDouble()); closePath() }
        g.color = color; g.fill(path)
    }

    private fun blur(from: BufferedImage): BufferedImage { val small = BufferedImage(160, 160, BufferedImage.TYPE_INT_RGB); small.createGraphics().apply { setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR); drawImage(from, 0, 0, 160, 160, null) }
        val out = ConvolveOp(Kernel(9, 9, FloatArray(81) { 1 / 81f }), ConvolveOp.EDGE_NO_OP, null).filter(small, null)
        return BufferedImage(from.width, from.height, BufferedImage.TYPE_INT_RGB).also { it.createGraphics().apply { setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC); drawImage(out, 0, 0, from.width, from.height, null) } } }
    private fun mix(a: Color, b: Color, t: Float) = Color((a.red + (b.red - a.red) * t).toInt(), (a.green + (b.green - a.green) * t).toInt(), (a.blue + (b.blue - a.blue) * t).toInt())
    private fun alpha(c: Color, a: Int) = Color(c.red, c.green, c.blue, a)
}
