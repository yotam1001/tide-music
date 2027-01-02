package tide.ui.screens

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import tide.data.MusicError
import tide.data.RankedArtist
import tide.data.Recap
import tide.data.cleanTitle
import tide.data.dateOf
import tide.data.Filling
import tide.data.key
import tide.data.lead
import tide.data.localDay
import tide.data.recapCards
import tide.data.recapFor
import tide.data.recapMonths
import tide.model.ArtistRef
import tide.model.Card
import tide.model.CardKind
import tide.ui.card.Poster
import tide.ui.card.PosterRow
import tide.data.Span
import tide.data.YourTide
import tide.data.listenerKey
import tide.model.Track
import androidx.compose.ui.graphics.graphicsLayer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import tide.ui.parts.*
import tide.ui.stats.*
import tide.ui.tale.Tale
import tide.ui.tale.scenes
import tide.ui.state.*
import tide.ui.theme.Icons
import tide.ui.theme.LocalPalette
import tide.ui.theme.Palette
import tide.ui.theme.Tide
import tide.ui.theme.dressed
import tide.ui.theme.plain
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

/** Photos of these artists, by artist id. Each is asked for once, when this page is open, and then remembered. */
@Composable
private fun rememberFaces(artists: List<RankedArtist>): Map<String, String> {
    val ui = LocalUi.current
    val store = ui.graph.listening ?: return emptyMap()
    val account by ui.graph.session.account.collectAsState()
    val ids = artists.take(5).map { it.artist.id }.filter { it.isNotEmpty() }
    return produceState(emptyMap<String, String>(), account, ids) {
        val who = listenerKey(account)
        value = store.faces(who)
        if (account != null) for (id in ids - value.keys - store.faceless(who, ui.clock.now())) {
            // A photo is a nicety: without one the cover stays.
            val url = try { ui.music.artist(id).card.artworkUrl } catch (error: CancellationException) { throw error } catch (_: MusicError.Unavailable) { null } catch (_: Throwable) { continue }
            store.keepFace(who, id, url, ui.clock.now())
            if (url != null) value = value + (id to url)
        }
    }.value
}

/** YouTube's own recaps, as far as they are there. [recap] is the one for the period that is open, and [waiting] while it is on its way. */
private class Recaps(val ready: Boolean, val season: Boolean, val year: Boolean, val recap: Recap?, val waiting: Boolean, val failed: Boolean, val again: () -> Unit)

/**
 * Looks for recaps among the playlists that Home and the library show already. The one for [period] is opened once,
 * when its period is, and then kept with the record.
 */
@Composable
private fun rememberRecaps(period: Period): Recaps {
    val ui = LocalUi.current
    val store = ui.graph.listening ?: return Recaps(true, false, false, null, false, false) { }
    val account by ui.graph.session.account.collectAsState()
    val settings by ui.graph.settings.settings.collectAsState()
    val changes by store.changes.collectAsState()
    val known by produceState<Pair<List<Recap>, Filling>?>(null, account, changes) { listenerKey(account).let { who -> value = store.recaps(who) to store.filling(who) } }
    val kept = known?.first.orEmpty()
    val allowed = account != null && settings.keepListening && known != null && known?.second != Filling.Deleted
    val seen by produceState(emptyList<tide.model.Card>(), account) { value = ui.who?.let { ui.graph.pages?.recaps(it) }.orEmpty() }
    val cards = if (allowed) recapCards(ui.home.shelves.items.flatMap { it.cards } + ui.library.playlists.items + seen) else emptyList()
    val today = localDay(ui.clock.now(), ui.clock.zone)
    val titles = cards.map { it.title } + kept.map { it.title }
    val card = recapFor(period.span, cards, today) { it.title }
    val recap = recapFor(period.span, kept, today) { it.title }
    var failed by remember(period, account) { mutableStateOf(false) }
    var tries by remember { mutableStateOf(0) }
    LaunchedEffect(period, account, card?.id, tries) {
        // One kept before lengths were is fetched once more, while the old one goes on being shown.
        if (card == null || kept.any { it.id == card.id && it.tracks.any { song -> song.durationSeconds != null } }) return@LaunchedEffect
        failed = false
        val tracks = try { ui.music.playlist(card.id).tracks.items } catch (error: CancellationException) { throw error } catch (_: Throwable) { emptyList() }
        if (tracks.size < 5) failed = true else if (kept.none { it.id == card.id } || tracks.any { it.durationSeconds != null }) store.keepRecap(listenerKey(account), Recap(card.id, card.title, tracks))
    }
    fun has(span: Span) = recapFor(span, titles, today) { it } != null
    return Recaps(known != null, has(Span.Month), has(Span.Year), recap, card != null && recap == null && !failed, failed && recap == null) { tries++ }
}

/** What was listened to lately. The page wears the colours of its pictures, and says only what the record knows. */
@Composable
fun YourTideScreen() {
    val ui = LocalUi.current
    val today = localDay(ui.clock.now(), ui.clock.zone)
    val week = rememberTide(Span.Week)
    val days = if (week == null || !week.any) 1 else (today - week.begun + 1).toInt()
    // Nothing is opened for a period that isn't offered.
    val recaps = rememberRecaps(ui.tidePeriod.takeIf { it != Period.Month || it in periods(days, season = false, year = false) } ?: Period.Week)
    val offered = periods(days, recaps.season, recaps.year)
    // While the recaps are still being read, whatever was open stays open.
    val period = ui.tidePeriod.takeIf { it in offered || !recaps.ready || week == null } ?: Period.Week
    val tide = rememberTide(period.span)
    val recap = recaps.recap?.takeIf { period == ui.tidePeriod && tide?.any == true && tide.span == period.span }
    // Tide's own count of a whole year is worth more than YouTube's list; until then the list is the better answer.
    val fromRecap = period == Period.Season || period == Period.Year && tide?.partial == true
    val book = recap?.takeIf { fromRecap }
    val waiting = fromRecap && tide?.any == true && book == null && recaps.waiting
    val artists = book?.artists ?: tide?.artists.orEmpty()
    val faces = rememberFaces(artists)
    val settings by ui.graph.settings.settings.collectAsState()
    val account by ui.graph.session.account.collectAsState()
    LaunchedEffect(account, settings.keepListening) { ui.fillTide() }
    val edges = LocalEdges.current
    val list = rememberLazyListState()
    var all by rememberSaveable(period) { mutableStateOf(false) }
    val front = when {
        book != null -> front(ui, book, faces)
        waiting || period == Period.Season -> null
        tide != null && tide.plays > 0 -> front(ui, tide, faces, today)
        else -> null
    }
    // Another time's numbers are still here for a moment after a new one was chosen, and must not be told under its name.
    val scenes = remember(front != null, tide, book, faces, period) { if (front == null) emptyList() else if (book != null) scenes(book, faces, front.poster) else if (tide?.span == period.span) scenes(tide, faces, today, front.poster) else emptyList() }
    val music = book?.tracks ?: tide?.let { if (it.counted) it.songs.take(MANY).map { song -> song.track } else it.lately.take(MANY) }.orEmpty()
    // Around New Year everyone looks back at the year.
    val newYear = dateOf(today).month.let { it == 12 || it == 1 }
    LaunchedEffect(ui.taleDue, recaps.ready, recaps.failed, scenes, period, offered) {
        if (!ui.taleDue || !recaps.ready || tide == null) return@LaunchedEffect
        if (newYear && !ui.tidePicked && Period.Year in offered && period != Period.Year) { ui.tidePeriod = Period.Year; return@LaunchedEffect }
        if (scenes.isNotEmpty()) { ui.tale = Tale(period, offered, scenes, music = music); ui.taleDue = false } else if (recaps.failed) ui.taleDue = false
    }
    LaunchedEffect(recaps.failed) { if (recaps.failed && ui.tale != null) ui.say("That recap didn't open") }
    // A photo that arrives late, or another time the listener chose, goes on in the story that is open.
    LaunchedEffect(scenes, period) { if (ui.tale != null && scenes.isNotEmpty()) ui.tale = Tale(period, offered, scenes, music = music) }
    // A black or grey cover has no colour to give; then the other picture's is the page's.
    val own = rememberArtColor(front?.first?.url)
    val others = rememberArtColor(front?.second?.url)
    val lent = (own == null || own.plain) && others?.plain == false
    val art = if (lent) others else own
    val page = Tide.colors
    val past = list.scrolledPast(if (front != null) 620 else 300)
    CompositionLocalProvider(LocalPalette provides remember(page, art) { page.dressed(art) }) {
        val c = Tide.colors
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val low = maxHeight < 700.dp
            // The page waits behind the story that is about to begin, unless that takes too long.
            var late by remember { mutableStateOf(false) }
            LaunchedEffect(ui.taleDue) { if (ui.taleDue) { delay(1500); late = true } }
            LazyColumn(Modifier.fillMaxSize().graphicsLayer { alpha = if (ui.tale != null || ui.taleDue && !late) 0f else 1f }, list, contentPadding = PaddingValues(bottom = edges.bottom + 28.dp)) {
                item(key = "top") {
                    Column(Modifier.fillMaxWidth().softTop(if (lent) front?.second?.url else front?.first?.url, c.window, if (front != null) 760.dp else 620.dp)) {
                        if (front != null) {
                            Diptych(front.first, front.second, art, edges.top + if (low) 262.dp else 352.dp)
                            Centred { Opening(front, if (scenes.isEmpty()) null else ({ ui.tale = Tale(period, offered, scenes, music = music) })) { ui.poster = front.poster } }
                        } else Centred { Plain(tide, today, offered, period, quiet = !waiting && period != Period.Season) }
                    }
                }
                when {
                    tide == null -> {}
                    !tide.any -> item(key = "empty") { if (ui.filling) Centred { RowBones(5) } else Empty(settings.keepListening) }
                    front == null && period == Period.Season && recaps.failed -> item(key = "failed") {
                        Centred {
                            Words("Your recap didn't open.", Tide.type.body, Modifier.padding(horizontal = edges.side).padding(top = 20.dp), c.muted)
                            TextAction("Try again", Modifier.padding(start = edges.side - 12.dp)) { recaps.again() }
                        }
                    }
                    waiting || front == null && period == Period.Season -> item(key = "waiting") { Centred { RowBones(5) } }
                    else -> {
                        if (book == null && tide.hasShape) item(key = "chart") { Centred { TideChart(tide, today, Modifier.padding(top = 26.dp)) } }
                        else if (book == null) chartBegins(tide, today)?.let { item(key = "chart") { Centred { Words(it, Tide.type.body, Modifier.padding(horizontal = edges.side).padding(top = 22.dp), c.muted, lines = 3) } } }
                        when {
                            book != null -> recapList(book, "Top songs", MANY, all, 1, ui) { all = !all }
                            tide.songs.size > 3 -> songs(tide, all, ui) { all = !all }
                            tide.lately.isNotEmpty() -> lately(tide.lately, all, ui) { all = !all }
                            else -> item(key = "quiet") { Centred { Words("Nothing played in this time. Try a longer one.", Tide.type.body, Modifier.padding(horizontal = edges.side, vertical = 20.dp), c.muted, lines = 3) } }
                        }
                        artists(if (book != null) "By songs in your recap" else if (tide.counted) null else "By songs played", artists, tide, faces, front?.artists ?: 0, ui)
                        if (recap != null && period == Period.Month) recapList(recap, "Last season", 5, false, 0, ui) {}
                        if (book == null && tide.peak != null) item(key = "hours") { HighTide(tide) }
                        item(key = "foot") { Centred { Foot(settings.keepListening, book == null && tide.older, book == null && tide.gaps, recap) } }
                    }
                }
            }
            OverPhoto(front != null && !past) {
                PageBar("Your tide", past) {
                    if (front != null && !past && offered.size > 1) CompositionLocalProvider(LocalPalette provides Tide.colors.copy(accent = Color.White, onAccent = Color(0xFF151214), accentInk = Color.White)) {
                        Periods(offered, period, Modifier.drawBehind { drawRoundRect(Color.Black.copy(alpha = .46f), Offset(-4.dp.toPx(), 2.dp.toPx()), Size(size.width, size.height - 4.dp.toPx()), CornerRadius(size.height / 2)) })
                    }
                }
            }
        }
    }
}

/** What the first screen says. [artists] is how many of them it shows already, so that the list goes on after them. */
internal class Front(
    val first: Leader, val second: Leader, val artists: Int, val dates: String, val number: String, val spoken: String,
    val note: String?, val counts: Boolean, val story: Telling.() -> Unit, val poster: Poster,
)

internal fun front(ui: TideUi, tide: YourTide, faces: Map<String, String>, today: Long): Front {
    fun face(artist: RankedArtist) = faces[artist.artist.id] ?: artist.track.artworkUrl
    fun songsBy(artist: RankedArtist) = Leader("${artist.songs}", "songs by", artist.artist.name, "", face(artist), Cover.Artist) { ui.openArtist(artist.artist) }
    val lead = tide.artists.first()
    val different = tide.lately.size
    // Another artist's, or both pictures would say the same.
    val album = tide.albums.firstOrNull { it.track.lead().key != lead.artist.key }
    val runner = tide.artists.getOrNull(1)?.takeIf { it.songs > 1 }
    val one = when {
        tide.counted -> tide.songs.first().let { song -> Leader("1", "Top song", song.track.cleanTitle, plays(song.plays), song.track.artworkUrl, Cover.Song, "Play", { ui.sheet = Sheet.Song(song.track) }) { ui.play(tide.songs.take(MANY).map { it.track }, 0, "Your top songs") } }
        album != null && album.songs >= (runner?.songs ?: 0) -> Leader("${album.songs}", "songs from", album.title, "", album.track.artworkUrl, Cover.Album) { ui.open(Route.Album(Card(CardKind.Album, album.id, album.title, album.track.artist, album.track.artworkUrl))) }
        runner != null -> songsBy(runner)
        else -> tide.lately.first().let { song -> Leader(null, "Last played", song.cleanTitle, song.artist, song.artworkUrl, Cover.Song, "Play", { ui.sheet = Sheet.Song(song) }) { ui.play(tide.lately.take(MANY), 0, "Lately") } }
    }
    val other = when {
        tide.counted -> Leader("1", "Top artist", lead.artist.name, roughLength(tide, lead.seconds), face(lead), Cover.Artist) { ui.openArtist(lead.artist) }
        lead.songs > 1 -> songsBy(lead)
        else -> Leader(null, "Artist", lead.artist.name, "", face(lead), Cover.Artist) { ui.openArtist(lead.artist) }
    }
    // Two artists stand in their order; anything else stands before the artist.
    val (first, second) = if (one.cover == Cover.Artist) other to one else one to other
    val days = (today - tide.from + 1).toInt()
    // Hours are only a headline when they were counted; a list of songs is a number of songs.
    val timed = !tide.older
    val number = if (timed) heardLength(tide.seconds) else "${grouped(different)} ${if (different == 1) "song" else "songs"}"
    val story: Telling.() -> Unit = {
        if (timed) { strong(count(different, "song")); say(" by "); strong(count(tide.artists.size, "artist")) } else { say("By "); strong(count(tide.artists.size, "artist")); say(", about "); strong(heardLength(tide.seconds)); say(" of music") }
        val fresh = tide.fresh.orEmpty()
        if (fresh.isNotEmpty() && fresh.size < tide.artists.size) {
            say(", "); fresh.take(3).forEach { face(face(it), it.artist.name) }; strong("${fresh.size} of them new")
        }
        say(". ")
        val best = tide.best
        when {
            best != null && tide.bars.count { it.seconds > 0 } > 1 -> { say(if (tide.span == Span.Year) "Your fullest month was " else "Your longest day was "); strong(bestTime(tide)!!.substringAfter(" ").substringBefore(" evening").substringBefore(" morning").substringBefore(" afternoon").substringBefore(" night")); say(", with ${roughLength(tide, best.bar.seconds)}.") }
            timed && days > 1 && !tide.gaps -> { say("About "); strong(heardLength(tide.seconds / days)); say(" a day.") }
            !timed && tide.lately.size > 2 -> { say("Last came "); song(tide.lately[0]); say(" and "); song(tide.lately[1]); say(".") }
        }
        // The song that came up the most since the time before, or else the ones right behind the first.
        val climber = if (tide.compared) tide.songs.take(10).withIndex().filter { (i, it) -> i > 0 && it.was != null && it.was - i > 1 }.maxByOrNull { (i, it) -> it.was!! - i } else null
        if (climber != null) { say(" "); song(climber.value.track); say(" came up "); strong("${climber.value.was!! - climber.index} places"); say(".") }
        else if (tide.songs.size > 2) { say(" "); song(tide.songs[1].track); say(" and "); song(tide.songs[2].track); say(" came next.") }
    }
    val shown = if (tide.counted || first.cover != Cover.Artist) 1 else 2
    val water = if (tide.partial || tide.older || tide.gaps || !tide.hasShape) null else swellOf(tide.bars)
    val name = when (tide.span) { Span.Week -> "My week in music"; Span.Month -> "My month in music"; Span.Year -> "My year in music" }
    // Five of the same kind: songs where they were counted, and otherwise the artists with the most different songs.
    val five = if (tide.songs.size > 2) tide.songs.take(5).mapIndexed { i, it -> PosterRow("${i + 1}", it.track.cleanTitle, it.track.artist, it.track.artworkUrl, false) }
    else tide.artists.drop(shown).filter { it.songs > 1 }.take(5).map { PosterRow("", it.artist.name, count(it.songs, "song"), face(it), true) }
    val poster = Poster(if (tide.partial) "My music lately" else name, number, first, second, five, water)
    return Front(first, second, shown, spanDates(tide, today), number, if (timed) "${spokenLength(tide.seconds)} of listening" else count(different, "song"), knownSince(tide, today), true, story, poster)
}

/** A year or a season as YouTube's own recap has it: real places, but no numbers of plays and no hours. */
internal fun front(ui: TideUi, recap: Recap, faces: Map<String, String>): Front {
    val song = recap.tracks.first()
    val artists = recap.artists
    val lead = artists.first()
    val months = recapMonths(recap.title)!!
    val year = months.count() == 12
    val name = if (year) "${months.first / 12}" else seasonName(months, short = true)
    val first = Leader("1", "Top song", song.cleanTitle, song.artist, song.artworkUrl, Cover.Song, "Play", { ui.sheet = Sheet.Song(song) }) { ui.play(recap.tracks, 0, recap.title) }
    val second = Leader("1", "Top artist", lead.artist.name, "${lead.songs} of your ${recap.tracks.size} songs", faces[lead.artist.id] ?: lead.track.artworkUrl, Cover.Artist) { ui.openArtist(lead.artist) }
    return Front(
        first, second, 1, recap.title, name, if (year) "The year $name" else seasonName(months, short = false), null, false,
        { say("After it came "); song(recap.tracks[1]); say(" and "); song(recap.tracks[2]); say(". "); strong(count(artists.size, "artist")); say(" are in your "); strong("${recap.tracks.size} songs"); say(if (year) " of the year." else " of the season.") },
        Poster(if (year) "My year in music" else "", name, first, second, recap.tracks.take(5).mapIndexed { i, it -> PosterRow("${i + 1}", it.cleanTitle, it.artist, it.artworkUrl, false) }, null),
    )
}

internal fun plays(n: Int) = if (n == 1) "1 play" else "${grouped(n)} plays"
private fun TideUi.openArtist(artist: ArtistRef) = openArtist(Track("", "", artist.name, listOf(artist)))

@Composable
private fun Periods(offered: List<Period>, chosen: Period, modifier: Modifier = Modifier) {
    val ui = LocalUi.current
    if (offered.size > 1) Row(modifier.padding(end = 8.dp), Arrangement.spacedBy(6.dp)) { offered.forEach { Chip(it.label, it == chosen) { ui.pickTide(it) } } }
}

/** The page's name with the button that shares it, and the days it is about. */
@Composable
private fun Name(dates: String, modifier: Modifier = Modifier, onShare: (() -> Unit)? = null) = Row(modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
    val c = Tide.colors
    Words("Your tide", Tide.type.section, Modifier.semantics { heading() })
    if (onShare != null) Box(Modifier.padding(start = 4.dp).size(48.dp).clip(CircleShape).clickable(onClickLabel = "Make a picture", role = Role.Button, onClick = onShare).semantics { contentDescription = "Share my tide" }, Alignment.Center) {
        Box(Modifier.size(38.dp).clip(CircleShape).background(c.text.copy(alpha = if (c.light) .06f else .10f)).border(1.dp, c.text.copy(alpha = .12f), CircleShape), Alignment.Center) { Icon(Icons.Share, null, Modifier.size(19.dp), c.text) }
    }
    Words(dates, Tide.type.meta, Modifier.weight(1f).padding(start = 12.dp), c.muted, lines = 2, align = TextAlign.End)
}

/** Under the two pictures: the page's name, its number, and what there is to tell about it. */
@Composable
private fun Opening(front: Front, onTell: (() -> Unit)?, onShare: () -> Unit) {
    val side = LocalEdges.current.side
    val rise by rememberRise()
    Name(front.dates, Modifier.padding(horizontal = side).padding(top = 6.dp), onShare)
    Total(front.number, front.spoken, Modifier.padding(horizontal = side)) { if (front.counts) rise else 1f }
    if (onTell != null) MainButton("Play the story", Modifier.padding(horizontal = side).padding(top = 8.dp, bottom = 6.dp), Icons.Play, onClick = onTell)
    Story(Modifier.padding(horizontal = side).padding(top = 8.dp), front.story)
    if (front.note != null) Words(front.note, Tide.type.meta, Modifier.padding(horizontal = side).padding(top = 8.dp), Tide.colors.muted, lines = 3)
}

/** The same without pictures: before anything is known, after a quiet time, or while a recap is on its way. */
@Composable
private fun Plain(tide: YourTide?, today: Long, offered: List<Period>, period: Period, quiet: Boolean) {
    val side = LocalEdges.current.side
    Spacer(Modifier.height(LocalEdges.current.top + 54.dp))
    Name(if (tide != null && tide.any && quiet) spanDates(tide, today) else "", Modifier.padding(horizontal = side))
    if (tide == null || !tide.any) { Spacer(Modifier.height(if (tide == null) 420.dp else 90.dp)); return }
    Periods(offered, period, Modifier.padding(start = side, top = 8.dp))
    if (quiet) Total(heardLength(0), "Nothing heard", Modifier.padding(horizontal = side).padding(top = 14.dp))
}

@Composable
internal fun Centred(content: @Composable ColumnScope.() -> Unit) =
    Box(Modifier.fillMaxWidth(), Alignment.TopCenter) { Column(Modifier.widthIn(max = Widest).fillMaxWidth(), content = content) }

// The page under it.

/** A list of songs that plays from wherever it is tapped. */
private fun LazyListScope.songList(title: String, detail: String?, play: String, shown: List<Track>, context: String, drop: Int, few: Int, all: Boolean, ui: TideUi, onAll: () -> Unit, line: @Composable (i: Int, track: Track, onClick: () -> Unit) -> Unit) {
    item(key = title) {
        Centred {
            Row(Modifier.padding(top = 30.dp, bottom = 4.dp, end = LocalEdges.current.side), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    SectionTitle(title)
                    if (detail != null) Words(detail, Tide.type.meta, Modifier.padding(horizontal = LocalEdges.current.side), Tide.colors.muted, lines = 2)
                }
                PlayCircle(false, side = 46.dp, label = play) { ui.play(shown, 0, context) }
            }
        }
    }
    val rows = shown.take(if (all) MANY else few)
    itemsIndexed(rows.drop(drop), key = { _, it -> "$title ${it.videoId}" }) { i, track -> Centred { line(i + drop, track) { ui.play(shown, i + drop, context) } } }
    if (shown.size > few && few >= FEW) item(key = "$title more") { Centred { TextAction(if (all) "Show fewer" else "Show more", Modifier.padding(start = LocalEdges.current.side - 12.dp), onClick = onAll) } }
}

private fun LazyListScope.songs(tide: YourTide, all: Boolean, ui: TideUi, onAll: () -> Unit) =
    songList("Top songs", null, "Play my top songs", tide.songs.take(MANY).map { it.track }, "Your top songs", 1, FEW, all, ui, onAll) { i, track, onClick ->
        val song = tide.songs[i]
        SongLine(track, plays(song.plays), onClick) { Place(i + 1, song.was, tide.compared) }
    }

/** Songs without places, because nobody counted them. */
private fun LazyListScope.lately(songs: List<Track>, all: Boolean, ui: TideUi, onAll: () -> Unit) =
    songList("Lately", null, "Play these songs", songs.take(MANY), "Lately", 0, FEW, all, ui, onAll) { _, track, onClick -> SongLine(track, null, onClick) }

/** A recap's order is the one YouTube counted. */
private fun LazyListScope.recapList(recap: Recap, title: String, few: Int, all: Boolean, drop: Int, ui: TideUi, onAll: () -> Unit) =
    songList(title, if (drop == 0) "Your ${recap.title}, from YouTube Music" else null, if (drop == 0) "Play your last season" else "Play my top songs", recap.tracks, recap.title, drop, minOf(few, FEW), all, ui, onAll) { i, track, onClick -> SongLine(track, null, onClick) { Place(i + 1, null, false) } }

/** A place, and under it how it changed since the time before. */
@Composable
private fun Place(place: Int, was: Int?, compared: Boolean) {
    val c = Tide.colors
    val up = if (was == null) 0 else was + 1 - place
    Column(Modifier.width(40.dp).semantics(mergeDescendants = true) { }, horizontalAlignment = Alignment.Start) {
        Words("$place", Tide.type.card, Modifier.semantics { contentDescription = "Number $place" }, c.muted)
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
internal fun SongLine(track: Track, detail: String?, onClick: () -> Unit, place: (@Composable () -> Unit)? = null) {
    val ui = LocalUi.current
    val c = Tide.colors
    val current by ui.currentId.collectAsState()
    Row(Modifier.fillMaxWidth().tap(onClick, { ui.sheet = Sheet.Song(track) }, "Play").heightIn(min = 62.dp).padding(horizontal = LocalEdges.current.side, vertical = 5.dp), verticalAlignment = Alignment.CenterVertically) {
        place?.invoke()
        TrackArt(track, 48.dp)
        Column(Modifier.weight(1f).padding(horizontal = 13.dp)) {
            Words(track.cleanTitle, Tide.type.row, color = if (track.videoId == current) c.accentInk else c.text)
            Words(track.artist, Tide.type.meta, Modifier.padding(top = 1.dp), c.muted)
        }
        if (detail != null) Words(detail, Tide.type.meta, color = c.muted)
    }
}

/** The artists after those at the top of the page. [by] says what they are ordered by when it isn't time. */
private fun LazyListScope.artists(by: String?, artists: List<RankedArtist>, tide: YourTide, faces: Map<String, String>, above: Int, ui: TideUi) {
    val rest = artists.take(FEW_ARTISTS).drop(above).filter { by == null || it.songs > 1 }
    if (rest.isEmpty()) return
    item(key = "artists") { Centred { SectionTitle(if (by == null) "Top artists" else "Artists", Modifier.padding(top = 30.dp, bottom = if (by == null) 4.dp else 0.dp)); if (by != null) Words(by, Tide.type.meta, Modifier.padding(horizontal = LocalEdges.current.side).padding(bottom = 4.dp), Tide.colors.muted) } }
    itemsIndexed(rest, key = { i, _ -> "artist $i" }) { i, it ->
        Centred { ArtistLine(it, faces[it.artist.id], if (by == null) roughLength(tide, it.seconds) else count(it.songs, "song"), { ui.openArtist(it.artist) }, if (by == null) ({ Place(i + 1 + above, it.was, tide.compared) }) else null) }
    }
}

@Composable
private fun ArtistLine(artist: RankedArtist, face: String?, detail: String, onClick: () -> Unit, place: (@Composable () -> Unit)?) {
    Row(Modifier.fillMaxWidth().tap(onClick, null, "Open").heightIn(min = 68.dp).padding(horizontal = LocalEdges.current.side, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        place?.invoke()
        Art(face ?: artist.track.artworkUrl, artist.artist.name, Cover.Artist, 54.dp, shape = CircleShape)
        Words(artist.artist.name, Tide.type.card, Modifier.weight(1f).padding(horizontal = 13.dp))
        Words(detail, Tide.type.meta, color = Tide.colors.muted)
    }
}

/** The closing picture: the day as water, from edge to edge. It stands highest at the hour with the most listening. */
@Composable
private fun HighTide(tide: YourTide) {
    val c = Tide.colors
    val peak = tide.peak ?: return
    val side = LocalEdges.current.side
    val deep = c.glow(c.accent)
    Column(Modifier.fillMaxWidth().padding(top = 40.dp).drawBehind { drawRect(Brush.verticalGradient(0f to c.window, .30f to deep, .78f to deep, 1f to c.window)) }.padding(vertical = 44.dp)) {
        Centred {
            Words("High tide", Tide.type.label, Modifier.padding(horizontal = side).semantics { heading() }, c.text.copy(alpha = .76f))
            Words(hourName(peak), Tide.type.hero.copy(fontSize = Tide.type.hero.fontSize * 1.5f, lineHeight = Tide.type.hero.lineHeight * 1.42f), Modifier.padding(horizontal = side).padding(top = 2.dp), lines = 3)
            Words(if (tide.older) "is when you listen most, by what Tide has heard itself." else "is when you listen most.", Tide.type.body, Modifier.padding(horizontal = side).padding(top = 2.dp), c.text.copy(alpha = .76f), lines = 3)
        }
        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
            val rise by rememberRise()
            Canvas(Modifier.fillMaxWidth().padding(top = 12.dp).height(250.dp).semantics { contentDescription = spokenDay(tide) }) { day(tide.hours, peak, c, deep, side, rise) }
            // Each where its hour is, whatever the width of its neighbours.
            Box(Modifier.fillMaxWidth().padding(horizontal = side).padding(top = 8.dp).clearAndSetSemantics { }) {
                listOf("Midnight", "6", "Noon", "6", "Midnight").forEachIndexed { i, hour -> Words(hour, Tide.type.tiny, Modifier.align(BiasAlignment(i / 2f - 1f, 0f)), c.text.copy(alpha = .76f)) }
            }
        }
    }
}

internal fun DrawScope.day(hours: List<Int>, peak: Int, c: Palette, ground: Color, side: Dp, rise: Float) {
    val edge = side.toPx()
    val spread = 62.dp.toPx()
    val top = 16.dp.toPx()
    val room = size.height - spread - top - 2.dp.toPx()
    // From two hours before midnight to two after the next, so the lines run on to the edges of the page.
    val levels = FloatArray((24 + 4) * STEPS + 1) { level(hours, it / STEPS.toFloat() - 2) }
    val highest = levels.max().coerceAtLeast(1f) / rise.coerceAtLeast(.001f)
    fun x(i: Int) = edge + (size.width - 2 * edge) * (i / STEPS.toFloat() - 2) / 24f
    fun y(i: Int, t: Float) = top + room - room * levels[i] / highest * (1 - t) + spread * t
    fun swell(t: Float) = Path().apply { moveTo(x(0), y(0, t)); for (i in 1..levels.lastIndex) lineTo(x(i), y(i, t)) }
    val under = swell(0f).apply { lineTo(x(levels.lastIndex), size.height); lineTo(x(0), size.height); close() }
    drawPath(under, Brush.verticalGradient(listOf(c.accentInk.copy(alpha = .42f), c.accentInk.copy(alpha = .04f)), startY = top))
    for (i in 14 downTo 0) { val t = i / 14f; drawPath(swell(t), c.accentInk.copy(alpha = 1f - t * .84f), style = Stroke((if (i == 0) 3.5f else 1.2f).dp.toPx(), join = StrokeJoin.Round)) }
    // The crest of the drawn water, which can lie a few minutes from the full hour.
    val at = ((peak + 1) * STEPS..(peak + 3) * STEPS).maxBy { levels[it] }
    drawCircle(ground, 10.dp.toPx(), Offset(x(at), y(at, 0f)))
    drawCircle(c.text, 6.5.dp.toPx(), Offset(x(at), y(at, 0f)))
}

private const val STEPS = 6

/** How high the water stands at [hour], which may lie between two: each hour's listening is a soft mound around it. */
private fun level(hours: List<Int>, hour: Float): Float {
    val near = hour.roundToInt()
    return (near - 3..near + 3).sumOf { h -> val d = h - hour; (hours[h.mod(24)] * exp(-d * d / 1.9f)).toDouble() }.toFloat()
}

@Composable
private fun Foot(counting: Boolean, older: Boolean, gaps: Boolean, recap: Recap?) {
    val ui = LocalUi.current
    val side = LocalEdges.current.side
    Hairline(Modifier.padding(horizontal = side).padding(top = 34.dp, bottom = 14.dp))
    if (!counting) Row(Modifier.padding(start = side, end = side - 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Words("Counting is off. What you play now isn't added.", Tide.type.strong, Modifier.weight(1f), lines = 3)
        TextAction("Turn on") { ui.graph.settings.update { it.copy(keepListening = true) } }
    }
    Words("Counted on this phone and never sent anywhere. A song counts after 30 seconds, or half of a short one. Tide remembers a year.", Tide.type.meta, Modifier.padding(horizontal = side), Tide.colors.muted, lines = 6)
    if (gaps) Words("Counting was off for some of this time, and what you played then is missing here.", Tide.type.meta, Modifier.padding(horizontal = side).padding(top = 8.dp), Tide.colors.muted, lines = 4)
    if (older) Words("Older plays come from your YouTube Music history. It lists a song once, however often you played it, and not when in the day or for how long, so the hours are about right at best.", Tide.type.meta, Modifier.padding(horizontal = side).padding(top = 8.dp), Tide.colors.muted, lines = 6)
    if (recap != null) Words("The order of the songs in ${recap.title} is YouTube Music's own.", Tide.type.meta, Modifier.padding(horizontal = side).padding(top = 8.dp), Tide.colors.muted, lines = 4)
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
        Box(Modifier.padding(horizontal = LocalEdges.current.side, vertical = 6.dp).fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(Brush.linearGradient(listOf(Color(0xFF8C2C4B), Color(0xFF35152A)))).tap({ ui.tellTide() }, null, "Open")) {
            Box(Modifier.matchParentSize().drawBehind { tideLines(ink, lines = 10, turn = .9f, strength = .26f) })
            Row(Modifier.padding(start = 16.dp, end = 14.dp, top = 18.dp, bottom = 18.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Words("Your tide", Tide.type.section, color = ink)
                    Words(if (week == null || week.plays == 0) "What you play, week by week" else if (week.older) "${count(week.lately.size, "song")} lately" else "${heardLength(week.seconds)} in the last 7 days", Tide.type.meta, Modifier.padding(top = 1.dp), ink.copy(alpha = .86f), lines = 2)
                }
                Icon(Icons.Chevron, null, Modifier.size(20.dp), ink)
            }
        }
    }
}
