package tide.ui.player

import androidx.compose.ui.graphics.drawscope.Stroke
import tide.ui.theme.Grain
import tide.ui.theme.playerPalette
import tide.ui.theme.LocalPalette
import androidx.compose.material3.LocalContentColor
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Rect
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.min
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import tide.model.Rating
import tide.model.Track
import tide.player.RepeatMode
import tide.ui.parts.*
import tide.ui.state.*
import tide.ui.theme.Icons
import tide.ui.theme.Tide
import tide.ui.theme.mix
import kotlin.math.abs
import kotlin.math.roundToInt

/** The mini player floats over the page as a card; on wide screens it is a bar from edge to edge. */
val MiniHeight = 56.dp
val MiniMargin = 8.dp
private val MiniCorner = 14.dp
internal val MiniArt = 40.dp
internal val MiniGap = 8.dp

private fun lerp(from: Float, to: Float, t: Float) = from + (to - from) * t

/** The colours behind the player: the cover's own, sinking into the window. */
@Composable
private fun playerGround(track: Track): Color {
    val c = Tide.colors
    val art = rememberArtColor(track.artworkUrl)
    val target = c.window.mix(art ?: if (c.light) Color(0xFFCF8F80) else Color(0xFF7D3A55), if (c.light) .60f else .52f)
    return animateColorAsState(target, if (Tide.motion) tween(500) else snap()).value
}

/**
 * The mini player and the full player as one sheet. Dragging moves it between the two, and the cover
 * travels with it. [below] is what the sheet rests on: the tab bar.
 */
@Composable
internal fun PlayerSheet(below: Dp, wide: Boolean, expansion: Slid, modifier: Modifier = Modifier) {
    val ui = LocalUi.current
    val now by ui.now.collectAsState()
    val track = now.track ?: return
    val scope = rememberCoroutineScope()
    val motion = Tide.motion
    val c = Tide.colors

    LaunchedEffect(ui.playerOpen, motion) {
        val to = if (ui.playerOpen) 1f else 0f
        if (motion) expansion.to(to, tween(320, easing = FastOutSlowInEasing)) else expansion.put(to)
    }

    BoxWithConstraints(modifier.fillMaxSize()) {
        val full = constraints.maxHeight.toFloat()
        val density = LocalDensity.current
        val rest = full - with(density) { (below + MiniHeight).toPx() }
        val anim = expansion
        val margin = if (wide) 0.dp else MiniMargin
        val drag = rememberDraggableState { by -> anim.put((anim.value - by / rest).coerceIn(0f, 1f)) }
        val visible by remember { derivedStateOf { anim.value > 0f } }
        val ground = playerGround(track)
        val soft = rememberSoftArt(track.artworkUrl)
        var root by remember { mutableStateOf<LayoutCoordinates?>(null) }

        Box(
            Modifier.fillMaxWidth().height(maxHeight).offset { IntOffset(0, (rest * (1f - anim.value)).roundToInt()) }
                .onPlaced { root = it }
                .draggable(drag, Orientation.Vertical, onDragStopped = { velocity ->
                    val open = if (abs(velocity) > 900) velocity < 0 else anim.value > if (ui.playerOpen) .82f else .22f
                    if (open == ui.playerOpen) { if (motion) anim.to(if (open) 1f else 0f, spring(stiffness = 500f)) else anim.put(if (open) 1f else 0f) }
                    ui.playerOpen = open
                })
                .drawBehind {
                    val p = anim.value
                    // Fully open, the player's own ground covers all of this.
                    if (p >= 1f) return@drawBehind
                    // A card at rest, which spreads to the whole screen in the first part of the pull.
                    val spread = (p * 4).coerceAtMost(1f)
                    val inset = margin.toPx() * (1f - spread)
                    val tall = if (wide) size.height else lerp(MiniHeight.toPx(), size.height, spread)
                    val box = Size(size.width - inset * 2, tall)
                    val round = CornerRadius(if (wide) 0f else MiniCorner.toPx() * (1f - spread))
                    // The cover out of focus, which the full player grows from.
                    val outline = Path().apply { addRoundRect(RoundRect(Rect(Offset(inset, 0f), box), round)) }
                    clipPath(outline) {
                        drawRect(ground)
                        if (soft != null) drawImage(soft, IntOffset.Zero, IntSize(soft.width, soft.height), IntOffset(inset.toInt(), 0), IntSize(box.width.toInt() + 1, tall.toInt() + 1), filterQuality = FilterQuality.High)
                        drawRect(Color.Black.copy(alpha = if (wide) .68f else .44f))
                        drawRect(Grain)
                    }
                    // Keeps a black cover's card from sinking into a black page.
                    if (!wide && p < 1f) drawRoundRect(Color.White.copy(alpha = .10f * (1f - p)), Offset(inset, 0f), box, round, Stroke(1.dp.toPx()))
                },
        ) {
            if (visible) {
                // Keeps touches from reaching the page under the player.
                Box(Modifier.fillMaxSize().clickable(remember { MutableInteractionSource() }, null, enabled = ui.playerOpen) {}.semantics { })
                FullPlayer(track, now, { anim.value }, { root }, margin)
            }
            val miniThere by remember { derivedStateOf { anim.value < .5f } }
            if (miniThere) Box(Modifier.graphicsLayer { alpha = (1f - anim.value * 4).coerceIn(0f, 1f) }) {
                val art = rememberArtColor(track.artworkUrl)
                val palette = remember(art) { playerPalette(art) }
                CompositionLocalProvider(LocalPalette provides palette, LocalContentColor provides palette.text) { if (wide) WideBar(track, now, visible) else Mini(track, now, visible) }
            }
        }
    }
}

@Composable
private fun ProgressLine(modifier: Modifier = Modifier) {
    val ui = LocalUi.current
    val position = rememberPosition(1000)
    val now by ui.now.collectAsState()
    val c = Tide.colors
    Box(modifier.fillMaxWidth().height(2.dp).drawBehind {
        drawRect(c.text.copy(alpha = .10f))
        if (now.durationMs > 0) {
            val w = size.width * (position.longValue / now.durationMs.toFloat()).coerceIn(0f, 1f)
            drawRect(c.accent, if (layoutDirection == LayoutDirection.Rtl) Offset(size.width - w, 0f) else Offset.Zero, Size(w, size.height))
        }
    })
}

@Composable
private fun Mini(track: Track, now: NowPlaying, artHidden: Boolean) {
    val ui = LocalUi.current
    val scope = rememberCoroutineScope()
    val slide = remember { Slid(0f) }
    var settling by remember { mutableStateOf<Job?>(null) }
    // What the card says while the song that was pushed away is leaving; the next one is already being made ready.
    val latest by rememberUpdatedState(track)
    var leaving by remember { mutableStateOf<Track?>(null) }
    val shown = leaving ?: track
    val motion = Tide.motion
    val haptics = LocalHapticFeedback.current
    val density = LocalDensity.current
    Box(Modifier.fillMaxWidth().padding(horizontal = MiniMargin).height(MiniHeight).clip(RoundedCornerShape(MiniCorner))) {
        Row(
            Modifier.fillMaxSize().clickable(onClickLabel = "Open the player", role = Role.Button) { ui.playerOpen = true }
                .draggable(rememberDraggableState { slide.put(slide.value + it) }, Orientation.Horizontal, onDragStarted = { settling?.cancel(); leaving = null }, onDragStopped = { speed -> settling = scope.launch {
                    val far = slide.value
                    val way = if (far < 0) -1 else 1
                    if (abs(far) < with(density) { 56.dp.toPx() } && abs(speed) < 900 || speed * way < -300) slide.to(0f, spring(stiffness = 500f), speed)
                    else {
                        // The song leaves the way it was pushed, and the other one comes in from across.
                        val edge = with(density) { 150.dp.toPx() }
                        haptics.performHapticFeedback(HapticFeedbackType.SegmentTick)
                        leaving = latest
                        // At once, so that the work of a new song is done while the old one is on its way out.
                        if (way < 0) ui.player.next() else ui.player.previous()
                        try { if (motion) slide.to(way * edge, tween(140, easing = LinearEasing)) } finally { leaving = null }
                        if (motion) { slide.put(-way * edge * .6f); slide.to(0f, tween(260, easing = LinearOutSlowInEasing)) } else slide.put(0f)
                    }
                } }).padding(start = MiniGap, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TrackArt(shown, MiniArt, Modifier.graphicsLayer { alpha = if (artHidden) 0f else 1f }, corner = 6.dp)
            Column(Modifier.weight(1f).padding(start = 12.dp, end = 4.dp).graphicsLayer { translationX = slide.value; alpha = (1f - abs(slide.value) / 150.dp.toPx()).coerceIn(0f, 1f) }) {
                Words(shown.title, Tide.type.strong)
                // Two lines of very large text don't fit the bar; the title is the one that is missed.
                if (LocalDensity.current.fontScale < 1.5f) Words(shown.byline, Tide.type.meta, color = Tide.colors.muted)
            }
            PlayGlyph(now, 26.dp)
            IconAction(Icons.Next, "Next song", glyph = 24.dp) { ui.player.next() }
        }
        ProgressLine(Modifier.align(Alignment.BottomCenter).padding(horizontal = MiniGap).clip(CircleShape))
    }
}

@Composable
private fun PlayGlyph(now: NowPlaying, glyph: Dp) {
    val ui = LocalUi.current
    if (now.buffering) Box(Modifier.size(48.dp).semantics { contentDescription = "Loading the song" }, Alignment.Center) { CircularProgressIndicator(Modifier.size(22.dp), Tide.colors.text, 2.dp) }
    else IconAction(if (now.playing) Icons.Pause else Icons.Play, if (now.playing) "Pause" else "Play", glyph = glyph) { ui.player.togglePlay() }
}

/** The bar on tablets and landscape phones: the desktop player bar, with room for every control. */
@Composable
private fun WideBar(track: Track, now: NowPlaying, artHidden: Boolean) {
    val ui = LocalUi.current
    Box(Modifier.fillMaxWidth().height(MiniHeight).clickable(onClickLabel = "Open the player", role = Role.Button) { ui.playerOpen = true }) {
        Row(Modifier.fillMaxSize().padding(start = MiniGap, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            TrackArt(track, MiniArt, Modifier.graphicsLayer { alpha = if (artHidden) 0f else 1f }, corner = 6.dp)
            Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                Words(track.title, Tide.type.strong)
                // Two lines of very large text don't fit the bar; the title is the one that is missed.
                if (LocalDensity.current.fontScale < 1.5f) Words(track.artist, Tide.type.meta, color = Tide.colors.muted)
            }
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                ShuffleButton(); IconAction(Icons.Previous, "Previous song", glyph = 24.dp) { ui.player.previous() }
                PlayButton(now, 46.dp, 24.dp)
                IconAction(Icons.Next, "Next song", glyph = 24.dp) { ui.player.next() }; RepeatButton()
            }
            Row(Modifier.weight(1f), Arrangement.End, Alignment.CenterVertically) {
                LikeButton(track)
                IconAction(Icons.Lyrics, "Lyrics") { ui.panel = PlayerPanel.Lyrics; ui.playerOpen = true }
                IconAction(Icons.Queue, "Queue") { ui.panel = PlayerPanel.Queue; ui.playerOpen = true }
            }
        }
        ProgressLine(Modifier.align(Alignment.TopCenter))
    }
}

@Composable
private fun PlayButton(now: NowPlaying, side: Dp, glyph: Dp) {
    val ui = LocalUi.current
    val c = Tide.colors
    Box(
        Modifier.padding(horizontal = 4.dp).size(side).clip(CircleShape).background(c.accent).clickable(role = Role.Button) { ui.player.togglePlay() }
            .semantics { contentDescription = if (now.playing) "Pause" else "Play"; if (now.buffering) stateDescription = "Loading the song" },
        Alignment.Center,
    ) {
        if (now.buffering) CircularProgressIndicator(Modifier.size(glyph), c.onAccent, 2.5.dp)
        else Icon(if (now.playing) Icons.Pause else Icons.Play, null, Modifier.size(glyph), c.onAccent)
    }
}

/** A dot says that it is on, and a [wave] that it does more than that. */
@Composable
private fun ToggleGlyph(icon: ImageVector, label: String, on: Boolean, state: String, wave: Boolean = false, onClick: () -> Unit) {
    val c = Tide.colors
    Box(Modifier.semantics { stateDescription = state }, Alignment.Center) {
        IconAction(icon, label, tint = if (on) c.accentInk else c.text.copy(alpha = .8f), onClick = onClick)
        if (wave) Spacer(Modifier.align(Alignment.BottomCenter).padding(bottom = 4.dp).size(16.dp, 5.dp).drawWithCache {
            val w = size.width; val middle = size.height / 2; val high = size.height * .8f
            val line = Path().apply { moveTo(0f, middle); quadraticTo(w * .125f, middle - high, w * .25f, middle); for (i in 1..3) quadraticTo(w * (.125f + i * .25f), middle + if (i % 2 == 1) high else -high, w * (i + 1) / 4, middle) }
            onDrawBehind { drawPath(line, c.accentInk, style = Stroke(1.8.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)) }
        }) else if (on) Box(Modifier.align(Alignment.BottomCenter).padding(bottom = 5.dp).size(4.dp).clip(CircleShape).background(c.accentInk))
    }
}

@Composable
internal fun ShuffleButton() {
    val ui = LocalUi.current
    val state by ui.queue.collectAsState()
    ToggleGlyph(if (state.smart) Icons.SmartShuffle else Icons.Shuffle, "Shuffle", state.shuffle, if (state.smart) "Smart, with new songs mixed in" else if (state.shuffle) "On" else "Off", wave = state.smart) { ui.nextShuffle() }
}

@Composable
internal fun RepeatButton() {
    val ui = LocalUi.current
    val state by ui.queue.collectAsState()
    val words = when (state.repeat) { RepeatMode.Off -> "Off"; RepeatMode.All -> "Whole queue"; RepeatMode.One -> "This song" }
    ToggleGlyph(if (state.repeat == RepeatMode.One) Icons.RepeatOne else Icons.Repeat, "Repeat", state.repeat != RepeatMode.Off, words) {
        ui.player.setRepeat(when (state.repeat) { RepeatMode.Off -> RepeatMode.All; RepeatMode.All -> RepeatMode.One; RepeatMode.One -> RepeatMode.Off })
    }
}

@Composable
internal fun LikeButton(track: Track) {
    val ui = LocalUi.current
    val liked = ui.ratings[track.videoId] == Rating.Liked
    IconAction(if (liked) Icons.LikeOn else Icons.Like, if (liked) "Remove like" else "Like", tint = if (liked) Tide.colors.accentInk else Tide.colors.text) { ui.rate(track, Rating.Liked) }
}

fun speedWords(speed: Float): String = (speed * 100).roundToInt().let { "${it / 100}" + (it % 100).let { r -> if (r == 0) "" else "." + r.toString().padStart(2, '0').trimEnd('0') } } + "×"

/** What is left of the sleep timer, counted in minutes. */
@Composable
fun sleepWords(at: Long?, afterTrack: Boolean): String? {
    val ui = LocalUi.current
    if (afterTrack) return "This song"
    if (at == null) return null
    val left by produceState(at - ui.clock.now(), at) { while (true) { value = at - ui.clock.now(); delay(5000) } }
    return if (left > 0) "${(left + 59_999) / 60_000} min" else null
}
