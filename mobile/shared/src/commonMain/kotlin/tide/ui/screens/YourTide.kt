package tide.ui.screens

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.BiasAlignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.min
import tide.data.RankedArtist
import tide.data.RankedSong
import tide.data.Span
import tide.data.YourTide
import tide.data.listenerKey
import tide.model.Track
import tide.ui.DarkSystemBars
import tide.ui.parts.*
import tide.ui.state.*
import tide.ui.theme.Icons
import tide.ui.theme.LocalPalette
import tide.ui.theme.Palette
import tide.ui.theme.Tide
import tide.ui.theme.dressed
import tide.ui.theme.lyricsPalette
import tide.ui.theme.mix
import kotlin.math.exp
import kotlin.math.roundToInt

/** As wide as a column of words and bars should get on a tablet. */
private val Widest = 640.dp
private const val FEW = 5
private const val MANY = 25

/** The listener's own record over [span]; null until it is read. The last answer stays until the next is ready. */
@Composable
private fun rememberTide(span: Span): YourTide? {
    val ui = LocalUi.current
    val store = ui.graph.listening ?: return null
    val account by ui.graph.session.account.collectAsState()
    val changes by store.changes.collectAsState()
    return produceState<YourTide?>(null, account, span, changes) { value = store.tide(listenerKey(account), span, ui.clock.now(), ui.clock.zone) }.value
}

/** What was listened to lately, counted on this phone. The page wears the colours of the song played most. */
@Composable
fun YourTideScreen() {
    val ui = LocalUi.current
    val tide = rememberTide(Span.entries[ui.tideSpan])
    val settings by ui.graph.settings.settings.collectAsState()
    val edges = LocalEdges.current
    val list = rememberLazyListState()
    var all by rememberSaveable { mutableStateOf(false) }
    val art = rememberArtColor(tide?.songs?.firstOrNull()?.track?.artworkUrl)
    val page = Tide.colors
    val deep = remember(art) { lyricsPalette(art).let { it.copy(window = it.window.mix(Color.Black, .80f)) } }
    val past = list.scrolledPast(420)
    Box(Modifier.fillMaxSize()) {
        CompositionLocalProvider(LocalPalette provides remember(page, art) { page.dressed(art) }) {
            LazyColumn(Modifier.fillMaxSize(), list, contentPadding = PaddingValues(bottom = edges.bottom + 28.dp)) {
                item(key = "top") { CompositionLocalProvider(LocalPalette provides deep) { Top(tide, ui.tideSpan) { ui.tideSpan = it } } }
                when {
                    tide == null -> {}
                    !tide.any -> item(key = "empty") { Empty(settings.keepListening) }
                    else -> {
                        if (tide.plays == 0) item(key = "quiet") { Centred { Words("Nothing played in this time. Try a longer one.", Tide.type.body, Modifier.padding(horizontal = edges.side, vertical = 20.dp), Tide.colors.muted, lines = 3) } }
                        else {
                            item(key = "facts") { Centred { Facts(tide) } }
                            songs(tide, all, ui) { all = !all }
                            artists(tide, ui)
                            item(key = "hours") { Centred { HighTide(tide) } }
                        }
                        item(key = "foot") { Centred { Foot(settings.keepListening) } }
                    }
                }
            }
        }
        DarkSystemBars(!past)
        CompositionLocalProvider(LocalPalette provides if (past) page else deep) { PageBar("Your tide", past) }
    }
}

@Composable
private fun Centred(content: @Composable ColumnScope.() -> Unit) =
    Box(Modifier.fillMaxWidth(), Alignment.TopCenter) { Column(Modifier.widthIn(max = Widest).fillMaxWidth(), content = content) }

// The top.

@Composable
private fun Top(tide: YourTide?, chosen: Int, onChoose: (Int) -> Unit) {
    val c = Tide.colors
    val edges = LocalEdges.current
    Box(Modifier.fillMaxWidth().drawBehind { water(c) }, Alignment.TopCenter) {
        Column(Modifier.widthIn(max = Widest).fillMaxWidth().padding(top = edges.top + 54.dp, bottom = 104.dp)) {
            Words("Your tide", Tide.type.hero, Modifier.padding(horizontal = edges.side).semantics { heading() })
            if (tide == null || !tide.any) { Spacer(Modifier.height(if (tide == null) 420.dp else 180.dp)); return@Column }
            Words(spanDates(tide), Tide.type.meta, Modifier.padding(horizontal = edges.side).padding(top = 2.dp, bottom = 8.dp), c.muted)
            ChipRow(Span.entries.map { it.label }, chosen, onChoose = onChoose)
            Total(tide.seconds, Modifier.padding(horizontal = edges.side).padding(top = 18.dp, bottom = 6.dp))
            comparison(tide)?.let { Words(it, Tide.type.body, Modifier.padding(horizontal = edges.side), lines = 3) }
            Bars(tide, Modifier.padding(horizontal = edges.side).padding(top = 24.dp))
        }
    }
}

/** Deep colour with the page's first contour lines in it. Its lower edge is a swell. */
private fun DrawScope.water(c: Palette) {
    val low = 46.dp.toPx()
    fun edge(path: Path, up: Float) = path.apply {
        val y = size.height - up
        lineTo(size.width, y - low)
        cubicTo(size.width * .70f, y - low * 1.5f, size.width * .46f, y + low * .30f, 0f, y - low * .22f)
    }
    // On into what shows while an iPhone lets the page bounce.
    val whole = edge(Path().apply { moveTo(0f, -size.width); lineTo(size.width, -size.width) }, 0f).apply { close() }
    drawPath(whole, Brush.verticalGradient(0f to c.window.mix(Color.White, .90f), 1f to c.window.mix(Color.Black, .80f), endY = size.height))
    for (i in 1..6) drawPath(edge(Path().apply { moveTo(size.width, size.height - i * 7.dp.toPx() * (1 + i * .12f) - low) }, i * 7.dp.toPx() * (1 + i * .12f)), Color.White.copy(alpha = .34f - i * .045f), style = Stroke(1.dp.toPx()))
}

/** The one large number. It fills the same part of the page at any text size: it is as large as it can be already. */
@Composable
private fun Total(seconds: Int, modifier: Modifier) = BoxWithConstraints(modifier.fillMaxWidth().semantics(mergeDescendants = true) { contentDescription = "${spokenLength(seconds)} of listening" }) {
    val size = with(LocalDensity.current) { min(maxWidth * .225f, 96.dp).toSp() }
    Text(
        buildAnnotatedString {
            heardLength(seconds).split(" ").chunked(2).forEachIndexed { i, (number, unit) ->
                if (i > 0) append(" ")
                append(number)
                withStyle(SpanStyle(fontSize = size * .36f, letterSpacing = 0.em)) { append(" $unit") }
            }
        },
        Modifier.clearAndSetSemantics { }, Tide.colors.text, style = Tide.type.hero.copy(fontSize = size, lineHeight = size * .92f, letterSpacing = (-.005f).em), maxLines = 1, softWrap = false,
    )
}

/** A bar for each day or month. One is always named; a tap or a finger drawn across names another. */
@Composable
private fun Bars(tide: YourTide, modifier: Modifier) {
    val c = Tide.colors
    val bars = tide.bars
    val highest = bars.maxOf { it.seconds }.coerceAtLeast(1)
    var picked by remember(tide.span) { mutableStateOf<Int?>(null) }
    val named = picked ?: bars.indices.maxBy { bars[it].seconds }
    val narrow = LocalDensity.current.fontScale > 1.2f
    Column(modifier) {
        if (tide.seconds > 0) Row(Modifier.padding(bottom = 12.dp).clearAndSetSemantics { }, verticalAlignment = Alignment.Bottom) {
            Words((if (picked != null) "" else if (tide.span == Span.Year) "Most in " else "Most on ") + barName(tide.span, bars[named]), Tide.type.label, Modifier.weight(1f), c.muted, lines = 2)
            Words(heardLength(bars[named].seconds), Tide.type.strong, Modifier.padding(start = 12.dp))
        }
        // Time runs from left to right in every language's charts.
        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
            Row(
                Modifier.fillMaxWidth().height(132.dp).drawBehind { drawLine(c.text.copy(alpha = .30f), Offset(0f, size.height), Offset(size.width, size.height), 1.dp.toPx()) }
                    .pointerInput(bars.size) { detectHorizontalDragGestures { change, _ -> picked = (change.position.x / size.width * bars.size).toInt().coerceIn(bars.indices) } },
            ) {
                bars.forEachIndexed { i, bar ->
                    val part by animateFloatAsState(bar.seconds / highest.toFloat(), if (Tide.motion) tween(420) else snap())
                    Box(
                        Modifier.weight(1f).fillMaxHeight().selectable(i == named, remember { MutableInteractionSource() }, null, role = Role.RadioButton) { picked = i }
                            .semantics { contentDescription = "${barName(tide.span, bar)}, ${if (bar.seconds == 0) "nothing" else spokenLength(bar.seconds)}" }
                            .drawBehind { pillar(part, if (i == named) c.text else c.text.copy(alpha = .46f)) },
                    )
                }
            }
            Row(Modifier.fillMaxWidth().padding(top = 7.dp).clearAndSetSemantics { }) {
                bars.indices.forEach { i ->
                    Box(Modifier.weight(1f), Alignment.Center) { barLabel(tide, i, narrow)?.let { Words(it, Tide.type.tiny, Modifier.wrapContentWidth(if (tide.span == Span.Month && i == bars.lastIndex) Alignment.End else Alignment.CenterHorizontally, unbounded = true), if (i == named) c.text else c.muted) } }
                }
            }
        }
    }
}

/** Round at the top, square where it stands. A day without music keeps a mark of its own. */
private fun DrawScope.pillar(part: Float, ink: Color) {
    val wide = minOf(size.width * .68f, 24.dp.toPx())
    val tall = (size.height * part).coerceAtLeast(2.dp.toPx())
    val round = CornerRadius(minOf(4.dp.toPx(), wide / 2, tall / 2))
    val at = Rect(Offset((size.width - wide) / 2, size.height - tall), Size(wide, tall))
    drawPath(Path().apply { addRoundRect(RoundRect(at, topLeft = round, topRight = round)) }, ink)
}

// The page under it.

@Composable
private fun Facts(tide: YourTide) {
    Row(Modifier.fillMaxWidth().padding(horizontal = LocalEdges.current.side).padding(top = 6.dp), Arrangement.spacedBy(12.dp)) {
        Fact(tide.plays, if (tide.plays == 1) "play" else "plays", Modifier.weight(1f))
        Fact(tide.songs.size, if (tide.songs.size == 1) "song" else "songs", Modifier.weight(1f))
        if (tide.streak > 1) Fact(tide.streak, "days in a row", Modifier.weight(1f)) else Fact(tide.artists.size, if (tide.artists.size == 1) "artist" else "artists", Modifier.weight(1f))
    }
}

@Composable
private fun Fact(number: Int, what: String, modifier: Modifier) = Column(modifier.semantics(mergeDescendants = true) { }) {
    Words(grouped(number), Tide.type.hero.copy(fontSize = Tide.type.hero.fontSize * 1.15f, lineHeight = Tide.type.hero.lineHeight * 1.15f))
    Words(what, Tide.type.meta, color = Tide.colors.muted, lines = 2)
}

private fun LazyListScope.songs(tide: YourTide, all: Boolean, ui: TideUi, onAll: () -> Unit) {
    val queue = tide.songs.take(MANY).map { it.track }
    fun play(i: Int) = ui.play(queue, i, "Your top songs")
    item(key = "songs") {
        Centred {
            SectionTitle("Top songs", Modifier.padding(top = 34.dp, bottom = 12.dp))
            First(tide.songs.first()) { play(0) }
        }
    }
    itemsIndexed(tide.songs.take(if (all) MANY else FEW).drop(1), key = { _, it -> "song ${it.track.videoId}" }) { i, song -> Centred { SongLine(i + 2, song) { play(i + 1) } } }
    item(key = "play") {
        Centred {
            FlowRow(Modifier.padding(horizontal = LocalEdges.current.side).padding(top = 12.dp), Arrangement.spacedBy(8.dp), Arrangement.spacedBy(4.dp)) {
                MainButton("Play my top songs", icon = Icons.Play) { play(0) }
                if (tide.songs.size > FEW) TextAction(if (all) "Show fewer" else "Show more", onClick = onAll)
            }
        }
    }
}

/** The song played most, large enough to be the picture of the page. */
@Composable
private fun First(song: RankedSong, onClick: () -> Unit) {
    val ui = LocalUi.current
    val c = Tide.colors
    val side = LocalEdges.current.side
    val cover = if (LocalDensity.current.fontScale > 1.25f) 112.dp else 148.dp
    Row(Modifier.fillMaxWidth().tap(onClick, { ui.sheet = Sheet.Song(song.track) }, "Play").padding(horizontal = side, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        TrackArt(song.track, cover, corner = 14.dp)
        Column(Modifier.weight(1f).padding(start = 18.dp)) {
            Words(song.track.title, Tide.type.page, lines = 3)
            Words(song.track.artist, Tide.type.body, Modifier.padding(top = 3.dp), c.muted, lines = 2)
            Words(count(song.plays, "play"), Tide.type.strong, Modifier.padding(top = 10.dp), c.accentInk)
        }
    }
}

@Composable
private fun SongLine(place: Int, song: RankedSong, onClick: () -> Unit) {
    val ui = LocalUi.current
    val c = Tide.colors
    val side = LocalEdges.current.side
    val current by ui.currentId.collectAsState()
    Row(Modifier.fillMaxWidth().tap(onClick, { ui.sheet = Sheet.Song(song.track) }, "Play").heightIn(min = 68.dp).padding(horizontal = side, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Words("$place", Tide.type.page, Modifier.widthIn(min = 38.dp), c.muted)
        TrackArt(song.track, 52.dp, corner = 8.dp)
        Column(Modifier.weight(1f).padding(horizontal = 14.dp)) {
            Words(song.track.title, Tide.type.row, color = if (song.track.videoId == current) c.accentInk else c.text)
            Words(song.track.artist, Tide.type.meta, Modifier.padding(top = 1.dp), c.muted)
        }
        Words(count(song.plays, "play"), Tide.type.meta, color = c.muted)
    }
}

private fun LazyListScope.artists(tide: YourTide, ui: TideUi) {
    item(key = "artists") { Centred { SectionTitle("Top artists", Modifier.padding(top = 38.dp, bottom = 8.dp)) } }
    val most = tide.artists.first().seconds.coerceAtLeast(1)
    itemsIndexed(tide.artists.take(FEW), key = { i, _ -> "artist $i" }) { _, it -> Centred { ArtistLine(it, it.seconds / most.toFloat()) { ui.openArtist(Track("", "", it.artist.name, listOf(it.artist))) } } }
}

/** A name in the page's large type over a line as long as the time spent with it. */
@Composable
private fun ArtistLine(artist: RankedArtist, part: Float, onClick: () -> Unit) {
    val c = Tide.colors
    Row(Modifier.fillMaxWidth().tap(onClick, null, "Open").heightIn(min = 72.dp).padding(horizontal = LocalEdges.current.side, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Art(artist.track.artworkUrl, artist.artist.name, Cover.Artist, 52.dp, shape = CircleShape)
        Column(Modifier.weight(1f).padding(start = 14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Words(artist.artist.name, Tide.type.section, Modifier.weight(1f))
                Words(heardLength(artist.seconds), Tide.type.meta, Modifier.padding(start = 10.dp), c.muted)
            }
            Box(Modifier.padding(top = 8.dp).fillMaxWidth().height(4.dp).clip(CircleShape).background(c.text.copy(alpha = .08f))) { Box(Modifier.fillMaxWidth(part).fillMaxHeight().clip(CircleShape).background(c.accent)) }
        }
    }
}

/** The day as water: it stands highest at the hour with the most listening. */
@Composable
private fun HighTide(tide: YourTide) {
    val c = Tide.colors
    val peak = tide.peak ?: return
    val side = LocalEdges.current.side
    SectionTitle("High tide", Modifier.padding(top = 38.dp))
    Words("${hourName(peak)} is when you listen most.", Tide.type.body, Modifier.padding(horizontal = side).padding(top = 2.dp), c.muted, lines = 3)
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
        Canvas(Modifier.fillMaxWidth().height(190.dp).semantics { contentDescription = spokenDay(tide) }) { day(tide.hours, peak, c, side) }
        // Each where its hour is, whatever the width of its neighbours.
        Box(Modifier.fillMaxWidth().padding(horizontal = side).padding(top = 6.dp).clearAndSetSemantics { }) {
            listOf("Midnight", "6", "Noon", "6", "Midnight").forEachIndexed { i, hour -> Words(hour, Tide.type.tiny, Modifier.align(BiasAlignment(i / 2f - 1f, 0f)), c.muted) }
        }
    }
}

private fun DrawScope.day(hours: List<Int>, peak: Int, c: Palette, side: Dp) {
    val edge = side.toPx()
    val spread = 46.dp.toPx()
    val top = 16.dp.toPx()
    val room = size.height - spread - top - 2.dp.toPx()
    // From two hours before midnight to two after the next, so the lines run on to the edges of the page.
    val levels = FloatArray((24 + 4) * STEPS + 1) { level(hours, it / STEPS.toFloat() - 2) }
    val highest = levels.max().coerceAtLeast(1f)
    fun x(i: Int) = edge + (size.width - 2 * edge) * (i / STEPS.toFloat() - 2) / 24f
    fun y(i: Int, t: Float) = top + room - room * levels[i] / highest * (1 - t) + spread * t
    fun swell(t: Float) = Path().apply { moveTo(x(0), y(0, t)); for (i in 1..levels.lastIndex) lineTo(x(i), y(i, t)) }
    val under = swell(0f).apply { lineTo(x(levels.lastIndex), size.height); lineTo(x(0), size.height); close() }
    drawPath(under, Brush.verticalGradient(listOf(c.accent.copy(alpha = .34f), c.accent.copy(alpha = 0f)), startY = top))
    for (i in 11 downTo 0) { val t = i / 11f; drawPath(swell(t), c.accentInk.copy(alpha = 1f - t * .88f), style = Stroke((if (i == 0) 2.5f else 1f).dp.toPx(), join = StrokeJoin.Round)) }
    // The crest of the drawn water, which can lie a few minutes from the full hour.
    val at = ((peak + 1) * STEPS..(peak + 3) * STEPS).maxBy { levels[it] }
    drawCircle(c.window, 7.5.dp.toPx(), Offset(x(at), y(at, 0f)))
    drawCircle(c.accentInk, 5.dp.toPx(), Offset(x(at), y(at, 0f)))
}

private const val STEPS = 6

/** How high the water stands at [hour], which may lie between two: each hour's listening is a soft mound around it. */
private fun level(hours: List<Int>, hour: Float): Float {
    val near = hour.roundToInt()
    return (near - 3..near + 3).sumOf { h -> val d = h - hour; (hours[h.mod(24)] * exp(-d * d / 1.9f)).toDouble() }.toFloat()
}

@Composable
private fun Foot(counting: Boolean) {
    val ui = LocalUi.current
    val side = LocalEdges.current.side
    Hairline(Modifier.padding(horizontal = side).padding(top = 34.dp, bottom = 14.dp))
    if (!counting) Row(Modifier.padding(start = side, end = side - 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Words("Counting is off. What you play now isn't added.", Tide.type.strong, Modifier.weight(1f), lines = 3)
        TextAction("Turn on") { ui.graph.settings.update { it.copy(keepListening = true) } }
    }
    Words("Counted on this phone and never sent anywhere. A song counts after 30 seconds, or half of a short one. Tide remembers a year.", Tide.type.meta, Modifier.padding(horizontal = side), Tide.colors.muted, lines = 6)
    TextAction("Delete your listening", Modifier.padding(start = side - 12.dp), Tide.colors.muted) { ui.sheet = Sheet.ForgetListening }
}

/** The first days, before there is anything to add up. */
@Composable
private fun Empty(counting: Boolean) {
    val ui = LocalUi.current
    Centred {
        Column(Modifier.padding(horizontal = LocalEdges.current.side).padding(top = 20.dp)) {
            val (title, body) = if (counting) "It starts with a song" to "Play something, and this page fills in: how long you listened and when, and the songs and artists you came back to. It's counted on this phone and stays here."
            else "Counting is off" to "Turn it on and this page adds up your songs and hours, on this phone only."
            Words(title, Tide.type.page, Modifier.semantics { heading() }, lines = 3)
            Words(body, Tide.type.body, Modifier.padding(top = 8.dp, bottom = 22.dp), Tide.colors.muted, lines = 8)
            if (counting) MainButton("Find something to play") { ui.select(Tab.Home) }
            else MainButton("Turn on") { ui.graph.settings.update { it.copy(keepListening = true) } }
        }
    }
}

/** The way in from the library: this week's hours on a card of their own. */
@Composable
internal fun TideCard() {
    val ui = LocalUi.current
    if (ui.graph.listening == null) return
    val week = rememberTide(Span.Week)
    val ink = Color(0xFFFFF8F6)
    Centred {
        Box(Modifier.padding(horizontal = LocalEdges.current.side, vertical = 6.dp).fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(Brush.linearGradient(listOf(Color(0xFF8C2C4B), Color(0xFF35152A)))).tap({ ui.open(Route.YourTide) }, null, "Open")) {
            Box(Modifier.matchParentSize().drawBehind { tideLines(ink, lines = 10, turn = .9f, strength = .26f) })
            Row(Modifier.padding(start = 16.dp, end = 14.dp, top = 18.dp, bottom = 18.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Words("Your tide", Tide.type.section, color = ink)
                    Words(if (week == null || week.seconds == 0) "What you play, week by week" else "${heardLength(week.seconds)} in the last 7 days", Tide.type.meta, Modifier.padding(top = 1.dp), ink.copy(alpha = .86f), lines = 2)
                }
                Icon(Icons.Chevron, null, Modifier.size(20.dp), ink)
            }
        }
    }
}
