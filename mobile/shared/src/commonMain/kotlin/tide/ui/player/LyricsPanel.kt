package tide.ui.player

import androidx.compose.animation.core.tween
import androidx.compose.animation.core.snap
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.style.ResolvedTextDirection
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import tide.model.LyricLine
import tide.model.Lyrics
import tide.model.Track
import tide.ui.parts.*
import tide.ui.theme.Icons
import tide.ui.theme.Tide

/** What a line wears before, while and after it is sung. */
class LyricInks(val sung: Color, val now: Color, val ahead: Color)

@Composable
fun LyricsPanel(track: Track, modifier: Modifier = Modifier, side: Dp = 24.dp, inks: LyricInks? = null) {
    val ui = LocalUi.current
    val loader = remember(track.videoId) { ui.lyrics(track) }
    LaunchedEffect(loader) { loader.ensure() }
    val lyrics = loader.value?.lyrics
    Box(modifier.fillMaxSize()) {
        when {
            lyrics != null && lyrics.lines.isNotEmpty() -> key(track.videoId) { Lines(lyrics, side, inks) }
            loader.value != null -> Notice(Icons.Lyrics, "No lyrics for this song", "Nobody has added them yet, or it's an instrumental.", Modifier.align(Alignment.Center))
            loader.error != null -> Failed(loader.error!!, Modifier.align(Alignment.Center)) { loader.reload() }
            else -> Loading(Modifier.padding(horizontal = side, vertical = 28.dp)) { listOf(230, 280, 190, 260, 300, 170).forEach { Bone(it.dp, 24.dp, Modifier.padding(bottom = 26.dp)) } }
        }
    }
}

/** Lets a list run out softly against the player's moving ground instead of being cut. */
internal fun Modifier.softEdges(top: Dp, bottom: Dp = top) = graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }.drawWithContent {
    drawContent()
    val from = top.toPx() / size.height; val to = 1f - bottom.toPx() / size.height
    drawRect(Brush.verticalGradient(0f to if (from > 0f) Color.Transparent else Color.Black, from to Color.Black, to to Color.Black, 1f to Color.Transparent), blendMode = BlendMode.DstIn)
}

@Composable
private fun Lines(lyrics: Lyrics, side: Dp, given: LyricInks?) {
    val c = Tide.colors
    val inks = given ?: c.text.copy(alpha = if (c.light) .52f else .42f).let { LyricInks(it, c.text, it) }
    val ui = LocalUi.current
    val list = rememberLazyListState()
    // Every frame only for songs whose words are timed: only those fill letter by letter.
    val byWord = remember(lyrics) { lyrics.synced && lyrics.lines.any { it.words.isNotEmpty() } }
    val position = rememberPosition(if (byWord) 0 else if (lyrics.synced) 120 else 1000)
    // A line that would fill half the page is easier to follow in parts.
    val lines = remember(lyrics) { if (lyrics.synced) lyrics.lines.inParts { it.length <= 46 } else lyrics.lines }
    val current by remember(lyrics) { derivedStateOf { if (lyrics.synced) lines.indexOfLast { (it.startMs ?: Long.MAX_VALUE) <= position.longValue + 120 } else -1 } }
    // The reader has the page until they ask to follow again, or leave it alone for a while.
    var reading by remember { mutableStateOf(false) }
    var touches by remember { mutableIntStateOf(0) }
    LaunchedEffect(list) { list.interactionSource.interactions.collect { if (it is DragInteraction.Start) { reading = true; touches++ } } }
    LaunchedEffect(touches, reading, list.isScrollInProgress) { if (reading && !list.isScrollInProgress) { delay(6000); reading = false } }
    val motion = Tide.motion
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val lead = with(androidx.compose.ui.platform.LocalDensity.current) { (maxHeight * .26f).roundToPx() }
        var placed by remember { mutableStateOf(false) }
        LaunchedEffect(current, reading) {
            if (reading || !lyrics.synced) return@LaunchedEffect
            val to = current.coerceAtLeast(0)
            if (placed && motion) list.animateScrollToItem(to, -lead) else list.scrollToItem(to, -lead)
            placed = true
        }
        LazyColumn(
            Modifier.fillMaxSize().softEdges(36.dp),
            list, contentPadding = PaddingValues(top = 28.dp, bottom = if (lyrics.synced) maxHeight * .6f else 48.dp),
        ) {
            itemsIndexed(lines, key = { i, _ -> i }) { i, line ->
                Line(line, active = i == current, if (i < current) inks.sung else inks.ahead, inks.now, synced = lyrics.synced, position, side) {
                    line.startMs?.let { ui.player.seekTo(it); reading = false; if (!ui.now.value.playing) ui.player.togglePlay() }
                }
            }
            item { Words("Lyrics from ${lyrics.source.removePrefix("Source: ")}", Tide.type.meta, Modifier.padding(horizontal = side, vertical = 24.dp), Tide.colors.muted) }
        }
        AnimatedVisibility(reading && lyrics.synced, Modifier.align(Alignment.BottomCenter).padding(bottom = 14.dp), fadeIn(), fadeOut()) {
            MainButton("Follow the song") { reading = false }
        }
    }
}

@Composable
private fun Line(line: LyricLine, active: Boolean, rest: Color, lit: Color, synced: Boolean, position: LongState, side: Dp, onTap: () -> Unit) {
    // Turning white softly rather than at once keeps the eye on the line.
    val dim by animateColorAsState(rest, if (Tide.motion) tween(260) else snap())
    var layout by remember { mutableStateOf<TextLayoutResult?>(null) }
    val spans = remember(line) { wordSpans(line) }
    val byWord = active && spans.isNotEmpty()
    Box(
        Modifier.fillMaxWidth().padding(horizontal = side - 10.dp).clip(RoundedCornerShape(10.dp))
            .then(if (synced && line.startMs != null) Modifier.clickable(onClickLabel = "Play from here", role = Role.Button, onClick = onTap) else Modifier)
            .semantics { if (active) stateDescription = "Singing now" }.padding(horizontal = 10.dp, vertical = 10.dp),
    ) {
        if (line.text.isBlank()) Icon(Icons.Note, "Instrumental", Modifier.size(26.dp), if (active) lit else dim)
        else Text(
            // Lyrics follow their own language: a Hebrew verse starts on the right.
            line.text, Modifier.fillMaxWidth().then(
                if (byWord) Modifier.drawWithContent {
                    drawContent()
                    val text = layout ?: return@drawWithContent
                    clipPath(sung(text, spans, position.longValue)) { drawText(text, lit) }
                } else Modifier,
            ),
            color = when { !synced -> lit; active && !byWord -> lit; else -> dim },
            style = if (synced) Tide.type.lyric else Tide.type.card.copy(lineHeight = Tide.type.lyric.lineHeight), textAlign = TextAlign.Start, onTextLayout = { layout = it },
        )
    }
}

internal class WordSpan(val from: Int, val to: Int, val startMs: Long, val endMs: Long)

/** Finds each timed word inside the line's text, in order. */
internal fun wordSpans(line: LyricLine): List<WordSpan> {
    var at = 0
    return line.words.mapNotNull { word ->
        val text = word.text.trim()
        val from = if (text.isEmpty()) -1 else line.text.indexOf(text, at)
        if (from < 0) null else WordSpan(from, from + text.length, word.startMs, word.endMs).also { at = it.to }
    }
}

/** The part of a line already sung, letter by letter, in the direction each word is read. */
private fun sung(text: TextLayoutResult, spans: List<WordSpan>, now: Long): Path {
    val path = Path()
    for (span in spans) {
        if (now < span.startMs) break
        val part = if (span.endMs <= span.startMs) 1f else ((now - span.startMs) / (span.endMs - span.startMs).toFloat()).coerceIn(0f, 1f)
        val letters = part * (span.to - span.from)
        for (i in span.from until span.to) {
            val share = (letters - (i - span.from)).coerceIn(0f, 1f)
            if (share <= 0f || i >= text.layoutInput.text.length) break
            val box = text.getBoundingBox(i)
            val width = box.width * share
            path.addRect(if (text.getBidiRunDirection(i) == ResolvedTextDirection.Rtl) Rect(box.right - width, box.top, box.right, box.bottom) else Rect(box.left, box.top, box.left + width, box.bottom))
        }
    }
    return path
}
