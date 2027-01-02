package tide.ui.player

import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.graphics.ImageBitmap
import tide.ui.theme.Grain
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.min
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import tide.model.Track
import tide.ui.DarkSystemBars
import tide.ui.path.TravelStrip
import tide.ui.path.rememberTravel
import tide.ui.parts.*
import tide.ui.state.*
import tide.ui.theme.Icons
import tide.ui.theme.LocalPalette
import tide.ui.theme.Tide
import tide.ui.theme.playerPalette
import kotlin.math.abs

private fun lerp(from: Float, to: Float, t: Float) = from + (to - from) * t
private val OFFLINE = tide.data.MusicError.Offline().message

/**
 * The full player. It is always dark and takes its one accent from the cover, so every song has its own.
 * On a phone held upright the cover fills the top from edge to edge and sinks into its own colours.
 */
@Composable
internal fun FullPlayer(track: Track, now: NowPlaying, progress: () -> Float, root: () -> LayoutCoordinates?, margin: Dp) {
    val ui = LocalUi.current
    val art = rememberArtColor(track.artworkUrl)
    val palette = remember(art) { playerPalette(art) }
    val settings by ui.graph.settings.settings.collectAsState()
    val turning = remember { Turning() }
    DarkSystemBars(ui.playerOpen)
    CompositionLocalProvider(LocalPalette provides palette, LocalContentColor provides palette.text) {
        val fade = Modifier.graphicsLayer { alpha = ((progress() - .35f) / .65f).coerceIn(0f, 1f) }
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val landscape = maxWidth >= 600.dp && maxWidth > maxHeight
            val short = maxHeight < 560.dp
            val insets = screenInsets()
            val safe = Modifier.padding(insets)
            val upright = !landscape
            // The cover starts at the very top of the screen and is a little taller than wide. Covers are square,
            // so that costs a tenth of it on either side; the page carries on below in its colours.
            val side = min(maxWidth * 1.24f, maxHeight * .60f)
            val extended = rememberExtendedArt(track.artworkUrl, if (upright) 0f else .12f, if (upright) side / maxHeight else .6f)
            // The lyrics lie over the player as a sheet: 0 covers it, 1 is out of sight below.
            val motion = Tide.motion
            val words = upright && ui.panel == PlayerPanel.Lyrics
            val down = remember { Slid(if (words) 0f else 1f) }
            // What the lyrics were opened over, until they cover it. Closing them always leads to the cover.
            var beneath by remember { mutableStateOf(PlayerPanel.Art) }
            LaunchedEffect(ui.panel, words, motion) {
                if (!words) beneath = ui.panel
                val to = if (words) 0f else 1f
                if (motion) down.to(to, tween(300, easing = FastOutSlowInEasing)) else down.put(to)
                if (words) beneath = PlayerPanel.Art
            }
            val bare by remember { derivedStateOf { down.value > 0f } }
            val gone by remember { derivedStateOf { down.value >= 1f } }
            // The lyrics page has a ground of its own; drawing this one under it would be wasted.
            if (bare || !words) Backdrop(
                extended, ui.panel != PlayerPanel.Art || landscape,
                Modifier.graphicsLayer { alpha = ((progress() - .25f) / .45f).coerceIn(0f, 1f) },
            )
            when {
                // A phone on its side: the cover, the words or the queue on one half, the controls on the other.
                landscape && short -> Row(safe.fillMaxSize().padding(horizontal = 20.dp)) {
                    Box(Modifier.weight(1f).fillMaxHeight().padding(vertical = 14.dp)) { Region(turning, track, ui.panel, progress, root, margin, fade) }
                    Spacer(Modifier.width(24.dp))
                    Column(Modifier.weight(1.15f).fillMaxHeight(), Arrangement.Center) {
                        TopBar(track, fade)
                        Spacer(Modifier.weight(1f))
                        Title(track, now, false, fade, small = true); WaveSeek(fade); Transport(now, fade, 58.dp); Spacer(Modifier.height(8.dp)); Dock(track, fade)
                        Spacer(Modifier.weight(1f))
                    }
                }
                // A tablet: the song on the left, what goes with it always open on the right.
                landscape -> Row(safe.fillMaxSize()) {
                    Column(Modifier.weight(1.1f).fillMaxHeight().padding(horizontal = 40.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        TopBar(track, fade)
                        Box(Modifier.weight(1f).fillMaxWidth().padding(vertical = 16.dp)) { Region(turning, track, PlayerPanel.Art, progress, root, margin, fade) }
                        Column(Modifier.widthIn(max = 560.dp).padding(bottom = 28.dp)) {
                            val queue by ui.queue.collectAsState()
                            val fresh = ui.isNew(track, queue)
                            if (fresh) NewSongRow(track, fade)
                            Title(track, now, false, fade, told = fresh); WaveSeek(fade); Transport(now, fade.padding(top = 6.dp), 72.dp) }
                    }
                    Column(Modifier.weight(1f).fillMaxHeight().then(fade).padding(top = 8.dp, end = 24.dp, bottom = 20.dp).clip(RoundedCornerShape(22.dp)).background(Color.Black.copy(alpha = .26f))) {
                        val panel = if (ui.panel == PlayerPanel.Lyrics) PlayerPanel.Lyrics else PlayerPanel.Queue
                        Row(Modifier.padding(start = 16.dp, top = 8.dp), Arrangement.spacedBy(8.dp)) {
                            Chip("Queue", panel == PlayerPanel.Queue) { ui.panel = PlayerPanel.Queue }
                            Chip("Lyrics", panel == PlayerPanel.Lyrics) { ui.panel = PlayerPanel.Lyrics }
                        }
                        if (panel == PlayerPanel.Lyrics) LyricsPanel(track, side = 24.dp) else QueuePanel(side = 20.dp, heading = false, current = false)
                    }
                }
                else -> {
                    val width = maxWidth; val height = maxHeight
                    // The box lets the cover keep its own height.
                    if (bare || !words) Box(Modifier.fillMaxSize().then(if (words) Modifier.clearAndSetSemantics { } else Modifier)) {
                        Upright(track, now, if (words) beneath else ui.panel, settings.fullScreenCover, width, height, side, progress, root, margin, fade, safe)
                    }
                    if (words || !gone) {
                        val scope = rememberCoroutineScope()
                        val full = constraints.maxHeight.toFloat().coerceAtLeast(1f)
                        val pull = remember(full, motion) {
                            Pull({ by -> down.put((down.value + by / full).coerceIn(0f, 1f)) }) { speed ->
                                if (speed > 900 || speed > -900 && down.value > .18f) ui.panel = PlayerPanel.Art
                                else scope.launch { if (motion) down.to(0f, spring(stiffness = 500f)) else down.put(0f) }
                            }
                        }
                        LyricsPage(track, now, pull, fade.graphicsLayer {
                            translationY = down.value * size.height
                            val round = (down.value * 12f).coerceAtMost(1f) * 28.dp.toPx()
                            clip = round > 0f; shape = RoundedCornerShape(topStart = round, topEnd = round)
                        })
                    }
                }
            }
        }
    }
}

@Composable
private fun Upright(
    track: Track, now: NowPlaying, panel: PlayerPanel, bleed: Boolean, width: Dp, height: Dp, side: Dp,
    progress: () -> Float, root: () -> LayoutCoordinates?, margin: Dp, fade: Modifier, safe: Modifier,
) {
    val turning = remember { Turning() }
    val front = inFront(track, turning)
    val ui = LocalUi.current
    val taken = rememberTakenDown { ui.panel = PlayerPanel.Art }
    if (bleed) BleedCover(turning, panel == PlayerPanel.Art, width, side, progress, margin)
    // With the queue open a swipe down closes the queue, and only from the cover the player.
    Column((if (panel == PlayerPanel.Queue) Modifier.takesDown(taken) else Modifier).then(safe).fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
        val inner = Modifier.widthIn(max = 600.dp)
        val onCover = bleed && panel == PlayerPanel.Art
        if (onCover) CloseOverCover(fade.align(Alignment.Start).padding(start = 10.dp)) else TopBar(track, fade.then(inner).padding(horizontal = 8.dp))
        // On a tall phone the line being sung stands large where the cover has sunk into its colours.
        val stage = onCover && height >= 740.dp
        Box(Modifier.weight(1f).fillMaxWidth().then(if (panel == PlayerPanel.Queue) with(taken) { Modifier.follows() } else Modifier)) {
            if (!bleed || panel != PlayerPanel.Art) Region(turning, track, panel, progress, root, margin, fade)
            if (stage) Stage(front, fade.then(inner).turned(turning, 90.dp).align(Alignment.BottomCenter).padding(bottom = 14.dp))
        }
        Column(inner.padding(horizontal = 24.dp)) {
            val queue by ui.queue.collectAsState()
            val fresh = panel == PlayerPanel.Art && height >= 600.dp && ui.isNew(front, queue)
            if (fresh) NewSongRow(front, fade.turned(turning, 56.dp))
            Title(front, now, panel != PlayerPanel.Art, fade, told = fresh, small = height < 700.dp, menu = onCover, words = Modifier.turned(turning, 56.dp))
            WaveSeek(fade) { if (onCover) Unusual() }
            val air = ((height - 640.dp) / 14).coerceIn(4.dp, 16.dp)
            Transport(now, fade.padding(top = air / 2, bottom = air + 4.dp), if (height < 700.dp) 62.dp else 72.dp)
            Dock(track, fade, upNext = stage)
            Spacer(Modifier.height(10.dp))
        }
    }
}

/** The cover's colours, far out of focus, and dark enough at the bottom for white text. */
@Composable
private fun Backdrop(picture: ImageBitmap?, reading: Boolean, modifier: Modifier) {
    // Words and lists need a darker page than a photograph does.
    val deep by animateFloatAsState(if (reading) 1f else 0f, if (Tide.motion) tween(300) else snap())
    val ground = Tide.colors.window
    Box(modifier.fillMaxSize().background(ground)) {
        AnimatedContent(picture, Modifier.fillMaxSize(), transitionSpec = { fadeIn(tween(600)) togetherWith fadeOut(tween(600)) }) { image ->
            Spacer(Modifier.fillMaxSize().drawBehind {
                if (image != null) drawImage(image, dstSize = IntSize(size.width.toInt() + 1, size.height.toInt() + 1), filterQuality = FilterQuality.High)
            })
        }
        Spacer(Modifier.fillMaxSize().drawBehind {
            drawRect(Brush.verticalGradient(0f to Color.Black.copy(alpha = .20f + .26f * deep), .5f to Color.Black.copy(alpha = .18f + .32f * deep), .78f to Color.Black.copy(alpha = .46f + .10f * deep), 1f to Color.Black.copy(alpha = .62f)))
            drawRect(Grain)
        })
    }
}

/** The covers as they are being turned, so that the words under them can go along. */
private class Turning {
    var pager by mutableStateOf<PagerState?>(null)
    /** How far the covers are from lying still, from -.5 to .5; at its ends one song hands over to the next. */
    val shift get() = pager?.currentPageOffsetFraction ?: 0f
}

/** What belongs to the cover in front: it gives way as the cover leaves, and the next song's comes in with its own. */
@Composable
private fun Modifier.turned(turning: Turning, far: Dp): Modifier {
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    return graphicsLayer {
        val shift = turning.shift
        alpha = (1f - abs(shift) * 2.4f).coerceIn(0f, 1f)
        translationX = -shift * 2 * far.toPx() * if (rtl) -1 else 1
    }
}

/** The song whose cover is in front. While covers turn that is not always the one that plays. */
@Composable
private fun inFront(track: Track, turning: Turning): Track {
    val state by LocalUi.current.queue.collectAsState()
    val front by remember(turning) { derivedStateOf { turning.pager?.takeIf { abs(it.currentPage - state.index) == 1 }?.let { state.queue.getOrNull(it.currentPage) } } }
    return front ?: track
}

/** Keeps the covers and the queue on the same song, whichever moved. */
@Composable
private fun rememberCovers(count: Int, index: Int, turning: Turning): PagerState {
    val ui = LocalUi.current
    val latest by rememberUpdatedState(index)
    val pager = rememberPagerState(index) { count }
    val dragging by pager.interactionSource.collectIsDraggedAsState()
    val motion = Tide.motion
    DisposableEffect(pager) { turning.pager = pager; onDispose { if (turning.pager === pager) turning.pager = null } }
    LaunchedEffect(index, count) {
        if (pager.currentPage != index && !pager.isScrollInProgress) {
            if (motion && abs(pager.currentPage - index) == 1) pager.animateScrollToPage(index, animationSpec = tween(380, easing = FastOutSlowInEasing)) else pager.scrollToPage(index)
        }
    }
    LaunchedEffect(pager) {
        var swiped = false; var before = 0f
        snapshotFlow { Turn(dragging, pager.isScrollInProgress, pager.currentPage, abs(pager.currentPageOffsetFraction)) }.collect { now ->
            // The song changes as soon as the finger is off and its cover is on the way in, and not only once that lies still.
            if (now.held) swiped = true
            else if (swiped && now.page != latest && (!now.moving || now.away < before)) { swiped = false; ui.player.jumpTo(now.page) }
            else if (!now.moving) swiped = false
            before = now.away
        }
    }
    return pager
}

private data class Turn(val held: Boolean, val moving: Boolean, val page: Int, val away: Float)

/** Cuts the top of a layer to [tall] pixels with rounded corners: a full cover on its way to a small square one. */
private class Cut(val tall: Float, val radius: Float) : Shape {
    override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density): Outline =
        Outline.Rounded(RoundRect(0f, 0f, size.width, tall, CornerRadius(radius)))
}

/** The cover from edge to edge. Swipe for another song; it shrinks into the mini player as the sheet closes. */
@Composable
private fun BleedCover(turning: Turning, shown: Boolean, width: Dp, side: Dp, progress: () -> Float, margin: Dp) {
    val ui = LocalUi.current
    val state by ui.queue.collectAsState()
    val pager = rememberCovers(state.queue.size, state.index.coerceAtLeast(0), turning)
    val motion = Tide.motion
    val look = rememberRecordLook(progress)
    // The record lies clear of the button in its corner, and of the line being sung under it.
    val top = screenInsets().calculateTopPadding() + 26.dp
    val across = min(width - 44.dp, side - top - 16.dp)
    val seen by animateFloatAsState(if (shown) 1f else 0f, if (motion) tween(260) else snap())
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    HorizontalPager(
        pager,
        Modifier.fillMaxWidth().height(side).graphicsLayer {
            val t = progress()
            val small = MiniArt.toPx() / size.width
            val scale = lerp(small, 1f, t)
            val edge = (MiniGap + margin).toPx()
            transformOrigin = TransformOrigin(0f, 0f)
            scaleX = scale; scaleY = scale
            translationX = lerp(if (rtl) size.width - edge - MiniArt.toPx() else edge, 0f, t)
            translationY = lerp(MiniGap.toPx(), 0f, t)
            // With the words or the queue open it only shows on its way down to the mini player.
            alpha = maxOf(seen, 1f - t * 3)
            clip = true
            shape = Cut(lerp(size.width.coerceAtMost(size.height), size.height, t), lerp(6.dp.toPx() / small, 0f, t))
            compositingStrategy = CompositingStrategy.Offscreen
        }.drawWithContent {
            drawContent()
            // A record has an edge of its own.
            val t = progress() * (1f - look.round)
            if (t <= 0f) return@drawWithContent
            // The foot dissolves into the page, which carries on in the same colours.
            // It slows down as it goes: a fade that stops all at once shows as a line, however faint it is there.
            fun left(part: Float) = Color.Black.copy(alpha = 1f - (1f - part) * t)
            // Only the clock lies on the cover, and it stays readable on a white one.
            drawRect(Brush.verticalGradient(listOf(Color.Black.copy(alpha = .38f * t), Color.Transparent), endY = 96.dp.toPx()))
            // A long name can bring the sung line up over its foot, where a white cover would swallow it.
            drawRect(Brush.verticalGradient(.58f to Color.Transparent, 1f to Color.Black.copy(alpha = .26f * t)))
            drawRect(Brush.verticalGradient(.66f to Color.Black, .76f to left(.84f), .84f to left(.52f), .91f to left(.22f), .96f to left(.05f), .99f to left(0f), 1f to left(0f)), blendMode = BlendMode.DstIn)
        },
        beyondViewportPageCount = 1, key = { it }, userScrollEnabled = shown,
    ) { page ->
        val track = state.queue.getOrNull(page) ?: return@HorizontalPager
        // The cover coming in slides over the one before it, which gives way more slowly: one edge moves, and not two pictures.
        Box(
            Modifier.fillMaxSize().clipToBounds().graphicsLayer {
                alpha = if (page == pager.currentPage || progress() > .98f) 1f else 0f
                val past = (pager.currentPage - page + pager.currentPageOffsetFraction).coerceIn(0f, 1f)
                // Records roll away beside each other.
                translationX = past * size.width * .55f * (1f - look.round) * if (rtl) -1 else 1
            }.semantics { contentDescription = "Cover of ${track.album.ifEmpty { track.title }}" },
        ) {
            RecordCover(track, look, page == state.index, width, side, across, top + across / 2, shown = shown, away = { (page - pager.currentPage - pager.currentPageOffsetFraction) * if (rtl) -1 else 1 }) {
                ArtFill(track.artworkUrl, track.album.ifEmpty { track.title }, Cover.Song, width * 1.4f)
            }
        }
    }
}

@Composable
private fun Region(turning: Turning, track: Track, panel: PlayerPanel, progress: () -> Float, root: () -> LayoutCoordinates?, margin: Dp, fade: Modifier) {
    when (panel) {
        PlayerPanel.Art -> CardCover(turning, progress, root, margin)
        PlayerPanel.Lyrics -> Box(fade.fillMaxSize(), Alignment.TopCenter) { LyricsPanel(track, Modifier.widthIn(max = 640.dp)) }
        PlayerPanel.Queue -> Box(fade.fillMaxSize(), Alignment.TopCenter) { QueuePanel(Modifier.widthIn(max = 640.dp).softEdges(0.dp, 28.dp), 24.dp, source = false, current = false) }
    }
}

/** The whole cover as a card, where the screen is wide or the listener prefers it. */
@Composable
private fun CardCover(turning: Turning, progress: () -> Float, root: () -> LayoutCoordinates?, margin: Dp) {
    val ui = LocalUi.current
    val state by ui.queue.collectAsState()
    val pager = rememberCovers(state.queue.size, state.index.coerceAtLeast(0), turning)
    val look = rememberRecordLook(progress)
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val side = min(min(maxWidth - 48.dp, maxHeight - 12.dp), 560.dp).coerceAtLeast(80.dp)
        val density = LocalDensity.current
        val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
        val width = maxWidth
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
                Box(Modifier.size(side).graphicsLayer {
                    // The record is round and brings a shadow of its own.
                    val card = look.round <= 0f
                    shape = RoundedCornerShape(18.dp); clip = card; shadowElevation = if (card) 28.dp.toPx() else 0f
                }.semantics { contentDescription = "Cover of ${track.album.ifEmpty { track.title }}" }) {
                    RecordCover(track, look, page == state.index, side, side, side, side / 2, 18.dp, away = { (page - pager.currentPage - pager.currentPageOffsetFraction) * (width / side) * if (rtl) -1 else 1 }) {
                        ArtFill(track.artworkUrl, track.album.ifEmpty { track.title }, Cover.Song, side)
                    }
                }
            }
        }
    }
}

/** The way back, on ground of its own so that it shows on any cover. */
@Composable
private fun CloseOverCover(modifier: Modifier) {
    val ui = LocalUi.current
    Box(
        modifier.padding(top = 2.dp).size(52.dp).clickable(remember { MutableInteractionSource() }, null, role = Role.Button) { ui.playerOpen = false }.semantics { contentDescription = "Close the player" },
        Alignment.Center,
    ) {
        Box(Modifier.size(40.dp).clip(CircleShape).background(Color.Black.copy(alpha = .46f)).border(1.dp, Color.White.copy(alpha = .16f), CircleShape), Alignment.Center) { Icon(Icons.Down, null, Modifier.size(24.dp), Color.White) }
    }
}

/** Only what is not as usual, so a running timer or a changed speed is never a surprise. */
@Composable
private fun Unusual(modifier: Modifier = Modifier) {
    val ui = LocalUi.current
    val state by ui.queue.collectAsState()
    val settings by ui.graph.settings.settings.collectAsState()
    val speed = settings.audio.speed
    val sleep = sleepWords(state.sleepAtEpochMs, state.sleepAfterTrack)
    val words = listOfNotNull(sleep?.let { if (it == "This song") "Stops after this song" else "Stops in $it" }, if (speed != 1f) "Speed ${speedWords(speed)}" else null)
    if (words.isNotEmpty()) Words(
        words.joinToString("  ·  "), Tide.type.tiny,
        modifier.clip(RoundedCornerShape(8.dp)).clickable(role = Role.Button) { ui.sheet = if (sleep != null) Sheet.Sleep else Sheet.Speed }.padding(horizontal = 8.dp, vertical = 3.dp),
        Tide.colors.accentInk, align = TextAlign.Center,
    )
}

@Composable
private fun TopBar(track: Track, modifier: Modifier) {
    val ui = LocalUi.current
    val state by ui.queue.collectAsState()
    Row(modifier.fillMaxWidth().heightIn(min = 52.dp), verticalAlignment = Alignment.CenterVertically) {
        IconAction(Icons.Down, "Close the player") { ui.playerOpen = false }
        Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
            if (state.contextTitle.isNotEmpty()) {
                Words("Playing from", Tide.type.tiny, color = Tide.colors.text.copy(alpha = .78f), align = TextAlign.Center)
                Words(state.contextTitle, Tide.type.label, align = TextAlign.Center)
            }
            Unusual(Modifier.padding(top = 1.dp))
        }
        IconAction(Icons.More, "Options for ${track.title}") { ui.sheet = Sheet.Song(track, SongOrigin.Player) }
    }
}

@Composable
private fun Title(track: Track, now: NowPlaying, compact: Boolean, modifier: Modifier, /** Something over it says already that the song is new. */ told: Boolean = false, small: Boolean = false, menu: Boolean = false, words: Modifier = Modifier) {
    val ui = LocalUi.current
    val c = Tide.colors
    Row(modifier.fillMaxWidth().heightIn(min = 60.dp), verticalAlignment = Alignment.CenterVertically) {
        if (compact) TrackArt(track, 46.dp, Modifier.clickable(onClickLabel = "Show the cover") { ui.panel = PlayerPanel.Art }, corner = 8.dp).also { Spacer(Modifier.width(12.dp)) }
        Column(words.weight(1f)) {
            val album = track.albumId != null
            SongTitle(
                track.title, if (compact) Tide.type.card else if (small) Tide.type.page else Tide.type.hero, if (compact || small) 1 else 2,
                if (album) Modifier.clickable(onClickLabel = "Go to album") { ui.openAlbum(track) } else Modifier,
            )
            Row(Modifier.clickable(onClickLabel = "Go to artist") { ui.openArtist(track) }.padding(vertical = 3.dp), verticalAlignment = Alignment.CenterVertically) {
                if (track.explicit) { Explicit(); Spacer(Modifier.width(7.dp)) }
                Words(when (now.error) {
                    null -> if (told) track.artist else track.byline
                    // It is the connection and not the song, and it mends itself.
                    OFFLINE -> "No connection. Plays on when it's back."
                    else -> now.error
                }, Tide.type.row, color = if (now.error != null) c.accentInk else c.text.copy(alpha = .78f))
            }
        }
        LikeButton(track)
        if (menu) IconAction(Icons.More, "Options for ${track.title}", Modifier.offset(x = 12.dp)) { ui.sheet = Sheet.Song(track, SongOrigin.Player) }
    }
}

/** Three controls, and a play button that changes shape with the music. They keep their order in every language. */
@Composable
private fun Transport(now: NowPlaying, modifier: Modifier, side: Dp) {
    val ui = LocalUi.current
    val c = Tide.colors
    val motion = Tide.motion
    val corner by animateDpAsState(if (now.playing) side * .34f else side / 2, if (motion) spring(dampingRatio = .6f, stiffness = 380f) else snap())
    val wide by animateDpAsState(if (now.playing) side * 1.5f else side * 1.2f, if (motion) spring(dampingRatio = .6f, stiffness = 380f) else snap())
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
        Row(modifier.fillMaxWidth(), Arrangement.SpaceEvenly, Alignment.CenterVertically) {
            IconAction(Icons.Previous, "Previous song", Modifier.size(64.dp), glyph = 34.dp) { ui.player.previous() }
            Box(
                Modifier.size(wide, side).clip(RoundedCornerShape(corner)).background(c.accent).clickable(role = Role.Button) { ui.player.togglePlay() }
                    .semantics { contentDescription = if (now.playing) "Pause" else "Play"; if (now.buffering) stateDescription = "Loading the song" },
                Alignment.Center,
            ) {
                if (now.buffering) CircularProgressIndicator(Modifier.size(side * .42f), c.onAccent, 2.5.dp)
                else Icon(if (now.playing) Icons.Pause else Icons.Play, null, Modifier.size(side * .48f), c.onAccent)
            }
            IconAction(Icons.Next, "Next song", Modifier.size(64.dp), glyph = 34.dp) { ui.player.next() }
        }
    }
}

/**
 * One quiet strip instead of a row of buttons: the line being sung, and what comes next. With [upNext] the line stands
 * large above it already and opens the lyrics itself, so the strip is all about the next song.
 */
@Composable
private fun Dock(track: Track, modifier: Modifier, upNext: Boolean = false) {
    val ui = LocalUi.current
    val c = Tide.colors
    val state by ui.queue.collectAsState()
    val next = state.queue.getOrNull(state.index + 1)
    fun flip(panel: PlayerPanel) { ui.panel = if (ui.panel == panel) PlayerPanel.Art else panel }
    val words = ui.panel == PlayerPanel.Lyrics
    val queue = ui.panel == PlayerPanel.Queue
    val shape = RoundedCornerShape(27.dp)
    val travel = rememberTravel(ui)
    Row(modifier.fillMaxWidth().height(54.dp).clip(shape).background(c.text.copy(alpha = .10f)).border(1.dp, c.text.copy(alpha = .07f), shape), verticalAlignment = Alignment.CenterVertically) {
        if (!upNext) Row(
            (if (travel == null) Modifier.weight(1f) else Modifier).fillMaxHeight().background(if (words) c.text.copy(alpha = .12f) else Color.Transparent).clickable(role = Role.Button) { flip(PlayerPanel.Lyrics) }
                .semantics { contentDescription = "Lyrics"; if (words) stateDescription = "On" }.padding(start = 18.dp, end = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Icons.Lyrics, null, Modifier.size(20.dp), if (words) c.accentInk else c.text)
            if (travel == null) SungLine(track, Modifier.weight(1f).padding(start = 12.dp), quiet = words)
        }
        if (!upNext) Box(Modifier.width(1.dp).height(24.dp).background(c.text.copy(alpha = .14f)))
        // A path says how far along it is, where a queue would say what comes next.
        if (travel != null) TravelStrip(travel, Modifier.weight(1f).fillMaxHeight())
        Row(
            (if (upNext && travel == null) Modifier.weight(1f) else Modifier).fillMaxHeight().background(if (queue) c.text.copy(alpha = .12f) else Color.Transparent).clickable(role = Role.Button) { flip(PlayerPanel.Queue) }
                .semantics { contentDescription = "Queue"; if (queue) stateDescription = "On" else if (next != null) stateDescription = "Next is ${next.title}" + if (state.smart) ". Smart shuffle is on" else "" }.padding(start = 14.dp, end = 16.dp),
            Arrangement.spacedBy(10.dp), Alignment.CenterVertically,
        ) {
            if (next != null && travel == null) TrackArt(next, 32.dp, corner = 7.dp)
            if (upNext && travel == null) Column(Modifier.weight(1f).clearAndSetSemantics { }) {
                if (next == null) Words("Queue", Tide.type.label) else {
                    Words("Up next", Tide.type.label.copy(fontSize = 11.sp, lineHeight = 14.sp), color = c.text.copy(alpha = .7f))
                    Words(next.title, Tide.type.strong)
                }
            }
            if (state.smart && travel == null) Icon(Icons.Waves, null, Modifier.size(20.dp), c.accentInk)
            Icon(Icons.Queue, null, Modifier.size(22.dp), if (queue) c.accentInk else c.text)
        }
    }
}

@Composable
private fun SungLine(track: Track, modifier: Modifier, quiet: Boolean) {
    val ui = LocalUi.current
    val loader = remember(track.videoId) { ui.lyrics(track) }
    // Skipping through songs should not ask for the words of each.
    LaunchedEffect(loader, ui.playerOpen) { if (ui.playerOpen) { delay(700); loader.ensure() } }
    val lyrics = loader.value?.lyrics?.takeIf { it.synced }
    val motion = Tide.motion
    val measure = rememberTextMeasurer(cacheSize = 0)
    val style = Tide.type.strong
    // The Lyrics page reads the words out; here they would interrupt at every line.
    BoxWithConstraints(modifier.clearAndSetSemantics { }, Alignment.CenterStart) {
        val room = constraints.maxWidth
        val line = if (lyrics == null || quiet) null else {
            val parts = remember(lyrics, room, style) { lyrics.lines.inParts { measure.measure(it, style, maxLines = 1, softWrap = false).size.width <= room } }
            val settings by ui.graph.settings.settings.collectAsState()
            val position = rememberPosition(150, settings.lyricsShiftMs.toLong())
            val at by remember(parts) { derivedStateOf { parts.indexOfLast { (it.startMs ?: Long.MAX_VALUE) <= position.longValue + 200 } } }
            parts.getOrNull(at)?.text?.trim()?.takeIf { it.isNotEmpty() }
        }
        AnimatedContent(line, transitionSpec = {
            if (motion) (fadeIn(tween(220)) + slideInVertically(tween(260)) { it / 2 }) togetherWith (fadeOut(tween(160)) + slideOutVertically(tween(220)) { -it / 2 })
            else EnterTransition.None togetherWith ExitTransition.None
        }, contentAlignment = Alignment.CenterStart) { words -> Words(words ?: "Lyrics", if (words == null) Tide.type.label else style) }
    }
}
