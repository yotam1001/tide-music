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
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import tide.ui.DarkSystemBars
import tide.ui.parts.*
import tide.ui.player.softEdges
import tide.ui.state.CardShape
import tide.ui.state.TideUi
import tide.ui.stats.*
import tide.ui.theme.*

/** What a shared picture of "Your tide" says. Only what is certain gets here: [swell] is null unless every day was heard by Tide. */
internal class Poster(val title: String, val dates: String, val number: String, val first: Leader, val second: Leader, val also: List<String>, val swell: Swell?)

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
    val second = rememberCardLight(poster.second.url?.let { if (poster.second.cover == Cover.Artist) facing(it) else it })
    val palette = remember(first) { lyricsPalette(first?.colour).let { it.copy(window = it.window.mix(Color(0xFF0C0C0E), .22f)) } }
    val layer = rememberGraphicsLayer()
    var sending by remember { mutableStateOf(false) }
    DarkSystemBars(true)
    CompositionLocalProvider(LocalPalette provides palette, LocalContentColor provides palette.text) {
        // Takes every touch, so none reaches the page underneath.
        Column(Modifier.fillMaxSize().background(palette.window).clickable(remember { MutableInteractionSource() }, null) {}.semantics { paneTitle = "Share my tide" }.padding(screenInsets()), horizontalAlignment = Alignment.CenterHorizontally) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp).heightIn(min = 56.dp), verticalAlignment = Alignment.CenterVertically) {
                IconAction(Icons.Close, "Close the picture") { ui.poster = null }
                Words("Share my tide", Tide.type.card, Modifier.weight(1f).padding(start = 4.dp))
            }
            Box(Modifier.weight(1f).fillMaxWidth().padding(horizontal = 24.dp, vertical = 10.dp), Alignment.Center) {
                if (first != null && second != null) CardPreview(layer, ui.cardShape, "Picture: ${poster.title}, ${poster.number}, ${poster.first.name}, ${poster.second.name}") { TidePoster(poster, ui.cardShape, first, second) }
            }
            Box(Modifier.padding(vertical = 8.dp)) { Shapes(ui) }
            MainButton("Share picture", Modifier.widthIn(max = 640.dp).fillMaxWidth().padding(horizontal = 24.dp, vertical = 12.dp), Icons.Share, enabled = first != null && second != null && !sending) {
                sending = true
                ui.act("Couldn't make the picture") { try { ui.graph.platform.sharePicture(layer.toImageBitmap()) } finally { sending = false } }
            }
        }
    }
}

private val White = Color(0xFFFDFBF9)
private val Side = 26.dp

/** The two pictures with the wave between them, and what they stand for. Goes on a page of [CardShape.pixels] at [CardDensity]. */
@Composable
internal fun TidePoster(poster: Poster, shape: CardShape, first: CardLight, second: CardLight) {
    val story = shape == CardShape.Story
    // A cover without colour leaves the poster to the other picture's.
    val colour = listOfNotNull(first.colour, second.colour).let { all -> all.firstOrNull { !it.plain } ?: all.firstOrNull() }
    val ground = lyricsPalette(colour).window.mix(Color(0xFF0B0B0D), .62f)
    val bright = maxOf(first.pool?.bright ?: .4f, second.pool?.bright ?: .4f)
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr, LocalDensity provides CardDensity) {
        Box(Modifier.fillMaxSize().background(ground)) {
            val high = if (story) 424.dp else 360.dp
            SplitPictures(Modifier.fillMaxWidth().height(high).softEdges(0.dp, if (story) 190.dp else 250.dp), { PictureOf(poster.first, first, high) }, { PictureOf(poster.second, second, high) })
            // Shade for the words at the top, and under the names.
            Spacer(Modifier.fillMaxSize().drawBehind {
                drawRect(Brush.verticalGradient(listOf(Color.Black.copy(alpha = .44f + bright * .36f), Color.Transparent), endY = (if (story) 210.dp else 120.dp).toPx()))
                val from = (if (story) 220.dp else 100.dp).toPx(); val to = (if (story) 400.dp else 250.dp).toPx()
                drawRect(Brush.verticalGradient(listOf(Color.Transparent, ground.copy(alpha = .74f)), from, to), Offset(0f, from), Size(size.width, size.height - from))
            })
            if (story) Foot(poster.swell, colour, Modifier.align(Alignment.BottomCenter))
            Row(Modifier.fillMaxWidth().padding(horizontal = Side).padding(top = if (story) 78.dp else 22.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Words(poster.title, Tide.type.section.copy(fontSize = Tide.type.section.fontSize * 1.1f), color = White)
                    if (poster.dates.isNotEmpty()) Words(poster.dates, Tide.type.meta, color = White.copy(alpha = .80f))
                }
                // The app's own icon in its own colours: who sees the picture should know it again in a store.
                Image(rememberVectorPainter(Icons.Logo), null, Modifier.size(28.dp))
                Words("Tide", Tide.type.card, Modifier.padding(start = 8.dp), White)
            }
            Column(Modifier.align(Alignment.BottomStart).fillMaxWidth().padding(horizontal = Side).padding(bottom = if (story) 128.dp else 20.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) { Named(poster.first, story); Named(poster.second, story) }
                Number(poster.number, if (story) 74.dp else 54.dp, Modifier.padding(top = if (story) 16.dp else 8.dp))
                if (story && poster.also.isNotEmpty()) Words("With ${listed(poster.also)}", Tide.type.body, Modifier.padding(top = 4.dp), White.copy(alpha = .82f), lines = 2)
            }
        }
    }
}

private fun listed(names: List<String>) = names.map { "\u2068${shortName(it)}\u2069" }.let { if (it.size < 2) it.joinToString() else it.dropLast(1).joinToString(", ") + " and " + it.last() }

@Composable
private fun PictureOf(leader: Leader, light: CardLight, high: Dp) {
    if (light.cover != null) Image(light.cover, null, Modifier.fillMaxSize().scale(light.zoom), contentScale = ContentScale.Crop) else ArtFill(null, leader.name, leader.cover, high)
}

@Composable
private fun RowScope.Named(leader: Leader, story: Boolean) = Column(Modifier.weight(1f)) {
    if (leader.big != null) Numeral(leader.big, White, Modifier.offset(x = (-3).dp), if (story) 96.dp else 62.dp)
    else Spacer(Modifier.height(if (story) 82.dp else 53.dp))
    Words(leader.kind, Tide.type.meta, color = White.copy(alpha = .84f))
    // Both names stand on one line, whether they need one row or two.
    Box(Modifier.heightIn(min = if (story) 44.dp else 22.dp)) { Words(leader.name, Tide.type.card, color = White, lines = if (story) 2 else 1) }
}

@Composable
private fun Number(text: String, high: Dp, modifier: Modifier) {
    val size = with(LocalDensity.current) { high.toSp() }
    Text(
        buildAnnotatedString { text.split(" ").chunked(2).forEachIndexed { i, words -> if (i > 0) append(" "); append(words[0]); if (words.size > 1) withStyle(SpanStyle(fontSize = size * .36f)) { append(" ${words[1]}") } } },
        modifier, White, style = Tide.type.hero.copy(fontSize = size, lineHeight = size * .96f, letterSpacing = (-.01f).em), maxLines = 1, softWrap = false,
    )
}

/** The water the poster stands on: the days as they were, or Tide's own contour lines where they aren't all known. Other apps may lay their buttons over it. */
@Composable
private fun Foot(swell: Swell?, colour: Color?, modifier: Modifier) {
    val ink = (colour ?: Color(0xFFD9698C)).mix(Color.White, .46f)
    Spacer(modifier.fillMaxWidth().height(if (swell == null) 190.dp else 112.dp).drawBehind {
        if (swell == null) tideLines(ink, lines = 12, turn = .9f, strength = .50f)
        else water(swell, { size.width * it }, 6.dp.toPx(), size.height, ink, ink.copy(alpha = .50f), 9, 2.5.dp.toPx(), 1.dp.toPx())
    })
}
