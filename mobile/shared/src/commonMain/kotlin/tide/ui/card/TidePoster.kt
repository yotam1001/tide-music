package tide.ui.card

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import coil3.SingletonImageLoader
import coil3.compose.LocalPlatformContext
import tide.ui.DarkSystemBars
import tide.ui.parts.*
import tide.ui.state.CardShape
import tide.ui.state.TideUi
import tide.ui.stats.*
import tide.ui.theme.*

/** One of the five on a poster: a song with its place, or an artist with the number of their songs, whose picture is [round]. */
internal class PosterRow(val number: String, val name: String, val quiet: String, val url: String?, val round: Boolean)

/** What a shared picture of "Your tide" says. Only what is certain gets here: [swell] is null unless every day was heard by Tide. */
internal class Poster(val title: String, val number: String, val first: Leader, val second: Leader, val rows: List<PosterRow>, val swell: Swell?) {
    /** The whole picture in words, for someone who can't see it. */
    val spoken: String get() {
        fun side(it: Leader) = listOf(it.spoken, it.name, it.detail).filter(String::isNotEmpty).joinToString(", ")
        val five = rows.joinToString("; ") { if (it.round) "${it.name}, ${it.quiet}" else "number ${it.number}, ${it.name} by ${it.quiet}" }
        return "Picture: ${listOf(title, number).filter(String::isNotEmpty).joinToString(", ")}. ${side(first)}. ${side(second)}." + if (rows.isEmpty()) "" else " Below them: $five."
    }
}

/** The small covers of the rows, loaded before anything is drawn: a shared picture can't fill in later. */
@Composable
internal fun rememberRowPictures(rows: List<PosterRow>): List<Painter?>? {
    val context = LocalPlatformContext.current
    return produceState<List<Painter?>?>(null, rows) { value = rows.map { row -> row.url?.let { cardPicture(SingletonImageLoader.get(context), context, sizedArt(it, 120), 120) } } }.value
}

/** Makes a picture of "Your tide" to share. Lies over everything while there is a [TideUi.poster]. */
@Composable
internal fun TidePosterMaker(ui: TideUi, modifier: Modifier = Modifier) {
    var last by remember { mutableStateOf<Poster?>(null) }
    ui.poster?.let { last = it }
    val motion = Tide.motion
    AnimatedVisibility(
        ui.poster != null, modifier,
        if (motion) fadeIn(tween(180)) + slideInVertically(tween(260)) { it / 10 } else EnterTransition.None,
        if (motion) fadeOut(tween(150)) + slideOutVertically(tween(200)) { it / 10 } else ExitTransition.None,
    ) { last?.let { key(it) { Maker(ui, it) } } }
}

@Composable
private fun Maker(ui: TideUi, poster: Poster) {
    val first = rememberCardLight(poster.first.url)
    val palette = remember(first) { lyricsPalette(first?.colour).let { it.copy(window = it.window.mix(Color(0xFF0C0C0E), .22f)) } }
    var ready by remember { mutableStateOf(false) }
    val layer = rememberGraphicsLayer()
    var sending by remember { mutableStateOf(false) }
    DarkSystemBars(true)
    CompositionLocalProvider(LocalPalette provides palette, LocalContentColor provides palette.text) {
        // Takes every touch, so none reaches the page underneath.
        Column(Modifier.fillMaxSize().background(palette.window).clickable(remember { MutableInteractionSource() }, null) {}.semantics { paneTitle = "Share my tide" }.padding(screenInsets()), horizontalAlignment = Alignment.CenterHorizontally) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp).heightIn(min = 56.dp), verticalAlignment = Alignment.CenterVertically) {
                IconAction(Icons.Close, "Close the picture") { ui.poster = null }
                Words("Share my tide", Tide.type.card, Modifier.weight(1f).padding(start = 4.dp).semantics { heading() })
            }
            Box(Modifier.weight(1f).fillMaxWidth().padding(horizontal = 24.dp, vertical = 10.dp), Alignment.Center) {
                PosterPicture(ui, poster, layer) { ready = it }
            }
            Box(Modifier.padding(vertical = 8.dp)) { Shapes(ui) }
            MainButton("Share picture", Modifier.widthIn(max = 640.dp).fillMaxWidth().padding(horizontal = 24.dp, vertical = 12.dp), Icons.Share, enabled = ready && !sending) {
                sending = true
                ui.act("Couldn't make the picture") { try { ui.graph.platform.sharePicture(layer.toImageBitmap()) } finally { sending = false } }
            }
        }
    }
}

/** The picture itself at the size there is room for, drawn into [layer] at the size it is shared in. Nothing until all of its covers are there. */
@Composable
internal fun PosterPicture(ui: TideUi, poster: Poster, layer: androidx.compose.ui.graphics.layer.GraphicsLayer, onReady: (Boolean) -> Unit) {
    val first = rememberCardLight(poster.first.url)
    val second = rememberCardLight(poster.second.url?.let { if (poster.second.cover == Cover.Artist) facing(it) else it })
    val covers = rememberRowPictures(poster.rows)
    val ready = first != null && second != null && covers != null
    LaunchedEffect(ready) { onReady(ready) }
    if (first != null && second != null && covers != null) CardPreview(layer, ui.cardShape, poster.spoken) { TidePoster(poster, ui.cardShape, first, second, covers) }
}

private val White = Color(0xFFFDFBF9)
private val Side = 26.dp

/** The two pictures with the wave between them, what they stand for, and the five. Goes on a page of [CardShape.pixels] at [CardDensity]. */
@Composable
internal fun TidePoster(poster: Poster, shape: CardShape, first: CardLight, second: CardLight, covers: List<Painter?>) {
    val story = shape == CardShape.Story
    // A cover without a colour worth showing leaves the poster to the other picture's, and both of them to Tide's own.
    val colour = listOfNotNull(first.colour, second.colour).firstOrNull { !it.plain && it.vivid } ?: Color(0xFFB0305A)
    val ground = lyricsPalette(colour).window.mix(Color(0xFF0B0B0D), .70f)
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr, LocalDensity provides CardDensity) {
        Box(Modifier.fillMaxSize().background(ground)) {
            val high = if (story) 346.dp else 236.dp
            SplitPictures(Modifier.fillMaxWidth().height(high), { PictureOf(poster.first, first, colour, high) }, { PictureOf(poster.second, second, colour, high) })
            // The pictures sink into the poster's own colour before the first word, so nothing is written on a face.
            Spacer(Modifier.fillMaxWidth().height(high + 1.dp).drawBehind { drawRect(Brush.verticalGradient(.48f to ground.copy(alpha = 0f), .70f to ground.copy(alpha = .66f), .88f to ground.copy(alpha = .92f), 1f to ground)) })
            if (story) Foot(poster.swell, colour, Modifier.align(Alignment.BottomCenter))
            Column(Modifier.align(Alignment.BottomStart).fillMaxWidth().padding(horizontal = Side).padding(bottom = if (story) 74.dp else 18.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) { Named(poster.first, story); Named(poster.second, story) }
                Row(Modifier.fillMaxWidth().padding(top = if (story) 12.dp else 8.dp), verticalAlignment = Alignment.Bottom) {
                    Number(poster.number, if (story) 46.dp else 34.dp, Modifier.weight(1f))
                    when {
                        !story -> Mark()
                        // A season's own name fills the line.
                        poster.title.isNotEmpty() -> Words(poster.title, Tide.type.strong, Modifier.padding(bottom = 7.dp), White.copy(alpha = .84f))
                    }
                }
                Column(Modifier.padding(top = if (story) 10.dp else 6.dp), Arrangement.spacedBy(if (story) 5.dp else 3.dp)) {
                    poster.rows.zip(covers).take(if (story) 5 else 3).forEach { (row, cover) -> RowOf(row, cover, if (story) 26.dp else 22.dp) }
                }
                if (story) Row(Modifier.padding(top = 14.dp)) { Mark() }
            }
        }
    }
}

/** The app's own icon in its own colours: who sees the picture should know it again in a store. */
@Composable
internal fun Mark() = Row(verticalAlignment = Alignment.CenterVertically) {
    Image(rememberVectorPainter(Icons.Logo), null, Modifier.size(26.dp))
    Words("Tide", Tide.type.card, Modifier.padding(start = 8.dp), White)
}

@Composable
private fun RowOf(row: PosterRow, cover: Painter?, high: Dp) = Row(Modifier.fillMaxWidth().height(high), verticalAlignment = Alignment.CenterVertically) {
    if (row.number.isNotEmpty()) Words(row.number, Tide.type.card, Modifier.width(22.dp), White.copy(alpha = .84f))
    Box(Modifier.size(high).clip(if (row.round) CircleShape else RoundedCornerShape(4.dp))) { if (cover != null) Image(cover, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) else ArtFill(null, row.name, if (row.round) Cover.Artist else Cover.Song, high) }
    // The name has the room it needs, and whoever it is by what that leaves.
    Words("\u2068${shortName(row.name)}\u2069", Tide.type.strong, Modifier.padding(start = 10.dp).widthIn(max = 178.dp), White)
    Words("\u2068${row.quiet}\u2069", Tide.type.meta, Modifier.weight(1f).padding(start = 8.dp), White.copy(alpha = .70f))
}

@Composable
private fun PictureOf(leader: Leader, light: CardLight, colour: Color?, high: Dp) = Box(Modifier.fillMaxSize()) {
    if (light.cover != null) Image(light.cover, null, Modifier.fillMaxSize().scale(light.zoom), contentScale = ContentScale.Crop) else ArtFill(null, leader.name, leader.cover, high)
    // A grey picture stands in the light of the other one.
    if (light.colour?.plain == true && colour?.plain == false) Spacer(Modifier.fillMaxSize().background(colour.copy(alpha = .30f)))
}

@Composable
private fun RowScope.Named(leader: Leader, story: Boolean) {
    if (story) Column(Modifier.weight(1f)) {
        if (leader.big != null) Numeral(leader.big, White, Modifier.offset(x = (-2).dp), 62.dp)
        Words(leader.kind, Tide.type.meta, color = White.copy(alpha = .84f))
        Words(shortName(leader.name), Tide.type.card, color = White, lines = 2)
    } else Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
        if (leader.big != null) Numeral(leader.big, White, Modifier.padding(end = 8.dp), 50.dp)
        Column { Words(leader.kind, Tide.type.tiny, color = White.copy(alpha = .84f)); Words(shortName(leader.name), Tide.type.strong, color = White, lines = 2) }
    }
}

@Composable
private fun Number(text: String, high: Dp, modifier: Modifier) {
    val size = with(LocalDensity.current) { (if (text.length > 11) high * .82f else high).toSp() }
    Text(
        buildAnnotatedString { text.split(" ").chunked(2).forEachIndexed { i, words -> if (i > 0) append(" "); append(words[0]); if (words.size > 1) withStyle(SpanStyle(fontSize = size * .42f)) { append(" ${words[1]}") } } },
        modifier, White, style = Tide.type.hero.copy(fontSize = size, lineHeight = size * .98f, letterSpacing = (-.01f).em), maxLines = 1, softWrap = false,
    )
}

/** The water the poster stands on: the days as they were, or Tide's own contour lines where they aren't all known. Other apps may lay their buttons over it. */
@Composable
private fun Foot(swell: Swell?, colour: Color?, modifier: Modifier) {
    val ink = (colour ?: Color(0xFFD9698C)).mix(Color.White, .46f)
    Spacer(modifier.fillMaxWidth().height(if (swell == null) 150.dp else 84.dp).drawBehind {
        if (swell == null) tideLines(ink, lines = 12, turn = .9f, strength = .50f)
        else water(swell, { size.width * it }, 6.dp.toPx(), size.height, ink, ink.copy(alpha = .50f), 9, 2.5.dp.toPx(), 1.dp.toPx())
    })
}
