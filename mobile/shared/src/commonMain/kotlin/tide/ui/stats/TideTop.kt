package tide.ui.stats

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.foundation.text.appendInlineContent
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.Placeholder
import androidx.compose.ui.text.PlaceholderVerticalAlign
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.min
import androidx.compose.ui.unit.sp
import tide.data.cleanTitle
import tide.model.Track
import tide.ui.parts.*
import tide.ui.theme.Tide
import tide.ui.theme.mix
import tide.ui.theme.plain

/**
 * One of the two pictures at the top of the page. [big] is a place, or how many songs: whatever is certain, and nothing
 * when neither is. [kind] stands over the [name] and finishes the numeral, as in "14" "songs by".
 */
internal class Leader(
    val big: String?, val kind: String, val name: String, val detail: String, val url: String?, val cover: Cover,
    val verb: String = "Open", val onMenu: (() -> Unit)? = null,
    /** How a screen reader begins, in place of [big] and [kind]. */
    val spoken: String = when (big) { null -> kind; "1" -> "Number one, ${kind.lowercase()}"; else -> "$big $kind" },
    val onClick: () -> Unit = {},
)

/** The one large number, such as "8 hr 45 min" or "200 songs". It fills the same part of the page at any text size: it is as large as it can be already. */
@Composable
internal fun Total(text: String, spoken: String, modifier: Modifier = Modifier, rise: () -> Float = { 1f }) = BoxWithConstraints(modifier.fillMaxWidth().semantics(mergeDescendants = true) { contentDescription = spoken }) {
    // Smaller where the words are many: a digit is a little over half as wide as it is high, and the unit a third of it.
    val long = text.split(" ").chunked(2).sumOf { (it[0].length * .60f + (it.getOrNull(1)?.length ?: 0) * .22f + .28f).toDouble() }.toFloat()
    val size = with(LocalDensity.current) { min(min(maxWidth * .225f, 104.dp), maxWidth / long).toSp() }
    val part = rise()
    Text(
        buildAnnotatedString {
            text.split(" ").chunked(2).forEachIndexed { i, words ->
                if (i > 0) append(" ")
                val number = words[0].replace(",", "").toIntOrNull()
                append(if (number == null || part >= 1f) words[0] else tide.ui.state.grouped((number * part).toInt()))
                if (words.size > 1) withStyle(SpanStyle(fontSize = size * .36f, letterSpacing = 0.em)) { append(" ${words[1]}") }
            }
        },
        Modifier.clearAndSetSemantics { }, Tide.colors.text, style = Tide.type.hero.copy(fontSize = size, lineHeight = size * .92f, letterSpacing = (-.005f).em), maxLines = 1, softWrap = false,
    )
}

/** What follows in brackets goes first, since few people would say it. */
internal fun shortName(name: String): String {
    val bare = if (name.length <= 30) name else name.substringBefore(" (")
    return if (bare.length <= 30) bare else bare.take(29).trimEnd() + "…"
}

/** A sentence with covers and faces in it, built piece by piece. */
internal class Telling(private val loud: Color) {
    val text = AnnotatedString.Builder()
    val pictures = mutableListOf<@Composable (Dp) -> Unit>()

    private fun picture(show: @Composable (Dp) -> Unit) { text.appendInlineContent("${pictures.size}", " "); text.append(" "); pictures += show }
    fun say(words: String) { text.append(words) }
    fun strong(words: String) { text.withStyle(SpanStyle(color = loud)) { append(words) } }
    /** Keeps a Hebrew title in one piece inside an English sentence. */
    private fun title(words: String) = strong("\u2068${shortName(words)}\u2069")
    fun song(track: Track) { picture { TrackArt(track, it, corner = 5.dp) }; title(track.cleanTitle) }
    fun face(url: String?, name: String) = picture { Art(url, name, Cover.Artist, it, shape = CircleShape) }
    fun artist(url: String?, name: String) { face(url, name); title(name) }
}

@Composable
internal fun Story(modifier: Modifier = Modifier, tell: Telling.() -> Unit) {
    val c = Tide.colors
    val told = Telling(c.text).apply(tell)
    val room = Placeholder(1.28.em, 1.18.em, PlaceholderVerticalAlign.TextCenter)
    val side = with(LocalDensity.current) { (Tide.type.section.fontSize * 1.18f).toDp() }
    Text(
        told.text.toAnnotatedString(), modifier, c.text.copy(alpha = .68f), style = Tide.type.section.copy(lineHeight = Tide.type.section.fontSize * 1.42f),
        inlineContent = told.pictures.withIndex().associate { (i, show) -> "$i" to InlineTextContent(room) { show(side) } },
    )
}

// The song and the artist fill the top of the page and melt into it, divided by a swell.

private val Seam = 52.dp

/** The line between the two pictures, over a strip [Seam] wide that begins at the second picture's edge. */
internal fun DrawScope.seam(mirrored: Boolean): Path {
    val wide = Seam.toPx()
    fun x(part: Float) = if (mirrored) size.width - wide * part else wide * part
    return Path().apply { moveTo(x(.9f), 0f); cubicTo(x(1.35f), size.height * .30f, x(-.35f), size.height * .52f, x(.25f), size.height) }
}

/** Two pictures side by side, the second cut along [seam]. */
@Composable
internal fun SplitPictures(modifier: Modifier, first: @Composable (wide: Dp) -> Unit, second: @Composable (wide: Dp) -> Unit) = BoxWithConstraints(modifier) {
    val reach = maxWidth * .5f + Seam / 2
    Box(Modifier.width(reach).fillMaxHeight()) { first(reach) }
    Box(Modifier.align(Alignment.TopEnd).width(reach).fillMaxHeight().drawWithContent {
        val mirrored = layoutDirection == LayoutDirection.Rtl
        val line = seam(mirrored)
        val far = (if (mirrored) -1 else 1) * size.width
        val wide = Seam.toPx()
        fun x(part: Float) = if (mirrored) size.width - wide * part else wide * part
        val inside = Path().apply { addPath(line); lineTo(x(.25f) + far, size.height); lineTo(x(.9f) + far, 0f); close() }
        clipPath(inside) { this@drawWithContent.drawContent() }
        drawPath(line, Color.White.copy(alpha = .92f), style = Stroke(2.5.dp.toPx()))
    }) { second(reach) }
}

/** How light a picture is on the whole, from 0 to 1; null until it is there. */
@Composable
private fun rememberBrightness(url: String?): Float? {
    val soft = rememberSoftArt(url) ?: return null
    return remember(soft) { soft.toPixelMap().let { map -> (0 until map.width * map.height).map { map[it % map.width, it / map.width].luminance() }.average().toFloat() } }
}

/** The colours of the words on the two pictures, and of the ground laid under them. */
private class OnPictures(val ink: Color, val ground: Color, /** Dark pictures on a light page: paper laid over black only turns grey. */ val island: Boolean)

@Composable
private fun onPictures(first: Leader, second: Leader, art: Color?): OnPictures {
    val c = Tide.colors
    val darkest = listOf(rememberBrightness(first.url), rememberBrightness(second.url)).mapNotNull { it }.minOrNull() ?: .5f
    val deep = (art ?: Color(0xFF7D3A55)).mix(Color(0xFF0B0B0D), .34f)
    return if (c.light && darkest < .09f) OnPictures(c.onPhoto, deep, true)
    // A page without a colour of its own takes a little of the picture's.
    else OnPictures(c.text, if (c.light || art == null) c.window else c.window.mix(art, .88f), false)
}

/** The lower edge of pictures that don't melt into the page: one long swell, as between them. */
private fun DrawScope.shore(): Path = Path().apply {
    val low = 20.dp.toPx(); val h = size.height
    moveTo(0f, h - low * 1.5f); cubicTo(size.width * .30f, h + low * .9f, size.width * .58f, h - low * 2.3f, size.width, h - low * .6f)
}

@Composable
internal fun Diptych(first: Leader, second: Leader, art: Color?, high: Dp, modifier: Modifier = Modifier) {
    val look = onPictures(first, second, art)
    val ground = look.ground
    val pull = rememberStretch()
    Box(modifier.fillMaxWidth().height(if (look.island) high + 26.dp else high).then(pull.watch)) {
        Box(Modifier.fillMaxSize().graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen; stretch(pull) }.drawWithContent {
            fun shade() {
                drawRect(Brush.verticalGradient(0f to Color.Black.copy(alpha = .50f), .18f to Color.Black.copy(alpha = .28f), .34f to Color.Transparent))
                // A veil of the page's own ground, so that its ink reads on a white cover as on a black one.
                drawRect(Brush.verticalGradient(.44f to ground.copy(alpha = 0f), .68f to ground.copy(alpha = if (look.island) .62f else .50f), .86f to ground.copy(alpha = .82f)))
            }
            if (look.island) {
                val edge = shore()
                val inside = Path().apply { addPath(edge); lineTo(size.width, 0f); lineTo(0f, 0f); close() }
                clipPath(inside) { this@drawWithContent.drawContent(); shade() }
                drawPath(edge, (art ?: Color.White).mix(Color.White, .60f), style = Stroke(2.5.dp.toPx()))
            } else {
                drawContent(); shade()
                drawRect(Brush.verticalGradient(.60f to Color.Black, .86f to Color.Black.copy(alpha = .40f), 1f to Color.Transparent), blendMode = BlendMode.DstIn)
            }
        }) { SplitPictures(Modifier.fillMaxSize(), { PictureOf(first, art, it, high) }, { PictureOf(second, art, it, high) }) }
        Row(Modifier.fillMaxSize().padding(horizontal = LocalEdges.current.side).padding(bottom = if (look.island) 30.dp else 0.dp), Arrangement.spacedBy(18.dp)) { Half(first, look); Half(second, look) }
    }
}

@Composable
private fun PictureOf(leader: Leader, art: Color?, wide: Dp, high: Dp) {
    val own = rememberArtColor(leader.url)
    Box(Modifier.fillMaxSize()) {
        ArtFill(leader.url?.let { if (leader.cover == Cover.Artist) facing(it) else it }, leader.name, leader.cover, high, ratio = wide / high)
        // A grey picture stands in the light of the other one.
        if (own?.plain == true && art?.plain == false) Spacer(Modifier.fillMaxSize().drawBehind { drawRect(Brush.verticalGradient(listOf(art.copy(alpha = .22f), art.copy(alpha = .46f)))) })
    }
}

/** Asks Google's image host to keep a face in a narrow crop, as YouTube Music itself does: without it a wide photo is cut down the middle. */
internal fun facing(url: String): String = if (Regex("=w\\d+-h\\d+").containsMatchIn(url) && "-p" !in url.substringAfterLast("=")) url.replace(Regex("(=w\\d+-h\\d+)"), "$1-p") else url

@Composable
private fun RowScope.Half(leader: Leader, look: OnPictures) {
    val ink = look.ink
    val ground = look.ground
    Column(Modifier.weight(1f).fillMaxHeight().tap(leader.onClick, leader.onMenu, leader.verb), Arrangement.Bottom) {
        if (leader.big != null) Numeral(leader.big, ink, Modifier.offset(x = (-3).dp).drawBehind {
            val middle = Offset(if (layoutDirection == LayoutDirection.Rtl) size.width - 40.dp.toPx() else 40.dp.toPx(), size.height * .52f)
            drawCircle(Brush.radialGradient(0f to ground.copy(alpha = .46f), .5f to ground.copy(alpha = .26f), 1f to ground.copy(alpha = 0f), center = middle, radius = 92.dp.toPx()), 92.dp.toPx(), middle)
        }, if (leader.big.length > 2) 76.dp else 94.dp)
        // As high with a short name as with a long one, so the two places stand on one line.
        Column(Modifier.padding(top = 2.dp).heightIn(min = with(LocalDensity.current) { 78.sp.toDp() })) {
            // A number over it belongs to the words: "14", "songs by".
            Words(leader.kind, Tide.type.label, Modifier.semantics { contentDescription = leader.spoken }, ink.copy(alpha = .84f))
            Words(leader.name, Tide.type.card, color = ink, lines = 2)
            if (leader.detail.isNotEmpty()) Words(leader.detail, Tide.type.meta, color = ink.copy(alpha = .84f), lines = 2)
        }
    }
}

@Composable
internal fun Numeral(text: String, ink: Color, modifier: Modifier, high: Dp) {
    val size = with(LocalDensity.current) { high.toSp() }
    Text(text, modifier.wrapContentSize(Alignment.TopStart, unbounded = true).clearAndSetSemantics { }, ink, style = Tide.type.hero.copy(fontSize = size, lineHeight = size * .86f, letterSpacing = (-.03f).em), softWrap = false)
}
