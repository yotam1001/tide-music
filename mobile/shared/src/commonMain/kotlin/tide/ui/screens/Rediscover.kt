package tide.ui.screens

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import tide.data.Again
import tide.data.cleanTitle
import tide.data.listenerKey
import tide.data.localDay
import tide.data.without
import tide.model.Rating
import tide.ui.parts.*
import tide.ui.state.*
import tide.ui.theme.Icons
import tide.ui.theme.LocalPalette
import tide.ui.theme.Tide
import tide.ui.theme.mix
import tide.ui.theme.playerPalette
import kotlin.math.PI
import kotlin.math.sin

private const val TITLE = "Rediscover"

/**
 * Today's songs to hear again, from this phone's own record; see [tide.data.rediscover]. Read when a page that shows
 * them opens. Until then the ones it showed last are there, so that nothing on Home moves each time.
 */
@Composable
internal fun rememberAgain(): List<Again> {
    val ui = LocalUi.current
    val store = ui.graph.listening ?: return emptyList()
    val account by ui.graph.session.account.collectAsState()
    val settings by ui.graph.settings.settings.collectAsState()
    val cleared by store.cleared.collectAsState()
    val who = listenerKey(account)
    val today = localDay(ui.clock.now(), ui.clock.zone)
    val blocked = settings.blockedArtists
    val disliked = ui.ratings.filterValues { it == Rating.Disliked }.keys
    LaunchedEffect(who, today, blocked, disliked, cleared) {
        ui.again = who to store.rediscovered(who, ui.clock.now(), ui.clock.zone) { it.videoId !in disliked && listOf(it).without(blocked).isNotEmpty() }
    }
    return ui.again?.takeIf { it.first == who }?.second.orEmpty()
}

private fun TideUi.playAgain(songs: List<Again>, from: Int) = play(songs.map { it.track }, from, TITLE)

/** The shelf on Home: each song's cover, half under water, with how long it has been there. */
@Composable
internal fun RediscoverShelf(songs: List<Again>) {
    val ui = LocalUi.current
    Column(Modifier.padding(top = 24.dp)) {
        SectionTitle(TITLE, action = "See all") { ui.open(Route.Rediscover) }
        Words("You used to play these a lot", Tide.type.meta, Modifier.padding(horizontal = LocalEdges.current.side).offset(y = (-7).dp).padding(bottom = 5.dp), Tide.colors.muted, lines = 2)
        LazyRow(contentPadding = PaddingValues(horizontal = LocalEdges.current.side), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            itemsIndexed(songs, key = { _, it -> it.track.videoId }) { i, song -> Sunken(song, i, 184.dp) { ui.playAgain(songs, i) } }
        }
    }
}

@Composable
private fun Sunken(song: Again, number: Int, wide: Dp, onClick: () -> Unit) {
    val ui = LocalUi.current
    val track = song.track
    val art = rememberArtColor(track.artworkUrl)
    val water = remember(art) { playerPalette(art) }
    val (small, large) = againWords(song, localDay(ui.clock.now(), ui.clock.zone))
    val grown = LocalDensity.current.fontScale.coerceIn(1f, 1.3f)
    Column(Modifier.width(wide).clip(RoundedCornerShape(18.dp)).tap(onClick, { ui.sheet = Sheet.Song(track) }, "Play").padding(bottom = 6.dp).semantics(mergeDescendants = true) { }) {
        Box(Modifier.size(wide, wide * 1.22f).clip(RoundedCornerShape(18.dp)).semantics { contentDescription = "$small $large" }) {
            // A song that is back has come up again: the water is almost gone.
            val level = if (song.back) .30f else .40f * grown
            Box(Modifier.fillMaxSize().drawWithContent { drawContent(); sea(level, number * .37f, 5.dp.toPx(), water.window, water.accent, 5) }) { ArtFill(track.artworkUrl, track.album.ifEmpty { track.title }, Cover.Song, wide * 1.22f) }
            Column(Modifier.align(Alignment.BottomStart).padding(horizontal = 14.dp).padding(bottom = 11.dp).clearAndSetSemantics { }) {
                Fitted(small, Tide.type.label, water.text.copy(alpha = .86f), Modifier.fillMaxWidth())
                Fitted(large, Tide.type.hero, water.text, Modifier.fillMaxWidth())
            }
        }
        Words(track.cleanTitle, Tide.type.strong, Modifier.padding(top = 9.dp))
        Words(track.artist, Tide.type.meta, Modifier.padding(top = 1.dp), Tide.colors.muted)
    }
}

/** One line of words, smaller where they would not fit. */
@Composable
private fun Fitted(text: String, style: TextStyle, color: Color, modifier: Modifier = Modifier) {
    val side = if (LocalLayoutDirection.current == LayoutDirection.Ltr) TextAlign.Left else TextAlign.Right
    BasicText(text, modifier, style.copy(color = color, textAlign = side), maxLines = 1, autoSize = TextAutoSize.StepBased(9.sp, style.fontSize, .5.sp))
}

/** Water over whatever lies under it, up to [level] of the height, with Tide's contour lines below its edge. */
private fun DrawScope.sea(level: Float, turn: Float, swell: Float, ground: Color, ink: Color, lines: Int) {
    if (level <= 0f) return
    val top = size.height * (1 - level)
    fun edge(down: Float, calm: Float) = Path().apply {
        fun at(x: Float) = top + down + swell * calm * (sin((x * .9f + turn) * 2 * PI.toFloat()) * .7f + sin((x * 1.9f - turn * 1.6f) * 2 * PI.toFloat()) * .3f)
        moveTo(0f, at(0f)); for (i in 1..40) lineTo(size.width * i / 40f, at(i / 40f))
    }
    val deep = (top + size.height * .22f).coerceAtMost(size.height)
    drawPath(edge(0f, 1f).apply { lineTo(size.width, size.height); lineTo(0f, size.height); close() }, Brush.verticalGradient(listOf(ground.copy(alpha = .62f), ground.copy(alpha = .93f)), startY = top, endY = deep))
    for (i in 0 until lines) {
        val t = i / lines.toFloat()
        drawPath(edge(size.height * level * t * .9f, 1f - t * .5f), ink.copy(alpha = if (i == 0) .95f else .34f * (1 - t)), style = Stroke((if (i == 0) 2f else 1f).dp.toPx(), cap = StrokeCap.Round))
    }
}

/** All of today's songs, by when they were last around, and the button that plays them. */
@Composable
internal fun RediscoverScreen() {
    val ui = LocalUi.current
    val songs = rememberAgain()
    val today = localDay(ui.clock.now(), ui.clock.zone)
    val edges = LocalEdges.current
    val list = rememberLazyListState()
    val groups = remember(songs, today) { 
        // What Tide counted itself comes first, the latest month on top, and then the recaps.
        songs.sortedWith(compareBy<Again> { it.recap != null }.thenByDescending { it.since ?: it.recap?.last ?: 0 }).groupBy { againHeading(it, today) }.toList()
    }
    val order = remember(groups) { groups.flatMap { it.second } }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val high = (maxHeight * .56f).coerceIn(300.dp, 520.dp)
        LazyColumn(Modifier.fillMaxSize(), list, contentPadding = PaddingValues(bottom = edges.bottom + 28.dp)) {
            if (songs.isEmpty()) item { Column(Modifier.padding(top = edges.top + 60.dp)) { Notice(Icons.Waves, "Nothing to bring back", "Songs you played a lot and then left show up here, once there are enough of them.") } }
            else {
                item(key = "top") { Shore(order, high) }
                groups.forEach { (heading, theirs) ->
                    item(key = heading) { Centred { SectionTitle(heading, Modifier.padding(top = 26.dp, bottom = 4.dp)) } }
                    items(theirs, key = { it.track.videoId }) { song -> Centred { SongLine(song.track, if (song.back) "Back today" else if (song.plays > 0) plays(song.plays) else null, { ui.playAgain(order, order.indexOf(song)) }) } }
                }
                item(key = "foot") { Centred { Words("Chosen on this phone, from what you played here and your YouTube recaps. Other songs tomorrow.", Tide.type.meta, Modifier.padding(horizontal = edges.side).padding(top = 24.dp), Tide.colors.muted, lines = 4) } }
            }
        }
        OverPhoto(songs.isNotEmpty() && !list.scrolledPast(260)) { PageBar(TITLE, list.scrolledPast(260)) }
    }
}

/** The covers on the beach, as the tide goes out and leaves them. */
@Composable
private fun Shore(songs: List<Again>, high: Dp) {
    val ui = LocalUi.current
    val edges = LocalEdges.current
    val art = rememberArtColor(songs.first().track.artworkUrl)
    val water = remember(art) { playerPalette(art) }
    val window = Tide.colors.window
    val motion = Tide.motion
    // How far the tide has gone out.
    val out = remember { Animatable(if (motion) 0f else 1f) }
    LaunchedEffect(motion) { if (motion) out.animateTo(1f, tween(1400, 160, FastOutSlowInEasing)) else out.snapTo(1f) }
    // The words always stay in the water, however large they are.
    var words by remember { mutableIntStateOf(0) }
    val stretch = rememberStretch()
    BoxWithConstraints(Modifier.fillMaxWidth().height(high).then(stretch.watch).clipToBounds()) {
        val columns = if (maxWidth > 700.dp) 6 else 3
        val side = maxWidth / columns
        Column(Modifier.fillMaxSize().clearAndSetSemantics { }.drawWithContent {
            drawContent()
            drawRect(Brush.verticalGradient(listOf(Color.Black.copy(alpha = .50f), Color.Transparent), endY = 120.dp.toPx()))
            val rest = ((words + 70.dp.toPx()) / size.height).coerceAtMost(.76f)
            val level = 1.06f + (rest - 1.06f) * out.value
            sea(level, 1f - out.value * .45f, 11.dp.toPx(), water.window, water.accent, 9)
            // The water runs out into the page.
            drawRect(Brush.verticalGradient(.86f to window.copy(alpha = 0f), 1f to window))
        }) {
            val rows = (high / side).toInt() + 1
            repeat(rows) { row ->
                Row(Modifier.requiredHeight(side)) {
                    repeat(columns) { column -> val track = songs[(row * columns + column) % songs.size].track; Box(Modifier.size(side)) { ArtFill(track.artworkUrl, track.album.ifEmpty { track.title }, Cover.Song, side) } }
                }
            }
        }
        CompositionLocalProvider(LocalPalette provides water) {
            Centred {
                Column(Modifier.height(high).wrapContentHeight(Alignment.Bottom).onSizeChanged { words = it.height }.padding(horizontal = edges.side).padding(bottom = 30.dp)) {
                    Fitted(TITLE, Tide.type.hero.copy(fontSize = 54.sp, lineHeight = 58.sp), water.text, Modifier.semantics { heading() })
                    Words("${count(songs.size, "song")} you used to play a lot", Tide.type.card, Modifier.padding(top = 2.dp, bottom = 16.dp), water.text.copy(alpha = .88f), lines = 2)
                    MainButton("Play all", icon = Icons.Play) { ui.playAgain(songs, 0) }
                }
            }
        }
    }
}
