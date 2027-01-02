package tide.ui.screens

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.BiasAlignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import tide.data.RankedArtist
import tide.data.RankedSong
import tide.data.Span
import tide.data.YourTide
import tide.data.listenerKey
import tide.model.Track
import kotlinx.coroutines.CancellationException
import tide.ui.parts.*
import tide.ui.stats.*
import tide.ui.state.*
import tide.ui.theme.Icons
import tide.ui.theme.LocalPalette
import tide.ui.theme.Palette
import tide.ui.theme.Tide
import tide.ui.theme.dressed
import kotlin.math.exp
import kotlin.math.roundToInt

/** As wide as a column of words and bars should get on a tablet. */
private val Widest = 640.dp
private const val FEW = 10
private const val FEW_ARTISTS = 5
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

/** Photos of the top three artists, by artist id. Each is asked for once, when this page is open, and then remembered. */
@Composable
private fun rememberFaces(tide: YourTide?): Map<String, String> {
    val ui = LocalUi.current
    val store = ui.graph.listening ?: return emptyMap()
    val account by ui.graph.session.account.collectAsState()
    val ids = tide?.artists.orEmpty().take(3).map { it.artist.id }.filter { it.isNotEmpty() }
    return produceState(emptyMap<String, String>(), account, ids) {
        val who = listenerKey(account)
        value = store.faces(who)
        if (account != null) for (id in ids - value.keys) {
            // A photo is a nicety: without one the cover stays.
            val url = try { ui.music.artist(id).card.artworkUrl } catch (error: CancellationException) { throw error } catch (_: Throwable) { null } ?: continue
            store.keepFace(who, id, url)
            value = value + (id to url)
        }
    }.value
}

/** Which first screen and which chart to draw. Only until one of each is chosen. */
internal enum class TideFace { Number, Pictures }
internal val LocalTideFace = staticCompositionLocalOf { TideFace.Pictures }
internal val LocalChartLook = staticCompositionLocalOf { ChartLook.Swell }

/** What was listened to lately, counted on this phone. The page wears the colours of the song played most. */
@Composable
fun YourTideScreen() {
    val ui = LocalUi.current
    val tide = rememberTide(Span.entries[ui.tideSpan])
    val faces = rememberFaces(tide)
    val settings by ui.graph.settings.settings.collectAsState()
    val account by ui.graph.session.account.collectAsState()
    LaunchedEffect(account, settings.keepListening) { ui.fillTide() }
    val edges = LocalEdges.current
    val list = rememberLazyListState()
    var all by rememberSaveable { mutableStateOf(false) }
    val lead = tide?.songs?.firstOrNull()?.track?.artworkUrl
    val art = rememberArtColor(lead)
    val page = Tide.colors
    val pictures = LocalTideFace.current == TideFace.Pictures && tide != null && tide.plays > 0
    val past = list.scrolledPast(if (pictures) 620 else 300)
    CompositionLocalProvider(LocalPalette provides remember(page, art) { page.dressed(art) }) {
        val c = Tide.colors
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val low = maxHeight < 700.dp
            LazyColumn(Modifier.fillMaxSize(), list, contentPadding = PaddingValues(bottom = edges.bottom + 28.dp)) {
                item(key = "top") {
                    Column(Modifier.fillMaxWidth().softTop(lead, c.window, if (pictures) 760.dp else 620.dp)) {
                        if (pictures) Diptych(leaders(ui, tide, faces), edges.top + if (low) 250.dp else 350.dp)
                        Centred {
                            if (!pictures) Spacer(Modifier.height(edges.top + 54.dp))
                            Opening(tide, pictures)
                            if (tide != null && tide.plays > 0) {
                                Story(tide, faces[tide.artists.first().artist.id], Modifier.padding(horizontal = edges.side).padding(top = 10.dp))
                                if (!pictures) PicturePair(leaders(ui, tide, faces), Modifier.padding(horizontal = edges.side).padding(top = 14.dp))
                            }
                        }
                    }
                }
                when {
                    tide == null -> {}
                    !tide.any -> item(key = "empty") { if (ui.filling) Centred { RowBones(5) } else Empty(settings.keepListening) }
                    else -> {
                        item(key = "chart") { Centred { TideChart(tide, LocalChartLook.current, Modifier.padding(top = 32.dp)) } }
                        if (tide.plays == 0) item(key = "quiet") { Centred { Words("Nothing played in this time. Try a longer one.", Tide.type.body, Modifier.padding(horizontal = edges.side, vertical = 20.dp), c.muted, lines = 3) } }
                        else {
                            songs(tide, all, ui) { all = !all }
                            artists(tide, faces, ui)
                            item(key = "hours") { Centred { HighTide(tide) } }
                        }
                        item(key = "foot") { Centred { Foot(settings.keepListening, tide.older) } }
                    }
                }
            }
            OverPhoto(pictures && !past) { PageBar("Your tide", past) { if (pictures && !past) CompositionLocalProvider(LocalPalette provides Tide.colors.copy(accent = Color.White, onAccent = Color(0xFF151214), accentInk = Color.White)) { Periods(ui, Modifier.drawBehind { drawRoundRect(Color.Black.copy(alpha = .46f), Offset(-4.dp.toPx(), 2.dp.toPx()), Size(size.width, size.height - 4.dp.toPx()), CornerRadius(size.height / 2)) }) } } }
        }
    }
}

private fun leaders(ui: TideUi, tide: YourTide, faces: Map<String, String>): Leaders {
    val artist = tide.artists.first()
    return Leaders(tide, faces[artist.artist.id], { ui.play(tide.songs.take(MANY).map { it.track }, 0, "Your top songs") }, { ui.openArtist(artist.artist) }, { ui.sheet = Sheet.Song(tide.songs.first().track) })
}

private fun TideUi.openArtist(artist: tide.model.ArtistRef) = openArtist(Track("", "", artist.name, listOf(artist)))

@Composable
private fun Periods(ui: TideUi, modifier: Modifier = Modifier) = Row(modifier.padding(end = 8.dp), Arrangement.spacedBy(6.dp)) { Span.entries.forEachIndexed { i, span -> Chip(span.label, i == ui.tideSpan) { ui.tideSpan = i } } }

/** The page's name, its time and the number. */
@Composable
private fun Opening(tide: YourTide?, pictures: Boolean) {
    val ui = LocalUi.current
    val side = LocalEdges.current.side
    val c = Tide.colors
    if (pictures && tide != null) {
        Words("Your tide, ${spanDates(tide)}", Tide.type.label, Modifier.padding(horizontal = side).padding(top = 18.dp).semantics { heading() }, c.muted, lines = 2)
        Total(tide.seconds, Modifier.padding(horizontal = side).padding(top = 4.dp))
        return
    }
    Row(Modifier.padding(horizontal = side)) {
        Words("Your tide", Tide.type.hero, Modifier.alignByBaseline().semantics { heading() })
        if (tide != null && tide.any) Words(spanDates(tide), Tide.type.meta, Modifier.weight(1f).alignByBaseline().padding(start = 12.dp), c.muted, lines = 2, align = TextAlign.End)
    }
    if (tide == null || !tide.any) { Spacer(Modifier.height(if (tide == null) 420.dp else 90.dp)); return }
    Periods(ui, Modifier.padding(start = side, top = 4.dp))
    Total(tide.seconds, Modifier.padding(horizontal = side).padding(top = 10.dp))
}

@Composable
private fun Centred(content: @Composable ColumnScope.() -> Unit) =
    Box(Modifier.fillMaxWidth(), Alignment.TopCenter) { Column(Modifier.widthIn(max = Widest).fillMaxWidth(), content = content) }

// The page under it.

private fun LazyListScope.songs(tide: YourTide, all: Boolean, ui: TideUi, onAll: () -> Unit) {
    val queue = tide.songs.take(MANY).map { it.track }
    fun play(i: Int) = ui.play(queue, i, "Your top songs")
    item(key = "songs") {
        Centred {
            Row(Modifier.padding(top = 30.dp, bottom = 4.dp, end = LocalEdges.current.side), verticalAlignment = Alignment.CenterVertically) {
                SectionTitle("Top songs", Modifier.weight(1f))
                PlayCircle(false, side = 46.dp, label = "Play my top songs") { play(0) }
            }
        }
    }
    itemsIndexed(tide.songs.take(if (all) MANY else FEW).drop(1), key = { _, it -> "song ${it.track.videoId}" }) { i, song -> Centred { SongLine(i + 2, song, tide.compared) { play(i + 1) } } }
    if (tide.songs.size > FEW) item(key = "more") { Centred { TextAction(if (all) "Show fewer" else "Show more", Modifier.padding(start = LocalEdges.current.side - 12.dp), onClick = onAll) } }
}

/** A place, and under it how it changed since the time before. */
@Composable
private fun Place(place: Int, was: Int?, compared: Boolean) {
    val c = Tide.colors
    val up = if (was == null) 0 else was + 1 - place
    Column(Modifier.width(40.dp).semantics(mergeDescendants = true) { }, horizontalAlignment = Alignment.Start) {
        Words("$place", Tide.type.card, color = c.muted)
        if (compared && (was == null || up != 0)) Row(Modifier.clearAndSetSemantics { contentDescription = if (was == null) "new" else if (up > 0) "up $up" else "down ${-up}" }, verticalAlignment = Alignment.CenterVertically) {
            if (was == null) Words("New", Tide.type.tiny, color = c.accentInk)
            else {
                val ink = if (up > 0) c.accentInk else c.muted
                Canvas(Modifier.size(7.dp, 6.dp)) { drawPath(Path().apply { val tip = if (up > 0) 0f else size.height; moveTo(size.width / 2, tip); lineTo(size.width, size.height - tip); lineTo(0f, size.height - tip); close() }, ink) }
                Words("${if (up > 0) up else -up}", Tide.type.tiny, Modifier.padding(start = 3.dp), ink)
            }
        }
    }
}

@Composable
private fun SongLine(place: Int, song: RankedSong, compared: Boolean, onClick: () -> Unit) {
    val ui = LocalUi.current
    val c = Tide.colors
    val current by ui.currentId.collectAsState()
    Row(Modifier.fillMaxWidth().tap(onClick, { ui.sheet = Sheet.Song(song.track) }, "Play").heightIn(min = 62.dp).padding(horizontal = LocalEdges.current.side, vertical = 5.dp), verticalAlignment = Alignment.CenterVertically) {
        Place(place, song.was, compared)
        TrackArt(song.track, 48.dp)
        Column(Modifier.weight(1f).padding(horizontal = 13.dp)) {
            Words(song.track.title, Tide.type.row, color = if (song.track.videoId == current) c.accentInk else c.text)
            Words(song.track.artist, Tide.type.meta, Modifier.padding(top = 1.dp), c.muted)
        }
        Words(count(song.plays, "play"), Tide.type.meta, color = c.muted)
    }
}

private fun LazyListScope.artists(tide: YourTide, faces: Map<String, String>, ui: TideUi) {
    val rest = tide.artists.take(FEW_ARTISTS).drop(1)
    if (rest.isEmpty()) return
    item(key = "artists") { Centred { SectionTitle("Top artists", Modifier.padding(top = 30.dp, bottom = 4.dp)) } }
    itemsIndexed(rest, key = { i, _ -> "artist $i" }) { i, it -> Centred { ArtistLine(i + 2, it, faces[it.artist.id], tide.compared) { ui.openArtist(it.artist) } } }
}

@Composable
private fun ArtistLine(place: Int, artist: RankedArtist, face: String?, compared: Boolean, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().tap(onClick, null, "Open").heightIn(min = 68.dp).padding(horizontal = LocalEdges.current.side, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Place(place, artist.was, compared)
        Art(face ?: artist.track.artworkUrl, artist.artist.name, Cover.Artist, 54.dp, shape = CircleShape)
        Words(artist.artist.name, Tide.type.card, Modifier.weight(1f).padding(horizontal = 13.dp))
        Words(heardLength(artist.seconds), Tide.type.meta, color = Tide.colors.muted)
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
private fun Foot(counting: Boolean, older: Boolean) {
    val ui = LocalUi.current
    val side = LocalEdges.current.side
    Hairline(Modifier.padding(horizontal = side).padding(top = 34.dp, bottom = 14.dp))
    if (!counting) Row(Modifier.padding(start = side, end = side - 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Words("Counting is off. What you play now isn't added.", Tide.type.strong, Modifier.weight(1f), lines = 3)
        TextAction("Turn on") { ui.graph.settings.update { it.copy(keepListening = true) } }
    }
    Words("Counted on this phone and never sent anywhere. A song counts after 30 seconds, or half of a short one. Tide remembers a year.", Tide.type.meta, Modifier.padding(horizontal = side), Tide.colors.muted, lines = 6)
    if (older) Words("Older plays come from your YouTube Music history. It doesn't say when in the day you played a song or for how long, so each counts as one whole song.", Tide.type.meta, Modifier.padding(horizontal = side).padding(top = 8.dp), Tide.colors.muted, lines = 6)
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
            val account by ui.graph.session.account.collectAsState()
            if (counting) FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                MainButton("Find something to play") { ui.select(Tab.Home) }
                // Only offered here after a deletion; otherwise it has happened by itself.
                if (account != null) QuietButton("Use my YouTube Music history") { ui.fillTide(asked = true) }
            }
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
