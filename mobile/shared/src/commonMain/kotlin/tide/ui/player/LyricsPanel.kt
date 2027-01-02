package tide.ui.player

import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.Velocity
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalGraphicsContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.ResolvedTextDirection
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import tide.model.LyricLine
import tide.model.Lyrics
import tide.model.Track
import tide.ui.parts.*
import tide.ui.state.LyricDraft
import tide.ui.state.placeOf
import tide.ui.theme.Icons
import tide.ui.theme.Tide
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

/** [page] is the words on a page of their own: larger, and out of focus away from the line being sung. [pull] takes that page down. */
@Composable
internal fun LyricsPanel(track: Track, modifier: Modifier = Modifier, side: Dp = 24.dp, page: Boolean = false, pull: Pull? = null) {
    val ui = LocalUi.current
    val loader = remember(track.videoId) { ui.lyrics(track) }
    LaunchedEffect(loader) { loader.ensure() }
    val lyrics = loader.value?.lyrics
    Box(modifier.fillMaxSize()) {
        when {
            lyrics != null && lyrics.lines.isNotEmpty() -> key(track.videoId) { Lines(track, lyrics, side, page, pull) }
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

/**
 * Where each line still is on its way to its new place. The list itself jumps; the lines follow on springs, each a
 * moment after the one above, so the verse rolls up like a wave instead of sliding as one sheet.
 */
private class Glide(count: Int) {
    private val off = FloatArray(count)
    private val speed = FloatArray(count)
    private val wait = FloatArray(count)
    private val tick = mutableIntStateOf(0)
    val pushes = mutableIntStateOf(0)

    /** Read while drawing, so a moving line costs no layout. */
    fun at(i: Int): Float { tick.intValue; return off[i] }

    fun push(by: Float, lines: IntRange, from: Int) {
        for (i in lines) { off[i] += by; wait[i] = (i - from).coerceIn(0, 8) * .020f }
        tick.intValue++; pushes.intValue++
    }

    suspend fun run() {
        var last = withFrameNanos { it }
        var moving = true
        while (moving) withFrameNanos { now ->
            var left = ((now - last) / 1e9f).coerceIn(0f, .05f); last = now
            while (left > 0f) { val step = minOf(left, .004f); left -= step; for (i in off.indices) move(i, step) }
            moving = off.indices.any { off[it] != 0f }
            tick.intValue++
        }
    }

    private fun move(i: Int, step: Float) {
        if (off[i] == 0f) return
        if (wait[i] > 0f) { wait[i] -= step; return }
        speed[i] += (-210f * off[i] - 26f * speed[i]) * step
        off[i] += speed[i] * step
        if (abs(off[i]) < .3f && abs(speed[i]) < 4f) { off[i] = 0f; speed[i] = 0f }
    }
}

/** What the finger on the words is doing: nothing, not yet clear, or taking the page down. */
private enum class Hand { Away, Down, Pulls }

@Composable
private fun Lines(track: Track, lyrics: Lyrics, side: Dp, page: Boolean, pull: Pull?) {
    val ui = LocalUi.current
    val list = rememberLazyListState()
    val motion = Tide.motion
    // A line that would fill half the page is easier to follow in parts.
    val lines = remember(lyrics) { if (lyrics.synced) lyrics.lines.inParts { it.length <= if (page) 40 else 46 }.withPauses() else lyrics.lines }
    // Words need every frame. A line timed as a whole needs them only around its start and while its dots breathe.
    val byWord = remember(lines) { lines.any { it.words.isNotEmpty() } }
    val settings by ui.graph.settings.settings.collectAsState()
    val position = rememberPosition(if (!lyrics.synced) 1000 else if (motion) 0 else 120, settings.lyricsShiftMs.toLong()) { at ->
        if (byWord) 0 else {
            val i = lines.indexOfLast { (it.startMs ?: Long.MAX_VALUE) <= at }
            val line = lines.getOrNull(i)
            // Wide awake again before the next line, or it would start a moment late.
            val soon = (lines.getOrNull(i + 1)?.startMs ?: Long.MAX_VALUE) - at < 500
            val calm = !soon && (line == null || line.text.isNotBlank() && at > (line.startMs ?: 0) + 600)
            if (calm) 80 else 0
        }
    }
    val current by remember(lines) { derivedStateOf { if (lyrics.synced) lines.indexOfLast { (it.startMs ?: Long.MAX_VALUE) <= position.longValue } else -1 } }
    // The page starts moving just before the line is sung, so that it is in place for its first word.
    val coming by remember(lines) { derivedStateOf { if (lyrics.synced) lines.indexOfLast { (it.startMs ?: Long.MAX_VALUE) <= position.longValue + LEAD_MS } else -1 } }
    val style = if (!lyrics.synced && !page) Tide.type.card.copy(lineHeight = Tide.type.lyric.lineHeight) else if (page && lyrics.synced) Tide.type.lyric.copy(fontSize = 32.sp, lineHeight = 39.sp) else Tide.type.lyric
    // The reader has the page until they ask to follow again, or leave it alone for a while.
    var reading by remember { mutableStateOf(false) }
    var touches by remember { mutableIntStateOf(0) }
    var atRest by remember { mutableStateOf(true) }
    // While the words follow the song, or are at their top, a swipe down takes the page away. Whoever has begun to read scrolls freely.
    var hand by remember { mutableStateOf(Hand.Away) }
    // The next song can begin under the finger; its words take the place of these, and nobody would let go of the page.
    DisposableEffect(pull) { onDispose { if (hand == Hand.Pulls) pull?.end(0f) } }
    val handing = if (pull == null) Modifier else Modifier.pointerInput(pull) {
        awaitEachGesture { awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial); atRest = !reading; hand = Hand.Down }
    }.nestedScroll(remember(pull, list) {
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                if (source != NestedScrollSource.UserInput || available.y == 0f) return Offset.Zero
                if (hand == Hand.Down) {
                    hand = if (available.y > 0 && (lyrics.synced && atRest || !list.canScrollBackward)) Hand.Pulls else Hand.Away
                    if (hand == Hand.Pulls && atRest) reading = false
                }
                if (hand != Hand.Pulls) return Offset.Zero
                pull.by(available.y)
                return Offset(0f, available.y)
            }
            override suspend fun onPreFling(available: Velocity): Velocity {
                if (hand != Hand.Pulls) return Velocity.Zero
                hand = Hand.Away; pull.end(available.y)
                return available
            }
        }
    })
    LaunchedEffect(list) { list.interactionSource.interactions.collect { if (it is DragInteraction.Start && hand != Hand.Pulls) { reading = true; touches++ } } }
    // A screen reader scrolls without a finger, and must keep its place as well.
    var following by remember { mutableStateOf(false) }
    LaunchedEffect(list) { snapshotFlow { list.isScrollInProgress }.collect { if (it && !following && hand != Hand.Pulls) { reading = true; touches++ } } }
    LaunchedEffect(touches, reading, list.isScrollInProgress) { if (reading && !list.isScrollInProgress) { delay(6000); reading = false } }
    val glide = remember(lines) { Glide(lines.size) }
    LaunchedEffect(glide, glide.pushes.intValue) { if (glide.pushes.intValue > 0) glide.run() }
    BoxWithConstraints(Modifier.fillMaxSize().then(handing).then(if (page) Modifier else Modifier.softEdges(36.dp)).clipToBounds()) {
        val tall = maxHeight
        val lead = with(LocalDensity.current) { (tall * .24f).roundToPx() }
        // The list reaches past the page, so a line still gliding out of sight is not dropped halfway.
        val past = if (motion && lyrics.synced) 160.dp else 0.dp
        val pastPx = with(LocalDensity.current) { past.toPx() }
        val fade = with(LocalDensity.current) { 84.dp.toPx() }
        /** How lit a line is by where it stands. On the page each line fades by itself, which spares a layer as large as the screen. */
        fun lit(i: Any, shift: Float): Float {
            if (!page) return 1f
            val info = list.layoutInfo
            val me = info.visibleItemsInfo.firstOrNull { it.key == i } ?: return if (i is String) 0f else 1f
            val top = me.offset - info.viewportStartOffset - pastPx + shift
            val middle = top + me.size / 2f
            val high = info.viewportEndOffset - info.viewportStartOffset - pastPx * 2
            // By its own edges, so that a line of three rows is gone before the page would cut it.
            val edge = minOf((top + me.size * .25f) / (fade * .7f), (high - top - me.size) / (fade * .8f)).coerceIn(0f, 1f)
            // Nobody knows which line of plain lyrics is sung, so the light follows the reader: the middle is brightest.
            return if (lyrics.synced) edge else edge * (1.35f - abs(middle / high - .42f) * 1.9f).coerceIn(.42f, 1f)
        }
        var placed by remember { mutableStateOf(false) }
        LaunchedEffect(coming, reading, lines) {
            if (reading || !lyrics.synced) return@LaunchedEffect
            val to = coming.coerceAtLeast(0)
            val there = list.layoutInfo.visibleItemsInfo
            val line = there.firstOrNull { it.index == to }
            if (placed && motion && line != null) {
                val moved = list.dispatchRawDelta((line.offset - lead).toFloat())
                if (moved != 0f) glide.push(moved, (there.first().index - 4).coerceAtLeast(0)..(there.last().index + 4).coerceAtMost(lines.lastIndex), to)
            } else { following = true; try { list.scrollToItem(to, -lead) } finally { following = false } }
            placed = true
        }
        LazyColumn(
            Modifier.fillMaxWidth().wrapContentHeight(unbounded = true).height(tall + past * 2), list,
            contentPadding = PaddingValues(top = past + 28.dp, bottom = past + if (lyrics.synced) tall * .6f else 48.dp),
        ) {
            if (page && !lyrics.synced) item { Words("These words aren't timed to the music. Scroll as you listen.", Tide.type.meta, Modifier.padding(horizontal = side).padding(top = 24.dp, bottom = 10.dp), Tide.colors.muted, lines = 2) }
            itemsIndexed(lines, key = { i, _ -> i }) { i, line ->
                val away = if (!lyrics.synced || reading) 0 else abs(i - current.coerceAtLeast(0))
                Line(line, lines.getOrNull(i + 1)?.startMs, i == current, away, lyrics.synced, page && motion, style, position, side, { glide.at(i) }, { lit(i, glide.at(i)) }, { ui.lyricDraft = LyricDraft(track, lyrics.placeOf(line, i)) }) {
                    line.startMs?.let { ui.player.seekTo((it - settings.lyricsShiftMs).coerceAtLeast(0)); reading = false; if (!ui.now.value.playing) ui.player.togglePlay() }
                }
            }
            item(key = "source") { Words("Lyrics from ${lyrics.source.removePrefix("Source: ")}", Tide.type.meta, Modifier.graphicsLayer { alpha = lit("source", 0f) }.padding(horizontal = side, vertical = 24.dp), Tide.colors.muted) }
        }
        AnimatedVisibility(reading && lyrics.synced, Modifier.align(Alignment.BottomCenter).padding(bottom = 14.dp), fadeIn(), fadeOut()) {
            MainButton("Follow the song") { reading = false }
        }
    }
}

/** How long before a line the page starts to move to it. */
private const val LEAD_MS = 280L

/** [away] is how many lines lie between this one and the one being sung. */
@Composable
internal fun Line(line: LyricLine, until: Long?, active: Boolean, away: Int, synced: Boolean, focus: Boolean, style: TextStyle, position: LongState, side: Dp, shift: () -> Float, seen: () -> Float, onHold: () -> Unit, onTap: () -> Unit) {
    val motion = Tide.motion
    val c = Tide.colors
    val ink = c.text
    val rest = if (c.light) .52f else .44f
    val blank = line.text.isBlank()
    val pause = synced && blank
    val seeks = synced && line.startMs != null
    val timed = remember(line) { if (synced && !pause) wordSpans(line) else emptyList() }
    // The last word is allowed to end, even when the next line has begun.
    val finishing by remember(timed) { derivedStateOf { timed.isNotEmpty() && position.longValue in timed.first().startMs..timed.last().endMs + SETTLE } }
    val lit = active || finishing && motion
    val colour by animateColorAsState(if (lit || !synced) ink else ink.copy(alpha = rest), if (motion) tween(if (timed.isEmpty() && lit) 240 else 420) else snap())
    val near by animateFloatAsState(if (lit || !synced) 1f else 0f, if (motion) spring(.75f, 220f) else snap())
    val faint by animateFloatAsState(1f - .13f * (away - 1).coerceIn(0, 4), if (motion) tween(420) else snap())
    // In steps: fading it would make a new blur for every line in every frame, and nobody sees the steps under the fade.
    val blur = if (!focus || away == 0 || lit) 0f else .5f + .75f * (away - 1).coerceAtMost(3)
    val measure = rememberTextMeasurer(cacheSize = 0)
    // Without times for its words a line lights up as one: guessed words would only look wrong.
    var layout by remember { mutableStateOf<TextLayoutResult?>(null) }
    val spans = remember(line, until, motion) { if (!synced || pause) emptyList() else timed }
    val graphics = LocalGraphicsContext.current
    val words = remember(layout, spans, lit, style) { if (lit && spans.isNotEmpty()) layout?.takeIf { it.layoutInput.text.text == line.text }?.let { singled(it, spans, measure, style) } else null }
    DisposableEffect(words) { onDispose { words?.forEach { it.release(graphics) } } }
    // Once the last word has settled the line has nothing left to draw until it is over.
    val now = remember(spans) { derivedStateOf { if (spans.isEmpty()) 0L else position.longValue.coerceIn(spans.first().startMs - 1, spans.maxOf { it.endMs } + SETTLE) } }
    val startsRight = layout?.let { it.layoutInput.text.isNotEmpty() && it.getParagraphDirection(0) == ResolvedTextDirection.Rtl } ?: false
    Box(
        Modifier.fillMaxWidth().padding(horizontal = side - 10.dp)
            .graphicsLayer {
                val size = .94f + .06f * near
                scaleX = size; scaleY = size
                transformOrigin = TransformOrigin(if (startsRight) 1f else 0f, .5f)
                translationY = shift()
                alpha = faint * seen()
                compositingStrategy = CompositingStrategy.ModulateAlpha
                renderEffect = if (blur > .05f) BlurEffect(blur * density, blur * density, TileMode.Decal) else null
            }
            .semantics(mergeDescendants = true) {
                if (active) stateDescription = "Singing now"
                if (seeks) { role = Role.Button; onClick("Play from here") { onTap(); true } }
                if (!blank) onLongClick("Share this line") { onHold(); true }
            },
    ) {
        // Beside the words rather than around them, so that its rounded corners don't cut their glow.
        // A line without a time has nowhere to seek to, so a tap on it shows nothing; holding it still shares it.
        if (seeks || !blank) Spacer(Modifier.matchParentSize().clearAndSetSemantics { }.clip(RoundedCornerShape(10.dp)).combinedClickable(
            remember { MutableInteractionSource() }, if (seeks) LocalIndication.current else null, onLongClick = if (blank) null else onHold, onClick = { if (seeks) onTap() },
        ))
        Box(Modifier.padding(horizontal = 10.dp, vertical = if (focus) 12.dp else 10.dp)) { if (pause) Dots(line, until, active, position, ink)
        else Text(
            // Lyrics follow their own language: a Hebrew verse starts on the right.
            line.text, Modifier.fillMaxWidth().then(
                if (words != null) Modifier.drawWithContent { words.forEach { word(it, graphics, now.value, ink, rest, glows = !c.light, lifts = motion) } } else Modifier,
            ),
            color = colour, style = style, textAlign = TextAlign.Start, onTextLayout = { layout = it },
        ) }
    }
}

/** Three dots that fill while nobody sings, so a long wait has an end in sight. */
@Composable
private fun Dots(line: LyricLine, until: Long?, active: Boolean, position: LongState, ink: Color) {
    val motion = Tide.motion
    val seen by animateFloatAsState(if (active) 1f else 0f, if (motion) tween(300) else snap())
    Spacer(Modifier.size(72.dp, 34.dp).semantics { contentDescription = "Instrumental" }.drawBehind {
        if (seen == 0f) return@drawBehind
        val start = line.startMs ?: 0
        val end = (line.endMs ?: until ?: (start + 1)).coerceAtLeast(start + 1)
        val at = position.longValue
        val done = ((at - start) / (end - start).toFloat()).coerceIn(0f, 1f)
        // They breathe, and draw in just before the voice comes.
        val breath = if (motion) 1f + .10f * sin((at - start) / 2400f * 2 * PI.toFloat()) else 1f
        val leaving = ((end - at) / 350f).coerceIn(0f, 1f)
        val radius = 6.dp.toPx() * breath * (.5f + .5f * leaving) * seen
        for (i in 0..2) {
            val lit = (done * 3 - i).coerceIn(0f, 1f)
            val x = (7 + i * 22).dp.toPx()
            drawCircle(ink.copy(alpha = (.28f + .72f * lit) * seen * leaving), radius * (.86f + .14f * lit), Offset(if (layoutDirection == androidx.compose.ui.unit.LayoutDirection.Rtl) size.width - x else x, size.height / 2))
        }
    })
}
