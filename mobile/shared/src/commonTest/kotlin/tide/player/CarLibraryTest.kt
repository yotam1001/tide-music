package tide.player

import kotlin.test.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.*
import tide.Settings
import tide.data.MusicError
import tide.data.MusicService
import tide.data.isArtwork
import tide.model.*

@OptIn(ExperimentalCoroutinesApi::class)
class CarLibraryTest {
    private class CarMusic : MusicService by FakeMusic() {
        val asked = mutableListOf<String>()
        var fail: MusicError? = null
        var home = listOf(Shelf("Quick picks", listOf(song("h1"), albumCard("A1"))), Shelf("For you", listOf(song("h2"))))
        var onPlaylist: suspend (String) -> PlaylistPage = { page(it, tracks("a", "b", "c")) }
        val more = mutableMapOf<String, Page<Track>>()
        var mine = Page(listOf(list("LM", "Liked Music"), list("P1", "Road trip")))
        var found: (SearchFilter) -> List<Shelf> = { emptyList() }

        private fun ask(what: String) { asked += what; fail?.let { throw it } }
        override suspend fun home(continuation: String?): Page<Shelf> { ask("home"); return Page(home) }
        override suspend fun playlist(id: String): PlaylistPage { ask("playlist $id"); return onPlaylist(id) }
        override suspend fun playlistMore(continuation: String): Page<Track> { ask("more $continuation"); return more.getValue(continuation) }
        override suspend fun libraryPlaylists(continuation: String?): Page<Card> { ask("playlists"); return mine }
        override suspend fun search(query: String, filter: SearchFilter): Page<Shelf> { ask("search $query $filter"); return Page(found(filter)) }
        override suspend fun album(id: String): AlbumPage { ask("album $id"); return AlbumPage(albumCard(id), "2020", tracks("x", "y"), null, "OL1") }
    }

    private class World {
        val music = CarMusic()
        var saved = emptyList<Track>()
        var now = 0L
        val library = CarLibrary(music, { saved }, CarLibrary.Titles("Home", "Playlists", "Liked songs", "Downloads", "Shuffle", "Songs"), { now })
    }

    private fun world(body: suspend World.() -> Unit) = runTest { World().body() }
    private fun PlayRequest?.ids() = this?.tracks?.map { it.videoId }

    @Test fun tabsAreFoldersAndFitTheCar() = world {
        assertEquals(listOf("home", "playlists", "playlist/LM", "downloads"), library.children("root").map { it.id })
        assertTrue(library.children("root").none { it.playable })
        assertEquals(2, library.children("root", tabs = 2).size)
        assertTrue(music.asked.isEmpty(), "tabs must show without a connection")
    }

    @Test fun everyFolderCanBeFollowed() = world {
        for (id in listOf("root", "home", "playlists", "playlist/LM", "downloads", "playlist/P1", "album/A1", "artist/UC1")) {
            assertEquals(false, library.item(id)?.playable, id)
        }
        assertNull(library.item("nonsense"))
        assertNull(library.item("song|home|h1"))
        library.children("home")
        assertEquals(true, library.item("song|home|h1")?.playable)
    }

    @Test fun homeKeepsItsShelvesTogetherAndStartsRadios() = world {
        val items = library.children("home")
        assertEquals(listOf("Quick picks", "Quick picks", "For you"), items.map { it.group })
        assertEquals(listOf(true, false, true), items.map { it.playable })
        val request = library.request(items[2].id)!!
        assertEquals(listOf("h2"), request.ids())
        assertTrue(request.radio)
    }

    @Test fun aSongFromAnOldHomeStillPlays() = world {
        val id = library.children("home").first().id
        now += 60 * 60_000
        music.home = emptyList()
        assertEquals(listOf("h1"), library.request(id).ids())
    }

    @Test fun playlistsLeaveOutLikedSongsWhichHaveATab() = world {
        assertEquals(listOf("playlist/P1"), library.children("playlists").map { it.id })
    }

    @Test fun aSongPlaysItsWholeList() = world {
        val items = library.children("playlist/P1")
        assertEquals(CarKind.Shuffle, items.first().kind)
        val request = library.request(items[2].id)!!
        assertEquals(listOf("a", "b", "c"), request.ids())
        assertEquals(1, request.start)
        assertEquals("P1", request.playlistId)
        assertTrue(library.request(items.first().id)!!.shuffle)
        assertEquals(listOf("playlist P1"), music.asked, "one answer serves browsing and playing")
    }

    @Test fun aLongListIsShownInPartAndPlayedWhole() = world {
        music.onPlaylist = { page(it, tracks("a", "b"), "1") }
        music.more["1"] = Page(tracks("c", "d"), "2")
        music.more["2"] = Page(tracks("e"))
        assertEquals(listOf("a", "b", "c", "d"), library.children("playlist/P1", wanted = 3).drop(1).map { it.id.substringAfterLast('|') })
        val request = library.request("song|playlist/P1|b")!!
        assertEquals(listOf("a", "b", "c", "d"), request.ids())
        assertEquals(listOf("e"), request.rest!!().map { it.videoId })
        assertEquals(5, library.children("playlist/P1").size - 1)
    }

    @Test fun aSongFurtherDownIsFoundAfterARestart() = world {
        music.onPlaylist = { page(it, tracks("a"), "1") }
        music.more["1"] = Page(tracks("b"))
        assertEquals(1, library.request("song|playlist/P1|b")?.start)
        assertNull(library.request("song|playlist/P1|gone"))
    }

    @Test fun theRestOfTheListJoinsTheQueue() = runTest {
        val scope = TestScope(UnconfinedTestDispatcher(testScheduler)).backgroundScope
        val clock = { testScheduler.currentTime }
        val player = TidePlayerController(FakeEngine(clock), FakeMusic(), FakeSettings(Settings(autoplay = false)), MemoryStorage(), scope, clock)
        fun ids() = player.state.value.queue.map { it.videoId }
        player.start(PlayRequest(tracks("a", "b"), 1, "Mix", "P1", rest = { tracks("b", "c") }), scope)
        assertEquals(listOf("a", "b", "c"), ids())
        val slow = CompletableDeferred<List<Track>>()
        player.start(PlayRequest(tracks("a"), 0, "Mix", "P1", rest = { slow.await() }), scope)
        player.play(tracks("z"), playlistId = "P2")
        slow.complete(tracks("c"))
        assertEquals(listOf("z"), ids(), "another choice must not get the first one's songs")
    }

    @Test fun listsAreRefreshedAfterAWhileAndWhenTheyChange() = world {
        library.children("playlist/LM")
        library.children("playlist/LM")
        assertEquals(1, music.asked.size)
        library.forget("playlist/LM")
        library.children("playlist/LM")
        now += 11 * 60_000
        library.children("playlist/LM")
        assertEquals(3, music.asked.size)
    }

    @Test fun nothingOfTheLastAccountIsShown() = runTest {
        val world = World()
        val late = CompletableDeferred<Unit>()
        var first = true
        world.music.onPlaylist = {
            if (first) { first = false; late.await(); page(it, tracks("old")) } else page(it, tracks("new"))
        }
        val items = async { world.library.children("playlist/LM") }
        runCurrent()
        world.library.clear()
        late.complete(Unit)
        assertEquals(listOf("song|playlist/LM|new"), items.await().map { it.id })
        assertEquals(listOf("new"), world.library.request("song|playlist/LM|new").ids())
    }

    @Test fun theRestStopsAtAnAccountChange() = world {
        music.onPlaylist = { page(it, tracks("a"), "1") }
        music.more["1"] = Page(tracks("b"))
        val request = library.request("song|playlist/LM|a")!!
        library.clear()
        assertEquals(emptyList(), request.rest!!())
        assertFalse("more 1" in music.asked)
    }

    @Test fun signedOutAndOfflineReachTheCar() = world {
        music.fail = MusicError.NeedsSignIn()
        assertFailsWith<MusicError.NeedsSignIn> { library.children("playlist/LM") }
        music.fail = MusicError.Offline()
        assertFailsWith<MusicError.Offline> { library.children("home") }
        assertTrue(asksForSignIn(MusicError.SignedOut().message))
        assertFalse(asksForSignIn(MusicError.Offline().message))
        assertFalse(asksForSignIn(null))
    }

    @Test fun downloadsWorkWithoutAConnection() = world {
        music.fail = MusicError.Offline()
        saved = tracks("d1", "d2")
        val items = library.children("downloads")
        assertEquals(3, items.size)
        assertTrue(items.drop(1).all { it.downloaded })
        assertEquals(1, library.request("song|downloads|d2")?.start)
        assertEquals(listOf("song|downloads|d2"), library.search("song D2").map { it.id })
        assertEquals(listOf("d2"), library.request(Spoken("song d2")).ids())
        assertEquals(listOf("d1", "d2"), library.request(Spoken("")).ids())
        assertFailsWith<MusicError.Offline> { library.search("unknown") }
        assertFailsWith<MusicError.Offline> { library.request(Spoken("unknown")) }
    }

    @Test fun searchShowsSongsThenTheRest() = world {
        music.found = { if (it == SearchFilter.Songs) listOf(Shelf("", listOf(song("s1")))) else listOf(Shelf("Top result", listOf(albumCard("A1"), song("s2"))), Shelf("Albums", listOf(albumCard("A1"), albumCard("A2")))) }
        val items = library.search(" a|b ")
        assertEquals(listOf("song|search/a|b|s1", "album/A1", "album/A2"), items.map { it.id })
        assertEquals(listOf("Songs", "Top result", "Albums"), items.map { it.group })
        val before = music.asked.size
        library.search("a|b")
        assertEquals(before, music.asked.size, "a car asks twice: once to search, once for the results")
        val request = library.request(items.first().id)!!
        assertEquals(listOf("s1"), request.ids())
        assertTrue(request.radio)
        assertTrue(library.search("  ").isEmpty())
    }

    @Test fun spokenRequestsFollowWhatWasMeant() = world {
        music.found = { filter ->
            when (filter) {
                SearchFilter.Albums -> listOf(Shelf("", listOf(albumCard("A1"))))
                SearchFilter.All, SearchFilter.Songs -> listOf(Shelf("", listOf(song("s1"))))
                else -> emptyList()
            }
        }
        assertTrue(library.request(Spoken("one"))!!.radio)
        assertEquals("OL1", library.request(Spoken("one", Spoken.About.Album))?.playlistId)
        assertEquals("P1", library.request(Spoken("road trip", Spoken.About.Playlist))?.playlistId)
        assertEquals("LM", library.request(Spoken("liked songs"))?.playlistId)
        assertEquals(listOf("s1"), library.request(Spoken("nobody", Spoken.About.Artist)).ids(), "a wrong guess falls back to everything")
        music.found = { emptyList() }
        assertNull(library.request(Spoken("nothing")))
    }

    @Test fun playMusicWithoutANamePlaysSomething() = world {
        val liked = library.request(Spoken(""))!!
        assertEquals("LM", liked.playlistId)
        assertTrue(liked.shuffle)
        music.onPlaylist = { throw MusicError.NeedsSignIn() }
        library.clear()
        assertEquals(listOf("h1", "h2"), library.request(Spoken("")).ids())
    }

    @Test fun theWordsAreFilledInFromTheDetails() {
        assertEquals("Blue Artist", Spoken("", title = "Blue", artist = "Artist").query)
        assertEquals("blue", Spoken(" blue ", title = "Other").query)
    }

    @Test fun onlyPublicArtworkIsServedToOtherApps() {
        assertTrue(isArtwork("https://i.ytimg.com/vi/x/hqdefault.jpg"))
        assertTrue(isArtwork("https://lh3.googleusercontent.com/abc=w544-h544"))
        for (url in listOf("http://i.ytimg.com/x", "https://example.com/i.ytimg.com", "https://i.ytimg.com.example.com/x", "https://a@i.ytimg.com/x", "https://music.youtube.com/library", "file:///data/x", ""))
            assertFalse(isArtwork(url), url)
    }

    private companion object {
        fun song(id: String) = Card(CardKind.Song, id, "Song $id", "Artist")
        fun albumCard(id: String) = Card(CardKind.Album, id, "Album $id")
        fun list(id: String, title: String) = Card(CardKind.Playlist, id, title)
        fun page(id: String, tracks: List<Track>, next: String? = null) = PlaylistPage(list(id, "List $id"), "", false, null, Page(tracks, next))
    }
}
