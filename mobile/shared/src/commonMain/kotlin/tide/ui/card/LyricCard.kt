package tide.ui.card

import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.SingletonImageLoader
import coil3.compose.LocalPlatformContext
import coil3.compose.asPainter
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import coil3.size.Scale
import tide.model.Track
import tide.ui.parts.ArtFill
import tide.ui.parts.Cover
import tide.ui.parts.Words
import tide.ui.parts.patiently
import tide.ui.player.softEdges
import tide.ui.player.stillWater
import tide.ui.readable
import tide.ui.state.CardLook
import tide.ui.state.CardShape
import tide.ui.theme.*

/** Everything a card takes from the song's cover, loaded before the card is drawn: a shared picture can't fill in later. */
internal class CardLight(val cover: Painter? = null, val small: Painter? = null, val pool: Pool? = null, val below: ImageBitmap? = null, val colour: Color? = null) {
    val zoom = cover?.let(::pastFrame) ?: 1f
}

/** Null while the cover is on its way. Without a connection the card does with Tide's own art until there is one. */
@Composable
internal fun rememberCardLight(url: String?): CardLight? {
    val context = LocalPlatformContext.current
    var light by remember(url) { mutableStateOf(if (url == null) CardLight() else null) }
    LaunchedEffect(url) {
        if (url == null) return@LaunchedEffect
        val loader = SingletonImageLoader.get(context)
        light = cardLight(loader, context, url) ?: CardLight()
        if (light?.cover == null) patiently { cardLight(loader, context, url) }?.let { light = it }
    }
    return light
}

/** A picture ready to be drawn into another, or null without a connection. */
internal suspend fun cardPicture(loader: ImageLoader, context: PlatformContext, address: String, side: Int): Painter? {
    // Readable, because some phones can't draw their fast kind of bitmap into a picture.
    val request = ImageRequest.Builder(context).data(address).size(side).scale(Scale.FILL).readable().build()
    return (loader.execute(request) as? SuccessResult)?.image?.asPainter(context, FilterQuality.Medium)
}

private suspend fun cardLight(loader: ImageLoader, context: PlatformContext, url: String): CardLight? {
    suspend fun load(address: String, side: Int) = cardPicture(loader, context, address, side)
    val cover = listOfNotNull(largestStill(url), sizedArt(url, 1080), url).distinct().firstNotNullOfOrNull { load(it, 1080) } ?: return null
    return CardLight(cover, load(sizedArt(url, 240), 160), pool(loader, context, url), extendedArt(loader, context, url, 0f, CardShape.Square.high / CardShape.Story.high.toFloat()), artColor(loader, context, url))
}

/** A card is drawn on a page 360 wide, three pixels to each, whatever the phone and its text size. */
internal const val CARD_WIDE = 360
internal val CardDensity = Density(3f, 1f)
internal val CardShape.pixels get() = IntSize(CARD_WIDE * 3, high * 3)

private val Side = 28.dp
private val Measure = CARD_WIDE.dp - Side * 2
/** Stories have the app's own buttons over their top and bottom. */
private val Story = PaddingValues(start = Side, end = Side, top = 80.dp, bottom = 92.dp)
private val Square = PaddingValues(Side)

/** [lines] as a picture. Goes on a page of [CardShape.pixels] at [CardDensity]. */
@Composable
internal fun LyricCard(track: Track, lines: List<String>, look: CardLook, shape: CardShape, light: CardLight) {
    val direction = if (rightToLeft(lines)) LayoutDirection.Rtl else LayoutDirection.Ltr
    CompositionLocalProvider(LocalLayoutDirection provides direction, LocalDensity provides CardDensity) {
        when (look) {
            CardLook.Blur -> BlurCard(track, lines, shape, light)
            CardLook.Paper -> PaperCard(track, lines, shape, light)
            CardLook.Cover -> CoverCard(track, lines, shape, light)
        }
    }
}

private val White = Color(0xFFFDFBF9)

/** The lyrics page, held still: the words large over the cover's colours. */
@Composable
private fun BlurCard(track: Track, lines: List<String>, shape: CardShape, light: CardLight) {
    val story = shape == CardShape.Story
    val ground = lyricsPalette(light.colour).window
    val water = remember(light, shape) { light.pool?.let { stillWater(it, ground, light.colour, 90, 90 * shape.high / CARD_WIDE) } }
    Column(Modifier.fillMaxSize().drawBehind { drawWater(water, ground) }.padding(if (story) Story else Square), if (story) Arrangement.Center else Arrangement.SpaceBetween) {
        VerseText(lines, White, if (story) 370.dp else 228.dp, if (story) 42 else 44)
        Credit(track, light, White, small = true, Modifier.padding(top = if (story) 34.dp else 20.dp))
    }
}

private fun DrawScope.drawWater(water: ImageBitmap?, ground: Color) {
    if (water == null) drawRect(ground) else drawImage(water, dstSize = IntSize(size.width.toInt() + 1, size.height.toInt() + 1), filterQuality = FilterQuality.High)
    drawRect(Grain)
}

/** A printed page: the cover's colour as paper and as ink, and in a story the cover itself above the words. */
@Composable
private fun PaperCard(track: Track, lines: List<String>, shape: CardShape, light: CardLight) {
    val story = shape == CardShape.Story
    val (paper, ink) = paperAndInk(light.colour)
    Column(Modifier.fillMaxSize().drawBehind { drawRect(paper) }.padding(if (story) Story else Square), if (story) Arrangement.Center else Arrangement.SpaceBetween) {
        if (story) {
            val measurer = rememberTextMeasurer(0)
            val style = Tide.type.lyric
            val right = LocalLayoutDirection.current == LayoutDirection.Rtl
            // Few words leave room for a large cover; many take it back.
            val side = remember(lines, style, right) { Covers.firstOrNull { measurer.verse(lines, style, PaperRoom - it, 34, right).size >= 23 } ?: Covers.last() }
            Sleeve(track, light.cover, light.zoom, side, 6.dp)
            Spacer(Modifier.height(26.dp))
            VerseText(lines, ink, PaperRoom - side, 34)
        } else VerseText(lines, ink, 228.dp, 44)
        Credit(track, light, ink, small = !story, Modifier.padding(top = if (story) 24.dp else 20.dp))
    }
}

private val Covers = listOf(Measure, 244.dp, 188.dp, 136.dp)
/** What a story's cover and words share, once a title over two rows has had its room. */
private val PaperRoom = 360.dp

internal fun paperAndInk(art: Color?): Pair<Color, Color> {
    val hue = art ?: Color(0xFFB0506F)
    return hue.mix(Color(0xFFFFFDF8), .22f) to hue.mix(Color(0xFF0C0A0B), .34f)
}

/** The cover from edge to edge, running on in its own colours under the words as it does in the player. */
@Composable
private fun CoverCard(track: Track, lines: List<String>, shape: CardShape, light: CardLight) {
    val story = shape == CardShape.Story
    val ground = lyricsPalette(light.colour).window
    Box(Modifier.fillMaxSize().drawBehind { drawWater(light.below, ground) }) {
        Sleeve(track, light.cover, light.zoom, CARD_WIDE.dp, 0.dp, if (story) Modifier.softEdges(0.dp, 120.dp) else Modifier.sunk())
        Column(Modifier.align(Alignment.BottomStart).fillMaxWidth().shaded(light.pool?.bright ?: .4f).padding(start = Side, end = Side, bottom = if (story) 92.dp else Side)) {
            VerseText(lines, White, if (story) 250.dp else 220.dp, if (story) 36 else 30)
            Credit(track, light, White, small = false, Modifier.padding(top = if (story) 24.dp else 16.dp))
        }
    }
}

/** A square has no room under the cover, so its lower half sinks into the colours; small words are lost on a busy cover. */
private fun Modifier.sunk() = graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }.drawWithContent {
    drawContent()
    drawRect(Brush.verticalGradient(.30f to Color.Black, .55f to Color.Black.copy(alpha = .52f), .80f to Color.Transparent), blendMode = BlendMode.DstIn)
}

/** Darkens what lies under the words, and only that: it begins a little above them, however many there are. */
private fun Modifier.shaded(bright: Float) = drawBehind {
    val above = 170.dp.toPx()
    val dark = .40f + bright * .34f
    val whole = size.height + above
    // Eased at both ends: a straight ramp shows as a band across a bright sky.
    val ramp = (0..8).map { i -> val t = i / 8f; above * t / whole to Color.Black.copy(alpha = dark * t * t * (3 - 2 * t)) }
    drawRect(Brush.verticalGradient(*ramp.toTypedArray(), 1f to Color.Black.copy(alpha = dark + .12f), startY = -above, endY = size.height), Offset(0f, -above), Size(size.width, whole))
}

@Composable
private fun Sleeve(track: Track, cover: Painter?, zoom: Float, side: Dp, corner: Dp, modifier: Modifier = Modifier) = Box(modifier.size(side).clip(RoundedCornerShape(corner))) {
    if (cover != null) Image(cover, null, Modifier.fillMaxSize().scale(zoom), contentScale = ContentScale.Crop)
    else ArtFill(null, track.album.ifEmpty { track.title }, Cover.Song, side)
}

private fun TextMeasurer.verse(lines: List<String>, style: TextStyle, high: Dp, most: Int, rightToLeft: Boolean) =
    with(CardDensity) { fit(lines, style, Measure.roundToPx(), high.toPx(), most, density, rightToLeft) }

/** The verse, drawn from the same layout it was measured with, so what fits is what is seen. */
@Composable
private fun VerseText(lines: List<String>, ink: Color, high: Dp, most: Int) {
    val measurer = rememberTextMeasurer(0)
    val style = Tide.type.lyric
    val right = LocalLayoutDirection.current == LayoutDirection.Rtl
    val verse = remember(lines, style, high, most, right) { measurer.verse(lines, style, high, most, right) }
    Spacer(Modifier.size(Measure, with(CardDensity) { verse.height.toDp() }).drawBehind {
        var y = 0f
        for (line in verse.lines) { drawText(line, ink, Offset(if (right) size.width - line.size.width else 0f, y)); y += line.size.height + verse.gap }
    })
}

/** Whose words they are, and the app they were made in. */
@Composable
private fun Credit(track: Track, light: CardLight, ink: Color, small: Boolean, modifier: Modifier = Modifier) = Row(modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
    if (small) { Sleeve(track, light.small ?: light.cover, light.zoom, 44.dp, 5.dp); Spacer(Modifier.width(12.dp)) }
    Column(Modifier.weight(1f)) {
        Words(track.title, Tide.type.strong, color = ink, lines = 2)
        Words(track.artist, Tide.type.meta, color = ink.copy(alpha = .74f))
    }
    Spacer(Modifier.width(16.dp))
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            // The app's own icon in its own colours: who sees the picture should know it again in a store.
            Image(rememberVectorPainter(Icons.Logo), null, Modifier.size(26.dp))
            Words("Tide", Tide.type.card, Modifier.padding(start = 8.dp), ink)
        }
    }
}
