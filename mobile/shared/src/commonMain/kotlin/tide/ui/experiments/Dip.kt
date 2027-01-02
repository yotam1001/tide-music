package tide.ui.experiments

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.VerticalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.min
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import tide.model.Rating
import tide.model.Track
import tide.ui.parts.*
import tide.ui.player.rememberPosition
import tide.ui.state.Sheet
import tide.ui.state.TideUi
import tide.ui.theme.*

internal val DipFeature = Feature(
    "dip", "Dip", "Swipe through songs you haven't played yet. Each one starts at its chorus, and your own music waits until you're done.",
    Icons.Waves, "New songs, straight to the chorus", Color(0xFF2F7F8D), Color(0xFF14304A),
) { ui, scope -> Dip(ui, scope) }

private class Dip(private val ui: TideUi, scope: CoroutineScope) : Experiment {
    override val title = "Dip"
    private val model = DipModel(ui, scope)
    @Composable override fun Screen() = DipScreen(ui, model)
}

@Composable
internal fun DipScreen(ui: TideUi, model: DipModel) {
    val resting = remember { playerPalette(Color(0xFF2F7F8D)) }
    BoxWithConstraints(Modifier.fillMaxSize().background(Color(0xFF0B1519))) {
        // On its side the cover stands where the name would be.
        val named = maxWidth <= maxHeight || model.pages.isEmpty()
        val error = model.error
        if (model.pages.isNotEmpty()) Songs(ui, model)
        else CompositionLocalProvider(LocalPalette provides resting, LocalContentColor provides resting.text) {
            Box(Modifier.fillMaxSize().drawBehind { tideLines(Color(0xFF8FD0DA), lines = 14, turn = .4f, strength = .20f) }, Alignment.Center) {
                when {
                    error != null -> Failed(error) { model.retry() }
                    model.dry -> Notice(Icons.Waves, "Nothing new just now", "Play a few songs first. Dip starts from what you listen to.") { MainButton("Close") { ui.experiments.close() } }
                    else -> Column(horizontalAlignment = Alignment.CenterHorizontally) { LevelBars(true, 34.dp, resting.accent); Words("Looking for songs you don't know yet", Tide.type.body, Modifier.padding(top = 16.dp), resting.muted) }
                }
            }
        }
        Row(Modifier.fillMaxWidth().padding(screenInsets().let { PaddingValues(top = it.calculateTopPadding() + 4.dp) }).padding(start = 20.dp, end = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            Words(if (named) "Dip" else "", Tide.type.page, Modifier.weight(1f).semantics { heading() }, Color.White)
            CompositionLocalProvider(LocalOverPhoto provides true) { IconAction(Icons.Close, "Close Dip", tint = Color.White) { ui.experiments.close() } }
        }
    }
}

@Composable
private fun Songs(ui: TideUi, model: DipModel) {
    val pager = rememberPagerState { model.pages.size }
    LaunchedEffect(pager) {
        // A quick flick past three songs should not start all three.
        snapshotFlow { pager.currentPage }.collectLatest { page -> if (page > 0) delay(140); model.taste(page) }
    }
    VerticalPager(pager, Modifier.fillMaxSize(), beyondViewportPageCount = 1, key = { model.pages[it].track.videoId }) { i ->
        val page = model.pages.getOrNull(i) ?: return@VerticalPager
        Page(ui, model, page, i == pager.currentPage, i == 0)
    }
}

@Composable
private fun Page(ui: TideUi, model: DipModel, page: Taste, front: Boolean, first: Boolean) {
    val track = page.track
    val art = rememberArtColor(track.artworkUrl)
    val palette = remember(art) { playerPalette(art) }
    val now by ui.now.collectAsState()
    val here = front && now.track?.videoId == track.videoId
    val paused = here && !now.playing && !now.buffering
    CompositionLocalProvider(LocalPalette provides palette, LocalContentColor provides palette.text) {
        BoxWithConstraints(Modifier.fillMaxSize().background(palette.window)) {
            val wide = maxWidth > maxHeight
            val tall = min(maxWidth * 1.12f, maxHeight * .58f)
            val ground = rememberExtendedArt(track.artworkUrl, if (wide) .12f else 0f, if (wide) .6f else tall / maxHeight)
            Spacer(Modifier.fillMaxSize().drawBehind {
                if (ground != null) drawImage(ground, dstSize = IntSize(size.width.toInt() + 1, size.height.toInt() + 1), filterQuality = FilterQuality.High)
                drawRect(Brush.verticalGradient(0f to Color.Black.copy(alpha = .16f), .5f to Color.Black.copy(alpha = .20f), .8f to Color.Black.copy(alpha = .50f), 1f to Color.Black.copy(alpha = .64f)))
                drawRect(Grain)
            })
            if (!wide) SunkCover(track, maxWidth, tall)
            // The whole page is the pause button, as the cover is what the listener is looking at.
            Box(
                Modifier.fillMaxWidth().height(if (wide) maxHeight else tall).clickable(remember { MutableInteractionSource() }, null, enabled = here, role = Role.Button) { ui.player.togglePlay() }
                    .semantics { contentDescription = if (paused) "Play" else "Pause" },
                if (wide) Alignment.CenterStart else Alignment.Center,
            ) { if (!wide) PausedMark(paused) }
            val insets = screenInsets()
            if (wide) Row(Modifier.fillMaxSize().padding(insets).padding(horizontal = 28.dp, vertical = 16.dp), Arrangement.spacedBy(32.dp), Alignment.CenterVertically) {
                val side = min(this@BoxWithConstraints.maxHeight - 64.dp, this@BoxWithConstraints.maxWidth * .42f)
                Box(Modifier.clip(RoundedCornerShape(18.dp)), Alignment.Center) { TrackArt(track, side, corner = 18.dp); PausedMark(paused) }
                Column(Modifier.weight(1f).widthIn(max = 560.dp)) { Telling(ui, model, page, here, first, side < 320.dp) }
            } else Column(Modifier.align(Alignment.BottomCenter).widthIn(max = 600.dp).padding(bottom = insets.calculateBottomPadding() + 14.dp).padding(horizontal = 24.dp)) {
                Telling(ui, model, page, here, first, this@BoxWithConstraints.maxHeight < 700.dp)
            }
        }
    }
}

/** The cover from edge to edge, its foot dissolving into the page's colours, as in the player. */
@Composable
private fun SunkCover(track: Track, width: Dp, tall: Dp) {
    Box(Modifier.fillMaxWidth().height(tall).graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }.drawWithContent {
        drawContent()
        drawRect(Brush.verticalGradient(listOf(Color.Black.copy(alpha = .46f), Color.Transparent), endY = 130.dp.toPx()))
        drawRect(Brush.verticalGradient(.52f to Color.Black, .66f to Color.Black.copy(alpha = .84f), .77f to Color.Black.copy(alpha = .52f), .87f to Color.Black.copy(alpha = .22f), .94f to Color.Black.copy(alpha = .05f), 1f to Color.Transparent), blendMode = BlendMode.DstIn)
    }) { ArtFill(track.artworkUrl, track.album.ifEmpty { track.title }, Cover.Song, width * 1.4f) }
}

@Composable
private fun PausedMark(paused: Boolean) {
    val seen by animateFloatAsState(if (paused) 1f else 0f, if (Tide.motion) tween(160) else snap())
    Box(Modifier.size(76.dp).graphicsLayer { alpha = seen; scaleX = .8f + .2f * seen; scaleY = scaleX }.clip(CircleShape).background(Color.Black.copy(alpha = .55f)), Alignment.Center) { Icon(Icons.Play, null, Modifier.size(34.dp), Color.White) }
}

/** Everything that is said about a song, and what can be done with it. */
@Composable
private fun ColumnScope.Telling(ui: TideUi, model: DipModel, page: Taste, here: Boolean, first: Boolean, tight: Boolean) {
    val track = page.track
    val c = Tide.colors
    Sung(ui, track, here, if (tight) 1 else 2)
    Words(page.why, Tide.type.label, Modifier.padding(top = if (tight) 8.dp else 18.dp), c.accentInk, lines = 1)
    Words(track.title, Tide.type.hero, Modifier.padding(top = 4.dp), lines = 2)
    Words(track.artist, Tide.type.body, Modifier.padding(top = 2.dp), c.muted)
    val liked = ui.ratings[track.videoId] == Rating.Liked
    var queued by remember(track.videoId) { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().padding(top = if (tight) 10.dp else 18.dp), verticalAlignment = Alignment.CenterVertically) {
        // It plays on from here without a gap, with its radio behind it.
        MainButton("Keep playing", icon = Icons.Play) { ui.playSong(track); ui.experiments.close(); ui.playerOpen = true }
        Spacer(Modifier.weight(1f))
        IconAction(if (liked) Icons.LikeOn else Icons.Like, if (liked) "Remove like" else "Like", tint = if (liked) c.accentInk else c.text, glyph = 25.dp) {
            if (!liked && ui.graph.session.account.value != null) model.more(track, "Because you liked ${track.title}")
            ui.rate(track, Rating.Liked)
        }
        IconAction(if (queued) Icons.Check else Icons.AddToQueue, if (queued) "In your queue" else "Add to queue", tint = if (queued) c.accentInk else c.text, glyph = 25.dp) {
            if (!queued) { queued = true; ui.addToQueue(listOf(track)); model.more(track, "Because you queued ${track.title}") }
        }
        IconAction(Icons.More, "Options for ${track.title}", glyph = 25.dp) { ui.sheet = Sheet.Song(track) }
    }
    Words(if (first) "Swipe up for the next song" else "", Tide.type.meta, Modifier.fillMaxWidth().padding(top = if (tight) 6.dp else 14.dp), c.muted, align = TextAlign.Center)
}

/** The line being sung, where the words are timed. Its place is kept, so that nothing below it moves. */
@Composable
private fun Sung(ui: TideUi, track: Track, here: Boolean, lines: Int) {
    val loader = remember(track.videoId) { ui.lyrics(track) }
    val words = loader.value?.lyrics?.takeIf { it.synced }
    val settings by ui.graph.settings.settings.collectAsState()
    val position = rememberPosition(100, settings.lyricsShiftMs.toLong())
    val line by remember(words, here) { derivedStateOf { if (!here) "" else words?.lines?.lastOrNull { (it.startMs ?: Long.MAX_VALUE) <= position.longValue + 60 }?.text.orEmpty().trim() } }
    val style = Tide.type.lyric
    val motion = Tide.motion
    val tall = with(androidx.compose.ui.platform.LocalDensity.current) { (style.lineHeight * lines).toDp() }
    // A screen reader would otherwise talk over the song.
    Box(Modifier.fillMaxWidth().height(tall).clearAndSetSemantics { }, Alignment.BottomStart) {
        AnimatedContent(line, contentAlignment = Alignment.BottomStart, transitionSpec = {
            (if (motion) (fadeIn(tween(240, 50)) + slideInVertically(tween(320)) { it / 2 }) togetherWith (fadeOut(tween(180)) + slideOutVertically(tween(280)) { -it / 2 })
            else EnterTransition.None togetherWith ExitTransition.None) using null
        }) { Words(it, style, Modifier.fillMaxWidth(), Color.White, lines = lines) }
    }
}
