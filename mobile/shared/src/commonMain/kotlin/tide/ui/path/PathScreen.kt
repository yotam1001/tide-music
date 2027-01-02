package tide.ui.path

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LocalContentColor
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import tide.data.Stop
import tide.data.cleanTitle
import tide.model.Track
import tide.ui.parts.*
import tide.ui.player.rememberPosition
import tide.ui.screens.PageBar
import tide.ui.state.Route
import tide.ui.state.Sheet
import tide.ui.state.count
import tide.ui.state.length
import tide.ui.theme.*

@Composable
fun PathScreen(route: Route.Path) = if (route.to == null) PathPicker(route.from) else PathPage(route.from, route.to)

/** A cover's colour as a ground for words: deep in the dark theme, washed out in the light one. Covers without a colour get one of Tide's. */
internal fun ground(art: Color?, other: Color, c: Palette): Color {
    val own = art?.takeIf { !it.plain } ?: other
    if (c.light) return c.window.mix(own, .58f)
    var ground = own
    while (ground.luminance() > .11f) ground = ground.mix(Color.Black, .92f)
    while (ground.luminance() < .035f) ground = ground.mix(Color.White, .94f)
    return ground
}

private fun ink(art: Color?, other: Color, c: Palette) = (art?.takeIf { !it.plain } ?: other).let { if (c.light) it.mix(Color.Black, .74f) else it.mix(Color.White, .62f) }

private val Rose = Color(0xFFC43F68)
private val Sea = Color(0xFF2F8C9B)
private val Dusk = Color(0xFF7B4A9E)

/** The page's own way from one song's colour to the other's. Blended as the eye sees it, and past the colour of the song they meet in, so that it never turns to mud. */
private fun shore(above: Color, middle: Color, below: Color, at: Float = .5f): Brush {
    val steps = 6
    return Brush.verticalGradient(*Array(steps * 2 + 1) { i -> if (i <= steps) at * i / steps to lerp(above, middle, i / steps.toFloat()) else at + (1 - at) * (i - steps) / steps to lerp(middle, below, (i - steps) / steps.toFloat()) })
}

/** How high one stop is, and how large its cover. */
private class Sizes(val end: Dp, val each: Dp, val endArt: Dp, val art: Dp)

@Composable
private fun PathPage(from: Track, to: Track) {
    val ui = LocalUi.current
    val model = remember(from.videoId, to.videoId) { ui.path(from, to) }
    LaunchedEffect(model) { model.ensure() }
    val c = Tide.colors
    val motion = Tide.motion
    val edges = LocalEdges.current
    val first = rememberArtColor(from.artworkUrl); val second = rememberArtColor(to.artworkUrl)
    val slow = if (motion) tween<Color>(700) else snap()
    val above by animateColorAsState(ground(first, Rose, c), slow); val below by animateColorAsState(ground(second, Sea, c), slow)
    val inkAbove by animateColorAsState(ink(first, Rose, c), slow); val inkBelow by animateColorAsState(ink(second, Sea, c), slow)
    val scroll = rememberScrollState()
    val stops = model.stops
    val meeting = stops?.firstOrNull { it.meets } ?: stops?.let { it[it.size / 2] }
    val between = rememberArtColor(meeting?.track?.artworkUrl)
    val middle by animateColorAsState(ground(between, Dusk, c), slow)
    // How much of the way has come in, from both ends towards where they meet.
    val seen = remember { Animatable(if (model.turn == 0) 0f else 1f) }
    var shown by remember { mutableStateOf(model.turn) }
    LaunchedEffect(model.turn, motion) {
        if (model.turn == shown) return@LaunchedEffect
        shown = model.turn
        if (motion) { seen.snapTo(0f); scroll.animateScrollTo(0); seen.animateTo(1f, tween(2200, easing = FastOutSlowInEasing)) } else seen.snapTo(1f)
    }
    CompositionLocalProvider(LocalPalette provides c.copy(accent = if (c.light) inkAbove else inkAbove.mix(Color.White, .7f), accentInk = inkAbove, onAccent = if (c.light) Color(0xFFFFFBF8) else Color(0xFF141113), muted = c.text.copy(alpha = .74f)), LocalContentColor provides c.text) {
        BoxWithConstraints(Modifier.fillMaxSize().background(c.window)) {
            val scale = LocalDensity.current.fontScale.coerceIn(1f, 1.6f)
            val bar = edges.top + 54.dp
            val foot = edges.bottom + 84.dp
            val wide = minOf(maxWidth, 620.dp)
            if (stops != null) {
                val sizes = Sizes(196.dp * ((scale - 1) * .7f + 1), 118.dp * ((scale - 1) * .6f + 1), 148.dp, 74.dp)
                Column(Modifier.fillMaxSize().verticalScroll(scroll).background(shore(above, middle, below)).padding(top = bar, bottom = foot), horizontalAlignment = Alignment.CenterHorizontally) {
                    Way(model, stops, wide, sizes, inkAbove, inkBelow) { seen.value }
                }
            } else Box(Modifier.fillMaxSize().background(shore(above, middle, below)).padding(top = bar, bottom = edges.bottom + 20.dp), Alignment.TopCenter) { Search(model, wide, this@BoxWithConstraints.maxHeight - bar - edges.bottom - 20.dp, inkAbove, inkBelow) }
            val past by remember { derivedStateOf { scroll.value > 300 } }
            PageBar(model.title, past && stops != null, ground = above)
            if (stops != null) Actions(model, Modifier.align(Alignment.BottomCenter).padding(bottom = edges.bottom))
        }
    }
}

/** What to do with the way. It lies over the page, so that it is there at any stop. */
@Composable
private fun Actions(model: PathModel, modifier: Modifier) {
    val ui = LocalUi.current
    val now by ui.now.collectAsState(); val queue by ui.queue.collectAsState()
    val here = queue.contextTitle == model.title
    val c = Tide.colors
    val shape = RoundedCornerShape(31.dp)
    val roomy = LocalDensity.current.fontScale < 1.3f
    Box(modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 8.dp), Alignment.Center) {
        Row(Modifier.widthIn(max = 460.dp).fillMaxWidth().shadow(18.dp, shape).clip(shape).background(if (c.light) c.surface else Color(0xFF17171B)).border(1.dp, c.text.copy(alpha = .09f), shape).padding(7.dp), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
            val playing = here && now.playing
            MainButton(if (playing) "Pause" else if (here) "Play on" else "Play", Modifier.weight(1f), if (playing) Icons.Pause else Icons.Play) { if (here) ui.player.togglePlay() else ui.play(model.songs, 0, model.title) }
            QuietButton(if (model.looking) "Looking" else "Another way", Modifier.weight(1.35f), if (roomy) Icons.Path else null, enabled = !model.looking) { model.look(another = true) }
            Box(Modifier.clip(RoundedCornerShape(24.dp)).background(Tide.colors.text.copy(alpha = .09f))) {
                IconAction(Icons.AddToPlaylist, "Save as a playlist") { if (ui.graph.session.account.value == null) ui.say("Sign in to save it as a playlist", "Sign in") { ui.signIn() } else ui.createPlaylist(model.title, model.songs) }
            }
        }
    }
}

/** Where the cover of stop [i] is, seen from the side the page begins at. */
private fun atStart(i: Int) = i % 2 == 0

@Composable
private fun Way(model: PathModel, stops: List<Stop>, wide: Dp, sizes: Sizes, inkAbove: Color, inkBelow: Color, seen: () -> Float) {
    val ui = LocalUi.current
    val c = Tide.colors
    val motion = Tide.motion
    val now by ui.now.collectAsState(); val queue by ui.queue.collectAsState()
    val here = queue.contextTitle == model.title
    val on = if (here) stops.indexOfFirst { it.track.videoId == now.track?.videoId } else -1
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val side = 22.dp
    val last = stops.lastIndex
    fun art(i: Int) = if (i == 0 || i == last) sizes.endArt else sizes.art
    fun high(i: Int) = if (i == 0 || i == last) sizes.end else sizes.each
    val density = LocalDensity.current
    val river = remember(stops.size, wide, sizes, rtl, density) {
        var y = 0f
        with(density) { River(stops.indices.map { i ->
            val x = (side + art(i) / 2).toPx(); val middle = y + high(i).toPx() / 2; y += high(i).toPx()
            Offset(if (atStart(i) != rtl) x else wide.toPx() - x, middle)
        }) }
    }
    val meeting = (stops.indexOfFirst { it.meets }.takeIf { it >= 0 } ?: (last / 2)).toFloat()
    val turn = rememberDrift(now.playing && here || model.looking)
    val position = rememberPosition(500)
    val path = remember { Path() }
    /** When stop [i] is reached by the water that comes in. */
    fun due(i: Int) = if (i <= meeting) i / meeting.coerceAtLeast(1f) else (last - i) / (last - meeting).coerceAtLeast(1f)
    Box(Modifier.width(wide).drawBehind {
        val ink = Brush.verticalGradient(listOf(inkAbove, inkBelow))
        val come = seen()
        val top = meeting * come; val bottom = last - (last - meeting) * come
        // What was played stands bright; what is still to come waits.
        val far = if (on < 0) 0f else on + if (now.durationMs > 0) (position.longValue / now.durationMs.toFloat()).coerceIn(0f, 1f) else 0f
        val rest = if (on < 0) 1f else .42f
        flow(river, path, far.coerceAtMost(top), top, ink, rest, turn.floatValue)
        flow(river, path, maxOf(bottom, far), last.toFloat(), ink, rest, turn.floatValue)
        if (on >= 0) flow(river, path, 0f, far, ink, 1f, turn.floatValue, 1.25f)
    }) {
        Column {
            stops.forEachIndexed { i, stop ->
                val lit = i == on
                StopRow(
                    stop, if (i == 0) "From" else if (i == last) "To" else if (stop.through != null) "They meet at ${stop.through}" else if (stop.meets) "Where they meet" else null, atStart(i), i == 0 || i == last, lit, lit && now.playing, high(i), art(i), side,
                    Modifier.graphicsLayer { val part = if (!motion || i == 0 || i == last) 1f else ((seen() - due(i) * .86f) / .14f).coerceIn(0f, 1f); alpha = part; scaleX = .7f + .3f * part; scaleY = scaleX },
                    i + 1, stops.size, if (i == 0) "${count(stops.size, "song")}, ${length(stops.sumOf { it.track.durationSeconds ?: 210 })}" else null,
                ) { ui.play(model.songs, i, model.title) }
            }
        }
    }
}

/** Large already, so it doesn't grow with the phone's text size: a long word would break. */
private val Large @Composable get() = with(LocalDensity.current) { Tide.type.hero.copy(fontSize = 33.dp.toSp(), lineHeight = 36.dp.toSp()) }

@Composable
private fun StopRow(stop: Stop, name: String?, start: Boolean, large: Boolean, lit: Boolean, playing: Boolean, high: Dp, art: Dp, side: Dp, modifier: Modifier, number: Int, of: Int, note: String?, onPlay: () -> Unit) {
    val ui = LocalUi.current
    val c = Tide.colors
    val grown by animateFloatAsState(if (lit) 1.16f else 1f, if (Tide.motion) tween(420) else snap())
    val shape = RoundedCornerShape(if (large) 20.dp else 14.dp)
    val picture: @Composable () -> Unit = {
        Box(Modifier.graphicsLayer { scaleX = if (large) 1f + (grown - 1f) * .3f else grown; scaleY = scaleX }.drawBehind {
            if (lit) for (i in 3 downTo 1) { val out = i * 7.dp.toPx(); drawRoundRect(Color.White.copy(alpha = .13f), Offset(-out, -out), androidx.compose.ui.geometry.Size(size.width + 2 * out, size.height + 2 * out), androidx.compose.ui.geometry.CornerRadius((if (large) 20.dp else 14.dp).toPx() + out)) }
        }.shadow(if (large || lit) 18.dp else 8.dp, shape).clip(shape).border(if (lit) 3.dp else 0.dp, if (lit) Color.White else Color.Transparent, shape), Alignment.Center) {
            TrackArt(stop.track, art, corner = if (large) 20.dp else 14.dp)
            if (lit) Box(Modifier.matchParentSize().background(Color.Black.copy(alpha = .38f)), Alignment.Center) { LevelBars(playing, if (large) 40.dp else 28.dp, Color.White) }
        }
    }
    val align = if (start == (LocalLayoutDirection.current == LayoutDirection.Ltr)) TextAlign.Left else TextAlign.Right
    val words: @Composable RowScope.() -> Unit = {
        Column(Modifier.weight(1f).padding(horizontal = 20.dp), horizontalAlignment = if (start) Alignment.Start else Alignment.End) {
            if (name != null) Words(name, Tide.type.label, color = c.accentInk, align = align, lines = 2)
            Words(stop.track.cleanTitle, if (large) Large else Tide.type.card, lines = if (large) 3 else 2, align = align)
            Words(stop.track.artist, if (large) Tide.type.body else Tide.type.meta, Modifier.padding(top = 2.dp), c.muted, align = align)
            if (note != null) Words(note, Tide.type.label, Modifier.padding(top = 8.dp), align = align)
        }
    }
    Row(
        modifier.fillMaxWidth().height(high).tap(onPlay, { ui.sheet = Sheet.Song(stop.track) }, "Play from here").semantics(mergeDescendants = true) { contentDescription = "Song $number of $of"; if (lit) stateDescription = if (playing) "Playing" else "Paused" }.padding(horizontal = side),
        verticalAlignment = Alignment.CenterVertically,
    ) { if (start) { picture(); words() } else { words(); picture() } }
}

/** While the search runs the whole way fits the screen: both songs, how far the water has come from each, and the gap between. */
@Composable
private fun Search(model: PathModel, wide: Dp, high: Dp, inkAbove: Color, inkBelow: Color) {
    val ui = LocalUi.current
    val c = Tide.colors
    val motion = Tide.motion
    val error = model.error
    val apart = model.missing
    if (high < 340.dp) return Aside(model, inkAbove, inkBelow)
    val side = 22.dp
    val large = minOf(148.dp, high * if (LocalDensity.current.fontScale > 1.2f) .19f else .25f)
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val density = LocalDensity.current
    val river = remember(wide, high, large, rtl, density) {
        with(density) {
            val a = (side + large / 2).toPx(); val b = wide.toPx() - a; val from = (large / 2).toPx(); val far = high.toPx() - from
            // Down out of the cover first: beside it stands the song's name.
            val open = (large + 26.dp).toPx(); val shut = high.toPx() - open
            fun x(start: Boolean) = if (start != rtl) a else b
            val turns = 6
            // Seven places: the two songs, and five for what is found between them.
            River((0..turns).map { i -> Offset(if (i == 0) x(true) else if (i == turns) x(false) else if (i == 1) x(true) else if (i == turns - 1) x(false) else if (i % 2 == 0) wide.toPx() * (if (rtl) .28f else .72f) else wide.toPx() * (if (rtl) .72f else .28f), if (i == 0) from else if (i == turns) far else open + (shut - open) * (i - 1) / (turns - 2)) })
        }
    }
    // With something to say in the middle, the water leaves it room.
    val short = if (high < 520.dp) 1.25f else 1.75f
    val near by animateFloatAsState(if (apart || error != null) short else (1.5f + (model.near.size - 1) * .42f).coerceAtMost(2.8f), if (motion) tween(1400, easing = FastOutSlowInEasing) else snap())
    val far by animateFloatAsState(if (apart || error != null) short else (1.5f + (model.far.size - 1) * .42f).coerceAtMost(2.8f), if (motion) tween(1400, easing = FastOutSlowInEasing) else snap())
    val turn = rememberDrift(model.looking)
    val path = remember { Path() }
    Box(Modifier.width(wide).height(high).drawBehind {
        // Each end runs dry towards the middle, where nothing is known yet.
        val a = river.at(near).y; val b = river.at(river.last - far).y
        flow(river, path, 0f, near, Brush.verticalGradient(0f to inkAbove, .5f to inkAbove, 1f to inkAbove.copy(alpha = 0f), startY = 0f, endY = a), .9f, turn.floatValue)
        flow(river, path, river.last - far, river.last, Brush.verticalGradient(0f to inkBelow.copy(alpha = 0f), .5f to inkBelow, 1f to inkBelow, startY = b, endY = size.height), .9f, turn.floatValue)
    }) {
        @Composable fun End(track: Track, name: String, start: Boolean, modifier: Modifier) = Row(modifier.fillMaxWidth().padding(horizontal = side).semantics(mergeDescendants = true) { }, verticalAlignment = Alignment.CenterVertically) {
            val align = if (start != rtl) TextAlign.Left else TextAlign.Right
            val art: @Composable () -> Unit = { TrackArt(track, large, Modifier.shadow(18.dp, RoundedCornerShape(20.dp)), corner = 20.dp) }
            if (start) art()
            Column(Modifier.weight(1f).padding(horizontal = 20.dp), horizontalAlignment = if (start) Alignment.Start else Alignment.End) {
                Words(name, Tide.type.label, color = if (start) inkAbove else inkBelow)
                Words(track.cleanTitle, if (high < 520.dp) Tide.type.hero else Large, lines = 2, align = align)
                Words(track.artist, Tide.type.body, color = c.muted, align = align)
            }
            if (!start) art()
        }
        End(model.from, "From", true, Modifier.align(Alignment.TopCenter))
        End(model.to, "To", false, Modifier.align(Alignment.BottomCenter))
        // The songs whose radios it has listened to, small, where the water has got to.
        fun place(i: Int, start: Boolean) = river.at(if (start) 1.36f + (i - 1) * .42f else river.last - 1.36f - (i - 1) * .42f)
        if (!apart && error == null) for ((list, start) in listOf(model.near to true, model.far to false)) list.drop(1).take(3).forEachIndexed { i, track ->
            val at = place(i + 1, start)
            key(track.videoId) { Art(track.artworkUrl, track.title, Cover.Song, 40.dp, Modifier.align(androidx.compose.ui.AbsoluteAlignment.TopLeft).absoluteOffset(with(density) { at.x.toDp() } - 20.dp, with(density) { at.y.toDp() } - 20.dp).shadow(10.dp, RoundedCornerShape(10.dp)), RoundedCornerShape(10.dp)) }
        }
        Column(Modifier.align(Alignment.Center).padding(horizontal = 32.dp).widthIn(max = 400.dp).semantics { liveRegion = LiveRegionMode.Polite }, horizontalAlignment = Alignment.CenterHorizontally) {
            when {
                error != null -> Failed(error) { model.look(false) }
                apart -> {
                    Words("These two don't meet", Tide.type.hero, Modifier.semantics { heading() }, lines = 2, align = TextAlign.Center)
                    Words("Tide followed the music around both songs as far as it could, and found nothing they share.", Tide.type.body, Modifier.padding(top = 8.dp, bottom = 16.dp), c.muted, lines = 5, align = TextAlign.Center)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally), verticalArrangement = Arrangement.spacedBy(8.dp)) { MainButton("Look again") { model.look(another = true) }; QuietButton("Pick another song") { ui.back() } }
                }
                else -> {
                    val heard = model.near.size + model.far.size - 2
                    Box(Modifier.clip(RoundedCornerShape(18.dp)).background(c.window.copy(alpha = .58f)).padding(horizontal = 18.dp, vertical = 10.dp)) { Words(if (heard == 0) "Listening around both songs" else "A little further out from each", Tide.type.strong, align = TextAlign.Center) }
                }
            }
        }
    }
}

/** The same on a phone lying on its side, where there is no height for a river: both songs at the sides, and what there is to say between them. */
@Composable
private fun Aside(model: PathModel, inkAbove: Color, inkBelow: Color) {
    val ui = LocalUi.current
    val c = Tide.colors
    val error = model.error
    Row(Modifier.fillMaxSize().padding(horizontal = 24.dp), Arrangement.spacedBy(20.dp), Alignment.CenterVertically) {
        @Composable fun End(track: Track, name: String, ink: Color) = Column(Modifier.width(150.dp).semantics(mergeDescendants = true) { }, horizontalAlignment = Alignment.CenterHorizontally) {
            TrackArt(track, 104.dp, Modifier.shadow(16.dp, RoundedCornerShape(18.dp)), corner = 18.dp)
            Words(name, Tide.type.label, Modifier.padding(top = 8.dp), ink)
            Words(track.cleanTitle, Tide.type.card, lines = 2, align = TextAlign.Center)
        }
        End(model.from, "From", inkAbove)
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).semantics { liveRegion = LiveRegionMode.Polite }, horizontalAlignment = Alignment.CenterHorizontally) {
            if (error != null) Failed(error) { model.look(false) } else if (model.missing) {
                Words("These two don't meet", Tide.type.hero, Modifier.semantics { heading() }, lines = 2, align = TextAlign.Center)
                Words("Tide followed the music around both songs as far as it could, and found nothing they share.", Tide.type.body, Modifier.padding(top = 6.dp, bottom = 14.dp), c.muted, lines = 5, align = TextAlign.Center)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) { MainButton("Look again") { model.look(another = true) }; QuietButton("Pick another song") { ui.back() } }
            } else Words("Listening around both songs", Tide.type.section, lines = 2, align = TextAlign.Center)
        }
        End(model.to, "To", inkBelow)
    }
}

/** Slow time for the water. It stands still while nothing plays, and for whoever asked for less motion. */
@Composable
private fun rememberDrift(moving: Boolean): MutableFloatState {
    val turn = remember { mutableFloatStateOf(.2f) }
    val motion = Tide.motion
    val ui = LocalUi.current
    LaunchedEffect(moving, motion, ui.playerOpen) {
        var last = 0L
        if (moving && motion && !ui.playerOpen) while (true) { withFrameMillis { at -> if (last > 0) turn.floatValue += (at - last).coerceAtMost(90) * .00016f; last = at }; delay(40) }
    }
    return turn
}
