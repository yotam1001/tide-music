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
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import tide.model.LyricLine
import tide.ui.DarkSystemBars
import tide.ui.parts.*
import tide.ui.player.softEdges
import tide.ui.player.stillWater
import tide.ui.state.*
import tide.ui.theme.*
import kotlin.math.roundToInt

/** Turns a few lines of a song into a picture to share. Lies over everything while there is a [TideUi.lyricDraft]. */
@Composable
internal fun LyricCardMaker(ui: TideUi, modifier: Modifier = Modifier) {
    var last by remember { mutableStateOf<LyricDraft?>(null) }
    ui.lyricDraft?.let { last = it }
    val motion = Tide.motion
    AnimatedVisibility(
        ui.lyricDraft != null, modifier,
        if (motion) fadeIn(tween(180)) + slideInVertically(tween(260)) { it / 10 } else EnterTransition.None,
        if (motion) fadeOut(tween(150)) + slideOutVertically(tween(200)) { it / 10 } else ExitTransition.None,
    ) { last?.let { key(it) { Maker(ui, it) } } }
}

@Composable
private fun Maker(ui: TideUi, draft: LyricDraft) {
    val light = rememberCardLight(draft.track.artworkUrl)
    val palette = remember(light) { lyricsPalette(light?.colour).let { it.copy(window = it.window.mix(Color(0xFF0C0C0E), .22f)) } }
    val loader = remember(draft) { ui.lyrics(draft.track) }
    LaunchedEffect(loader) { loader.ensure() }
    val lyrics = loader.value?.lyrics
    val lines = remember(lyrics) { lyrics?.spoken().orEmpty() }
    if (lyrics != null && lines.isNotEmpty()) LaunchedEffect(draft, lyrics) { draft.settle(if (ui.currentId.value == draft.track.videoId) lyrics.placeAt(ui.position() + ui.graph.settings.settings.value.lyricsShiftMs) else 0, lines.size) }
    DarkSystemBars(true)
    CompositionLocalProvider(LocalPalette provides palette, LocalContentColor provides palette.text) {
        // Takes every touch, so none reaches the player underneath.
        Column(Modifier.fillMaxSize().background(palette.window).clickable(remember { MutableInteractionSource() }, null) {}.semantics { paneTitle = "Share lyrics" }.padding(screenInsets())) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp).heightIn(min = 56.dp), verticalAlignment = Alignment.CenterVertically) {
                IconAction(Icons.Close, "Close the picture") { ui.lyricDraft = null }
                Words("Share lyrics", Tide.type.card, Modifier.weight(1f).padding(start = 4.dp))
            }
            val chosen = draft.chosen
            when {
                lines.isNotEmpty() && chosen != null -> Bench(ui, draft, lines, chosen, light)
                loader.value != null -> Centred { Notice(Icons.Lyrics, "No lyrics for this song", "Nobody has added them yet, or it's an instrumental.") }
                loader.error != null -> Centred { Failed(loader.error!!) { loader.reload() } }
                else -> Loading(Modifier.padding(24.dp)) { listOf(230, 280, 190).forEach { Bone(it.dp, 24.dp, Modifier.padding(bottom = 26.dp)) } }
            }
        }
    }
}

@Composable
private fun Centred(content: @Composable () -> Unit) = Box(Modifier.fillMaxSize(), Alignment.Center) { content() }

/** The picture as it will be, and under it, or beside it on a wide screen, what can be changed about it. */
@Composable
private fun Bench(ui: TideUi, draft: LyricDraft, lines: List<LyricLine>, chosen: IntRange, light: CardLight?) {
    val layer = rememberGraphicsLayer()
    val words = remember(lines, chosen) { lines.slice(chosen).map { it.text.trim() } }
    var sending by remember { mutableStateOf(false) }
    val send = {
        sending = true
        ui.act("Couldn't make the picture") { try { ui.graph.platform.sharePicture(layer.toImageBitmap()) } finally { sending = false } }
        Unit
    }
    val preview = @Composable { modifier: Modifier ->
        Box(modifier.padding(horizontal = 24.dp, vertical = 10.dp), Alignment.Center) {
            if (light != null) CardPreview(layer, ui.cardShape, "Picture with the words: ${words.joinToString(", ")}") { LyricCard(draft.track, words, ui.cardLook, ui.cardShape, light) }
        }
    }
    val share = @Composable { MainButton("Share picture", Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 12.dp), Icons.Share, enabled = light != null && !sending, onClick = send) }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        if (maxWidth > maxHeight) Row(Modifier.fillMaxSize()) {
            preview(Modifier.weight(1f).fillMaxHeight())
            Column(Modifier.weight(1f).widthIn(max = 560.dp).fillMaxHeight()) {
                Looks(ui, light)
                Choice(draft, lines, chosen, Modifier.weight(1f))
                share()
            }
        } else Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
            val room = (this@BoxWithConstraints.maxHeight * .29f).coerceAtMost(280.dp)
            preview(Modifier.weight(1f).fillMaxWidth())
            Looks(ui, light)
            Choice(draft, lines, chosen, Modifier.widthIn(max = 640.dp).height(room))
            Box(Modifier.widthIn(max = 640.dp)) { share() }
        }
    }
}

/** Shows [card] at whatever size there is room for, but draws it at the size it is shared in, into [layer]: the preview is the picture. */
@Composable
internal fun CardPreview(layer: GraphicsLayer, shape: CardShape, spoken: String, card: @Composable () -> Unit) {
    val real = shape.pixels
    val corner = RoundedCornerShape(14.dp)
    Layout(
        { Box(Modifier.drawWithContent { layer.record(size = real) { this@drawWithContent.drawContent() }; drawLayer(layer) }) { card() } },
        Modifier.shadow(20.dp, corner).clip(corner).border(1.dp, Tide.colors.text.copy(alpha = .20f), corner).clearAndSetSemantics { role = Role.Image; contentDescription = spoken },
    ) { parts, limits ->
        val scale = minOf(limits.maxWidth / real.width.toFloat(), limits.maxHeight / real.height.toFloat())
        val part = parts.single().measure(Constraints.fixed(real.width, real.height))
        layout((real.width * scale).roundToInt(), (real.height * scale).roundToInt()) { part.placeWithLayer(0, 0) { scaleX = scale; scaleY = scale; transformOrigin = TransformOrigin(0f, 0f) } }
    }
}

/** Each look as a small piece of itself, then the two shapes. */
@Composable
private fun Looks(ui: TideUi, light: CardLight?) = Row(Modifier.fillMaxWidth().padding(top = 6.dp, bottom = 10.dp), Arrangement.Center, Alignment.CenterVertically) {
    Row(Modifier.selectableGroup(), Arrangement.spacedBy(4.dp)) { CardLook.entries.forEach { look -> Option(look.label, ui.cardLook == look, { ui.cardLook = look }) { Swatch(look, light) } } }
    Box(Modifier.padding(horizontal = 10.dp).size(1.dp, 40.dp).background(Tide.colors.text.copy(alpha = .16f)))
    Shapes(ui)
}

@Composable
internal fun Shapes(ui: TideUi) = Row(Modifier.selectableGroup(), Arrangement.spacedBy(4.dp)) {
    CardShape.entries.forEach { shape -> Option(shape.label, ui.cardShape == shape, { ui.cardShape = shape }) { Outline(if (shape == CardShape.Story) 14.dp else 20.dp, if (shape == CardShape.Story) 24.dp else 20.dp) } }
}

@Composable
private fun Option(label: String, on: Boolean, onClick: () -> Unit, picture: @Composable BoxScope.() -> Unit) {
    val c = Tide.colors
    Column(Modifier.selectable(on, remember { MutableInteractionSource() }, null, role = Role.RadioButton, onClick = onClick).widthIn(min = 56.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        val outer = RoundedCornerShape(14.dp)
        Box(Modifier.size(50.dp).border(2.dp, if (on) c.text else Color.Transparent, outer).padding(5.dp).clip(RoundedCornerShape(9.dp)).background(c.text.copy(alpha = .09f)), Alignment.Center, content = picture)
        Words(label, Tide.type.tiny, Modifier.padding(top = 4.dp), if (on) c.text else c.muted, align = TextAlign.Center)
    }
}

@Composable
private fun Swatch(look: CardLook, light: CardLight?) = when (look) {
    CardLook.Blur -> {
        val water = remember(light) { light?.pool?.let { stillWater(it, Color.Black, light.colour, 40, 40) } }
        val ground = lyricsPalette(light?.colour).window
        Spacer(Modifier.fillMaxSize().drawBehind { if (water == null) drawRect(ground) else drawImage(water, dstSize = IntSize(size.width.toInt() + 1, size.height.toInt() + 1), filterQuality = FilterQuality.High) })
    }
    CardLook.Paper -> {
        val (paper, ink) = paperAndInk(light?.colour)
        Box(Modifier.fillMaxSize().background(paper), Alignment.Center) { Text("Aa", color = ink, style = Tide.type.card) }
    }
    CardLook.Cover -> light?.small.let { if (it != null) Image(it, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) else ArtFill(null, "", Cover.Song, 40.dp) }
}

@Composable
private fun Outline(wide: Dp, high: Dp) = Box(Modifier.size(wide, high).border(1.7.dp, Tide.colors.text, RoundedCornerShape(3.dp)))

/** The song's lines. The chosen ones lie on one light ground, since they belong together. */
@Composable
private fun Choice(draft: LyricDraft, lines: List<LyricLine>, chosen: IntRange, modifier: Modifier) {
    val list = rememberLazyListState((chosen.first - 1).coerceAtLeast(0))
    Column(modifier) {
        Words("Choose up to $MOST_LINES lines", Tide.type.meta, Modifier.padding(horizontal = 24.dp, vertical = 6.dp), Tide.colors.muted)
        LazyColumn(Modifier.fillMaxWidth().weight(1f).softEdges(8.dp, 24.dp), list, PaddingValues(start = 12.dp, end = 12.dp, top = 6.dp, bottom = 18.dp)) {
            itemsIndexed(lines, key = { i, _ -> i }) { i, line -> Line(line.text.trim(), i in chosen, i == chosen.first, i == chosen.last) { draft.tap(i) } }
        }
    }
}

@Composable
private fun Line(text: String, on: Boolean, first: Boolean, last: Boolean, onTap: () -> Unit) {
    val c = Tide.colors
    val top = if (first) 12.dp else 0.dp
    val bottom = if (last) 12.dp else 0.dp
    Box(
        Modifier.fillMaxWidth().clip(if (on) RoundedCornerShape(top, top, bottom, bottom) else RoundedCornerShape(12.dp)).background(if (on) c.text.copy(alpha = .13f) else Color.Transparent)
            .toggleable(on, role = Role.Checkbox, onValueChange = { onTap() }).heightIn(min = 46.dp).padding(horizontal = 12.dp, vertical = 9.dp),
        Alignment.CenterStart,
    ) { Text(text, Modifier.fillMaxWidth(), if (on) c.text else c.text.copy(alpha = .60f), style = Tide.type.card, textAlign = TextAlign.Start) }
}
