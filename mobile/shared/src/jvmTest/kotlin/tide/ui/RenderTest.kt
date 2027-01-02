package tide.ui

import tide.ui.theme.TideTheme
import tide.ui.theme.Tide
import tide.ui.parts.LocalUi
import tide.ui.card.LyricCard
import tide.ui.card.Poster
import tide.ui.card.TidePoster
import tide.ui.card.rememberRowPictures
import tide.ui.card.pixels
import tide.ui.card.rememberCardLight
import tide.ui.jam.JamScreen
import tide.ui.jam.JamActions
import tide.jam.JamState
import tide.jam.JamRole
import tide.jam.JamPhase
import androidx.compose.ui.Modifier
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.background
import androidx.compose.runtime.Composable
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.use
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import tide.Settings
import tide.ThemeMode
import tide.data.MusicError
import tide.model.Card
import tide.model.CardKind
import tide.model.MoodCategory
import tide.model.SearchFilter
import tide.player.AudioSettings
import tide.player.Download
import tide.player.DownloadStatus
import tide.ui.parts.LocalBars
import tide.ui.state.*
import java.io.File
import kotlin.test.BeforeTest
import kotlin.test.Test

@OptIn(ExperimentalCoroutinesApi::class)
/** Draws every screen without a phone into build/renders. Look at them; they are the review. */
class RenderTest {
    private class Look(val name: String, val w: Int, val h: Int, val density: Float, val font: Float = 1f, val theme: ThemeMode = ThemeMode.Dark, val rtl: Boolean = false, val bars: PaddingValues = PaddingValues(top = 30.dp, bottom = 20.dp))

    private val dark = Look("dark", 1080, 2340, 2.75f)
    private val light = Look("light", 1080, 2340, 2.75f, theme = ThemeMode.Light)
    private val large = Look("large-text", 1080, 2340, 2.75f, font = 1.5f)
    private val small = Look("small", 720, 1280, 2f, bars = PaddingValues(top = 24.dp))
    private val side = Look("landscape", 2340, 1080, 2.75f, bars = PaddingValues(start = 30.dp, bottom = 16.dp))
    private val tablet = Look("tablet", 2560, 1600, 2f, bars = PaddingValues(top = 24.dp, bottom = 16.dp))
    private val rtl = Look("rtl", 1080, 2340, 2.75f, rtl = true)
    private val phones = listOf(dark, light, large, small)
    private val all = phones + side + tablet

    @BeforeTest fun art() { FakeArt.install(); tide.ui.theme.artWork = kotlinx.coroutines.Dispatchers.Unconfined }

    /** On the AWT thread: Compose posts some layout bookkeeping there, which races a scene drawn anywhere else (CMP-10678). */
    private fun render(screen: String, look: Look, fake: Fake = Fake(), place: TideUi.() -> Unit = {}, then: (TideUi.() -> Unit)? = null) = show(screen, look, fake, place, then) { TideApp(it) }

    private fun show(screen: String, look: Look, fake: Fake, place: TideUi.() -> Unit, then: (TideUi.() -> Unit)?, content: @Composable (TideUi) -> Unit) =
        try { javax.swing.SwingUtilities.invokeAndWait { draw(screen, look, fake, place, then, content) } } catch (error: java.lang.reflect.InvocationTargetException) { throw error.targetException }

    private fun draw(screen: String, look: Look, fake: Fake, place: TideUi.() -> Unit, then: (TideUi.() -> Unit)?, content: @Composable (TideUi) -> Unit) {
        val only = System.getenv("TIDE_RENDER")
        if (only != null && !Regex(only).containsMatchIn("$screen-${look.name}")) return
        fake.settings.update { it.copy(theme = look.theme) }
        // One thread and a clock of our own, so a render is the same every time.
        val time = StandardTestDispatcher()
        val ui = TideUi(fake.graph, FixedClock, time)
        time.scheduler.runCurrent()
        ui.place()
        time.scheduler.advanceTimeBy(300)
        ImageComposeScene(look.w, look.h, Density(look.density, look.font), coroutineContext = time) {
            CompositionLocalProvider(LocalBars provides look.bars, LocalLayoutDirection provides if (look.rtl) LayoutDirection.Rtl else LayoutDirection.Ltr) { content(ui) }
        }.use { scene ->
            var t = 0L
            repeat(14) { scene.render(t); t += 120_000_000; time.scheduler.advanceTimeBy(120) }
            if (then != null) { ui.then(); repeat(9) { scene.render(t); t += 16_000_000; time.scheduler.advanceTimeBy(16) } }
            val png = scene.render(t).encodeToData()!!.bytes
            File("build/renders").apply { mkdirs() }.resolve("$screen-${look.name}.png").writeBytes(png)
        }
    }

    private val nothing = JamActions({ _, _ -> }, { }, { }, { }, { }, { }, { }, { }, { })
    private fun open(panel: PlayerPanel): TideUi.() -> Unit = { this.panel = panel; playerOpen = true }
    private val mixed = FakeDownloads((0..6).map { Download(Songs.track(it), DownloadStatus.Done, 1f) } + Download(Songs.track(8), DownloadStatus.Downloading, .62f) + Download(Songs.track(9), DownloadStatus.Queued, 0f) + Download(Songs.track(10), DownloadStatus.Failed, 0f))

    @Test fun home() {
        all.forEach { render("home", it) }
        render("home-tinted", dark, Fake(settings = Settings(animations = false, tintFromArtwork = true)))
        for (look in listOf(dark, light)) render("home-signed-out", look, Fake(session = FakeSession(false), player = FakePlayer()))
        render("home-loading", dark, Fake(FakeMusic(hang = true)))
        render("home-offline", dark, Fake(FakeMusic(MusicError.Offline())))
        render("home-rejected", dark, Fake(session = FakeSession(rejected = true)))
        render("home-mood", dark) { home.choose(MoodCategory("Chill", "Moods and moments", "mChill")) }
        render("home-hebrew", rtl, Fake(FakeMusic(hebrew = true), player = FakePlayer((0..5).map { Songs.hebrew(it) })))
        render("home-hebrew", dark, Fake(FakeMusic(hebrew = true), player = FakePlayer((0..5).map { Songs.hebrew(it) })))
    }

    /** Songs to hear again: on Home, their own page, and the water going out. */
    @Test fun rediscover() {
        val long = Look("long", 1080, 3600, 2.75f); val longLight = Look("long-light", 1080, 3600, 2.75f, theme = ThemeMode.Light)
        fun fake(hebrew: Boolean = false) = Fake(listening = dropped(hebrew = hebrew))
        for (look in listOf(long, longLight)) render("home-rediscover", look, fake())
        for (look in listOf(large, small, tablet)) render("home-rediscover", Look(look.name, look.w, look.h * 2, look.density, look.font, bars = look.bars), fake())
        render("home-rediscover", Look("rtl", 1080, 3600, 2.75f, rtl = true), fake(true))
        for (look in all + rtl + long) render("star-rediscover", look, fake(look.rtl)) { open(Route.Rediscover) }
        // One of them was played this morning.
        val back = fake(); kotlinx.coroutines.runBlocking { back.graph.listening!!.run { val who = tide.data.listenerKey(FakeSession().account.value); keep(who, tide.data.Heard(NOW - 3_600_000L, rediscovered(who, NOW, FixedClock.zone) { true }[1].track, 200)) } }
        render("home-rediscover-back", long, back)
        render("star-rediscover-nothing", dark, Fake(listening = dropped(recap = false, lately = 0).also { kotlinx.coroutines.runBlocking { it.clear() } })) { open(Route.Rediscover) }
        for (at in listOf(5, 9, 13)) moving("star-rediscover-ebbing-$at", at, fake(), 2340, 100) { open(Route.Rediscover) }
    }

    @Test fun search() {
        val recent = Settings(animations = false, searchHistory = listOf("mira vale", "slow harbour", "מכתב מהים"))
        phones.forEach { render("explore", it, Fake(settings = recent)) { select(Tab.Search) } }
        render("explore", tablet, Fake(settings = recent)) { select(Tab.Search) }
        render("suggestions", dark, Fake(settings = recent)) { select(Tab.Search); search.type("mir") }
        for (look in listOf(dark, light, side)) render("results", look) { select(Tab.Search); search.submit("mira") }
        render("results-songs", dark) { select(Tab.Search); search.submit("mira"); search.narrow(SearchFilter.Songs) }
        render("results-none", dark, Fake(FakeMusic(empty = true))) { select(Tab.Search); search.submit("zzz") }
    }

    @Test fun jams() {
        phones.forEach { render("jams", it) { select(Tab.Jams) } }
        render("jams", tablet) { select(Tab.Jams) }
        val invite = tide.jam.InviteCode("K7QM2X")
        for ((name, jam) in listOf(
            "host" to JamState(JamRole.Host, JamPhase.Live, "2 friends are listening", invite = invite, listeners = listOf(1, 2)),
            "guest" to JamState(JamRole.Guest, JamPhase.Live, "In time with the host", number = 2),
            "waking" to JamState(JamRole.Host, JamPhase.Waking, "Waking the free server. This can take a minute."),
        )) for (look in listOf(dark, light)) show("jams-$name", look, Fake(), {}, null) { ui ->
            CompositionLocalProvider(LocalUi provides ui) {
                TideTheme(look.theme == ThemeMode.Light) { androidx.compose.foundation.layout.Box(Modifier.fillMaxSize().background(Tide.colors.window)) { JamScreen(jam, ui.queue.value, nothing, padding = PaddingValues(top = 32.dp)) } }
            }
        }
    }

    @Test fun library() {
        phones.forEach { render("library", it) { select(Tab.Library) } }
        render("library", tablet) { select(Tab.Library) }
        for (section in LibrarySection.entries.drop(1)) render("library-${section.label.lowercase()}", dark, Fake(downloads = mixed)) { select(Tab.Library); library.section = section }
        render("library-downloads-artist", dark, Fake(downloads = mixed)) { select(Tab.Library); library.section = LibrarySection.Downloads; library.downloadOrder = DownloadOrder.Artist }
        for (look in listOf(dark, light)) render("library-choosing", look) { select(Tab.Library); library.section = LibrarySection.Songs; choose(Songs.track(1)); choose(Songs.track(3)) }
        render("library-signed-out", dark, Fake(session = FakeSession(false), player = FakePlayer())) { select(Tab.Library) }
    }

    @Test fun collections() {
        for (look in all) render("album", look) { open(Route.Album(Songs.card(CardKind.Album, 2))) }
        for (look in all) render("playlist", look) { open(Route.Playlist(Songs.playlists[0])) }
        render("playlist-default-cover", dark) { open(Route.Playlist(Songs.playlists[2])) }
        render("playlist-liked", dark) { open(Route.Playlist(LikedSongs)) }
        render("playlist-edit", dark) { open(Route.Playlist(Songs.playlists[0])); playlist(Songs.playlists[0]).run { ensure(); editing = true } }
        render("playlist-empty", dark, Fake(FakeMusic(empty = true))) { open(Route.Playlist(Songs.playlists[0])) }
        render("playlist-loading", dark, Fake(FakeMusic(hang = true))) { open(Route.Playlist(Songs.playlists[0])) }
        render("playlist", rtl) { open(Route.Playlist(Songs.playlists[4])) }
        for (look in listOf(dark, light, large, side, tablet)) render("artist", look) { open(Route.Artist(Songs.card(CardKind.Artist, 0))) }
        render("mood", dark) { open(Route.Mood("Focus", "mFocus")) }
    }

    /** The three orders of the queue, and new songs among one's own. */
    @Test fun smartShuffle() {
        fun tunes(smart: Boolean) = (0..12).map { Tunes.track(it).copy(suggested = smart && it % 5 == 4) }
        fun queue(shuffle: Boolean, smart: Boolean, how: tide.player.NewSongs = tide.player.NewSongs.Ready, songs: List<tide.model.Track> = tunes(smart)) = Fake(player = FakePlayer(songs)).also { it.player.state.value = it.player.state.value.copy(shuffle = shuffle, smart = smart, newSongs = how, contextTitle = "Grey mornings") }
        val at = open(PlayerPanel.Queue)
        render("queue-own", dark, queue(false, false), at); render("queue-shuffled", dark, queue(true, false), at)
        for (look in listOf(dark, light, small, large, rtl, side, tablet)) render("queue-smart", look, queue(true, true), at)
        render("queue-smart-largest", Look("small", 720, 1280, 2f, font = 2f), queue(true, true), at)
        render("queue-smart-looking", dark, queue(true, true, tide.player.NewSongs.Looking, tunes(false)), at); render("queue-smart-offline", dark, queue(true, true, tide.player.NewSongs.Offline, tunes(false)), at)
        render("queue-smart-kept", dark, queue(true, true), at, then = { keepSong(Tunes.track(4).copy(suggested = true)) })
        render("queue-smart-hebrew", rtl, queue(true, true, songs = (0..5).map { Songs.hebrew(it).copy(suggested = it == 2) }), at)
        // Covers from nearly black to nearly white.
        render("queue-smart-covers", Look("dark", 1080, 3400, 2.75f), queue(true, true, songs = (0..14).map { Tunes.track(it).copy(suggested = it > 0) }), at)
        for (look in listOf(dark, small, large, side, tablet, rtl)) render("player-new-song", look, Fake(settings = Settings(), player = FakePlayer((0..5).map { Tunes.track(it).copy(suggested = it == 0) })).also { it.player.state.value = it.player.state.value.copy(shuffle = true, smart = true) }, open(PlayerPanel.Art))
        render("player-smart", dark, Fake(settings = Settings()).also { it.player.state.value = it.player.state.value.copy(shuffle = true, smart = true) }, open(PlayerPanel.Art))
        render("library-how-to-shuffle", dark) { sheet = Sheet.HowToShuffle { } }
    }

    @Test fun player() {
        all.forEach { render("player", it, Fake(settings = Settings()), open(PlayerPanel.Art)) }
        for ((name, title) in listOf("two-rows" to "The Less We Know About The Harbour", "three-rows" to "Flowers in a Hurricane (feat. The Lizard Wizards of the North) [Extended Mix]")) {
            val long = Fake(settings = Settings(), player = FakePlayer(listOf(Songs.track(1).copy(title = title)) + (2..5).map { Songs.track(it) }))
            render("player-$name", dark, long, open(PlayerPanel.Art)); render("queue-$name", dark, long, open(PlayerPanel.Queue))
        }
        render("player-hebrew", dark, Fake(settings = Settings(), player = FakePlayer((0..5).map { Songs.hebrew(it) })), open(PlayerPanel.Art))
        render("player-untimed", dark, Fake(FakeMusic(timed = "none"), settings = Settings()), open(PlayerPanel.Art))
        render("player-card", dark, Fake(settings = Settings(fullScreenCover = false)), open(PlayerPanel.Art))
        all.forEach { render("lyrics", it, place = open(PlayerPanel.Lyrics)) }
        all.forEach { render("queue", it, place = open(PlayerPanel.Queue)) }
        val hebrew = { Fake(player = FakePlayer((0..5).map { Songs.hebrew(it) })) }
        render("player", rtl, hebrew(), open(PlayerPanel.Art)); render("lyrics", rtl, hebrew(), open(PlayerPanel.Lyrics)); render("queue", rtl, hebrew(), open(PlayerPanel.Queue))
        for (timed in listOf("word", "line", "none")) render("lyrics-moving-$timed", dark, Fake(FakeMusic(timed = timed), settings = Settings()), open(PlayerPanel.Lyrics))
        render("lyrics-moving", rtl, Fake(settings = Settings(), player = FakePlayer((0..5).map { Songs.hebrew(it) })), open(PlayerPanel.Lyrics))
        render("lyrics-none", dark, Fake(FakeMusic(empty = true)), open(PlayerPanel.Lyrics))
    }

    /** The cover as a record: at rest, in every shape of player, and on its way. */
    @Test fun record() {
        fun lead(i: Int) = FakePlayer(listOf(i, 1, 2, 3).map { Songs.track(it) })
        fun turning() = Settings(animations = false, record = true)
        for (look in all + rtl) render("player-record", look, Fake(settings = turning()), open(PlayerPanel.Art))
        for ((name, art) in listOf("white" to 200, "black" to 201, "loud" to 202, "grey" to 203, "paper" to 204, "water" to 1, "face" to 102))
            render("player-record-$name", dark, Fake(settings = turning(), player = FakePlayer(listOf(Songs.track(1).copy(artworkUrl = "art://$art"), Songs.track(2)))), open(PlayerPanel.Art))
        render("player-record-card", dark, Fake(settings = turning().copy(fullScreenCover = false)), open(PlayerPanel.Art))
        // The switch has only just been touched, and the cover is turning into the record.
        for (at in listOf(3, 6, 9)) { val fake = Fake(player = lead(0)); moving("player-record-becoming-$at", 20 + at, fake, 2340, 50, { if (it == 20) fake.settings.update { s -> s.copy(record = true) } }, open(PlayerPanel.Art)) }
        moving("player-record-running", 70, Fake(settings = turning(), player = lead(4)), 2340, 50, place = open(PlayerPanel.Art))
        for (at in listOf(3, 5)) { val fake = Fake(settings = turning(), player = lead(4)); moving("player-record-next-$at", 30 + at, fake, 2340, 50, { if (it == 30) fake.player.next() }, open(PlayerPanel.Art)) }
        for (at in listOf(3, 5)) moving("player-record-opening-$at", at, Fake(settings = turning(), player = lead(0)), 2340, 50, place = open(PlayerPanel.Art))
        // A finger goes round from three o'clock to past six, and the song with it.
        moving("player-record-held", 44, Fake(settings = turning(), player = lead(0)), 2340, 50, { step ->
            val turn = (step - 30) * 9 * kotlin.math.PI.toFloat() / 180
            val at = androidx.compose.ui.geometry.Offset(540 + 430 * kotlin.math.cos(turn), 610 + 430 * kotlin.math.sin(turn))
            if (step >= 30) sendPointerEvent(if (step == 30) PointerEventType.Press else PointerEventType.Move, at, type = PointerType.Touch)
        }, open(PlayerPanel.Art))
    }

    /** The pictures themselves, pixel for pixel as they are shared. */
    @Test fun lyricCards() {
        val one = listOf("Slow harbour, hold me while the evening falls")
        val four = listOf("All the lights are leaning on the sea", "Nothing here is asking much of me", "Left the window open to the sound", "Every boat was turning slowly round")
        val long = listOf("I told the operator I would wait on the line until the morning if I had to, just to hear you say you were all right", "And she said honey, everybody waits for somebody", "So I counted all the headlights coming over the bridge and I gave every one of them your name", "Until I ran out of names")
        val hebrew = listOf("שמעתי אותך מזמזמת מעבר לקיר", "נמל שקט, תחזיק אותי עד הבוקר")
        val songs = listOf(Triple("one", Songs.track(0), one), Triple("four", Songs.track(2), four), Triple("long", Songs.track(11), long), Triple("hebrew", Songs.hebrew(1), hebrew), Triple("hebrew-four", Songs.hebrew(2), hebrew + listOf("כל האורות נשענים על המים", "Night Bus, קו אחרון הביתה")), Triple("bare", Songs.track(4).copy(artworkUrl = null), one))
        for (shape in CardShape.entries) for (look in CardLook.entries) for ((name, track, lines) in songs)
            show("lyrics-card-${look.label.lowercase()}-$name", Look(shape.label.lowercase(), shape.pixels.width, shape.pixels.height, 3f), Fake(), {}, null) { ui ->
                CompositionLocalProvider(LocalUi provides ui) { TideTheme(false, null, false) { rememberCardLight(track.artworkUrl)?.let { LyricCard(track, lines, look, shape, it) } } }
            }
    }

    @Test fun sharingLyrics() {
        fun draft(track: tide.model.Track, lines: IntRange): TideUi.() -> Unit = { panel = PlayerPanel.Lyrics; playerOpen = true; lyricDraft = LyricDraft(track).apply { chosen = lines } }
        for (look in all) render("lyrics-share", look, place = draft(Songs.track(0), 1..2))
        render("lyrics-share-square", dark) { draft(Songs.track(0), 1..2)(); cardLook = CardLook.Cover; cardShape = CardShape.Square }
        render("lyrics-share-paper", dark) { draft(Songs.track(0), 3..3)(); cardLook = CardLook.Paper }
        render("lyrics-share", rtl, Fake(player = FakePlayer((0..5).map { Songs.hebrew(it) })), draft(Songs.hebrew(0), 1..2))
        render("lyrics-share-none", dark, Fake(FakeMusic(empty = true))) { lyricDraft = LyricDraft(Songs.track(0)) }
    }

    /** The cover on its way from the mini player, and a page mid-list with motion on. */
    @Test fun moving() {
        for (look in listOf(dark, rtl, tablet)) render("opening", look, Fake(settings = Settings()), {}) { playerOpen = true }
    }

    @Test fun sheets() {
        for (look in phones + side) render("song-menu", look) { sheet = Sheet.Song(Songs.track(2)) }
        render("add-to-playlist", dark) { sheet = Sheet.AddToPlaylist(listOf(Songs.track(2))) }
        render("new-playlist", dark) { sheet = Sheet.NewPlaylist() }
        render("delete", light) { sheet = Sheet.Delete(Songs.playlists[0]) }
        render("sleep", dark) { playerOpen = true; sheet = Sheet.Sleep }
        render("speed", dark) { playerOpen = true; sheet = Sheet.Speed }
        render("accounts", dark) { sheet = Sheet.Accounts }
        for (look in listOf(dark, light, large)) render("star", look) { askStar() }
        render("toast", dark) { say("Created Rainy desk", "Open") }
    }

    @Test fun yourTide() {
        val tall = Look("tall", 1080, 6400, 2.75f); val tallLight = Look("tall-light", 1080, 6400, 2.75f, theme = ThemeMode.Light); val tallLarge = Look("tall-large-text", 1080, 8200, 2.75f, font = 1.5f)
        val long = Look("long", 1080, 3000, 2.75f); val longLight = Look("long-light", 1080, 3000, 2.75f, theme = ThemeMode.Light)
        val year = listened(400)
        fun page(name: String, look: Look, fake: Fake, period: Period = Period.Week) = render("your-tide-$name", look, fake, { home.ensure(); tidePeriod = period; open(Route.YourTide) })
        fun rich(player: Boolean = true) = if (player) Fake(listening = year) else Fake(listening = year, player = FakePlayer())
        // What the owner has: YouTube's history with every song once, with and without YouTube's recaps.
        fun real(recaps: Boolean, player: Boolean = true) = FakeMusic(past = RealPast, recaps = if (recaps) Recaps else emptyList()).let { if (player) Fake(it, listening = listened(0)) else Fake(it, listening = listened(0), player = FakePlayer()) }
        for (period in listOf(Period.Week, Period.Month, Period.Year)) { val name = period.label.lowercase(); for (look in listOf(dark, light)) page(name, look, rich(), period); page(name, long, rich(false), period) }
        for (period in listOf(Period.Week, Period.Season, Period.Year)) { val name = period.label.lowercase(); for (look in listOf(dark, light)) page("real-$name", look, real(true), period); page("real-$name", tall, real(true, false), period) }
        page("real-plain", long, real(false, false)); page("past-month", tall, Fake(FakeMusic(past = TunesPast, recaps = Recaps), listening = listened(0), player = FakePlayer()), Period.Month)
        for ((name, lead) in listOf("white" to 11, "black" to 3, "loud" to 7, "grey" to 6, "hebrew" to 2)) { val store = listened(40, lead = lead); for (look in listOf(dark, light)) page(name, look, Fake(listening = store)) }
        page("quiet", long, Fake(listening = listened(30, perDay = 2), player = FakePlayer())); page("first-day", longLight, Fake(listening = listened(1), player = FakePlayer())); page("four-days", long, Fake(listening = listened(4), player = FakePlayer()))
        page("none", dark, Fake(listening = listened(40, quiet = 9), player = FakePlayer()))
        for (look in listOf(small, large, tablet, rtl)) { page("week", look, rich()); page("real-week", look, real(true)) }
        for (look in listOf(tall, tallLight, tallLarge)) page("week", look, rich(false))
        for (look in listOf(dark, light)) page("empty", look, Fake(FakeMusic(empty = true), listening = listened(0)))
        page("off", dark, Fake(listening = listened(0), settings = Settings(animations = false, keepListening = false)))
        render("your-tide-in-library", dark, rich()) { select(Tab.Library) }
        render("your-tide-in-accounts", dark, rich()) { sheet = Sheet.Accounts }
        // On its way: the water rising, and a week turning into a month.
        for (at in listOf(3, 6)) moving("your-tide-rising-$at", at, rich(false)) { open(Route.YourTide) }
    }

    /** A page [steps] frames of 100 ms after it opened, with motion on. */
    private fun moving(name: String, steps: Int, fake: Fake, high: Int = 3000, each: Int = 100, during: ImageComposeScene.(Int) -> Unit = {}, place: TideUi.() -> Unit) {
        fake.settings.update { it.copy(animations = true) }
        javax.swing.SwingUtilities.invokeAndWait {
            if (System.getenv("TIDE_RENDER")?.let { Regex(it).containsMatchIn(name) } == false) return@invokeAndWait
            val time = StandardTestDispatcher()
            val ui = TideUi(fake.graph, FixedClock, time); time.scheduler.runCurrent(); ui.place()
            ImageComposeScene(1080, high, Density(2.75f), coroutineContext = time) { CompositionLocalProvider(LocalBars provides dark.bars) { TideApp(ui) } }.use { scene ->
                var t = 0L
                repeat(steps) { scene.during(it); scene.render(t); t += each * 1_000_000L; time.scheduler.advanceTimeBy(each.toLong()) }
                File("build/renders").apply { mkdirs() }.resolve("$name.png").writeBytes(scene.render(t).encodeToData()!!.bytes)
            }
        }
    }

    /** What the page would offer to share, worked out without drawing the page. */
    private fun posterOf(ui: TideUi, period: Period, real: Boolean): Poster = tellingOf(ui, period, real).first

    private fun tellingOf(ui: TideUi, period: Period, real: Boolean): Pair<Poster, List<tide.ui.tale.Scene>> = kotlinx.coroutines.runBlocking {
        val store = ui.graph.listening!!
        if (real) store.fill(ui.who!!, RealPast, NOW, FixedClock.zone)
        val known = store.tide(ui.who!!, period.span, NOW, FixedClock.zone)
        val card = if (!real || period == Period.Week) null else if (period == Period.Season) Recaps[1] else Recaps[0]
        val recap = card?.let { tide.data.Recap(it.id, it.title, ui.music.playlist(it.id).tracks.items) }
        val faces = (recap?.artists ?: known.artists).take(3).associate { it.artist.id to ui.music.artist(it.artist.id).card.artworkUrl!! }
        val today = tide.data.localDay(NOW, FixedClock.zone)
        val poster = (if (recap != null) tide.ui.screens.front(ui, recap, faces) else tide.ui.screens.front(ui, known, faces, today)).poster
        poster to if (recap != null) tide.ui.tale.scenes(recap, faces, poster) else tide.ui.tale.scenes(known, faces, today, poster)
    }

    /** Every scene at rest, and some on their way. */
    @Test fun tale() {
        val year = listened(400)
        fun real() = Fake(FakeMusic(past = RealPast, recaps = Recaps), listening = listened(0))
        for ((name, fake, period) in listOf<Triple<String, () -> Fake, Period>>(Triple("week", { Fake(listening = year) }, Period.Week), Triple("real-week", ::real, Period.Week), Triple("real-year", ::real, Period.Year))) {
            val scenes = tellingOf(TideUi(fake().graph, FixedClock, kotlinx.coroutines.Dispatchers.Unconfined), period, name.startsWith("real")).second
            val offered = listOf(Period.Week, Period.Year)
            scenes.indices.forEach { i -> render("tale-$name-$i", dark, fake(), { tale = tide.ui.tale.Tale(period, offered, scenes, i) }) }
            if (name == "week") for (look in listOf(small, large, side, tablet, rtl)) scenes.indices.forEach { i -> render("tale-$name-$i", look, fake(), { tale = tide.ui.tale.Tale(period, offered, scenes, i) }) }
            if (name == "real-year") for ((i, steps) in listOf(0 to 12, 1 to 30, 2 to 20, 2 to 32, 3 to 30, 0 to 98)) moving("tale-moving-$i-$steps", steps, fake(), 2400, 50) { tale = tide.ui.tale.Tale(period, offered, scenes, i) }
        }
    }

    /** The pictures that are shared, at their own size, and the page that makes them. */
    @Test fun tidePosters() {
        val year = listened(400)
        fun real() = Fake(FakeMusic(past = RealPast, recaps = Recaps), listening = listened(0))
        val kinds = listOf<Triple<String, () -> Fake, Period>>(
            Triple("week", { Fake(listening = year) }, Period.Week), Triple("year", { Fake(listening = year) }, Period.Year),
            Triple("real-week", ::real, Period.Week), Triple("real-season", ::real, Period.Season), Triple("real-year", ::real, Period.Year),
            Triple("white", { Fake(listening = listened(40, lead = 11)) }, Period.Week), Triple("black", { Fake(listening = listened(40, lead = 3)) }, Period.Week), Triple("hebrew", { Fake(listening = listened(40, lead = 2)) }, Period.Week),
        )
        for ((name, fake, period) in kinds) for (shape in CardShape.entries) {
            val made = fake()
            val poster = posterOf(TideUi(made.graph, FixedClock, kotlinx.coroutines.Dispatchers.Unconfined), period, name.startsWith("real"))
            show("tide-poster-$name", Look(shape.label.lowercase(), shape.pixels.width, shape.pixels.height, 3f), made, {}, null) { ui ->
                CompositionLocalProvider(LocalUi provides ui) { TideTheme(false, null, false) {
                    val first = rememberCardLight(poster.first.url); val second = rememberCardLight(poster.second.url); val covers = rememberRowPictures(poster.rows)
                    if (first != null && second != null && covers != null) TidePoster(poster, shape, first, second, covers)
                } }
            }
        }
        for (look in listOf(dark, small)) render("tide-poster-maker", look, Fake(listening = year), { open(Route.YourTide); poster = posterOf(this, Period.Week, false) })
    }

    /** Thirteen made-up songs from one to another. */
    private val way = run {
        fun song(title: String, artist: String, art: Int, seconds: Int) = tide.model.Track("p$art", title, artist, listOf(tide.model.ArtistRef("UCp$artist", artist)), artworkUrl = "art://$art", durationSeconds = seconds)
        listOf(song("Slow Harbour", "Mira Vale", 0, 214), song("These Quiet Rooms", "Ida Fenn", 101, 187), song("Hold On to Me", "Marlow", 204, 243), song("Winter Signal", "Ada Lisle", 4, 172), song("Lanterns", "Kilo & June", 200, 205),
            song("Only in the Evening", "Lena Roe", 106, 231), song("Salt and Static", "North Arcade", 202, 198), song("לילה לבן", "תחנת לילה", 3, 226), song("Coming Down Slowly", "Teo Lark", 103, 190), song("מכתב מהים", "הגל החמישי", 12, 217), song("רחוב שקט, חלון פתוח", "אור ים", 201, 208), song("Before the Morning", "Nils Amber", 110, 179), song("Understory", "True North", 7, 236), song("Second Floor", "Cass & Co", 102, 201))
    }

    /** From one song to another: where to, looking, folded, on its way open, unfolded, and in the player. */
    @Test fun path() {
        val known = listened(30)
        fun fake(near: suspend (String) -> List<tide.model.Track> = { emptyList() }, fail: MusicError? = null, player: FakePlayer = FakePlayer((3..8).map { Songs.track(it) }), motion: Boolean = false) = Fake(FakeMusic(fail, near = near), listening = known, player = player, settings = Settings(animations = motion))
        fun TideUi.show(songs: List<tide.model.Track>, open: Boolean) { path(songs.first(), songs.last()).adopt(songs); path = tide.ui.path.PathStage(songs.first(), songs.last(), unfolded = open) }
        val thirteen = way.take(13); val eleven = way.take(6) + way.subList(7, 11) + way[12]
        val hebrew = listOf(way[10]) + way.subList(1, 9) + way[9].copy(title = "עוד סיבוב אחד לפני הבוקר שמגיע תמיד מאוחר", artworkUrl = "art://5", videoId = "long")
        for (open in listOf(false, true)) { val name = if (open) "path-unfolded" else "path-folded"
            for (look in all + rtl) render(name, look, fake()) { show(thirteen, open) }
            render("$name-eleven", dark, fake()) { show(eleven, open) }; render("$name-fourteen", dark, fake()) { show(way, open) }
            for (look in listOf(dark, rtl)) render("$name-hebrew", look, fake()) { show(hebrew, open) }
            render("$name-pale", dark, fake()) { show(listOf(way[4]) + way.subList(1, 4) + way.subList(5, 11) + way[10].copy(artworkUrl = "art://203", title = "Kitchen Radio", videoId = "pale"), open) }
        }
        // While it opens, a frame at a time.
        for (steps in listOf(4, 7, 10, 14, 20)) moving("path-moving-$steps", 20 + steps, fake(motion = true), 2340, 16) { show(thirteen, false); scope.launch { kotlinx.coroutines.delay(320); path!!.open = true } }
        for (look in all + rtl) render("path-where", look, fake()) { path = tide.ui.path.PathStage(Songs.track(0)) }
        suspend fun foreign(id: String) = neighbours { if (it == "v0") 30 else 44 }(id.substringBefore(' ')).take(6).map { it.copy(videoId = "${it.videoId} $id", title = "${it.title} $id", artists = emptyList(), artist = "${it.artist} $id") }
        for ((name, rounds) in listOf("begun" to 0, "further" to 4)) for (look in if (rounds == 0) listOf(dark) else listOf(dark, small, side)) { var asked = 0
            render("path-looking-$name", look, fake({ id -> if (asked++ < 2 + rounds && rounds > 0) foreign(id) else { kotlinx.coroutines.CompletableDeferred<Unit>().await(); emptyList() } })) { path = tide.ui.path.PathStage(Songs.track(0), Songs.track(7)) } }
        for (look in all) render("path-apart", look, fake(::foreign)) { path = tide.ui.path.PathStage(Songs.track(0), Songs.track(7)) }
        render("path-offline", dark, fake(fail = MusicError.Offline())) { path = tide.ui.path.PathStage(Songs.track(0), Songs.track(7)) }
        render("path-menu", dark, fake()) { show(thirteen, false); sheet = Sheet.OfPath(thirteen.first(), thirteen.last()) }
        // In the player, and its songs from there.
        for ((name, at) in listOf("start" to 0, "way" to 6, "end" to 12)) for (look in if (at == 6) all + rtl else listOf(dark)) render("path-player-$name", look, fake(player = FakePlayer(thirteen))) { graph.settings.update { it.copy(path = thirteen.map { s -> s.videoId }) }; player.jumpTo(at); playerOpen = true }
        render("path-unfolded-playing", dark, fake(player = FakePlayer(thirteen))) { graph.settings.update { it.copy(path = thirteen.map { s -> s.videoId }) }; player.jumpTo(6); playerOpen = true; show(thirteen, true) }
    }

    @Test fun settings() {
        val full = Look("full", 1080, 5600, 2.75f)
        for (look in listOf(dark, light, large, small, side)) render("settings", look) { open(Route.Settings) }
        render("settings-signed-out", dark, Fake(session = FakeSession(false))) { open(Route.Settings) }
        for (look in listOf(dark, light, full)) { render("settings-look", look) { open(Route.LookSettings) }; render("settings-sound", look) { open(Route.SoundSettings) } }
        render("settings-storage", dark, Fake(downloads = mixed)) { open(Route.StorageSettings) }; render("settings-about", dark) { open(Route.About) }
        for (look in listOf(dark, light)) render("equalizer", look, Fake(settings = Settings(animations = false, audio = AudioSettings(equalizerEnabled = true, equalizerBands = tide.ui.screens.Presets[6].second)))) { open(Route.Equalizer) }
        render("privacy", dark) { open(Route.Privacy) }
        render("licences", dark) { open(Route.Licences) }
    }
}
