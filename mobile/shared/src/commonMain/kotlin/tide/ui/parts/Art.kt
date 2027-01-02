package tide.ui.parts

import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.ui.graphics.GraphicsLayerScope
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.unit.IntOffset
import tide.ui.theme.largestStill
import tide.ui.theme.extendedArt
import androidx.compose.foundation.layout.offset
import androidx.compose.material3.Text
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.em
import tide.ui.theme.softArt
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.foundation.Image
import coil3.SingletonImageLoader
import coil3.compose.AsyncImage
import coil3.PlatformContext
import coil3.compose.LocalPlatformContext
import coil3.compose.asPainter
import coil3.memory.MemoryCache
import coil3.request.ImageRequest
import coil3.request.crossfade
import kotlinx.coroutines.delay
import tide.model.Card
import tide.model.CardKind
import tide.model.Track
import tide.ui.state.LIKED_ID
import tide.ui.theme.ArtGradients
import tide.ui.theme.Icons
import tide.ui.theme.Tide
import tide.ui.theme.artColor
import tide.ui.theme.sizedArt
import tide.ui.theme.stableSeed

enum class Cover { Song, Album, Playlist, Artist, Liked, Supermix }

fun Card.cover() = when {
    id == LIKED_ID -> Cover.Liked
    kind == CardKind.Playlist && id.startsWith("RDTMAK") && artworkUrl == null -> Cover.Supermix
    kind == CardKind.Playlist -> Cover.Playlist
    kind == CardKind.Artist -> Cover.Artist
    kind == CardKind.Album -> Cover.Album
    else -> Cover.Song
}

@Composable
fun CardArt(card: Card, side: Dp, modifier: Modifier = Modifier, corner: Dp = 6.dp) =
    Art(card.artworkUrl.takeIf { card.id != LIKED_ID }, card.id + NAMED + card.title, card.cover(), side, modifier, if (card.kind == CardKind.Artist) CircleShape else RoundedCornerShape(corner))

@Composable
fun TrackArt(track: Track, side: Dp, modifier: Modifier = Modifier, corner: Dp = 5.dp) =
    Art(track.artworkUrl, track.album.ifEmpty { track.title }, Cover.Song, side, modifier, RoundedCornerShape(corner))

/** Artwork at one drawn size. The placeholder is the theme's own art, never a grey square. */
@Composable
fun Art(url: String?, seed: String, cover: Cover, side: Dp, modifier: Modifier = Modifier, shape: Shape = RoundedCornerShape(6.dp)) {
    Box(modifier.size(side).clip(shape)) { ArtFill(url, seed, cover, side) }
}

/** The same, filling whatever its parent gives it. [side] only chooses how large a copy to ask for. */
@Composable
fun ArtFill(url: String?, seed: String, cover: Cover, side: Dp, modifier: Modifier = Modifier, ratio: Float = 1f) {
    val platform = LocalPlatformContext.current
    val wanted = with(LocalDensity.current) { side.roundToPx() }
    val kept = remember(url, wanted, ratio) { url?.let { keptArt(platform, if (wanted > 544) largestStill(it) ?: sizedArt(it, wanted, ratio) else sizedArt(it, wanted, ratio), wanted) } }
    if (kept != null) return Image(kept, null, modifier.fillMaxSize(), contentScale = ContentScale.Crop)
    var shown by remember(url) { mutableStateOf(false) }
    var loaded by remember(url) { mutableStateOf(false) }
    val motion = Tide.motion
    if (loaded && !shown) LaunchedEffect(url) { if (motion) delay(180); shown = true }
    Box(modifier.fillMaxSize()) {
        if (!shown) Placeholder(seed, cover, side)
        if (url != null) {
            val context = LocalPlatformContext.current
            val px = with(LocalDensity.current) { side.roundToPx() }
            var missing by remember(url) { mutableStateOf(false) }
            var tries by remember(url) { mutableStateOf(0) }
            var failed by remember(url) { mutableStateOf(false) }
            // One lost request used to leave a cover blank for as long as its row was on screen.
            if (failed) LaunchedEffect(url, tries) { delay(ART_RETRY_MS[tries.coerceAtMost(ART_RETRY_MS.lastIndex)]); tries++; failed = false }
            val still = if (px > 544 && !missing) largestStill(url) else null
            val request = remember(url, still, px, ratio, motion, tries) {
                ImageRequest.Builder(context).data(still ?: if (tries % 2 == 1) url else sizedArt(url, px, ratio)).size(px, (px / ratio).toInt()).crossfade(if (motion) 140 else 0).build()
            }
            // Under a large cover lies the one the page before it showed: it is there at once, and stays if the large one fails.
            val under = remember(url) { if (px > 544) listOf(544, 240, 120).firstNotNullOfOrNull { keptArt(platform, sizedArt(url, it), 0) } else null }
            if (under != null && !shown) Image(under, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
            else if (px > 544 && !shown) AsyncImage(remember(url) { ImageRequest.Builder(context).data(sizedArt(url, 120)).size(120).build() }, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
            key(tries) { AsyncImage(request, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop, onSuccess = { loaded = true }, onError = { 
                val why = it.result.throwable.message.orEmpty()
                if (tries == 0) println("Tide: a cover of $px px did not load: ${it.result.throwable::class.simpleName} $why")
                if (still != null) missing = true else if ("HTTP 4" !in why || tries < GONE_TRIES) failed = true
             }) }
        }
    }
}

/**
 * A cover still in memory. Drawn as it is, without the machinery that loads one: that has to be started and called off
 * again for every cover that scrolls past, which costs more than the cover itself.
 */
private fun keptArt(context: PlatformContext, address: String, px: Int): Painter? {
    val kept = SingletonImageLoader.get(context).memoryCache?.get(MemoryCache.Key(address)) ?: return null
    // Made for a smaller place.
    if (kept.extras["coil#is_sampled"] == true && kept.image.width < px) return null
    return kept.image.asPainter(context)
}

/** Waits between attempts at a cover. Every other attempt asks for the size YouTube itself named. */
private val ART_RETRY_MS = longArrayOf(1_500, 4_000, 8_000)
/** An address that leads nowhere gets this many tries; a lost connection gets as many as it takes. */
private const val GONE_TRIES = 3

@Composable
private fun Placeholder(seed: String, cover: Cover, side: Dp) {
    val number = remember(seed) { stableSeed(seed.replace(NAMED, "")) }
    val glyph = (side * .36f).coerceIn(16.dp, 72.dp)
    when (cover) {
        Cover.Playlist -> NamedCover(number, seed.substringAfter(NAMED, ""), side)
        Cover.Liked -> Box(Modifier.fillMaxSize().background(Brush.linearGradient(listOf(Color(0xFFD65A80), Color(0xFF8E2548)))), Alignment.Center) { Icon(Icons.Heart, null, Modifier.size(glyph), Color(0xFFFFF8F6)) }
        Cover.Supermix -> Box(Modifier.fillMaxSize().background(Brush.linearGradient(listOf(Color(0xFF83203C), Color(0xFF3B1630)))), Alignment.Center) { LevelBars(false, glyph, Color(0xFFF7F0D6)) }
        else -> {
            val (from, to) = ArtGradients[number % ArtGradients.size]
            Box(Modifier.fillMaxSize().background(Brush.linearGradient(listOf(from, to))), Alignment.Center) {
                Icon(if (cover == Cover.Artist) Icons.Person else if (cover == Cover.Album) Icons.Disc else Icons.Note, null, Modifier.size(glyph), Color.White.copy(alpha = .82f))
            }
        }
    }
}

private val CoverInks = listOf(
    Triple(Color(0xFF7A2140), Color(0xFF2A0F1F), Color(0xFFF7D9D2)), Triple(Color(0xFF1F5A63), Color(0xFF0D2230), Color(0xFFD8EDE6)),
    Triple(Color(0xFF55356F), Color(0xFF1C1430), Color(0xFFE9DAF2)), Triple(Color(0xFFA8503C), Color(0xFF3A1A1C), Color(0xFFFBE6D2)),
)

/** What a playlist without artwork wears: tide lines over one of four grounds, chosen by its id. */
@Composable
fun DefaultCover(variant: Int, modifier: Modifier = Modifier) {
    val (from, to, ink) = CoverInks[variant % 4]
    Canvas(modifier.fillMaxSize()) {
        drawRect(Brush.linearGradient(listOf(from, to), Offset.Zero, Offset(size.width, size.height)))
        tideLines(ink, lines = 11, turn = variant * .7f)
    }
}

/** Divides a cover's seed from the name to write on it. */
private const val NAMED = "\n"
private val Little = setOf("the", "a", "an", "and", "of", "for", "my", "from", "in", "on", "to", "feat")

/** One or two letters that tell one playlist from the next, in its own language. */
internal fun initials(name: String): String {
    val words = name.split(Regex("[^\\p{L}\\p{N}]+")).filter(String::isNotEmpty)
    val chosen = words.filter { it.lowercase() !in Little }.ifEmpty { words }
    return chosen.take(2).joinToString("") { it.take(1).uppercase() }
}

/** A cover for a playlist without one: its letters, large and cut by the edge, over a tide in a colour of its own. */
@Composable
private fun NamedCover(number: Int, name: String, side: Dp) {
    val hue = (number % 24) * 15f
    val letters = remember(name) { initials(name) }
    Box(Modifier.fillMaxSize().background(Brush.linearGradient(listOf(Color.hsl(hue, .46f, .44f), Color.hsl((hue + 38f) % 360f, .55f, .20f))))) {
        Canvas(Modifier.fillMaxSize()) { tideLines(Color.White, lines = 9, turn = number % 5 * .5f, strength = .34f) }
        if (letters.isNotEmpty()) {
            val size = with(LocalDensity.current) { (side * .50f).toSp() }
            Text(
                letters, Modifier.align(Alignment.BottomStart).offset(x = side * .07f, y = side * .07f).clearAndSetSemantics { }, Color.White.copy(alpha = .94f),
                style = Tide.type.hero.copy(fontSize = size, lineHeight = size, letterSpacing = (-.04f).em), maxLines = 1, softWrap = false,
            )
        }
    }
}

/**
 * How far a page is pulled below the top of the screen. iPhones let a page bounce there; what lies behind its top then
 * stretches to fill the gap, as in Apple Music and Spotify, instead of leaving a bare strip.
 */
internal class Stretch(private val on: Boolean) {
    var by by mutableFloatStateOf(0f); private set
    /** Goes on what stands at the very top of the page. */
    val watch = Modifier.onGloballyPositioned { by = if (on) it.positionInRoot().y.coerceAtLeast(0f) else 0f }
}

@Composable
internal fun rememberStretch(): Stretch {
    // Under a banner the page has no room of its own at the top, and its place is then no measure of a bounce.
    val on = LocalEdges.current.top > 0.dp
    return remember(on) { Stretch(on) }
}

/** A picture at the top grows from its lower edge. */
internal fun GraphicsLayerScope.stretch(pull: Stretch) {
    if (size.height <= 0f) return
    val grown = 1f + pull.by / size.height
    scaleX = grown; scaleY = grown; transformOrigin = TransformOrigin(.5f, 1f)
}

/** The song's own colours out of focus behind the top of a page, sinking into [window]. */
@Composable
fun Modifier.softTop(url: String?, window: Color, height: Dp): Modifier {
    val soft = rememberSoftArt(url)
    val light = Tide.colors.light
    val pull = rememberStretch()
    return then(pull.watch).drawBehind {
        val h = height.toPx().coerceAtMost(size.height)
        val up = pull.by
        if (soft != null) drawImage(soft, dstOffset = IntOffset(0, -up.toInt()), dstSize = IntSize(size.width.toInt() + 1, (h + up).toInt() + 1), filterQuality = FilterQuality.High, alpha = if (light) .55f else .85f)
        drawRect(Brush.verticalGradient(0f to window.copy(alpha = if (soft == null) 1f else .34f), .6f to window.copy(alpha = .66f), 1f to window, startY = -up, endY = h), Offset(0f, -up), Size(size.width, h + up + 1))
    }
}

/** Tide's contour lines: one swell, drawn many times as it runs out. */
fun DrawScope.tideLines(ink: Color, lines: Int = 12, turn: Float = 0f, strength: Float = .8f) = clipRect {
    val w = size.width; val h = size.height
    val rise = .10f + .05f * kotlin.math.sin(turn * 2.1f)
    for (i in 0 until lines) {
        val t = i / (lines - 1f)
        val path = Path().apply {
            moveTo(-.05f * w, h * (.46f + .50f * t + rise * t))
            // The second curve leaves the join in the direction the first arrives, so the swell has no corner.
            val joinY = .64f + .47f * t - rise / 2; val inX = .50f; val inY = .96f + .22f * t - rise
            cubicTo(w * (.28f + .10f * turn.coerceAtMost(1f)), h * (.30f + .62f * t), w * inX, h * inY, w * .70f, h * joinY)
            cubicTo(w * (1.40f - inX), h * (2 * joinY - inY), w * .98f, h * (.24f + .52f * t * t + rise), w * 1.06f, h * (.12f + .40f * t))
        }
        drawPath(path, ink.copy(alpha = strength * (1f - t * .88f)), style = Stroke((h * .0065f).coerceIn(.8f, 2.6f)))
    }
}

/** What is made from a cover waits for it as the cover itself does: through a tunnel, but not for ever. */
internal suspend fun <T : Any> patiently(make: suspend () -> T?): T? {
    repeat(40) { tried -> make()?.let { return it }; delay(ART_RETRY_MS[tried.coerceAtMost(ART_RETRY_MS.lastIndex)]) }
    return null
}

/** The colour a cover lends its page; null until known. Kept for the session, so pages open already coloured. */
@Composable
fun rememberArtColor(url: String?): Color? {
    val ui = LocalUi.current
    val context = LocalPlatformContext.current
    LaunchedEffect(url) {
        if (url != null && url !in ui.artColors) patiently { artColor(SingletonImageLoader.get(context), context, url) }?.let { ui.artColors[url] = it }
    }
    return url?.let { ui.artColors[it] }
}

/** The same cover out of focus, for behind the player. The last one stays until the next is ready. */
@Composable
fun rememberSoftArt(url: String?): ImageBitmap? {
    val context = LocalPlatformContext.current
    var soft by remember { mutableStateOf<ImageBitmap?>(null) }
    LaunchedEffect(url) { soft = url?.let { patiently { softArt(SingletonImageLoader.get(context), context, it) } } }
    return soft
}

/** A cover continued over the whole screen; see [extendedArt]. */
@Composable
fun rememberExtendedArt(url: String?, top: Float, tall: Float): ImageBitmap? {
    val context = LocalPlatformContext.current
    var picture by remember { mutableStateOf<ImageBitmap?>(null) }
    LaunchedEffect(url, top, tall) { picture = url?.let { patiently { extendedArt(SingletonImageLoader.get(context), context, it, top, tall) } } }
    return picture
}

/** Ground for a page headed by a picture [tall] high: the picture's own colours carried down and into [window], with no seam between. */
@Composable
fun Modifier.carriedDown(url: String?, tall: Dp, window: Color): Modifier {
    val whole = tall + 200.dp
    val picture = rememberExtendedArt(url, 0f, tall / whole)
    val light = Tide.colors.light
    return drawBehind {
        // The picture is made for a taller space than some headings fill.
        if (picture != null) clipRect { drawImage(picture, dstSize = IntSize(size.width.toInt() + 1, whole.roundToPx()), filterQuality = FilterQuality.High) }
        val from = (tall.toPx() * .62f / size.height).coerceIn(0f, .9f)
        // In the light theme dark words stand on this, so it turns to paper sooner.
        drawRect(Brush.verticalGradient(0f to window.copy(alpha = if (picture == null) 1f else 0f), from to window.copy(alpha = if (light) .55f else .30f), (from + 1f) / 2 to window.copy(alpha = if (light) .90f else .66f), 1f to window))
    }
}
