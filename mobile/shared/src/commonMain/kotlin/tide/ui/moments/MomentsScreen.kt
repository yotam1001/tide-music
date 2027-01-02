package tide.ui.moments

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import tide.data.Moment
import tide.data.MusicError
import tide.data.cleanTitle
import tide.ui.parts.*
import tide.ui.player.rememberPosition
import tide.ui.screens.PageBar
import tide.ui.screens.Ready
import tide.ui.screens.rememberDownloaded
import tide.ui.screens.scrolledPast
import tide.ui.state.*
import tide.ui.theme.*
import kotlin.math.PI
import kotlin.math.sin

private val Deep = listOf(Color(0xFF9C2F52), Color(0xFF146B66), Color(0xFF6B45B0), Color(0xFFA8502F), Color(0xFF2C58A8))
private val OFFLINE = MusicError.Offline().message

/** A cover's colour, deep enough for white words in either theme; without one, a colour of Tide's own. */
private fun deep(art: Color?, number: Int): Color {
    var ground = art?.takeIf { !it.plain } ?: Deep[number.mod(Deep.size)]
    while (ground.luminance() > .10f) ground = ground.mix(Color.Black, .92f)
    while (ground.luminance() < .035f) ground = ground.mix(Color.White, .94f)
    return ground
}

private fun total(list: List<Moment>): String { val seconds = (list.sumOf { it.lengthMs } / 1000).toInt(); return if (seconds < 60) "$seconds seconds" else "${seconds / 60} min" + if (seconds % 60 > 0) " ${seconds % 60} s" else "" }

@Composable
fun MomentsScreen() {
    val ui = LocalUi.current
    val model = ui.moments
    val all = model.all ?: return Box(Modifier.fillMaxSize())
    val edges = LocalEdges.current
    val list = rememberLazyListState()
    val now by ui.now.collectAsState(); val queue by ui.queue.collectAsState()
    val here = queue.contextTitle == MOMENTS && queue.part != null
    val on = if (here) all.indexOfFirst { it.track.videoId == queue.current?.videoId && it.fromMs == queue.part?.first } else -1
    val motion = Tide.motion
    val offline = here && now.error == OFFLINE
    val saved = rememberDownloaded()
    val there = if (offline) all.filter { it.track.videoId in saved } else emptyList()
    val under = with(LocalDensity.current) { -(edges.top + 62.dp).roundToPx() }
    // The page goes along with the music, unless someone is looking around in it. The first is fine where it stands, under the page's name.
    LaunchedEffect(on, there.isEmpty()) { val at = on + if (there.isEmpty()) 1 else 2; if (on == 0) { if (motion) list.animateScrollToItem(0) else list.scrollToItem(0) } else if (on > 0 && !list.isScrollInProgress) { if (motion) list.animateScrollToItem(at, under) else list.scrollToItem(at, under) } }
    Box(Modifier.fillMaxSize()) {
        if (all.isEmpty()) Empty() else LazyColumn(Modifier.fillMaxSize(), list, contentPadding = PaddingValues(bottom = edges.bottom + 24.dp), horizontalAlignment = Alignment.CenterHorizontally, cacheWindow = Ready) {
            item(key = "top") { Top(all, here, now.playing) }
            if (there.isNotEmpty()) item(key = "offline") {
                Row(Modifier.widthIn(max = 640.dp).fillMaxWidth().padding(horizontal = edges.side, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Words("You're offline. ${if (there.size == 1) "One of them is" else "${there.size} of them are"} downloaded.", Tide.type.body, Modifier.weight(1f), lines = 3)
                    TextAction("Play ${if (there.size == 1) "it" else "those"}") { model.play(there) }
                }
            }
            itemsIndexed(all, key = { _, moment -> moment.id }) { i, moment ->
                MomentCard(moment, i, i == on, on >= 0 && now.playing, Modifier.animateItem()) { if (i == on) ui.player.togglePlay() else model.play(all, i) }
            }
        }
        PageBar("Moments", all.isNotEmpty() && list.scrolledPast(300)) { if (all.isNotEmpty()) IconAction(Icons.Share, "Share them as text") { model.share(all) } }
    }
}

@Composable
private fun Top(all: List<Moment>, here: Boolean, playing: Boolean) {
    val ui = LocalUi.current
    val c = Tide.colors
    val edges = LocalEdges.current
    val art = rememberArtColor(all.first().track.artworkUrl)
    Column(Modifier.fillMaxWidth().glow(c.glow(art), c.window, 420.dp).padding(top = edges.top + 54.dp, bottom = 18.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Column(Modifier.widthIn(max = 640.dp).fillMaxWidth().padding(horizontal = edges.side)) {
            // Large already, so it doesn't grow with the phone's text size and lose its end.
            val size = with(LocalDensity.current) { 58.dp.toSp() }
            Words("Moments", Tide.type.hero.copy(fontSize = size, lineHeight = size * 1.06f), Modifier.semantics { heading() })
            Words("${count(all.size, "best part")} of ${count(all.distinctBy { it.track.videoId }.size, "song")}, ${total(all)}", Tide.type.body, Modifier.padding(top = 2.dp), c.text.copy(alpha = .82f), lines = 2)
            MainButton(if (here && playing) "Pause" else if (here) "Play on" else if (all.size == 1) "Play it" else "Play them all", Modifier.padding(top = 16.dp), if (here && playing) Icons.Pause else Icons.Play) { if (here) ui.player.togglePlay() else ui.moments.play(all) }
        }
    }
}

/** One part of one song: the line that is sung there, as large as it deserves, on the song's own cover. While it plays, water rises in it from its beginning to its end. */
@Composable
private fun MomentCard(moment: Moment, number: Int, on: Boolean, playing: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val ui = LocalUi.current
    val track = moment.track
    val art = rememberArtColor(track.artworkUrl)
    val ground = remember(art, number) { deep(art, number) }
    val ink = ground.mix(Color.White, .50f)
    val motion = Tide.motion
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val position = rememberPosition(if (on && motion) 30 else 500)
    val lit by animateFloatAsState(if (on || !playing) 1f else .62f, if (motion) tween(500) else snap())
    val turn = remember { mutableFloatStateOf(number * .37f) }
    LaunchedEffect(on, playing, motion, ui.playerOpen) { var last = 0L; if (on && playing && motion && !ui.playerOpen) while (true) { withFrameMillis { t -> if (last > 0) turn.floatValue += (t - last).coerceAtMost(90) * .00012f; last = t }; delay(33) } }
    Box(
        modifier.padding(horizontal = 12.dp, vertical = 6.dp).widthIn(max = 640.dp).fillMaxWidth().graphicsLayer { alpha = lit }.clip(RoundedCornerShape(26.dp)).background(Brush.verticalGradient(listOf(ground.mix(Color.White, .94f), ground.mix(Color.Black, .80f))))
            .tap(onClick, { ui.sheet = Sheet.OfMoment(moment) }, if (on) "Play or pause" else "Play from here").semantics { if (on) stateDescription = if (playing) "Playing" else "Paused" },
    ) {
        // The cover stands at the far side and dissolves into its own colour under the words.
        Box(Modifier.matchParentSize().clearAndSetSemantics { }, Alignment.CenterEnd) {
            Box(Modifier.fillMaxHeight().fillMaxWidth(.66f).graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }.drawWithContent {
                drawContent()
                val stops = arrayOf(0f to Color.Transparent, .22f to Color.Black.copy(alpha = .10f), .55f to Color.Black.copy(alpha = .58f), .85f to Color.Black, 1f to Color.Black)
                drawRect(if (rtl) Brush.horizontalGradient(*stops, startX = size.width, endX = 0f) else Brush.horizontalGradient(*stops), blendMode = BlendMode.DstIn)
            }) { ArtFill(track.artworkUrl, track.album.ifEmpty { track.title }, Cover.Song, 300.dp) }
        }
        Box(Modifier.matchParentSize().drawBehind {
            drawRect(Brush.verticalGradient(.45f to Color.Transparent, 1f to ground.mix(Color.Black, .7f).copy(alpha = .78f)))
            if (on) rising(((position.longValue - moment.fromMs) / moment.lengthMs.coerceAtLeast(1).toFloat()).coerceIn(0f, 1f), turn.floatValue, ink, rtl)
        })
        Column(Modifier.fillMaxWidth().heightIn(min = 190.dp).padding(start = 20.dp, top = 18.dp, bottom = 16.dp, end = 8.dp), Arrangement.SpaceBetween) {
            val line = moment.line
            Words(line.ifEmpty { track.cleanTitle }, Tide.type.lyric.let { if (line.length > 60) it.copy(fontSize = 23.sp, lineHeight = 29.sp) else it.copy(lineHeight = 33.sp) }, Modifier.fillMaxWidth(.80f), Color.White, lines = 4)
            Row(Modifier.padding(top = 18.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    if (line.isNotEmpty()) Words(track.cleanTitle, Tide.type.strong, color = Color.White)
                    Words(track.artist, Tide.type.meta, color = Color.White.copy(alpha = .84f))
                }
                Words("${(moment.lengthMs + 500) / 1000} s", Tide.type.time, Modifier.padding(horizontal = 4.dp), Color.White.copy(alpha = .9f))
                IconAction(Icons.More, "Options for this part of ${track.title}", tint = Color.White) { ui.sheet = Sheet.OfMoment(moment) }
            }
        }
    }
}

/** Water that fills a card up to [level], with Tide's contour lines under its edge. */
private fun DrawScope.rising(level: Float, turn: Float, ink: Color, rtl: Boolean) {
    val swell = 7.dp.toPx()
    fun edge(at: Float, sway: Float) = Path().apply {
        val y = size.height * (1 - at)
        for (i in 0..40) { val x = i / 40f; val h = y + swell * (sin((x * 1.3f + sway) * 2 * PI.toFloat()) * .7f + sin((x * 2.3f - sway * 1.6f) * 2 * PI.toFloat()) * .3f); if (i == 0) moveTo(0f, h) else lineTo(size.width * x, h) }
    }
    val top = edge(level, turn)
    drawPath(Path().apply { addPath(top); lineTo(size.width, size.height); lineTo(0f, size.height); close() }, Brush.verticalGradient(listOf(ink.copy(alpha = .50f), ink.copy(alpha = .16f)), startY = size.height * (1 - level)))
    // Bright over the picture and faint under the words, which a line would otherwise strike through.
    for (i in 0..5) if (level - i * .07f > 0f) {
        val bright = .95f - i * .15f
        val from = if (rtl) size.width else 0f
        drawPath(edge(level - i * .07f, turn + i * .05f), Brush.horizontalGradient(0f to Color.White.copy(alpha = bright * .16f), .5f to Color.White.copy(alpha = bright * .22f), .86f to Color.White.copy(alpha = bright), startX = from, endX = size.width - from), style = Stroke((if (i == 0) 2.8f else 1.2f).dp.toPx()))
    }
}

/** Nothing kept yet: shows the one thing there is to do. */
@Composable
private fun Empty() {
    val ui = LocalUi.current
    val c = Tide.colors
    val edges = LocalEdges.current
    val now by ui.now.collectAsState()
    val track = now.track
    val art = rememberArtColor(track?.artworkUrl)
    BoxWithConstraints(Modifier.fillMaxSize().glow(c.glow(art), c.window, 520.dp).padding(top = edges.top + 54.dp, bottom = edges.bottom + 16.dp)) {
        val side = minOf(maxWidth * .52f, maxHeight * .36f, 260.dp)
        val ink = (art?.takeIf { !it.plain } ?: c.accent).mix(if (c.light) Color.Black else Color.White, .55f)
        Column(Modifier.fillMaxSize().padding(horizontal = 24.dp), Arrangement.Center, Alignment.CenterHorizontally) {
            Box(Modifier.size(side).drawBehind { for (i in 1..4) drawCircle(ink.copy(alpha = .62f - i * .12f), size.minDimension * (.50f + i * .105f), style = Stroke((if (i == 1) 2.6f else 1.3f).dp.toPx())) }, Alignment.Center) {
                if (track != null) TrackArt(track, side * .82f, Modifier.shadow(20.dp, RoundedCornerShape(22.dp)), corner = 22.dp)
                else Box(Modifier.size(side * .82f).clip(RoundedCornerShape(22.dp)).background(c.accent), Alignment.Center) { Icon(Icons.Drop, null, Modifier.size(side * .3f), c.onAccent) }
            }
            Words("Tap the cover twice", Tide.type.hero.copy(fontSize = 34.sp, lineHeight = 38.sp), Modifier.padding(top = side * .30f).semantics { heading() }, lines = 2, align = TextAlign.Center)
            Words("when a song gets to the part you love. Tide keeps just that part, and plays all of them back to back here.", Tide.type.body, Modifier.padding(top = 8.dp).widthIn(max = 340.dp), c.text.copy(alpha = .82f), lines = 6, align = TextAlign.Center)
            if (track != null) MainButton("Open the player", Modifier.padding(top = 20.dp)) { ui.panel = PlayerPanel.Art; ui.playerOpen = true }
        }
    }
}

/** The way in, among the other things in the library that are the listener's own. */
@Composable
internal fun MomentsDoor() {
    val ui = LocalUi.current
    val model = ui.moments
    if (!model.on) return
    val all = model.all.orEmpty()
    val ink = Color(0xFFFFF8F6)
    Box(Modifier.fillMaxWidth(), Alignment.Center) {
        Box(Modifier.padding(horizontal = LocalEdges.current.side, vertical = 6.dp).widthIn(max = 640.dp).fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(Brush.linearGradient(listOf(Color(0xFF5B46B4), Color(0xFF221A4A)))).tap({ ui.open(Route.Moments) }, null, "Open")) {
            Box(Modifier.matchParentSize().drawBehind { for (i in 0..7) drawCircle(ink.copy(alpha = .26f - i * .03f), (26 + i * 26).dp.toPx(), Offset(if (layoutDirection == LayoutDirection.Rtl) 74.dp.toPx() else size.width - 74.dp.toPx(), size.height / 2), style = Stroke(1.2.dp.toPx())) })
            Row(Modifier.heightIn(min = 76.dp).padding(start = 16.dp, end = 14.dp, top = 12.dp, bottom = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Words("Moments", Tide.type.section, color = ink)
                    Words(if (all.isEmpty()) "The best parts of your songs" else "${count(all.size, "best part")}, ${total(all)}", Tide.type.meta, Modifier.padding(top = 1.dp), ink.copy(alpha = .86f), lines = 2)
                }
                val covers = all.map { it.track }.distinctBy { it.artworkUrl }.take(3)
                if (covers.isEmpty()) Icon(Icons.Drop, null, Modifier.padding(end = 46.dp).size(28.dp), ink)
                else Row(Modifier.padding(end = 10.dp).clearAndSetSemantics { }, Arrangement.spacedBy((-16).dp)) { covers.forEachIndexed { i, track -> TrackArt(track, 46.dp, Modifier.graphicsLayer { rotationZ = (i - 1) * 7f }.shadow(8.dp, RoundedCornerShape(9.dp)), corner = 9.dp) } }
                Icon(Icons.Chevron, null, Modifier.size(20.dp), ink)
            }
        }
    }
}

/** What can be done with one moment, its ends included. */
@Composable
internal fun ColumnScope.MomentMenu(first: Moment) {
    val ui = LocalUi.current
    val model = ui.moments
    val moment = model.all.orEmpty().firstOrNull { it.id == first.id } ?: first
    val track = moment.track
    val loader = remember(track.videoId) { ui.lyrics(track) }
    LaunchedEffect(loader) { loader.ensure() }
    fun run(action: () -> Unit) { ui.sheet = null; action() }
    Row(Modifier.padding(start = 20.dp, end = 20.dp, top = 8.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        TrackArt(track, 56.dp)
        Column(Modifier.weight(1f).padding(start = 14.dp)) {
            Words(moment.line.ifEmpty { track.cleanTitle }, Tide.type.card, lines = 2)
            Words(if (moment.line.isEmpty()) track.artist else "${track.cleanTitle}, ${track.artist}", Tide.type.meta, Modifier.padding(top = 1.dp), Tide.colors.muted)
        }
    }
    TrimLine(moment, loader.value?.lyrics, (track.durationSeconds ?: 0) * 1000L, Modifier.padding(horizontal = 24.dp), playhead = false) { model.trim(moment, it.first, it.last, loader.value?.lyrics) }
    Words("Drag either end to change the part", Tide.type.meta, Modifier.fillMaxWidth().padding(top = 2.dp, bottom = 10.dp), Tide.colors.muted, align = TextAlign.Center)
    Hairline(Modifier.padding(horizontal = 20.dp))
    Spacer(Modifier.height(6.dp))
    MenuRow(Icons.Play, "Hear this part") { run { model.play(listOf(moment)) } }
    MenuRow(Icons.Note, "Play the whole song") { run { ui.playSong(track) } }
    MenuRow(Icons.Share, "Share as text") { run { model.share(moment) } }
    MenuRow(Icons.More, "Options for the song") { ui.sheet = Sheet.Song(track) }
    MenuRow(Icons.Trash, "Remove") { run { model.remove(moment) } }
}
