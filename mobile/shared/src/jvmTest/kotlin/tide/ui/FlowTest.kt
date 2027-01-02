@file:OptIn(ExperimentalTestApi::class)

package tide.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.unit.dp
import tide.ui.parts.softTop
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.Density
import kotlinx.coroutines.Dispatchers
import okio.Path.Companion.toPath
import tide.Settings
import tide.data.MusicError
import tide.model.Rating
import tide.ui.player.wordSpans
import tide.ui.screens.LoadMore
import tide.ui.state.*
import tide.ui.theme.mainColor
import tide.ui.theme.sizedArt
import kotlin.test.*

/** What a listener does, and what the app then asks for. */
class FlowTest {
    private lateinit var ui: TideUi

    private fun flow(fake: Fake = Fake(player = FakePlayer((0..8).map { Songs.track(it) }, playing = false)), start: TideUi.() -> Unit = {}, steps: ComposeUiTest.(Fake) -> Unit) {
        FakeArt.install()
        ui = TideUi(fake.graph, FixedClock, Dispatchers.Unconfined).apply(start)
        runDesktopComposeUiTest(width = 900, height = 1800) {
            setContent { CompositionLocalProvider(androidx.compose.ui.platform.LocalDensity provides Density(2f)) { TideApp(ui) } }
            waitForIdle()
            steps(fake)
        }
    }

    private fun ComposeUiTest.press(label: String) { onAllNodesWithContentDescription(label).onLast().performClick(); waitForIdle() }
    /** The player asks for the words of a song only once it has stayed for a moment. */
    private fun ComposeUiTest.wordsArrive() { mainClock.advanceTimeBy(1_000); waitForIdle() }
    private fun ComposeUiTest.tap(text: String) { onAllNodesWithText(text).onLast().performClick(); waitForIdle() }

    @Test fun playerOpensAndBackClosesOneThingAtATime() = flow {
        onNodeWithText("Slow Harbour").performClick(); waitForIdle()
        assertTrue(ui.playerOpen)
        wordsArrive(); press("Lyrics"); assertEquals(PlayerPanel.Lyrics, ui.panel)
        press("Options for Slow Harbour"); assertNotNull(ui.sheet)
        assertTrue(ui.back()); assertNull(ui.sheet)
        ui.back(); assertEquals(PlayerPanel.Art, ui.panel)
        ui.back(); waitForIdle(); assertFalse(ui.playerOpen)
        assertFalse(ui.canGoBack, "Home with nothing over it leaves back to the system")
    }

    @Test fun miniPlayerDragsOpenAndPlayerDragsShut() = flow { fake ->
        onAllNodesWithText("Mira Vale").onLast().performTouchInput { swipe(center, center.copy(y = center.y - 900f), 300) }; waitForIdle()
        assertTrue(ui.playerOpen)
        onNodeWithContentDescription("Close the player").performTouchInput { swipe(center, center.copy(y = center.y + 900f), 300) }; waitForIdle()
        assertFalse(ui.playerOpen)
        assertEquals(emptyList(), fake.player.calls)
    }

    @Test fun aCardThatWasOnlyNudgedGoesBackToItsPlace() = flow {
        repeat(4) { i ->
            onAllNodesWithText("Mira Vale").onLast().performTouchInput { down(center); repeat(6) { moveBy(androidx.compose.ui.geometry.Offset(if (i % 2 == 0) 0f else 9f, -14f), 40) }; up() }; waitForIdle()
            assertFalse(ui.playerOpen); onNodeWithContentDescription("Close the player").assertDoesNotExist()
        }
    }

    @Test fun lyricsSwipeDownToThePlayer() = flow(start = { playerOpen = true; panel = PlayerPanel.Lyrics }) {
        fun swipeBy(y: Float) { onRoot().performTouchInput { swipe(center, center.copy(y = center.y + y), 300) }; waitForIdle() }
        onNodeWithContentDescription("Close the lyrics").performTouchInput { swipe(center, center.copy(y = center.y + 900f), 300) }; waitForIdle()
        assertEquals(PlayerPanel.Art, ui.panel); assertTrue(ui.playerOpen, "Only the lyrics close")
        ui.panel = PlayerPanel.Lyrics; waitForIdle()
        // In the middle of a song the words scroll back, whether or not anyone had begun to read.
        swipeBy(250f); assertEquals(PlayerPanel.Lyrics, ui.panel); onNodeWithText("Follow the song").assertExists()
        swipeBy(-700f); assertEquals(PlayerPanel.Lyrics, ui.panel)
        repeat(12) { if (ui.panel == PlayerPanel.Lyrics) swipeBy(700f) }
        assertEquals(PlayerPanel.Art, ui.panel, "From the first line there is nowhere else to go"); assertTrue(ui.playerOpen)
    }

    private val record = Settings(animations = false, record = true)
    private fun queued() = FakePlayer((0..8).map { Songs.track(it) }, playing = false)
    private fun ComposeUiTest.disc() = onAllNodesWithTag("Record", useUnmergedTree = true)[0]
    /** A finger on the record's edge, [from] degrees clockwise from three o'clock, that goes round by [by], [step] at a time. */
    private fun ComposeUiTest.goRound(from: Int, by: Int, step: Int = 10, letGo: Boolean = false) {
        fun TouchInjectionScope.edge(degrees: Int) = center + androidx.compose.ui.geometry.Offset(kotlin.math.cos(degrees * kotlin.math.PI / 180).toFloat(), kotlin.math.sin(degrees * kotlin.math.PI / 180).toFloat()) * (width * .42f)
        // A long first step would cut across the record, and that pushes it.
        disc().performTouchInput { down(edge(from)); moveTo(edge(from + if (by > 0) 10 else -10)); for (i in 1..kotlin.math.abs(by) / step) moveTo(edge(from + if (by > 0) i * step else -i * step)); if (letGo) up() }
        waitForIdle()
    }

    @Test fun theCoverIsARecordOnlyWhereSettingsSaySo() = flow(start = { playerOpen = true }) { fake ->
        onAllNodesWithTag("Record", useUnmergedTree = true).assertCountEquals(0)
        ui.playerOpen = false; ui.open(Route.LookSettings); waitForIdle()
        onNodeWithText("Cover as a record").performScrollTo().performClick(); waitForIdle(); assertTrue(fake.settings.settings.value.record)
        ui.playerOpen = true; waitForIdle(); disc().assertExists()
        fake.settings.update { it.copy(record = false) }; waitForIdle(); onAllNodesWithTag("Record", useUnmergedTree = true).assertCountEquals(0)
        assertTrue(fake.player.calls.isEmpty()); assertTrue(ui.playerOpen)
    }

    @Test fun turningTheRecordMovesTheSongWhenTheFingerLetsGo() = flow(Fake(player = queued(), settings = record), { playerOpen = true }) { fake ->
        val before = ui.position()
        goRound(0, 180)
        val there = ui.position()
        // Ten turns are the whole song, so half a turn is a twentieth of it.
        assertTrue(there - before in 6_500..8_500, "Clockwise is forwards: $before to $there")
        assertTrue(fake.player.calls.isEmpty(), "The song itself waits for the finger")
        onNodeWithText(time(there), useUnmergedTree = true).assertExists()
        disc().performTouchInput { up() }; waitForIdle()
        assertEquals(listOf("seek $there"), fake.player.calls); assertEquals(there, ui.position()); assertNull(ui.scrubbed.value)
        goRound(180, -180); disc().performTouchInput { up() }; waitForIdle()
        assertTrue(ui.position() < there - 6_500, "And back: ${ui.position()}")
        assertTrue(ui.playerOpen); assertEquals(0, ui.queue.value.index)
    }

    @Test fun theRecordStopsAtBothEndsOfTheSong() = flow(Fake(player = queued(), settings = record), { playerOpen = true }) { fake ->
        goRound(0, -360 * 6, 120); assertEquals(0, ui.position()); disc().performTouchInput { up() }; waitForIdle()
        goRound(0, 360 * 11, 120); disc().performTouchInput { up() }; waitForIdle()
        assertEquals(listOf("seek 0", "seek 167000"), fake.player.calls, "Never into the next song")
    }

    @Test fun aRecordPushedAsideMakesRoomForTheNext() = flow(Fake(player = queued(), settings = record), { playerOpen = true }) { fake ->
        disc().performTouchInput { swipe(centerRight.copy(x = width * .9f), centerLeft, 200) }; waitForIdle()
        assertEquals(listOf("jumpTo 1"), fake.player.calls); assertTrue(ui.playerOpen)
        disc().assertExists()
    }

    @Test fun theRecordLetsThePlayerBePulledDown() = flow(Fake(player = queued(), settings = record), { playerOpen = true }) { fake ->
        disc().performTouchInput { swipe(center, center.copy(y = center.y + 700f), 200) }; waitForIdle()
        assertFalse(ui.playerOpen); assertTrue(fake.player.calls.isEmpty())
    }

    @Test fun aFlickCarriesTheRecordOn() = flow(Fake(player = queued(), settings = record.copy(animations = true)), { playerOpen = true }) { fake ->
        val before = ui.position()
        goRound(0, 90, letGo = true)
        // The finger itself went a quarter of a turn, which is just over four seconds.
        assertTrue(ui.position() > before + 6_000, "$before to ${ui.position()}")
        assertEquals(listOf("seek ${ui.position()}"), fake.player.calls, "The song is moved once, when it has come to rest")
    }

    @Test fun aSongThatBeginsUnderTheFingerIsLeftAlone() = flow(Fake(player = queued(), settings = record), { playerOpen = true }) { fake ->
        goRound(0, 90); fake.player.next(); waitForIdle()
        assertNull(ui.scrubbed.value)
        onRoot().performTouchInput { up() }; waitForIdle()
        assertEquals(listOf("next"), fake.player.calls); assertNull(ui.scrubbed.value)
    }

    @Test fun aHeldLineBecomesAPicture() = flow(start = { playerOpen = true; panel = PlayerPanel.Lyrics }) { fake ->
        onNodeWithText("All the lights are leaning on the sea").performTouchInput { longClick() }; waitForIdle()
        assertEquals(4..4, ui.lyricDraft?.chosen)
        assertTrue(fake.player.calls.isEmpty(), "Holding a line must not seek: ${fake.player.calls}")
        tap("Nothing here is asking much of me"); assertEquals(4..5, ui.lyricDraft?.chosen)
        onNodeWithContentDescription("Picture with the words: All the lights are leaning on the sea, Nothing here is asking much of me").assertExists()
        tap("All the lights are leaning on the sea"); assertEquals(5..5, ui.lyricDraft?.chosen)
        tap("Share picture")
        val story = fake.platform.pictures.single()
        assertEquals(1080 to 1920, story.width to story.height)
        val seen = story.toPixelMap()
        assertTrue((0 until 1080 step 3).any { x -> (600 until 1400 step 3).any { y -> seen[x, y].run { red > .9f && green > .9f && blue > .9f } } }, "The words are on it")
        for ((x, y) in listOf(2 to 2, 1077 to 2, 2 to 1917, 1077 to 1917)) assertEquals(1f, seen[x, y].alpha, "The picture reaches its corners")
        tap("Square"); tap("Cover"); tap("Share picture")
        fake.platform.pictures.last().let { assertEquals(1080 to 1080, it.width to it.height) }
        assertTrue(ui.back()); waitForIdle()
        assertNull(ui.lyricDraft); assertEquals(PlayerPanel.Lyrics, ui.panel, "Back returns to the words")
        onNodeWithText("All the lights are leaning on the sea").performClick(); waitForIdle()
        assertEquals("seek 90000", fake.player.calls.first { it.startsWith("seek") }, "A tap still seeks")
    }

    @Test fun linesWithoutTimesAreSharedToo() = flow(Fake(FakeMusic(timed = "none"), player = FakePlayer(listOf(Songs.track(0)), playing = false)), { playerOpen = true; panel = PlayerPanel.Lyrics }) { fake ->
        onNodeWithText("Every boat was turning slowly round").performClick(); waitForIdle()
        assertTrue(fake.player.calls.isEmpty()); assertNull(ui.lyricDraft)
        onNodeWithText("Every boat was turning slowly round").performTouchInput { longClick() }; waitForIdle()
        assertEquals(1..1, ui.lyricDraft?.chosen)
    }

    @Test fun theSongMenuSharesTheLineBeingSung() = flow { fake ->
        ui.sheet = Sheet.Song(Songs.track(0)); waitForIdle(); tap("Share lyrics")
        assertNull(ui.sheet); assertEquals(3..3, ui.lyricDraft?.chosen)
        press("Close the picture"); assertNull(ui.lyricDraft)
        // A song that isn't playing has no line of its own, so it starts at the first.
        ui.sheet = Sheet.Song(Songs.track(2)); waitForIdle(); tap("Share lyrics")
        assertEquals(0..0, ui.lyricDraft?.chosen); assertTrue(fake.player.calls.isEmpty())
    }

    @Test fun chosenLinesStayTogether() {
        assertEquals(3..4, (3..3).tapped(4)); assertEquals(2..3, (3..3).tapped(2)); assertEquals(3..6, (3..3).tapped(6))
        assertEquals(4..7, (3..6).tapped(7), "A fifth line pushes the first out"); assertEquals(2..5, (3..6).tapped(2)); assertEquals(20..20, (3..6).tapped(20))
        assertEquals(4..6, (3..6).tapped(3)); assertEquals(3..5, (3..6).tapped(6)); assertEquals(5..6, (3..6).tapped(4)); assertEquals(3..3, (3..3).tapped(3), "One line always stays")
    }

    @Test fun rowsOfAPictureAreEvenAndEndAtAPause() {
        val no = List(5) { false }
        assertEquals(listOf(3), tide.ui.card.breaks(listOf(1f, 1f, 1f, 1f, 2f), no, 0f, 2, 10f), "No lost last word")
        assertEquals(listOf(2), tide.ui.card.breaks(List(5) { 1f }, listOf(false, true, false, false, false), 0f, 2, 10f), "After the comma")
        assertEquals(listOf(2, 4), tide.ui.card.breaks(List(6) { 1f }, List(6) { false }, 0f, 3, 2f))
        assertNull(tide.ui.card.breaks(List(5) { 1f }, no, 0f, 2, 2f), "Too many words for the rows")
    }

    @Test fun aPartOfALongLineSharesTheWholeLine() {
        val long = "Slow harbour, hold me while the evening falls"
        val shown = tide.ui.player.splitLine(Songs.lyrics.lines[3], 84_000) { it.length <= 40 }
        assertEquals(2, shown.size)
        shown.forEach { part -> assertEquals(long, Songs.lyrics.spoken()[Songs.lyrics.placeOf(part, 99)].text) }
        // A chorus comes round again: it has to be the one that was held.
        val twice = tide.model.Lyrics(listOf("Oh, the sea" to 0L, "And away" to 5_000L, "Oh, the sea" to 10_000L).map { (t, at) -> tide.model.LyricLine(t, at) }, true, "")
        assertEquals(0, twice.placeOf(twice.lines[0], 0)); assertEquals(2, twice.placeOf(twice.lines[2], 2))
    }

    @Test fun aSwipeOrATapPutsTheKeyboardAway() = flow(start = { select(Tab.Search) }) {
        val field = onNodeWithContentDescription("Songs, artists, albums")
        field.performClick(); waitForIdle(); field.assertIsFocused()
        onRoot().performTouchInput { swipe(center, center.copy(y = center.y + 300f), 200) }; waitForIdle()
        field.assertIsNotFocused()
        field.performClick(); waitForIdle(); field.assertIsFocused()
        onNodeWithText("Search").performTouchInput { click(centerRight) }; waitForIdle()
        field.assertIsNotFocused(); assertEquals(Tab.Search, ui.tab)
    }

    @Test fun homeShowsLastTimesPageWithoutAConnection() {
        val files = okio.fakefilesystem.FakeFileSystem()
        val store = tide.data.PageStore(files, "/pages".toPath(), Dispatchers.Unconfined)
        val old = tide.data.SavedHome(listOf(tide.model.Shelf("Kept from yesterday", listOf(Songs.card(tide.model.CardKind.Album, 1)))))
        val music = FakeMusic(MusicError.Offline())
        flow(Fake(music, pages = store), { kotlinx.coroutines.runBlocking { store.keepHome(who!!, old) } }) {
            onNodeWithText("Kept from yesterday").assertExists()
            music.fail = null
            // Nobody scrolls down to the row that says so; the page sees to it.
            mainClock.advanceTimeBy(5_000); waitForIdle()
            assertFalse(ui.home.shelves.stale); onNodeWithText("Kept from yesterday").assertDoesNotExist()
            kotlinx.coroutines.runBlocking { ui.graph.session.signOut() }; waitForIdle()
            assertFalse(files.exists("/pages".toPath()), "Nothing stays after signing out")
        }
    }

    @Test fun shortPagesKeepComingWhileTheEndIsNear() = runDesktopComposeUiTest(width = 400, height = 800) {
        val scope = kotlinx.coroutines.CoroutineScope(Dispatchers.Unconfined)
        // One small row a page: nothing ever scrolls, and the end stays in sight until the last page.
        val pager = Pager<Int>(scope) { from -> val at = from?.toInt() ?: 0; tide.model.Page(listOf(at), if (at < 9) "${at + 1}" else null) }
        pager.ensure()
        setContent {
            val list = androidx.compose.foundation.lazy.rememberLazyListState()
            list.LoadMore(pager)
            androidx.compose.foundation.lazy.LazyColumn(state = list) { items(pager.items.size) { androidx.compose.material3.Text("row $it") } }
        }
        waitForIdle()
        assertEquals((0..9).toList(), pager.items)
    }

    @Test fun thePageTopFillsTheGapOfABounce() = runDesktopComposeUiTest(width = 200, height = 400) {
        setContent {
            tide.ui.theme.TideTheme(false, null, false) { CompositionLocalProvider(tide.ui.parts.LocalEdges provides tide.ui.parts.Edges(24.dp, 0.dp, 16.dp)) {
                // As far down as an iPhone's bounce would have it.
                androidx.compose.foundation.layout.Box(Modifier.fillMaxSize().background(Color.Blue).padding(top = 100.dp)) {
                    androidx.compose.foundation.layout.Box(Modifier.fillMaxSize().softTop(null, Color.Red, 200.dp))
                }
            } }
        }
        waitForIdle()
        val seen = onRoot().captureToImage().toPixelMap()
        // The colour thins out on its way down, so only mostly red; without it these would be plain blue.
        for (y in listOf(2, 50, 98)) assertTrue(seen[100, y].red > .5f, "at $y: ${seen[100, y]}")
    }

    @Test fun aKeptPageGivesWayPieceByPiece() = kotlinx.coroutines.test.runTest {
        val pages = mapOf(null to tide.model.Page(listOf("a", "x"), "2"), "2" to tide.model.Page(listOf("c", "y"), "3"), "3" to tide.model.Page(listOf("z"), null))
        val pager = Pager<String>(this, same = { it }) { pages.getValue(it) }
        pager.show(listOf("a", "b", "c", "d", "e"))
        pager.reload().join()
        assertEquals(listOf("a", "x", "c", "d", "e"), pager.items); assertEquals(3, pager.kept)
        pager.more(); testScheduler.advanceUntilIdle()
        assertEquals(listOf("a", "x", "c", "y", "e"), pager.items)
        pager.more(); testScheduler.advanceUntilIdle()
        assertEquals(listOf("a", "x", "c", "y", "z"), pager.items); assertEquals(0, pager.kept)
    }

    @Test fun aRecapIsRememberedOnDaysYouTubeDoesNotShowIt() = kotlinx.coroutines.test.runTest {
        val store = tide.data.PageStore(okio.fakefilesystem.FakeFileSystem(), "/pages".toPath(), Dispatchers.Unconfined)
        val autumn = Songs.playlists[0].copy(id = "PLautumn", title = "September-November Recap '26", subtitle = "YouTube Music"); val year = autumn.copy(id = "PLyear", title = "2026 Recap")
        assertEquals(emptyList(), store.recaps("7"))
        store.sawRecaps("7", listOf(autumn)); store.sawRecaps("7", listOf(year)); store.sawRecaps("7", emptyList())
        assertEquals(listOf("PLyear", "PLautumn"), store.recaps("7").map { it.id }); assertEquals(emptyList(), store.recaps("8"))
        // Opening many pages since makes no difference.
        for (i in 0..90) store.keep("7", "list", "PL$i", kotlinx.serialization.serializer<String>(), "x")
        assertEquals(2, store.recaps("7").size)
    }

    @Test fun aPlaylistIsThereAtOnceTheSecondTime() {
        val store = tide.data.PageStore(okio.fakefilesystem.FakeFileSystem(), "/pages".toPath(), Dispatchers.Unconfined)
        val list = Songs.playlists[0]
        flow(Fake(pages = store)) { ui.open(Route.Playlist(list)); waitForIdle(); assertFalse(ui.playlist(list).page.stale) }
        val music = FakeMusic(MusicError.Offline())
        flow(Fake(music, pages = store)) { fake ->
            ui.open(Route.Playlist(list)); waitForIdle()
            val model = ui.playlist(list)
            assertTrue(model.page.stale); assertTrue(model.tracks.items.isNotEmpty())
            assertEquals(false, model.page.value?.owned, "Nothing can be edited until the real list is there")
            fake.player.calls.clear()
            ui.act("") { model.play() }; waitForIdle()
            assertTrue(fake.player.calls.first().startsWith("play"), fake.player.calls.toString())
            music.fail = null; model.ensure(); waitForIdle()
            assertFalse(model.page.stale); assertFalse(model.tracks.stale)
        }
    }

    @Test fun closingTheStarCardIsForGood() = flow { fake ->
        ui.askStar(); waitForIdle()
        press("Close and never show this again")
        assertFalse(ui.askingStar); assertTrue(fake.settings.settings.value.starAnswered)
        assertTrue("won't ask again" in ui.message!!.text)
        assertTrue(fake.platform.calls.isEmpty())
    }

    @Test fun theStarWaitsForSomeoneWhoKeepsComingBack() {
        val day = 24 * 60 * 60_000L
        val regular = tide.Settings(launches = tide.ui.state.STAR_AFTER_LAUNCHES, firstOpenedMs = day)
        assertTrue(tide.ui.state.starDue(regular, 9 * day))
        assertFalse(tide.ui.state.starDue(regular, 3 * day))
        assertFalse(tide.ui.state.starDue(regular.copy(launches = 4), 9 * day))
        assertFalse(tide.ui.state.starDue(regular.copy(starAnswered = true), 9 * day))
    }

    @Test fun aPageThatRepeatsTheLastOneDoesNotRepeatItsCards() = kotlinx.coroutines.test.runTest {
        val pages = mapOf(null to tide.model.Page(listOf("a", "b"), "2"), "2" to tide.model.Page(listOf("b", "c"), null))
        val pager = tide.ui.state.Pager<String>(this, { it }) { pages.getValue(it) }
        pager.reload().join()
        assertEquals(listOf("a", "b", "c"), pager.all())
    }

    @Test fun aResetLoaderNeverHearsTheOldAnswer() = kotlinx.coroutines.test.runTest {
        val loader = tide.ui.state.Loader<String>(this) { kotlinx.coroutines.delay(50); "theirs" }
        loader.ensure(); testScheduler.advanceTimeBy(10)
        loader.reset(); testScheduler.advanceUntilIdle()
        assertNull(loader.value); assertFalse(loader.loading)
    }

    @Test fun pinsComeFirstOnHomeAndBelongToTheAccount() = flow { fake ->
        val card = Songs.card(tide.model.CardKind.Album, 3)
        ui.pin(card, true); waitForIdle()
        assertTrue(ui.isPinned(card)); assertEquals(listOf(card), ui.pins(fake.settings.settings.value))
        ui.pin(card, false); assertFalse(ui.isPinned(card))
    }

    private fun ComposeUiTest.scrollTo(text: String) { onAllNodes(hasScrollToNodeAction()).onFirst().performScrollToNode(hasText(text)); waitForIdle() }

    /** Brings something on a long page into it and presses it, wherever it then lies: the tabs hover over the foot of the page. */
    private fun ComposeUiTest.pressOnPage(what: SemanticsMatcher) {
        onAllNodes(hasScrollToNodeAction()).onFirst().performScrollToNode(what); waitForIdle()
        onAllNodes(what and hasClickAction()).onFirst().performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick); waitForIdle()
    }

    @Test fun yourTideOpensFromTheAccountAndPlaysWhatItLists() = flow(Fake(listening = listened(40))) { fake ->
        ui.sheet = Sheet.Accounts; waitForIdle(); tap("Your tide")
        assertEquals(Route.YourTide, ui.route); assertNull(ui.sheet)
        // It is told first, and the page with the numbers lies under it. The clock of these tests stands in January.
        assertEquals(Period.Year, ui.tale?.period); ui.back(); waitForIdle(); assertNull(ui.tale)
        ui.pickTide(Period.Week); waitForIdle(); assertNull(ui.tale, "It begins by itself only once")
        val store = ui.graph.listening!!
        fun top(span: tide.data.Span) = kotlinx.coroutines.runBlocking { store.tide(ui.who!!, span, NOW, FixedClock.zone) }
        val week = top(tide.data.Span.Week)
        onNodeWithContentDescription("${spokenLength(week.seconds)} of listening").assertExists()
        pressOnPage(hasContentDescription("Friday 15 January", substring = true))
        onNodeWithText("Friday 15 January", useUnmergedTree = true).assertExists()
        pressOnPage(hasContentDescription("Play my top songs"))
        assertEquals("play ${week.songs.size.coerceAtMost(25)} 0 Your top songs null false", fake.player.calls.last())
        assertEquals(week.songs.first().track.videoId, ui.currentId.value)
        pressOnPage(hasText(week.songs[2].track.title))
        assertTrue(" 2 Your top songs" in fake.player.calls.last(), fake.player.calls.last())
        scrollTo("Top artists"); pressOnPage(hasText(week.artists[1].artist.name) and hasText(heardLength(week.artists[1].seconds)))
        assertEquals("artist ${week.artists[1].artist.id}", ui.route.key)
        // The photos of the first three were asked for once each, and are remembered.
        val asked = week.artists.take(3).map { "artist ${it.artist.id}" }
        assertEquals(asked.toSet(), fake.music.calls.filter { it in asked }.toSet()); assertTrue(kotlinx.coroutines.runBlocking { store.faces(ui.who!!) }.keys.containsAll(week.artists.take(3).map { it.artist.id }))
        ui.back(); waitForIdle(); assertEquals(1, fake.music.calls.count { it == asked[0] })
        ui.tidePeriod = Period.Month; waitForIdle()
        onAllNodes(hasScrollToNodeAction()).onFirst().performScrollToIndex(0); waitForIdle()
        onNodeWithContentDescription("${spokenLength(top(tide.data.Span.Month).seconds)} of listening").assertExists()
    }

    @Test fun yourTideWorksWithoutAnAccountAndCanBeDeleted() = flow(Fake(session = FakeSession(false), player = FakePlayer(), listening = listened(5, null)), { select(Tab.Library); library.section = LibrarySection.History }) {
        tap("Your tide"); assertEquals(Route.YourTide, ui.route); if (ui.tale != null) ui.back(); waitForIdle()
        scrollTo("Delete your listening"); tap("Delete your listening")
        assertEquals(Sheet.ForgetListening, ui.sheet); tap("Delete")
        onNodeWithText("It starts with a song").assertExists()
        assertTrue(kotlinx.coroutines.runBlocking { ui.graph.listening!!.plays("guest") }.isEmpty())
    }

    @Test fun yourTideCanBeTurnedOffAndOnAgain() = flow(Fake(listening = listened(0)), { open(Route.SoundSettings) }) { fake ->
        // Further than the row itself: the tabs hover over the foot of the page.
        onNodeWithText("Find more timed lyrics").performScrollTo(); onNodeWithText("Count what I play").performClick(); waitForIdle()
        assertFalse(fake.settings.settings.value.keepListening)
        ui.open(Route.YourTide); waitForIdle()
        onNodeWithText("Counting is off").assertExists(); tap("Turn on")
        assertTrue(fake.settings.settings.value.keepListening); onNodeWithText("It starts with a song").assertDoesNotExist()
        assertEquals(1, fake.music.calls.count { it == "history" }, "With counting on again, the first filling comes")
    }

    private fun kept(who: String? = ui.who) = kotlinx.coroutines.runBlocking { ui.graph.listening!!.plays(who ?: "guest") }

    @Test fun yourTideBeginsWithTheAccountsHistoryOnce() = flow(Fake(FakeMusic(past = TunesPast), listening = listened(0)), { open(Route.YourTide) }) { fake ->
        assertEquals(TunesPast.sumOf { it.second.size }, kept().size); assertTrue(kept().all { it.days != null })
        onNodeWithText("It starts with a song").assertDoesNotExist()
        ui.back(); waitForIdle(); ui.open(Route.YourTide); waitForIdle()
        assertEquals(1, fake.music.calls.count { it == "history" })
        // Another account gets its own, and the first keeps what it had.
        val first = ui.who
        kotlinx.coroutines.runBlocking { fake.session.switchTo(fake.session.accounts()[1]) }; waitForIdle()
        assertNotEquals(first, ui.who); assertEquals(2, fake.music.calls.count { it == "history" }); assertEquals(kept(first).size, kept().size)
        // Deleted is deleted, until it is asked for.
        ui.forgetListening(); waitForIdle(); ui.back(); waitForIdle(); ui.open(Route.YourTide); waitForIdle()
        assertTrue(kept().isEmpty()); assertEquals(2, fake.music.calls.count { it == "history" }); assertTrue(kept(first).isNotEmpty())
        tap("Use my YouTube Music history"); assertTrue(kept().isNotEmpty())
    }

    @Test fun aRealHistoryMakesNoChartsOfSongsHeardOnce() = flow(Fake(FakeMusic(past = RealPast, recaps = Recaps), listening = listened(0)), { home.ensure(); open(Route.YourTide) }) { fake ->
        onNodeWithContentDescription("175 songs").assertExists() // The eighth day is not of this week.
        onNodeWithText("Top song").assertDoesNotExist(); onNodeWithText("1 play", substring = true).assertDoesNotExist()
        scrollTo("Lately"); onNodeWithText("Top songs").assertDoesNotExist()
        assertTrue(fake.music.calls.none { it.startsWith("playlist RC") }, "No recap is about a week")
        ui.tidePeriod = Period.Month; waitForIdle(); onNodeWithContentDescription("175 songs").assertExists() // A month would only repeat the week.
        onNodeWithText("Month").assertDoesNotExist()
        ui.tidePeriod = Period.Year; waitForIdle()
        // The year's own recap, opened once; never the other three.
        assertEquals(listOf("playlist RC"), fake.music.calls.filter { it.startsWith("playlist RC") })
        onAllNodes(hasScrollToNodeAction()).onFirst().performScrollToIndex(0); waitForIdle()
        onNodeWithContentDescription("The year 2026").assertExists(); onNodeWithContentDescription("Number one, top song").assertExists(); onNodeWithContentDescription("Number one, top artist").assertExists()
        tap("Season"); onNodeWithContentDescription("September to November 2026").assertExists()
        assertEquals(listOf("playlist RC", "playlist RCx"), fake.music.calls.filter { it.startsWith("playlist RC") })
        ui.tidePeriod = Period.Year; waitForIdle(); ui.back(); waitForIdle(); ui.open(Route.YourTide); waitForIdle()
        assertEquals(2, fake.music.calls.count { it.startsWith("playlist RC") }, "Both are kept")
    }

    @Test fun theStoryGoesForwardAndBackAndEndsInAPicture() = flow(Fake(listening = listened(40)), { open(Route.YourTide); pickTide(Period.Week) }) { fake ->
        pressOnPage(hasText("Play the story"))
        val scenes = ui.tale!!.scenes
        onNodeWithText("You listened for", substring = true, useUnmergedTree = true).assertDoesNotExist()
        fun side(part: Float) { onAllNodes(isRoot()).onFirst().performTouchInput { click(androidx.compose.ui.geometry.Offset(width * part, height * .22f)) }; waitForIdle() }
        side(.8f); onNodeWithContentDescription("You listened for", substring = true).assertExists()
        side(.1f); onNodeWithContentDescription("You listened for", substring = true).assertDoesNotExist()
        side(.1f); assertNotNull(ui.tale, "Before the first there is nothing")
        repeat(scenes.size + 2) { side(.8f) }
        tap("Share picture"); waitUntil(timeoutMillis = 5_000) { fake.platform.pictures.isNotEmpty() }
        tap("See all the numbers"); assertNull(ui.tale); assertEquals(Route.YourTide, ui.route)
        pressOnPage(hasText("Play the story")); press("Close the story"); assertNull(ui.tale)
    }

    private fun aPath() = Fake(FakeMusic(near = neighbours { if (it == "v0") 30 else 44 }), player = FakePlayer((0..8).map { Songs.track(it) }, playing = false))

    @Test fun aPathLeadsFromASongsMenuToAnother() = flow(aPath()) { fake ->
        ui.sheet = Sheet.Song(Songs.track(0)); waitForIdle(); onNodeWithText("Path to another song").performScrollTo(); tap("Path to another song")
        assertNull(ui.sheet); onNodeWithText("Where to?").assertExists()
        onNodeWithContentDescription("Any song").performTextInput("harbour"); onNodeWithContentDescription("Any song").performImeAction(); waitForIdle()
        onNodeWithContentDescription("Still Here, True North").performScrollTo().performClick(); waitForIdle()
        val songs = ui.path(Songs.track(0), Songs.track(7)).songs
        assertTrue(songs.size in 6..14); assertEquals("v0", songs.first().videoId); assertEquals("v7", songs.last().videoId)
        press("More for this path"); tap("Save as playlist"); assertTrue("create Slow Harbour to Still Here ${songs.map { it.videoId }}" in fake.music.calls)
        tap("Play"); assertEquals("play ${songs.size} 0 Slow Harbour to Still Here null false", fake.player.calls.last())
        assertNull(ui.path); assertTrue(ui.playerOpen, "The normal player")
    }

    /** Opens the path between two songs without the question. */
    private fun ComposeUiTest.path(): List<tide.model.Track> { ui.path = tide.ui.path.PathStage(Songs.track(0), Songs.track(7)); waitForIdle(); return ui.path(Songs.track(0), Songs.track(7)).songs }
    private fun folded(songs: List<tide.model.Track>) = "Show the ${songs.size - 2} songs between"

    @Test fun theStripesUnfoldWithATapAndWithTheFinger() = flow(aPath()) { fake ->
        val songs = path()
        fun third() = onNodeWithContentDescription("Song 3 of ${songs.size}", substring = true)
        third().assertDoesNotExist(); press(folded(songs)); assertTrue(ui.path!!.open); third().assertIsDisplayed()
        // Back folds them, and only then leaves.
        ui.back(); waitForIdle(); assertFalse(ui.path!!.open); third().assertDoesNotExist()
        onNodeWithContentDescription(folded(songs)).performTouchInput { swipe(center, center.copy(y = center.y + 500f), 250) }; waitForIdle(); assertTrue(ui.path!!.open, "A pull opens them")
        third().performTouchInput { swipe(center, center.copy(y = center.y + 500f), 250) }; waitForIdle(); assertFalse(ui.path!!.open, "And the same pull folds them")
        onNodeWithContentDescription(folded(songs)).performTouchInput { swipe(center, center.copy(y = center.y - 500f), 250) }; waitForIdle(); assertTrue(ui.path!!.open, "Either way")
        ui.back(); waitForIdle()
        onNodeWithContentDescription(folded(songs)).performTouchInput { swipe(center, center.copy(y = center.y + 30f), 400) }; waitForIdle(); assertFalse(ui.path!!.open, "A nudge springs back")
        onRoot().performTouchInput { swipe(topCenter.copy(y = 200f), topCenter.copy(y = 1200f), 200) }; waitForIdle(); assertNull(ui.path, "A swipe down elsewhere closes it")
        assertTrue(fake.player.calls.none { it.startsWith("play") })
    }

    @Test fun theMovementCanBeCaughtAnywhere() = flow(aPath()) { fake ->
        val songs = path()
        // From here on the test moves the clock itself.
        mainClock.autoAdvance = false; fake.settings.update { it.copy(animations = true) }; mainClock.advanceTimeBy(600)
        val stripes = onNodeWithContentDescription(folded(songs)); val start = stripes.fetchSemanticsNode().boundsInRoot.top
        fun edge() = stripes.fetchSemanticsNode().boundsInRoot.top
        stripes.performClick(); mainClock.advanceTimeBy(120); val early = edge(); mainClock.advanceTimeBy(100); val later = edge()
        assertTrue(later < early && early < start + 40f, "On its way up: $start, $early, $later")
        // Back while it is still opening: it turns round from where it is, without a jump.
        ui.back(); mainClock.advanceTimeByFrame(); mainClock.advanceTimeByFrame()
        mainClock.advanceTimeBy(3_000)
        assertFalse(ui.path!!.open); assertEquals(start, onNodeWithContentDescription(folded(songs)).fetchSemanticsNode().boundsInRoot.top, 1f, "All the way home")
        // And a finger that takes hold of it in the middle has the last word.
        onNodeWithContentDescription(folded(songs)).performClick(); mainClock.advanceTimeBy(120)
        onRoot().performTouchInput { down(center); repeat(12) { moveBy(androidx.compose.ui.geometry.Offset(0f, 60f)) }; up() }
        mainClock.advanceTimeBy(3_000)
        if (ui.path!!.open) assertTrue(onNodeWithContentDescription("Song 2 of ${songs.size}", substring = true).fetchSemanticsNode().boundsInRoot.top < start - 100f) else assertEquals(start, onNodeWithContentDescription(folded(songs)).fetchSemanticsNode().boundsInRoot.top, 1f)
    }

    @Test fun anotherWayChangesTheStripesInPlace() = flow(aPath()) {
        val first = path(); press("More for this path"); tap("Another way"); waitForIdle()
        val second = ui.path(Songs.track(0), Songs.track(7)).songs
        assertEquals(first.first(), second.first()); assertEquals(first.last(), second.last()); onNodeWithContentDescription(folded(second)).assertIsDisplayed()
        press(folded(second)); onNodeWithContentDescription("Song 2 of ${second.size}", substring = true).assertIsDisplayed()
    }

    @Test fun aBandPlaysFromThereAndThePlayerKnowsTheWay() = flow(aPath()) { fake ->
        val songs = path(); press(folded(songs))
        onNodeWithContentDescription("Song 3 of ${songs.size}", substring = true).performTouchInput { longClick() }; waitForIdle(); assertEquals(Sheet.Song(songs[2]), ui.sheet); ui.back(); waitForIdle()
        onNodeWithContentDescription("Song 3 of ${songs.size}", substring = true).performClick(); waitForIdle()
        assertEquals("play ${songs.size} 2 Slow Harbour to Still Here null false", fake.player.calls.last()); assertNull(ui.path); assertTrue(ui.playerOpen)
        fun strip(words: String) = onNodeWithContentDescription("Your path. $words", substring = true)
        strip("${songs.size - 3} songs until Still Here").assertExists()
        // From the strip to its songs, and to another of them without starting over.
        strip("").performClick(); waitForIdle(); assertTrue(ui.path!!.open)
        onNodeWithContentDescription("Song 4 of ${songs.size}", substring = true).performClick(); waitForIdle(); assertEquals("jumpTo 3", fake.player.calls.last()); assertTrue(ui.playerOpen)
        fake.player.jumpTo(songs.lastIndex); waitForIdle(); strip("You've arrived").assertExists()
        // Autoplay's own songs don't end it, until one of them plays.
        fake.player.state.value = fake.player.state.value.let { it.copy(queue = it.queue + Songs.track(20, recommended = true)) }; waitForIdle(); strip("You've arrived").assertExists()
        fake.player.jumpTo(songs.size); waitForIdle(); strip("").assertDoesNotExist()
        fake.player.jumpTo(2); waitForIdle(); strip("").assertExists()
        ui.addToQueue(listOf(Songs.track(5))); waitForIdle(); strip("").assertDoesNotExist()
        onNodeWithContentDescription("Queue").assertExists()
    }

    @Test fun twoSongsThatDontMeet() = flow(Fake(FakeMusic(near = { id -> listOf(Songs.track(id.hashCode().mod(1000) + 50).copy(videoId = "x$id", title = "Alone $id", artist = id, artists = emptyList())) }), player = FakePlayer((0..8).map { Songs.track(it) }, playing = false))) {
        ui.path = tide.ui.path.PathStage(Songs.track(0), Songs.track(7)); waitForIdle()
        onNodeWithText("These two don't meet").assertExists(); tap("Pick another song"); onNodeWithText("Where to?").assertExists()
        press("Close"); assertNull(ui.path)
    }

    @Test fun homeSaysWhereItEnds() = flow {
        scrollTo("You're all caught up"); val before = ui.topRequests
        onNodeWithText("Back to top").performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick); waitForIdle(); assertEquals(before + 1, ui.topRequests)
    }

    @Test fun aCoverPushedAsideChangesTheSongOnce() = flow(start = { playerOpen = true }) { fake ->
        fun push(part: Float, back: Boolean = false) { onRoot().performTouchInput { val y = height * .2f; val from = androidx.compose.ui.geometry.Offset(width * if (back) .2f else .8f, y); swipe(from, from.copy(x = from.x + width * part * if (back) 1 else -1), 250) }; waitForIdle() }
        push(.6f); assertEquals(listOf("jumpTo 1"), fake.player.calls.filter { it.startsWith("jumpTo") })
        push(.06f); assertEquals(1, fake.player.calls.count { it.startsWith("jumpTo") }, "A touch that barely moves changes nothing")
    }

    @Test fun theLyricsPageSkipsSongs() = flow(start = { playerOpen = true; panel = PlayerPanel.Lyrics }) { fake ->
        press("Next song"); press("Previous song"); assertEquals(listOf("next", "previous"), fake.player.calls); assertEquals(PlayerPanel.Lyrics, ui.panel)
    }

    @Test fun theLineBeingSungIsShownOnceAndTheBarNamesTheNextSong() = flow(start = { playerOpen = true }) {
        onNodeWithText("Up next", useUnmergedTree = true).assertExists()
        wordsArrive()
        assertEquals(1, onAllNodesWithContentDescription("Lyrics").fetchSemanticsNodes().size, "One way to the lyrics, which is the line itself")
        press("Lyrics"); assertEquals(PlayerPanel.Lyrics, ui.panel); ui.back(); waitForIdle()
        press("Queue"); assertEquals(PlayerPanel.Queue, ui.panel)
    }

    @Test fun wordsWithoutTimesCanStillBeOpenedFromThePlayer() {
        flow(Fake(FakeMusic(timed = "none")), { playerOpen = true }) { wordsArrive(); press("Lyrics"); assertEquals(PlayerPanel.Lyrics, ui.panel) }
        flow(Fake(FakeMusic(empty = true)), { playerOpen = true }) { wordsArrive(); onNodeWithContentDescription("Lyrics").assertDoesNotExist() }
    }

    @Test fun myTideBecomesAPicture() = flow(Fake(listening = listened(40)), { open(Route.YourTide) }) { fake ->
        pressOnPage(hasContentDescription("Share my tide")); assertNotNull(ui.poster)
        onAllNodesWithText("Square").onLast().performClick(); waitForIdle()
        tap("Share picture"); waitUntil(timeoutMillis = 5_000) { fake.platform.pictures.isNotEmpty() }
        assertEquals(1080 to 1080, fake.platform.pictures.single().let { it.width to it.height })
        assertTrue(ui.back()); assertNull(ui.poster); assertEquals(Route.YourTide, ui.route)
    }

    @Test fun aRecapThatDoesNotOpenCanBeTriedAgain() = flow(Fake(FakeMusic(past = RealPast, recaps = Recaps), listening = listened(0)), { home.ensure(); open(Route.YourTide) }) { fake ->
        fake.music.fail = MusicError.Offline(); tap("Season")
        onNodeWithText("Your recap didn't open.").assertExists()
        fake.music.fail = null; tap("Try again"); onNodeWithContentDescription("September to November 2026").assertExists()
    }

    @Test fun yourTideAsksForNoHistoryItMayNotHave() {
        for (fake in listOf(Fake(session = FakeSession(false), player = FakePlayer(), listening = listened(0, null)), Fake(listening = listened(0), settings = Settings(animations = false, keepListening = false)), Fake(listening = listened(40))))
            flow(fake, { open(Route.YourTide) }) { assertFalse("history" in fake.music.calls) }
        // Without a connection the page is simply new, and asks again the next time.
        flow(Fake(FakeMusic(MusicError.Offline()), listening = listened(0)), { open(Route.YourTide) }) { fake ->
            onNodeWithText("It starts with a song").assertExists(); assertNull(ui.message)
            fake.music.fail = null; ui.back(); waitForIdle(); ui.open(Route.YourTide); waitForIdle(); assertTrue(kept().isNotEmpty())
        }
    }

    @Test fun aBlockedArtistLeavesWhatWasOfferedAndStaysInWhatWasChosen() {
        val fake = Fake()
        val ui = TideUi(fake.graph, FixedClock, Dispatchers.Unconfined)
        val offered = fake.player.state.value.queue.last { it.recommended }
        val artist = offered.artists.firstOrNull() ?: tide.model.ArtistRef("", offered.artist)
        ui.block(artist, true)
        assertTrue(ui.isBlocked(artist)); assertTrue(fake.player.calls.any { it.startsWith("removeAt") || it.startsWith("remove") }, fake.player.calls.toString())
        ui.block(artist, false); assertFalse(ui.isBlocked(artist))
    }

    @Test fun severalSongsAreChosenAndQueuedTogether() = flow(start = { select(Tab.Library); library.section = tide.ui.state.LibrarySection.Songs }) { fake ->
        val first = ui.library.songs.items[0]; val second = ui.library.songs.items[1]
        ui.choose(first); waitForIdle()
        tap(second.title)
        assertEquals(listOf(first.videoId, second.videoId), ui.chosen?.map { it.videoId })
        assertTrue(fake.player.calls.isEmpty(), "Choosing must not play: ${fake.player.calls}")
        press("Add to queue")
        assertNull(ui.chosen); assertTrue(fake.player.calls.single().startsWith("addToQueue"), fake.player.calls.toString())
        ui.choose(first); assertTrue(ui.back()); assertNull(ui.chosen)
    }

    @Test fun theQueueOffersThreeOrders() = flow(start = { playerOpen = true; panel = PlayerPanel.Queue }) { fake ->
        fun on(name: String) = onNodeWithText(name).assertIsSelected()
        on("In order"); onNodeWithText("The order you chose.").assertExists()
        tap("Shuffle"); on("Shuffle"); onNodeWithText("Your songs, well mixed. What you just heard comes later.").assertExists()
        tap("Smart"); on("Smart"); onNodeWithText("Your songs, and a new one now and then.").assertExists()
        fake.player.state.value = fake.player.state.value.copy(newSongs = tide.player.NewSongs.Looking); waitForIdle()
        onNodeWithText("Looking for songs that fit…").assertExists()
        fake.player.state.value = fake.player.state.value.copy(newSongs = tide.player.NewSongs.Offline); waitForIdle()
        onNodeWithText("No connection, so only your own songs for now.").assertExists()
        tap("In order"); on("In order")
        assertEquals(listOf("smart false", "smart true", "shuffle false"), fake.player.calls)
    }

    private fun withNew(context: String?) = Fake(player = FakePlayer((0..8).map { Songs.track(it).copy(suggested = it == 2 || it == 3) }, playing = false)).also { it.player.state.value = it.player.state.value.copy(shuffle = true, smart = true, contextPlaylistId = context) }

    @Test fun aNewSongIsKeptAmongLikedSongsAndComesBackOut() = flow(withNew(null), { playerOpen = true; panel = PlayerPanel.Queue }) { fake ->
        onAllNodesWithText("New for you").assertCountEquals(2)
        press("Keep Overpass")
        assertTrue("keep 3 true" in fake.player.calls); assertEquals("rate v3 Liked", fake.music.calls.last())
        onNodeWithText("Kept in Liked Songs").assertExists(); onNodeWithContentDescription("Overpass is kept").assertExists()
        tap("Undo")
        assertEquals("keep 3 false", fake.player.calls.last()); assertEquals("rate v3 None", fake.music.calls.last())
        onNodeWithContentDescription("Keep Overpass").assertExists()
        onNodeWithText("Signals").performTouchInput { swipe(center, center.copy(x = center.x + 700f), 200) }; waitForIdle()
        assertEquals("removeAt 2", fake.player.calls.last()); onNodeWithText("Signals").assertDoesNotExist()
    }

    @Test fun aNewSongGoesIntoTheListenersOwnPlaylistAndCanBeMoved() = flow(withNew("PL0"), { playerOpen = true; panel = PlayerPanel.Queue }) { fake ->
        press("Keep Overpass")
        assertTrue("addTo PL0 [v3]" in fake.music.calls, "${fake.music.calls}")
        val place = (ui.kept["v3"] ?: error("Not kept")).title
        onNodeWithText("Kept in $place").assertExists(); tap("Change")
        assertIs<Sheet.AddToPlaylist>(ui.sheet); tap("Liked Songs")
        assertNull(ui.sheet); assertTrue("rate v3 Liked" in fake.music.calls); assertEquals(LIKED_ID, ui.kept["v3"]?.id)
    }

    @Test fun holdingANewSongOpensItsMenuOrMovesIt() = flow(withNew(null), { playerOpen = true; panel = PlayerPanel.Queue }) { fake ->
        onNodeWithText("Signals").performTouchInput { longClick() }; waitForIdle()
        assertIs<Sheet.Song>(ui.sheet); assertTrue(fake.player.calls.isEmpty(), "${fake.player.calls}"); ui.back(); waitForIdle()
        onNodeWithText("Signals").performTouchInput { down(center); advanceEventTime(700); repeat(12) { moveBy(androidx.compose.ui.geometry.Offset(0f, 20f)); advanceEventTime(16) }; up() }; waitForIdle()
        assertNull(ui.sheet); assertTrue(fake.player.calls.single().startsWith("move 2 "), "${fake.player.calls}")
    }

    @Test fun thePlayerSaysThatASongIsNew() = flow(Fake(player = FakePlayer((0..4).map { Songs.track(it).copy(suggested = it == 0) }, playing = false)), { playerOpen = true }) { fake ->
        fake.player.state.value = fake.player.state.value.copy(shuffle = true, smart = true); waitForIdle()
        onNodeWithText("New for you").assertExists(); press("Keep Slow Harbour"); onNodeWithContentDescription("Slow Harbour is kept").assertExists()
        fake.player.jumpTo(1); waitForIdle(); onNodeWithText("New for you").assertDoesNotExist()
    }

    @Test fun holdingShuffleOnAPageOffersBothKinds() = flow(start = { open(Route.Playlist(Songs.playlists[0])) }) { fake ->
        onAllNodesWithContentDescription("Shuffle").onFirst().performTouchInput { longClick() }; waitForIdle()
        assertIs<Sheet.HowToShuffle>(ui.sheet); tap("Smart")
        assertNull(ui.sheet); assertTrue(fake.settings.settings.value.smartShuffle)
        assertTrue(fake.player.calls.first().endsWith("true"), "${fake.player.calls}")
    }

    @Test fun twoThousandSongsChangeTheirOrderWithoutAStutter() = flow(Fake(settings = Settings(animations = true), player = FakePlayer((0 until 2_000).map { Songs.track(it) }, playing = false)), { playerOpen = true; panel = PlayerPanel.Queue }) { fake ->
        val own = fake.player.state.value.queue
        mainClock.autoAdvance = false
        val took = (0 until 12).map { n ->
            val next = if (n % 2 == 0) own.take(1) + own.drop(1).shuffled(kotlin.random.Random(n)) else own
            val from = System.nanoTime()
            fake.player.state.value = fake.player.state.value.copy(queue = next, shuffle = n % 2 == 0)
            mainClock.advanceTimeByFrame(); val first = (System.nanoTime() - from) / 1e6
            repeat(30) { mainClock.advanceTimeByFrame() }
            first to (System.nanoTime() - from) / 1e6 / 31
        }.drop(4)
        println("PROBE 2000 songs reordered: first frame ${took.map { it.first.toInt() }} ms, then ${took.map { it.second.toInt() }} ms a frame")
        assertTrue(took.map { it.first }.sorted()[took.size / 2] < 150, "$took")
        mainClock.autoAdvance = true
    }

    @Test fun onlyTheListOfDownloadsFollowsTheirProgress() = flow(start = { select(Tab.Library) }) { fake ->
        // One follower is TideUi itself, which passes on only what is finished.
        assertEquals(1, fake.downloads.items.subscriptionCount.value)
        ui.library.section = tide.ui.state.LibrarySection.Downloads; waitForIdle()
        assertEquals(2, fake.downloads.items.subscriptionCount.value)
    }

    @Test fun downloadsAreArranged() {
        val items = (0..5).map { tide.player.Download(Songs.track(it), tide.player.DownloadStatus.Done, 1f) }
        assertEquals(items.asReversed(), tide.ui.state.arranged(items, tide.ui.state.DownloadOrder.Recent).single().second)
        for (by in tide.ui.state.DownloadOrder.entries) assertEquals(items.toSet(), tide.ui.state.arranged(items, by).flatMap { it.second }.toSet())
        val artists = tide.ui.state.arranged(items, tide.ui.state.DownloadOrder.Artist).map { it.first }
        assertEquals(artists.sortedBy { it.lowercase() }, artists); assertEquals(artists.distinct(), artists)
    }

    @Test fun aPastedLinkOpensWhatItLeadsTo() = flow { _ ->
        ui.search.submit("https://music.youtube.com/browse/MPREb_abcdefghijk"); waitForIdle()
        assertTrue(ui.route is tide.ui.state.Route.Album, "${ui.route}")
        assertEquals("", ui.search.text)
    }

    @Test fun theTabHighlightCanBeDragged() = flow {
        // Slowly, so that it is where it stops that counts and not how hard it was thrown.
        onNodeWithContentDescription("Home").performTouchInput { down(center); repeat(20) { moveBy(androidx.compose.ui.geometry.Offset(width * .15f, 0f)); advanceEventTime(30) }; advanceEventTime(300); up() }; waitForIdle()
        assertTrue(ui.tab == tide.ui.state.Tab.Library || ui.tab == tide.ui.state.Tab.Jams, "ended on ${ui.tab}")
        onNodeWithContentDescription("Search").performClick(); waitForIdle()
        assertEquals(tide.ui.state.Tab.Search, ui.tab)
    }

    @Test fun aSongPulledAsideIsQueued() = flow(start = { select(Tab.Library); library.section = tide.ui.state.LibrarySection.Songs }) { fake ->
        val song = ui.library.songs.items[1]
        val row = onAllNodesWithText(song.title).onLast()
        row.performTouchInput { swipe(center, center.copy(x = center.x + 60f), 200) }; waitForIdle()
        assertEquals(emptyList(), fake.player.calls, "A small move is not meant")
        row.performTouchInput { swipe(center, center.copy(x = center.x + 300f), 200) }; waitForIdle()
        assertEquals(listOf("addToQueue [${song.videoId}]"), fake.player.calls)
    }

    @Test fun swipingTheCoverSkips() = flow(start = { playerOpen = true }) { fake ->
        onNodeWithContentDescription("Cover of Low Season").performTouchInput { swipeLeft() }; waitForIdle()
        assertEquals(listOf("jumpTo 1"), fake.player.calls)
    }

    @Test fun theQueueClosesWithASwipeDown() = flow(start = { playerOpen = true; panel = PlayerPanel.Queue }) { fake ->
        fun from(text: String, y: Float) { onAllNodesWithText(text).onLast().performTouchInput { swipe(center, center.copy(y = center.y + y), 300) }; waitForIdle() }
        from("Night Bus", 60f); assertEquals(PlayerPanel.Queue, ui.panel, "A short pull springs back")
        from("Night Bus", 500f); assertEquals(PlayerPanel.Art, ui.panel); assertTrue(ui.playerOpen, "Only the queue closes")
        ui.panel = PlayerPanel.Queue; waitForIdle(); from("Playing from", 500f); assertEquals(PlayerPanel.Art, ui.panel); assertTrue(ui.playerOpen)
        // Further down in the list the same swipe scrolls it back first.
        ui.panel = PlayerPanel.Queue; waitForIdle()
        onAllNodes(hasScrollToNodeAction()).onLast().performTouchInput { swipe(center, center.copy(y = center.y - 400f), 300) }; waitForIdle()
        onAllNodes(hasScrollToNodeAction()).onLast().performTouchInput { swipe(center, center.copy(y = center.y + 120f), 400) }; waitForIdle()
        assertEquals(PlayerPanel.Queue, ui.panel); assertEquals(emptyList(), fake.player.calls)
    }

    @Test fun queueReordersByHandleAndRemovesBySwipe() = flow(start = { playerOpen = true; panel = PlayerPanel.Queue }) { fake ->
        onNodeWithTag("Move Night Bus", useUnmergedTree = true).performTouchInput { down(center); repeat(12) { moveBy(androidx.compose.ui.geometry.Offset(0f, 22f)); advanceEventTime(16) }; up() }
        waitForIdle()
        assertEquals(listOf("move 1 3"), fake.player.calls)
        assertEquals("Night Bus", fake.player.state.value.queue[3].title)
        onNodeWithText("Signals").performTouchInput { swipe(center, center.copy(x = center.x - 700f), 200) }; waitForIdle()
        assertTrue(fake.player.calls.last() == "removeAt 1", fake.player.calls.toString())
    }

    @Test fun songMenuAsksForTheRightThings() = flow(start = { sheet = Sheet.Song(Songs.track(2)) }) { fake ->
        fun again() { ui.sheet = Sheet.Song(Songs.track(2)); waitForIdle() }
        tap("Play next"); assertEquals("playNext [v2]", fake.player.calls.last()); assertNull(ui.sheet)
        again(); tap("Add to queue"); assertEquals("addToQueue [v2]", fake.player.calls.last())
        again(); tap("Start song radio"); assertEquals("radio v2", fake.player.calls.last())
        again(); tap("Download"); assertEquals("add [v2]", fake.downloads.calls.last())
        again(); tap("Share"); assertTrue("watch?v=v2" in fake.platform.calls.last())
        again(); press("Like"); assertTrue("rate v2 Liked" in fake.music.calls); assertEquals(Rating.Liked, ui.ratings["v2"])
        again(); tap("Add to playlist"); tap("Coast road"); assertTrue("addTo PL2 [v2]" in fake.music.calls)
        again(); tap("Go to album"); assertEquals("album MPRE2", ui.route.key)
        again(); tap("Go to artist"); assertEquals("artist UC2", ui.route.key)
    }

    @Test fun aFailedLikeIsTakenBack() = flow(Fake(FakeMusic(MusicError.Offline()))) {
        ui.rate(Songs.track(3), Rating.Liked); waitForIdle()
        assertEquals(Rating.None, ui.ratings["v3"])
        assertEquals("Couldn't rate the song. You're offline.", ui.message?.text)
    }

    @Test fun playlistPlaysFromTheTappedSongAndSavesItsEdits() = flow(start = { open(Route.Playlist(Songs.playlists[0])) }) { fake ->
        onAllNodesWithText("Night Bus").onFirst().performScrollTo().performClick(); waitForIdle()
        assertEquals("play 14 1 Rainy desk PL0 false", fake.player.calls.last())
        val model = ui.playlist(Songs.playlists[0])
        model.move(0, 2)
        assertEquals("moveIn PL0 s0 s3", fake.music.calls.last())
        model.remove(model.tracks.items[0])
        assertEquals("removeFrom PL0 [s1]", fake.music.calls.last())
        model.order(SortBy.Title)
        assertEquals("A Quiet Sun", model.shown(model.tracks.items, null, SortBy.Title).first().title)
    }

    @Test fun searchKeepsRecentsAndNarrows() = flow { fake ->
        press("Search")
        onNodeWithContentDescription("Songs, artists, albums").performTextInput("mira"); waitForIdle()
        onNodeWithContentDescription("Songs, artists, albums").performImeAction(); waitForIdle()
        assertTrue("search mira All" in fake.music.calls)
        assertEquals(listOf("mira"), fake.settings.settings.value.searchHistory)
        onAllNodesWithText("Albums").onFirst().performClick(); waitForIdle()
        assertTrue("search mira Albums" in fake.music.calls)
        ui.back(); assertEquals("", ui.search.text); assertEquals(Tab.Search, ui.tab)
    }

    @Test fun aSongPlaysWhileItsNameIsStillBeingTyped() = flow { fake ->
        press("Search")
        onNodeWithContentDescription("Songs, artists, albums").performTextInput("mir")
        waitUntil(timeoutMillis = 5_000) { ui.search.suggestions.found.isNotEmpty() }; waitForIdle()
        onAllNodesWithText(Songs.track(1).title).onFirst().performClick(); waitForIdle()
        assertEquals(listOf("radio v1"), fake.player.calls)
        assertNull(ui.search.submitted); onNodeWithContentDescription("Songs, artists, albums").assertIsNotFocused()
    }

    @Test fun signedOutHomeInvitesAndStillWorks() = flow(Fake(session = FakeSession(false), player = FakePlayer())) { fake ->
        onNodeWithText("Listen again").assertExists()
        tap("Sign in"); assertEquals(listOf("signIn"), fake.platform.calls)
        assertFalse("libraryPlaylists" in fake.music.calls)
    }

    @Test fun onlyARejectedSessionAsksToSignInAgain() {
        val words = "YouTube Music ended your session. Sign in again to see your library."
        flow(Fake(FakeMusic(MusicError.Offline()))) { onNodeWithText(words).assertDoesNotExist(); onNodeWithText("You're offline").assertExists() }
        flow(Fake(session = FakeSession(rejected = true))) { onNodeWithText(words).assertExists() }
    }

    @Test fun seekingTellsThePlayerAndPositionTicksDoNotMoveSlices() = flow(start = { playerOpen = true }) { fake ->
        onNodeWithContentDescription("Song position").performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.SetProgress) { it(.5f) }; waitForIdle()
        assertEquals("seek 84000", fake.player.calls.last())
        val before = ui.now.value; val queue = ui.queue.value
        fake.player.state.value = fake.player.state.value.let { it.copy(engine = it.engine.copy(positionMs = 90_000, positionAtEpochMs = NOW + 5)) }
        assertSame(before, ui.now.value); assertSame(queue, ui.queue.value)
    }

    @Test fun switchingAccountReloadsTheLibrary() = flow(start = { select(Tab.Library) }) { fake ->
        val asked = fake.music.calls.count { it == "libraryPlaylists" }
        ui.sheet = Sheet.Accounts; waitForIdle(); tap("Harbour Tapes")
        assertEquals("Harbour Tapes", fake.session.account.value?.name)
        assertTrue(fake.music.calls.count { it == "libraryPlaylists" } > asked)
    }

    @Test fun placesSurviveTheSystemClosingTide() {
        val first = TideUi(Fake().graph, FixedClock, Dispatchers.Unconfined).apply { select(Tab.Library); open(Route.Playlist(Songs.playlists[1])) }
        val second = TideUi(Fake().graph, FixedClock, Dispatchers.Unconfined).apply { restore(first.savedPlace()) }
        assertEquals(first.place, second.place); assertEquals(2, second.depth)
    }

    @Test fun smallRules() {
        assertEquals(listOf(0 to 3, 4 to 8), wordSpans(tide.model.LyricLine("the tide", words = listOf(tide.model.LyricWord("the ", 0, 1), tide.model.LyricWord("tide", 1, 2)))).map { it.from to it.to })
        assertEquals(listOf("a", "b", "a#1"), uniqueKeys(listOf("a", "b", "a")) { it })
        assertEquals("https://lh3.googleusercontent.com/x=w544-h544-l90-rj", sizedArt("https://lh3.googleusercontent.com/x=w60-h60-l90-rj", 400))
        assertEquals("1:02:05", time(3_725_000)); assertEquals("0:09", time(9_400))
        val blue = mainColor(400) { androidx.compose.ui.graphics.Color(0xFF1B3C8C) }!!
        assertTrue(blue.blue > blue.red && blue.blue > blue.green)
        assertEquals("Good morning", greeting(5)); assertEquals("Good evening", greeting(2))
    }

    @Test fun droppedSongsComeBackOnHome() = flow(Fake(listening = dropped(), player = FakePlayer())) { fake ->
        onNodeWithText("Rediscover").performScrollTo(); waitForIdle()
        val asked = fake.music.calls.toList()
        tap("See all"); assertEquals(Route.Rediscover, ui.route)
        val songs = ui.again!!.second
        tap("Play all")
        assertEquals("play ${songs.size} 0 Rediscover null false", fake.player.calls.single())
        assertEquals(songs.map { it.track.videoId }.toSet(), ui.queue.value.queue.map { it.videoId }.toSet())
        assertEquals(emptyList(), (fake.music.calls - asked.toSet()).filter { !it.startsWith("rating") }, "It asks YouTube for nothing")
        // Whom the listener doesn't want to hear is gone at once.
        val artist = songs[0].track.artists[0]; ui.block(artist, true); waitForIdle()
        assertTrue(ui.again!!.second.none { artist in it.track.artists }); assertTrue(ui.again!!.second.isNotEmpty())
    }

    @Test fun homeSaysNothingWhereThereIsTooLittle() = flow(Fake(listening = listened(40))) { onAllNodesWithText("Rediscover").assertCountEquals(0) }
}
