package tide.ui.player

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.animation.core.FastOutSlowInEasing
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
import androidx.compose.ui.platform.LocalDensity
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
private val MiniArt = 40.dp
private val MiniGap = 8.dp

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
fun PlayerSheet(below: Dp, wide: Boolean, expansion: Animatable<Float, AnimationVector1D>, modifier: Modifier = Modifier) {
    val ui = LocalUi.current
    val now by ui.now.collectAsState()
    val track = now.track ?: return
    val scope = rememberCoroutineScope()
    val motion = Tide.motion
    val c = Tide.colors

    LaunchedEffect(ui.playerOpen, motion) {
        val to = if (ui.playerOpen) 1f else 0f
        if (motion) expansion.animateTo(to, tween(320, easing = FastOutSlowInEasing)) else expansion.snapTo(to)
    }

    BoxWithConstraints(modifier.fillMaxSize()) {
        val full = constraints.maxHeight.toFloat()
        val density = LocalDensity.current
        val rest = full - with(density) { (below + MiniHeight).toPx() }
        val anim = expansion
        val margin = if (wide) 0.dp else MiniMargin
        val drag = rememberDraggableState { by -> scope.launch { anim.snapTo((anim.value - by / rest).coerceIn(0f, 1f)) } }
        val visible by remember { derivedStateOf { anim.value > 0f } }
        val ground = playerGround(track)
        var root by remember { mutableStateOf<LayoutCoordinates?>(null) }

        Box(
            Modifier.fillMaxWidth().height(maxHeight).offset { IntOffset(0, (rest * (1f - anim.value)).roundToInt()) }
                .onPlaced { root = it }
                .draggable(drag, Orientation.Vertical, onDragStopped = { velocity ->
                    val open = if (abs(velocity) > 900) velocity < 0 else anim.value > if (ui.playerOpen) .82f else .22f
                    if (open == ui.playerOpen) { if (motion) anim.animateTo(if (open) 1f else 0f, spring(stiffness = 500f)) else anim.snapTo(if (open) 1f else 0f) }
                    ui.playerOpen = open
                })
                .drawBehind {
                    val p = anim.value
                    // A card at rest, which spreads to the whole screen in the first part of the pull.
                    val spread = (p * 4).coerceAtMost(1f)
                    val inset = margin.toPx() * (1f - spread)
                    val tall = if (wide) size.height else lerp(MiniHeight.toPx(), size.height, spread)
                    val box = Size(size.width - inset * 2, tall)
                    val round = CornerRadius(if (wide) 0f else MiniCorner.toPx() * (1f - spread))
                    drawRoundRect(c.raised, Offset(inset, 0f), box, round)
                    if (p < 1f) {
                        if (wide) drawRect(Brush.horizontalGradient(listOf(ground.copy(alpha = .9f), ground.copy(alpha = .15f))), size = Size(size.width, MiniHeight.toPx()), alpha = 1f - p)
                        else drawRoundRect(ground, Offset(inset, 0f), box, round, alpha = 1f - p)
                    }
                    if (p > 0f) drawRoundRect(Brush.verticalGradient(0f to ground, .55f to ground.mix(c.window, .35f), 1f to c.window), Offset(inset, 0f), box, round, alpha = (p * 2).coerceAtMost(1f))
                },
        ) {
            if (visible) {
                // Keeps touches from reaching the page under the player.
                Box(Modifier.fillMaxSize().clickable(remember { MutableInteractionSource() }, null, enabled = ui.playerOpen) {}.semantics { })
                FullPlayer(track, now, { anim.value }, { root }, margin)
            }
            val miniThere by remember { derivedStateOf { anim.value < .5f } }
            if (miniThere) Box(Modifier.graphicsLayer { alpha = (1f - anim.value * 4).coerceIn(0f, 1f) }) { if (wide) WideBar(track, now, visible) else Mini(track, now, visible) }
        }
    }
}

@Composable
private fun ProgressLine(modifier: Modifier = Modifier) {
    val ui = LocalUi.current
    val position = rememberPosition(500)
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
    val slide = remember { Animatable(0f) }
    Box(Modifier.fillMaxWidth().padding(horizontal = MiniMargin).height(MiniHeight).clip(RoundedCornerShape(MiniCorner))) {
        Row(
            Modifier.fillMaxSize().clickable(onClickLabel = "Open the player", role = Role.Button) { ui.playerOpen = true }
                .draggable(rememberDraggableState { scope.launch { slide.snapTo((slide.value + it * .6f).coerceIn(-160f, 160f)) } }, Orientation.Horizontal, onDragStopped = {
                    val far = slide.value
                    if (far < -90) ui.player.next() else if (far > 90) ui.player.previous()
                    slide.animateTo(0f, tween(180))
                }).padding(start = MiniGap, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TrackArt(track, MiniArt, Modifier.graphicsLayer { alpha = if (artHidden) 0f else 1f }, corner = 6.dp)
            Column(Modifier.weight(1f).padding(start = 12.dp, end = 4.dp).graphicsLayer { translationX = slide.value }) {
                Words(track.title, Tide.type.strong)
                Words(track.artist, Tide.type.meta, color = Tide.colors.muted)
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
                Words(track.artist, Tide.type.meta, color = Tide.colors.muted)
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

@Composable
private fun ToggleGlyph(icon: ImageVector, label: String, on: Boolean, state: String, onClick: () -> Unit) {
    val c = Tide.colors
    Box(Modifier.semantics { stateDescription = state }, Alignment.Center) {
        IconAction(icon, label, tint = if (on) c.accentInk else c.text.copy(alpha = .8f), onClick = onClick)
        if (on) Box(Modifier.align(Alignment.BottomCenter).padding(bottom = 5.dp).size(4.dp).clip(CircleShape).background(c.accentInk))
    }
}

@Composable
private fun ShuffleButton() {
    val ui = LocalUi.current
    val state by ui.queue.collectAsState()
    ToggleGlyph(Icons.Shuffle, "Shuffle", state.shuffle, if (state.shuffle) "On" else "Off") { ui.player.setShuffle(!state.shuffle) }
}

@Composable
private fun RepeatButton() {
    val ui = LocalUi.current
    val state by ui.queue.collectAsState()
    val words = when (state.repeat) { RepeatMode.Off -> "Off"; RepeatMode.All -> "Whole queue"; RepeatMode.One -> "This song" }
    ToggleGlyph(if (state.repeat == RepeatMode.One) Icons.RepeatOne else Icons.Repeat, "Repeat", state.repeat != RepeatMode.Off, words) {
        ui.player.setRepeat(when (state.repeat) { RepeatMode.Off -> RepeatMode.All; RepeatMode.All -> RepeatMode.One; RepeatMode.One -> RepeatMode.Off })
    }
}

@Composable
private fun LikeButton(track: Track) {
    val ui = LocalUi.current
    val liked = ui.ratings[track.videoId] == Rating.Liked
    IconAction(if (liked) Icons.LikeOn else Icons.Like, if (liked) "Remove like" else "Like", tint = if (liked) Tide.colors.accentInk else Tide.colors.text) { ui.rate(track, Rating.Liked) }
}

@Composable
private fun DislikeButton(track: Track) {
    val ui = LocalUi.current
    val on = ui.ratings[track.videoId] == Rating.Disliked
    IconAction(if (on) Icons.DislikeOn else Icons.Dislike, if (on) "Remove dislike" else "Dislike", tint = if (on) Tide.colors.accentInk else Tide.colors.text) { ui.rate(track, Rating.Disliked) }
}

@Composable
private fun FullPlayer(track: Track, now: NowPlaying, progress: () -> Float, root: () -> LayoutCoordinates?, margin: Dp) {
    val ui = LocalUi.current
    val fade = Modifier.graphicsLayer { alpha = ((progress() - .35f) / .65f).coerceIn(0f, 1f) }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val landscape = maxWidth >= 600.dp && maxWidth > maxHeight
        val short = maxHeight < 560.dp
        val safe = Modifier.padding(screenInsets())
        when {
            // A phone on its side: the cover, the words or the queue on one half, the controls on the other.
            landscape && short -> Row(safe.fillMaxSize().padding(horizontal = 20.dp)) {
                Box(Modifier.weight(1f).fillMaxHeight().padding(vertical = 14.dp)) { Region(track, ui.panel, progress, root, margin, fade) }
                Spacer(Modifier.width(24.dp))
                Column(Modifier.weight(1.15f).fillMaxHeight(), Arrangement.Center) {
                    TopBar(track, fade)
                    Spacer(Modifier.weight(1f))
                    Title(track, now, false, fade); SeekBar(fade); Transport(now, fade, 60.dp); Extras(fade)
                    Spacer(Modifier.weight(1f))
                }
            }
            // A tablet: the song on the left, what goes with it always open on the right.
            landscape -> Row(safe.fillMaxSize()) {
                Column(Modifier.weight(1.1f).fillMaxHeight().padding(horizontal = 40.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    TopBar(track, fade)
                    Box(Modifier.weight(1f).fillMaxWidth().padding(vertical = 16.dp)) { Region(track, PlayerPanel.Art, progress, root, margin, fade) }
                    Column(Modifier.widthIn(max = 560.dp).padding(bottom = 20.dp)) { Title(track, now, false, fade); SeekBar(fade); Transport(now, fade, 72.dp); Extras(fade, panels = false) }
                }
                Column(Modifier.weight(1f).fillMaxHeight().then(fade).padding(top = 8.dp, end = 24.dp, bottom = 20.dp).clip(RoundedCornerShape(18.dp)).background(Tide.colors.window.copy(alpha = .45f))) {
                    val panel = if (ui.panel == PlayerPanel.Lyrics) PlayerPanel.Lyrics else PlayerPanel.Queue
                    Row(Modifier.padding(start = 16.dp, top = 8.dp), Arrangement.spacedBy(8.dp)) {
                        Chip("Queue", panel == PlayerPanel.Queue) { ui.panel = PlayerPanel.Queue }
                        Chip("Lyrics", panel == PlayerPanel.Lyrics) { ui.panel = PlayerPanel.Lyrics }
                    }
                    if (panel == PlayerPanel.Lyrics) LyricsPanel(track, side = 24.dp) else QueuePanel(side = 20.dp, heading = false, current = false)
                }
            }
            else -> Column(safe.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
                val inner = Modifier.widthIn(max = 600.dp)
                // Tall phones share the spare height between the cover and the controls instead of leaving it all around the cover.
                val air = ((this@BoxWithConstraints.maxHeight - 720.dp) / 8).coerceIn(0.dp, 16.dp)
                TopBar(track, fade.then(inner).padding(horizontal = 8.dp))
                Box(Modifier.weight(1f).fillMaxWidth().padding(top = air)) { Region(track, ui.panel, progress, root, margin, fade) }
                Column(inner.padding(start = 20.dp, end = 20.dp, bottom = air / 2)) {
                    Title(track, now, ui.panel != PlayerPanel.Art, fade)
                    SeekBar(fade)
                    Transport(now, fade.padding(vertical = air), 66.dp)
                    Extras(fade)
                }
            }
        }
    }
}

@Composable
private fun TopBar(track: Track, modifier: Modifier) {
    val ui = LocalUi.current
    val state by ui.queue.collectAsState()
    Row(modifier.fillMaxWidth().heightIn(min = 52.dp), verticalAlignment = Alignment.CenterVertically) {
        IconAction(Icons.Down, "Close the player") { ui.playerOpen = false }
        Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
            if (state.contextTitle.isNotEmpty()) {
                Words("Playing from", Tide.type.tiny, color = Tide.colors.text.copy(alpha = .72f), align = TextAlign.Center)
                Words(state.contextTitle, Tide.type.label, align = TextAlign.Center)
            }
        }
        IconAction(Icons.More, "Options for ${track.title}") { ui.sheet = Sheet.Song(track, SongOrigin.Player) }
    }
}

@Composable
private fun Region(track: Track, panel: PlayerPanel, progress: () -> Float, root: () -> LayoutCoordinates?, margin: Dp, fade: Modifier) {
    when (panel) {
        PlayerPanel.Art -> ArtPager(progress, root, margin)
        PlayerPanel.Lyrics -> Box(fade.fillMaxSize(), Alignment.TopCenter) { LyricsPanel(track, Modifier.widthIn(max = 640.dp)) }
        PlayerPanel.Queue -> Box(fade.fillMaxSize(), Alignment.TopCenter) { QueuePanel(Modifier.widthIn(max = 640.dp).softEdges(0.dp, 28.dp), 24.dp, source = false, current = false) }
    }
}

/** The cover. Swipe for the next or the last song; it shrinks into the mini player as the sheet closes. */
@Composable
private fun ArtPager(progress: () -> Float, root: () -> LayoutCoordinates?, margin: Dp) {
    val ui = LocalUi.current
    val state by ui.queue.collectAsState()
    val index = state.index.coerceAtLeast(0)
    val latest by rememberUpdatedState(index)
    val pager = rememberPagerState(index) { state.queue.size }
    val dragging by pager.interactionSource.collectIsDraggedAsState()
    var swiped by remember { mutableStateOf(false) }
    val motion = Tide.motion
    if (dragging) swiped = true
    LaunchedEffect(index, state.queue.size) {
        if (pager.currentPage != index && !pager.isScrollInProgress) {
            if (motion && abs(pager.currentPage - index) == 1) pager.animateScrollToPage(index) else pager.scrollToPage(index)
        }
    }
    LaunchedEffect(pager) {
        snapshotFlow { pager.settledPage to pager.isScrollInProgress }.collect { (page, moving) ->
            if (!moving && swiped) { swiped = false; if (page != latest) ui.player.jumpTo(page) }
        }
    }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val side = min(min(maxWidth - 40.dp, maxHeight - 12.dp), 560.dp).coerceAtLeast(80.dp)
        val density = LocalDensity.current
        val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
        var shift by remember { mutableStateOf(Offset.Zero) }
        val small = with(density) { MiniArt.toPx() / side.toPx() }
        HorizontalPager(
            pager,
            Modifier.fillMaxSize().onPlaced { me ->
                // From the cover's place here to its place in the mini player.
                val top = root() ?: return@onPlaced
                val s = with(density) { side.toPx() }; val gap = with(density) { MiniGap.toPx() }
                val at = top.localPositionOf(me, Offset((me.size.width - s) / 2, (me.size.height - s) / 2))
                val edge = gap + with(density) { margin.toPx() }
                shift = Offset((if (rtl) top.size.width - edge - s * small else edge) - at.x, gap - at.y)
            }.graphicsLayer {
                val t = progress()
                val scale = lerp(small, 1f, t)
                scaleX = scale; scaleY = scale
                val s = side.toPx()
                transformOrigin = TransformOrigin(((size.width - s) / 2) / size.width, ((size.height - s) / 2) / size.height)
                translationX = lerp(shift.x, 0f, t); translationY = lerp(shift.y, 0f, t)
            },
            beyondViewportPageCount = 1, key = { it },
        ) { page ->
            val track = state.queue.getOrNull(page) ?: return@HorizontalPager
            Box(Modifier.fillMaxSize().graphicsLayer { alpha = if (page == pager.currentPage || progress() > .98f) 1f else 0f }, Alignment.Center) {
                Box(Modifier.shadow(22.dp, RoundedCornerShape(12.dp)).size(side).clip(RoundedCornerShape(12.dp)).semantics { contentDescription = "Cover of ${track.album.ifEmpty { track.title }}" }) {
                    ArtFill(track.artworkUrl, track.album.ifEmpty { track.title }, Cover.Song, side)
                }
            }
        }
    }
}

@Composable
private fun Title(track: Track, now: NowPlaying, compact: Boolean, modifier: Modifier) {
    val ui = LocalUi.current
    val c = Tide.colors
    Row(modifier.fillMaxWidth().heightIn(min = 68.dp).padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        if (compact) TrackArt(track, 48.dp, Modifier.clickable(onClickLabel = "Show the cover") { ui.panel = PlayerPanel.Art }, corner = 6.dp).also { Spacer(Modifier.width(12.dp)) }
        Column(Modifier.weight(1f)) {
            val album = track.albumId != null
            Words(
                track.title, if (compact) Tide.type.card else Tide.type.section.copy(fontSize = Tide.type.section.fontSize * 1.12f, lineHeight = Tide.type.section.lineHeight * 1.12f),
                (if (Tide.motion) Modifier.basicMarquee(iterations = 2, initialDelayMillis = 2500) else Modifier).then(if (album) Modifier.clickable(onClickLabel = "Go to album") { ui.openAlbum(track) } else Modifier),
            )
            Row(Modifier.clickable(onClickLabel = "Go to artist") { ui.openArtist(track) }.padding(vertical = 3.dp), verticalAlignment = Alignment.CenterVertically) {
                if (track.explicit) { Explicit(); Spacer(Modifier.width(7.dp)) }
                Words(if (now.error != null) "This song won't play. Skip it or try again." else track.artist, Tide.type.row, color = if (now.error != null) c.accentInk else c.text.copy(alpha = .76f))
            }
        }
        DislikeButton(track)
        LikeButton(track)
    }
}

/** Playback controls keep their order in every language. */
@Composable
private fun Transport(now: NowPlaying, modifier: Modifier, side: Dp) {
    val ui = LocalUi.current
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
        Row(modifier.fillMaxWidth().padding(vertical = 4.dp), Arrangement.SpaceBetween, Alignment.CenterVertically) {
            ShuffleButton()
            IconAction(Icons.Previous, "Previous song", Modifier.size(56.dp), glyph = 32.dp) { ui.player.previous() }
            PlayButton(now, side, side * .47f)
            IconAction(Icons.Next, "Next song", Modifier.size(56.dp), glyph = 32.dp) { ui.player.next() }
            RepeatButton()
        }
    }
}

@Composable
private fun Extras(modifier: Modifier, panels: Boolean = true) {
    val ui = LocalUi.current
    val state by ui.queue.collectAsState()
    val settings by ui.graph.settings.settings.collectAsState()
    val speed = settings.audio.speed
    Row(modifier.fillMaxWidth().padding(top = 2.dp, bottom = 8.dp)) {
        val cell = Modifier.weight(1f)
        fun flip(panel: PlayerPanel) { ui.panel = if (ui.panel == panel) PlayerPanel.Art else panel }
        if (panels) {
            Extra(Icons.Lyrics, "Lyrics", ui.panel == PlayerPanel.Lyrics, cell) { flip(PlayerPanel.Lyrics) }
            Extra(Icons.Queue, "Queue", ui.panel == PlayerPanel.Queue, cell) { flip(PlayerPanel.Queue) }
        }
        Extra(Icons.Sleep, sleepWords(state.sleepAtEpochMs, state.sleepAfterTrack) ?: "Sleep", state.sleepAtEpochMs != null || state.sleepAfterTrack, cell, "Sleep timer") { ui.sheet = Sheet.Sleep }
        Extra(Icons.Speed, if (speed == 1f) "Speed" else speedWords(speed), speed != 1f, cell, "Playback speed") { ui.sheet = Sheet.Speed }
        Extra(Icons.Share, "Share", false, cell) { state.current?.let(ui::share) }
    }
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

@Composable
private fun Extra(icon: ImageVector, text: String, on: Boolean, modifier: Modifier, label: String = text, onClick: () -> Unit) {
    val c = Tide.colors
    val ink = if (on) c.accentInk else c.text.copy(alpha = .8f)
    Column(
        modifier.heightIn(min = 52.dp).clip(RoundedCornerShape(12.dp)).clickable(role = Role.Button, onClick = onClick).semantics { contentDescription = label; if (on) stateDescription = if (text == label) "On" else text }.padding(vertical = 5.dp),
        Arrangement.Center, Alignment.CenterHorizontally,
    ) {
        Icon(icon, null, Modifier.size(22.dp), ink)
        Words(text, Tide.type.tiny, Modifier.padding(top = 4.dp).semantics { }, ink, align = TextAlign.Center)
    }
}
