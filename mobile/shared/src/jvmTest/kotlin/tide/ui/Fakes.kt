package tide.ui

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respondError
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.emptyFlow
import tide.jam.JamController
import tide.jam.JamEngine
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import okio.Path.Companion.toPath
import tide.AppGraph
import tide.PlatformActions
import tide.Settings
import tide.SettingsStore
import tide.data.MusicError
import tide.data.MusicService
import tide.data.SessionStore
import tide.model.*
import tide.player.*
import tide.ui.state.LIKED_ID
import tide.ui.state.TideClock

const val NOW = 1_800_000_000_000L
/** Friday 15 January 2027, 20:00, twelve hours ahead of UTC. */
val FixedClock = TideClock({ NOW }, { 20 }, { 12 * 3_600_000L })

/** An invented catalogue. Names belong to nobody. */
object Songs {
    private val artists = listOf("Mira Vale", "Kilo & June", "North Arcade", "Hollow Coast", "Ada Lisle", "Vera Moss", "Echo Frame", "True North").mapIndexed { i, n -> ArtistRef("UC$i", n) }
    private val titles = listOf("Slow Harbour", "Night Bus", "Signals", "Overpass", "Understory", "Tide Lines", "A Quiet Sun", "Still Here", "Low Season", "Paper Lanterns", "Salt and Static", "The Long Way Round Before the Morning", "Glasshouse", "Kitchen Radio", "Second Floor", "Northbound", "Amber Room", "Small Hours")
    val albums = listOf("Low Season", "Midnight Geometry", "Red Terrain", "Lower Light", "Soft Machines", "Field Notes")
    val hebrew = listOf("לילה לבן" to "תחנת לילה", "מכתב מהים" to "הגל החמישי", "רחוב שקט, חלון פתוח" to "תחנת לילה", "Night Bus (גרסת רדיו)" to "הגל החמישי", "עוד סיבוב אחד לפני הבוקר" to "בית ישן")
    fun track(i: Int, recommended: Boolean = false): Track {
        val artist = artists[i % artists.size]
        val both = i % 7 == 3
        val people = if (both) listOf(artist, artists[(i + 2) % artists.size]) else listOf(artist)
        return Track("v$i", titles[i % titles.size], people.joinToString(", ") { it.name }, people, albums[i % albums.size], "MPRE${i % albums.size}", 168 + i * 37 % 140, "art://$i", explicit = i % 5 == 2, setVideoId = "s$i", recommended = recommended)
    }
    fun hebrew(i: Int) = hebrew[i % hebrew.size].let { (t, a) -> Track("h$i", t, a, listOf(ArtistRef("UCh$i", a)), "ערב בעיר", "MPRE9", 214 + i * 11, "art://${i + 3}", setVideoId = "hs$i") }
    fun card(kind: CardKind, i: Int): Card = when (kind) {
        CardKind.Song -> track(i).let { Card(kind, it.videoId, it.title, it.artist, it.artworkUrl, it.artists, it.durationSeconds, it.explicit) }
        CardKind.Album -> Card(kind, "MPRE$i", albums[i % albums.size], "Album · ${artists[i % artists.size].name}", "art://${i + 4}", listOf(artists[i % artists.size]))
        CardKind.Artist -> artists[i % artists.size].let { Card(kind, it.id, it.name, "${i + 2}.1M monthly listeners", "art://${i * 3 + 1}") }
        CardKind.Playlist -> playlists[i % playlists.size]
    }
    val playlists = listOf("Rainy desk" to 48, "Sunday kitchen" to 112, "Coast road" to 64, "Gym, loud" to 87, "נסיעות ארוכות" to 31, "Sleep" to 20, "Old favourites" to 240, "Japan 27" to 19).mapIndexed { i, (name, n) -> Card(CardKind.Playlist, "PL$i", name, "$n songs", if (i == 2 || i == 5) null else "art://${i * 5 + 2}") }
    val supermix = Card(CardKind.Playlist, "RDTMAKfake", "My Supermix", "Made for you", "art://9")
    val lyrics = Lyrics(
        listOf("Left the window open to the sound", "Every boat was turning slowly round", "I could hear you humming through the wall", "Slow harbour, hold me while the evening falls", "", "All the lights are leaning on the sea", "Nothing here is asking much of me").mapIndexed { i, text ->
            val start = 60_000L + i * 6000
            var at = start
            LyricLine(text, start, start + 6000, text.split(" ").filter { it.isNotEmpty() }.map { w -> LyricWord(w, at, at + 620).also { at += 640 } })
        }, true, "YouTube Music",
    )
    val hebrewLyrics = Lyrics(listOf("השארתי חלון פתוח אל הים", "כל הסירות הסתובבו לאט", "שמעתי אותך מזמזמת מעבר לקיר", "נמל שקט, תחזיק אותי עד הבוקר", "כל האורות נשענים על המים").mapIndexed { i, text ->
        val start = 66_000L + i * 6000; var at = start
        LyricLine(text, start, start + 6000, text.split(" ").map { w -> LyricWord(w, at, at + 800).also { at += 820 } })
    }, true, "LRCLIB")
}

/** What the invented listener plays: long and short titles, a Hebrew artist, and covers that are light, dark, grey and loud. */
object Tunes {
    val people = (listOf("Mira Vale", "Kilo & June", "North Arcade", "Hollow Coast", "Ada Lisle", "Vera Moss", "Echo Frame", "True North").mapIndexed { i, n -> ArtistRef("UC$i", n) } + ArtistRef("UC8", "תחנת לילה"))
    private val all = listOf(
        Triple("Understory", 4, 4), Triple("Paper Lanterns", 1, 204), Triple("לילה לבן", 8, 202), Triple("Night Bus", 1, 201), Triple("The Long Way Round Before the Morning", 3, 11), Triple("A Quiet Sun", 6, 6),
        Triple("Glasshouse", 4, 203), Triple("Salt and Static", 2, 202), Triple("Kitchen Radio", 0, 8), Triple("Small Hours", 5, 5), Triple("Amber Room", 0, 0), Triple("Second Floor (Live at the Harbour Hall)", 7, 200),
        Triple("Overpass", 3, 3), Triple("מכתב מהים", 8, 7), Triple("Northbound", 7, 15), Triple("Low Season", 0, 12), Triple("Signals", 2, 2), Triple("Tide Lines", 5, 13),
    )
    val size = all.size
    fun track(i: Int) = all[i].let { (title, who, art) -> Track("t$i", title, people[who].name, listOf(people[who]), artworkUrl = "art://$art") }
}

/** Two hundred different songs, as many as YouTube Music's history holds, by sixty-odd artists, some with many songs. */
object Many {
    private val one = listOf("Slow", "Paper", "Second", "Northern", "Small", "Glass", "Amber", "Quiet", "Hollow", "Early", "Salt", "Distant", "Open", "Winter")
    private val two = listOf("Harbour", "Lanterns", "Floor", "Signal", "Hours", "House", "Room", "Sun", "Coast", "Train", "Static", "Thunder", "Window", "Garden", "Letters")
    private val more = listOf("Ida Fenn", "The Low Tides", "Marlow", "Juno Park", "Osk", "Pale Harbour", "Lena Roe", "Sunday Engine", "Teo Lark", "Winter Radio", "אור ים", "Cass & Co", "Hana Birk", "Old Ferry", "Nils Amber", "Mother Night Choir", "Velvet Atlas")
    private val arts = listOf(204, 4, 201, 0, 202, 6, 203, 11, 200, 1, 3, 7, 15, 2, 8, 13)
    fun track(i: Int): Track {
        // The first few come back again and again.
        val who = if (i % 9 == 0) 4 else if (i % 7 == 1) 1 else if (i % 11 == 2) 8 else if (i % 13 == 3) 0 else 9 + i * 5 % 52
        val name = if (who < 9) Tunes.people[who] else ArtistRef("UC${20 + who}", more[(who - 9) % more.size] + if (who - 9 >= more.size) " ${(who - 9) / more.size + 1}" else "")
        return Track("m$i", (if (i % 6 == 0) "${name.name} - " else "") + "${one[i % one.size]} ${two[i * 4 % two.size]}" + when { i % 17 == 5 -> " (Recorded at the Old Lighthouse, Side Two)"; i % 5 == 1 -> " (Official Audio)"; i % 11 == 4 -> " (Live)"; else -> "" }, name.name, listOf(name), if (who == 1) "Midnight Geometry" else "Album $who ${i % 5}", if (who == 1) "MPREkj" else "MPRE$who${i % 5}", 150 + i * 37 % 140, "art://${if (who < 9) arts[(who + i % 3) % arts.size] else arts[i % arts.size]}")
    }
}

/** Radios in a world of [Many] songs that lie on a line, each near its neighbours; songs of other catalogues lie at [place]. */
fun neighbours(reach: Int = 12, place: (String) -> Int): suspend (String) -> List<Track> = { id ->
    val at = if (id.startsWith("m")) id.drop(1).toInt() else place(id)
    (1..reach).flatMap { listOf(at - it, at + it) }.filter { it >= 0 && "m$it" != id }.map { Many.track(it) }
}

/** What a real account's history looks like: every song once, however often it played, and about a week of it. */
val RealPast = listOf("Today" to 24, "Yesterday" to 31, "This week" to 120, "Last week" to 25).let { groups -> var at = 0; groups.map { (title, n) -> title to List(n) { Many.track(at++) } } }
val Recaps = listOf("2026 Recap", "September-November Recap '26", "June-August Recap '26", "2025 Recap").mapIndexed { i, name -> Card(CardKind.Playlist, "RC" + "x".repeat(i), name, "YouTube Music", "art://${i + 2}") }

/** The same listener's YouTube Music history, as it comes: names of days, then of weeks and months. */
val TunesPast = kotlin.random.Random(3).let { random -> listOf("Today" to 5, "Yesterday" to 11, "This week" to 34, "Last week" to 41, "December 2026" to 90, "November 2026" to 19).map { (title, n) -> title to List(n) { Tunes.track((random.nextFloat() * random.nextFloat() * Tunes.size).toInt()).copy(durationSeconds = 170 + random.nextInt(120)) } } }

/**
 * An invented listener who plays most in the evening and keeps coming back to a few songs, [lead] above all.
 * [days] of it up to [NOW], without the last [quiet] ones.
 */
fun listened(days: Int, who: Account? = FakeSession().account.value, perDay: Int = 15, lead: Int = 0, quiet: Int = 0): tide.data.ListeningStore {
    val store = tide.data.ListeningStore(okio.fakefilesystem.FakeFileSystem(), "/listening".toPath(), Dispatchers.Unconfined)
    val random = kotlin.random.Random(11)
    val hours = listOf(7, 8, 8, 9, 13, 17, 18, 18, 19, 20, 20, 21, 21, 21, 22, 22, 23)
    val today = NOW + 12 * 3_600_000L - 20 * 3_600_000L - 12 * 3_600_000L
    // What someone likes drifts from week to week, so places change.
    fun pick(ago: Int): Int {
        val weights = List(Tunes.size) { i -> (if (i == lead) 9f else 4.2f / (1 + i * .35f)) * (if (i == lead) 1.5f else 1.1f + kotlin.math.sin(i * 1.7f + ago / 6f)) }
        var left = random.nextFloat() * weights.sum()
        return weights.indexOfFirst { left -= it; left <= 0 }.coerceAtLeast(0)
    }
    kotlinx.coroutines.runBlocking {
        for (ago in days - 1 downTo quiet) {
            // A quiet spring, a busy autumn, and now and then a day without any.
            val season = .75f + .45f * kotlin.math.sin(ago / 48f + 1.4f)
            if (ago == 12 || ago > 12 && random.nextFloat() < .07f) continue
            repeat((perDay * season * (.35f + random.nextFloat() * 1.1f)).toInt().coerceAtLeast(1)) { n ->
                val at = today - ago * 86_400_000L + hours.filter { ago > 0 || it < 20 }.random(random) * 3_600_000L + n * 240_000L
                store.keep(tide.data.listenerKey(who), tide.data.Heard(at, Tunes.track(pick(ago)), 190 + random.nextInt(110)))
            }
        }
    }
    return store
}

/** Someone who had other favourites last summer and autumn, and a recap of the year, and plays none of them now. */
fun dropped(recap: Boolean = true, lately: Int = 30, hebrew: Boolean = false): tide.data.ListeningStore = listened(20).also { store ->
    val who = tide.data.listenerKey(FakeSession().account.value)
    fun old(i: Int) = if (hebrew && i % 2 == 0 && i < 10) Songs.hebrew(i / 2) else Many.track(i * 5 + 2)
    kotlinx.coroutines.runBlocking {
        for (i in 0 until lately) store.keep(who, tide.data.Heard(NOW - (i % 14 + 1) * 86_400_000L - i * 300_000L, Many.track(120 + i), 200))
        for (i in 0..13) repeat(6 + i * 7 % 13) { n -> store.keep(who, tide.data.Heard(NOW - (66 + i * 11 + n * 2) * 86_400_000L - i * 300_000L, old(i), 200)) }
        if (recap) store.keepRecap(who, tide.data.Recap("RCyear", "2026 Recap", (0..39).map { Many.track(it * 3 + 1) }))
    }
}

/** [timed] is how closely the lyrics are timed: by word, by line or not at all. */
class FakeMusic(var fail: MusicError? = null, var hang: Boolean = false, val hebrew: Boolean = false, var empty: Boolean = false, val timed: String = "word", val past: List<Pair<String, List<Track>>>? = null, val recaps: List<Card> = emptyList(), val near: suspend (String) -> List<Track> = { emptyList() }) : MusicService {
    val calls = mutableListOf<String>()
    private suspend fun <T> answer(call: String, value: () -> T): T { calls += call; if (hang) CompletableDeferred<Unit>().await(); fail?.let { throw it }; return value() }
    private fun cards(kind: CardKind, n: Int, from: Int = 0) = (from until from + n).map { Songs.card(kind, it) }

    override suspend fun home(continuation: String?) = answer("home $continuation") {
        if (empty) Page(emptyList()) else if (continuation != null) Page(listOf(Shelf("From your library", cards(CardKind.Album, 6, 2)))) else Page(
            listOf(
                Shelf("Listen again", listOf(Songs.card(CardKind.Album, 0), Songs.card(CardKind.Artist, 4), Songs.card(CardKind.Playlist, 0), Songs.card(CardKind.Album, 2), Songs.card(CardKind.Artist, 5), Songs.supermix)),
                Shelf("Quick picks", if (hebrew) (0..8).map { i -> Songs.hebrew(i).let { Card(CardKind.Song, it.videoId, it.title, it.artist, it.artworkUrl, it.artists) } } else cards(CardKind.Song, 12, 3)),
                Shelf("Albums for you", cards(CardKind.Album, 6)), Shelf("Artists you might like", cards(CardKind.Artist, 6)),
            ) + if (recaps.isEmpty()) emptyList() else listOf(Shelf("Recaps", recaps)), "more",
        )
    }
    override suspend fun explore() = answer("explore") {
        ExplorePage(listOf(Shelf("New releases", cards(CardKind.Album, 6, 1)), Shelf("Top songs in Israel", (0..8).map { if (it % 3 == 1) Songs.hebrew(it).let { t -> Card(CardKind.Song, t.videoId, t.title, t.artist, t.artworkUrl) } else Songs.card(CardKind.Song, it + 6) })),
            listOf("Chill", "Focus", "Workout", "Energize", "Feel good", "Party", "Romance", "Sleep", "Commute").map { MoodCategory(it, "Moods and moments", "m$it") } + listOf("Hip-hop", "Indie and alternative", "Jazz", "Mizrahi", "Electronic", "Classical").map { MoodCategory(it, "Genres", "g$it") })
    }
    override suspend fun mood(params: String) = answer("mood $params") { listOf(Shelf("Playlists", cards(CardKind.Playlist, 6)), Shelf("Albums", cards(CardKind.Album, 5))) }
    override suspend fun suggestions(query: String) = answer("suggestions $query") { Suggestions(listOf("$query valley", "${query}a vale", "$query slow harbour", "$query live at home"), cards(CardKind.Artist, 1) + cards(CardKind.Song, 2) + cards(CardKind.Album, 1)) }
    override suspend fun search(query: String, filter: SearchFilter) = answer("search $query $filter") {
        if (empty) Page(emptyList()) else when (filter) {
            SearchFilter.All -> Page(listOf(Shelf("Top result", cards(CardKind.Artist, 1)), Shelf("Songs", cards(CardKind.Song, 4, 0).map { it.copy(subtitle = "Song · ${it.subtitle}") }), Shelf("Albums", cards(CardKind.Album, 3)), Shelf("Playlists", cards(CardKind.Playlist, 3))))
            SearchFilter.Albums -> Page(listOf(Shelf("Albums", cards(CardKind.Album, 6)))); SearchFilter.Artists -> Page(listOf(Shelf("Artists", cards(CardKind.Artist, 6))))
            SearchFilter.Playlists -> Page(listOf(Shelf("Playlists", cards(CardKind.Playlist, 6)))); else -> Page(listOf(Shelf("Songs", cards(CardKind.Song, 20))))
        }
    }
    override suspend fun searchMore(continuation: String) = answer("searchMore") { Page<Shelf>(emptyList()) }
    override suspend fun album(id: String) = answer("album $id") { val n = id.removePrefix("MPRE").toIntOrNull() ?: 0; val c = Songs.card(CardKind.Album, n); AlbumPage(c, "2026", (0..10).map { Songs.track(it * 8 + n % 8).copy(album = c.title, artist = c.artists[0].name, artists = c.artists, artworkUrl = c.artworkUrl) }, false, "OLAK$n") }
    override suspend fun playlist(id: String) = answer("playlist $id") {
        recaps.firstOrNull { it.id == id }?.let { card -> PlaylistPage(card, "", false, null, Page(List(if ("Recap" in card.title && '-' in card.title) 30 else 100) { i -> if (i < Tunes.size) Tunes.track((i * 7 + 4 + card.id.length) % Tunes.size) else Many.track(i * 3) })) } ?:
        if (empty) PlaylistPage(Songs.playlists[0].copy(id = id), "", true, null, Page(emptyList())) else
        PlaylistPage(if (id == LIKED_ID) Card(CardKind.Playlist, LIKED_ID, "Liked Music", "", "art://1") else Songs.playlists.firstOrNull { it.id == id } ?: Songs.supermix, if (id == "PL0") "For grey mornings with too many tabs open." else "", id.startsWith("PL"), null, Page((0..13).map { if (it == 2 || it == 5) Songs.hebrew(it) else Songs.track(it) }))
    }
    override suspend fun playlistMore(continuation: String) = answer("playlistMore") { Page<Track>(emptyList()) }
    override suspend fun artist(id: String) = answer("artist $id") {
        val n = id.removePrefix("UC").toIntOrNull() ?: 0
        ArtistPage(Songs.card(CardKind.Artist, n).copy(artworkUrl = "art://${100 + n}"), "A songwriter from a harbour town who records at night and plays most of the instruments alone. The songs are quiet until they are not. This text is long enough to need a second look, and it keeps going for a while so that the page has something to fold away.", false, (0..4).map { Songs.track(it * 8 + n) }, "PLsongs", listOf(Shelf("Albums", cards(CardKind.Album, 5)), Shelf("Fans might also like", cards(CardKind.Artist, 6, n + 1))))
    }
    override suspend fun libraryPlaylists(continuation: String?) = answer("libraryPlaylists") { Page(if (empty) emptyList() else Songs.playlists) }
    override suspend fun libraryAlbums(continuation: String?) = answer("libraryAlbums") { Page(cards(CardKind.Album, 6)) }
    override suspend fun libraryArtists(continuation: String?) = answer("libraryArtists") { Page(cards(CardKind.Artist, 8)) }
    override suspend fun librarySongs(continuation: String?) = answer("librarySongs") { Page((0..15).map { Songs.track(it) }) }
    override suspend fun history() = answer("history") { past ?: if (empty) emptyList() else listOf("Today" to (0..3).map { Songs.track(it) }, "Yesterday" to (4..9).map { Songs.track(it) }) }
    override suspend fun radio(videoId: String) = answer("radio") { }.let { near(videoId) }
    override suspend fun autoplay(videoId: String, playlistId: String?, exclude: Set<String>) = answer("autoplay") { emptyList<Track>() }
    override suspend fun lyrics(track: Track) = answer("lyrics") { if (empty) null else if (track.videoId.startsWith("h")) Songs.hebrewLyrics else when (timed) { "line" -> Songs.lyrics.copy(lines = Songs.lyrics.lines.map { it.copy(words = emptyList()) }); "none" -> Songs.lyrics.copy(lines = Songs.lyrics.lines.filter { it.text.isNotEmpty() }.map { LyricLine(it.text) }, synced = false); else -> Songs.lyrics } }
    override suspend fun rating(videoId: String): Rating { calls += "rating $videoId"; return if (videoId == "v0") Rating.Liked else Rating.None }
    override suspend fun rate(videoId: String, rating: Rating) = answer("rate $videoId $rating") { }
    override suspend fun setAlbumSaved(audioPlaylistId: String, saved: Boolean) = answer("setAlbumSaved $saved") { }
    override suspend fun setPlaylistSaved(id: String, saved: Boolean) = answer("setPlaylistSaved $saved") { }
    override suspend fun setSubscribed(artistId: String, subscribed: Boolean) = answer("setSubscribed $subscribed") { }
    override suspend fun createPlaylist(title: String, videoIds: List<String>) = answer("create $title $videoIds") { "PLnew" }
    override suspend fun renamePlaylist(id: String, title: String) = answer("rename $id $title") { }
    override suspend fun deletePlaylist(id: String) = answer("delete $id") { }
    override suspend fun addToPlaylist(id: String, videoIds: List<String>) = answer("addTo $id $videoIds") { }
    override suspend fun removeFromPlaylist(id: String, tracks: List<Track>) = answer("removeFrom $id ${tracks.map { it.setVideoId }}") { }
    override suspend fun moveInPlaylist(id: String, setVideoId: String, beforeSetVideoId: String?) = answer("moveIn $id $setVideoId $beforeSetVideoId") { }
}

class FakeSession(signedIn: Boolean = true, rejected: Boolean = false) : SessionStore {
    private val people = listOf(Account("Noa Example", "@noa-example", "art://4"), Account("Harbour Tapes", "@harbour-tapes", null, 1))
    override val account = MutableStateFlow(if (signedIn) people[0] else null)
    override val rejected = MutableStateFlow(rejected)
    override suspend fun adopt(cookieHeader: String, userAgent: String) = people[0]
    override suspend fun accounts() = people
    override suspend fun switchTo(account: Account) { this.account.value = account }
    override suspend fun signOut() { account.value = null }
}

class FakePlayer(tracks: List<Track> = emptyList(), playing: Boolean = true) : PlayerController {
    val calls = mutableListOf<String>()
    override val state = MutableStateFlow(PlayerState(tracks, if (tracks.isEmpty()) -1 else 0, EngineState(tracks.firstOrNull()?.videoId, playing && tracks.isNotEmpty(), false, 80_300, NOW, (tracks.firstOrNull()?.durationSeconds ?: 0) * 1000L), contextTitle = if (tracks.isEmpty()) "" else "Coast road", contextPlaylistId = "PL2"))
    private fun start(tracks: List<Track>, index: Int, title: String, id: String?) { state.value = PlayerState(tracks, index, EngineState(tracks[index].videoId, true, false, 0, NOW, (tracks[index].durationSeconds ?: 200) * 1000L), contextTitle = title, contextPlaylistId = id) }
    override fun play(tracks: List<Track>, startIndex: Int, contextTitle: String, playlistId: String?, shuffle: Boolean) { calls += "play ${tracks.size} $startIndex $contextTitle $playlistId $shuffle"; start(tracks, startIndex, contextTitle, playlistId) }
    override fun playRadio(seed: Track) { calls += "radio ${seed.videoId}"; start(listOf(seed), 0, seed.title, null) }
    override fun playNext(tracks: List<Track>) { calls += "playNext ${tracks.map { it.videoId }}"; state.update { it.copy(queue = it.queue.take(it.index + 1) + tracks + it.queue.drop(it.index + 1)) } }
    override fun addToQueue(tracks: List<Track>) { calls += "addToQueue ${tracks.map { it.videoId }}"; state.update { it.copy(queue = it.queue + tracks) } }
    override fun extend(tracks: List<Track>) { calls += "extend ${tracks.map { it.videoId }}"; state.update { it.copy(queue = it.queue + tracks) } }
    override fun jumpTo(index: Int) { calls += "jumpTo $index"; state.update { it.copy(index = index) } }
    override fun move(from: Int, to: Int) { calls += "move $from $to"; state.update { it.copy(queue = it.queue.toMutableList().apply { add(to, removeAt(from)) }) } }
    override fun removeAt(index: Int) { calls += "removeAt $index"; state.update { it.copy(queue = it.queue.filterIndexed { i, _ -> i != index }) } }
    override fun clearUpcoming() { calls += "clear"; state.update { it.copy(queue = it.queue.take(it.index + 1)) } }
    override fun togglePlay() { calls += "toggle"; state.update { it.copy(engine = it.engine.copy(playing = !it.engine.playing)) } }
    override fun next() { calls += "next"; state.update { it.copy(index = (it.index + 1).coerceAtMost(it.queue.lastIndex)) } }
    override fun previous() { calls += "previous" }
    override fun seekTo(ms: Long) { calls += "seek $ms"; state.update { it.copy(engine = it.engine.copy(positionMs = ms)) } }
    override fun setShuffle(on: Boolean) { calls += "shuffle $on"; state.update { it.copy(shuffle = on, smart = on && it.smart) } }
    override fun setSmartShuffle(on: Boolean) { calls += "smart $on"; state.update { it.copy(shuffle = true, smart = on) } }
    override fun keepSuggestion(index: Int, keep: Boolean) { calls += "keep $index $keep"; state.update { it.copy(queue = it.queue.mapIndexed { i, t -> if (i == index) t.copy(suggested = !keep) else t }) } }
    override fun setRepeat(mode: RepeatMode) { calls += "repeat $mode"; state.update { it.copy(repeat = mode) } }
    override fun setAutoplay(on: Boolean) { calls += "autoplay $on"; state.update { it.copy(autoplay = on) } }
    override fun sleepIn(minutes: Int?) { calls += "sleep $minutes"; state.update { it.copy(sleepAtEpochMs = minutes?.let { m -> NOW + m * 60_000L }) } }
    override fun sleepAfterTrack(on: Boolean) { calls += "sleepAfter $on"; state.update { it.copy(sleepAfterTrack = on) } }
    override fun stop() {}
}

class FakeDownloads(items: List<Download> = emptyList()) : Downloads {
    val calls = mutableListOf<String>()
    override val items = MutableStateFlow(items)
    override fun add(tracks: List<Track>) { calls += "add ${tracks.map { it.videoId }}"; items.update { it + tracks.map { t -> Download(t, DownloadStatus.Queued, 0f) } } }
    override fun remove(videoIds: Set<String>) { calls += "remove $videoIds"; items.update { list -> list.filter { it.track.videoId !in videoIds } } }
    override suspend fun usage() = 812_000_000L to 236_000_000L
    override suspend fun clearCache() { calls += "clearCache" }
}

class FakeSettings(start: Settings) : SettingsStore {
    override val settings = MutableStateFlow(start)
    override fun update(change: (Settings) -> Settings) = settings.update(change)
}

class FakePlatform : PlatformActions {
    val calls = mutableListOf<String>()
    override suspend fun signIn(): Boolean { calls += "signIn"; return true }
    override fun share(text: String) { calls += "share $text" }
    val pictures = mutableListOf<androidx.compose.ui.graphics.ImageBitmap>()
    override suspend fun sharePicture(picture: androidx.compose.ui.graphics.ImageBitmap) { pictures += picture }
    override fun openUrl(url: String) { calls += "open $url" }
    override val versionName = "0.1.0"
    override val supportsEqualizer = true
    override val supportsSkipSilence = true
}

class Fake(
    val music: FakeMusic = FakeMusic(), val session: FakeSession = FakeSession(),
    val player: FakePlayer = FakePlayer((0..5).map { Songs.track(it) } + (6..12).map { Songs.track(it, recommended = true) }),
    val downloads: FakeDownloads = FakeDownloads(), settings: Settings = Settings(animations = false), val platform: FakePlatform = FakePlatform(),
    pages: tide.data.PageStore? = null, listening: tide.data.ListeningStore? = null,
) {
    val settings = FakeSettings(settings)
    private val scope = CoroutineScope(Dispatchers.Unconfined)
    private val jams = JamController(HttpClient(MockEngine { respondError(HttpStatusCode.ServiceUnavailable) }), player, JamEngine(SilentEngine, scope), scope, null)
    val graph = AppGraph(music, session, player, downloads, this.settings, platform, jams, pages = pages, listening = listening)
}

private object SilentEngine : AudioEngine {
    override val state = MutableStateFlow(EngineState())
    override val events = emptyFlow<EngineEvent>()
    override fun load(track: Track, startAtMs: Long, play: Boolean) = Unit
    override fun setNext(track: Track?) = Unit
    override fun play() = Unit
    override fun pause() = Unit
    override fun seekTo(ms: Long) = Unit
    override fun stop() = Unit
    override fun apply(settings: AudioSettings) = Unit
}
