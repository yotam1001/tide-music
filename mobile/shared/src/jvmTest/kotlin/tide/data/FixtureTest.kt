package tide.data

import kotlinx.coroutines.test.runTest
import tide.model.*
import kotlin.test.*

internal fun fixture(name: String) = checkNotNull(FixtureTest::class.java.getResource("/data/$name.json")) { name }.readText()

/** Real signed-out replies captured in January 2027, trimmed; lyrics and listeners' names are replaced. */
class FixtureTest {
    private val server = FakeServer { seen ->
        val more = "ctoken" in seen.url || seen.body["continuation"] != null
        val query = seen.body["params"].string
        json(fixture(when (seen.endpoint) {
            "browse" -> when {
                seen.browseId == "FEmusic_home" -> if (more) "home_more" else "home"
                more -> "playlist_more"
                seen.browseId == "FEmusic_explore" -> "explore"
                seen.browseId == "FEmusic_moods_and_genres" -> "moods"
                seen.browseId == "FEmusic_moods_and_genres_category" -> "mood"
                seen.browseId!!.startsWith("MPRE") -> "album"
                seen.browseId!!.startsWith("UC") -> "artist"
                seen.browseId!!.startsWith("MPLY") -> if (seen.body["context"]["client"]["clientName"].string == "ANDROID_MUSIC") "lyrics_timed" else "lyrics_plain"
                else -> "playlist"
            }
            "search" -> when {
                query == null -> "search_all"
                more -> "search_songs_more"
                query.startsWith("EgWKAQII") -> "search_songs"
                query.startsWith("EgWKAQIY") -> "search_albums"
                query.startsWith("EgWKAQIg") -> "search_artists"
                else -> "search_playlists"
            }
            "music/get_search_suggestions" -> "suggestions"
            "next" -> if (more) "next_more" else if (query != null) "radio" else "next"
            else -> error(seen.endpoint)
        }))
    }
    private val service = YouTubeMusicService(server.client, FakeSession(false)) { false }

    private fun check(card: Card) {
        assertTrue(card.title.isNotBlank() && card.id.isNotBlank(), card.toString())
        assertTrue(card.artworkUrl!!.startsWith("https://"), card.toString())
        if ("googleusercontent" in card.artworkUrl!!) assertTrue("h544" in card.artworkUrl!! || "=s544" in card.artworkUrl!!, card.toString())
    }

    @Test fun home() = runTest {
        val first = service.home()
        assertEquals(listOf("Good vibes for 2027", "Party music"), first.items.map { it.title })
        first.items.flatMap { it.cards }.forEach(::check)
        val card = first.items[0].cards[0]
        assertEquals(CardKind.Playlist, card.kind)
        assertTrue(card.id.startsWith("RDCLAK"))
        assertEquals("Ed Sheeran, Imagine Dragons, HAIM, The Script", card.subtitle)
        val second = service.home(first.continuation)
        assertTrue(second.items.isNotEmpty())
        second.items.flatMap { it.cards }.forEach(::check)
        assertEquals("visitor", server.seen.last().header("X-Goog-Visitor-Id"))
        assertEquals("SOCS=CAI", server.seen.last().header("Cookie"))
        assertNull(server.seen.last().header("Authorization"))
    }

    @Test fun explore() = runTest {
        val page = service.explore()
        assertEquals(listOf("New albums & singles", "Trending", "New music videos"), page.shelves.map { it.title })
        assertEquals(CardKind.Album, page.shelves[0].cards[0].kind)
        assertEquals("LonelyNight", page.shelves[0].cards[0].subtitle)
        assertEquals("Omer Adam", page.shelves[1].cards[0].subtitle)
        assertEquals("Phoebe Bridgers", page.shelves[2].cards[0].subtitle)
        assertEquals(setOf("Moods & moments", "Genres"), page.categories.map { it.group }.toSet())
        assertEquals("Coffee shop blends", service.mood(page.categories[0].params).first().title)
        assertEquals(page.categories[0].params, server.seen.last().body["params"].string)
    }

    @Test fun suggestions() = runTest {
        val offered = service.suggestions("daft pu")
        assertEquals("daft punk", offered.words.first())
        assertEquals(listOf(CardKind.Artist, CardKind.Song, CardKind.Song), offered.found.map { it.kind })
        assertTrue(offered.found.all { it.title.isNotEmpty() && it.artworkUrl != null })
        assertEquals(tide.model.Suggestions(), service.suggestions("d"))
    }

    @Test fun searchEverything() = runTest {
        val shelves = service.search("daft punk get lucky", SearchFilter.All).items
        assertEquals("Top result", shelves[0].title)
        assertEquals("5NV6Rdv1a3I", shelves[0].cards.single().id)
        assertEquals("Daft Punk", shelves[0].cards.single().artists[0].name)
        assertEquals(setOf("Top result", "Songs", "Videos", "Artists", "Albums", "Playlists"), shelves.map { it.title }.toSet())
        shelves.flatMap { it.cards }.forEach(::check)
        assertTrue(shelves.flatMap { it.cards }.none { it.title == "Example profile" || "Podcast" in it.title })
        val artist = shelves.first { it.title == "Artists" }.cards.first()
        assertEquals("71.8M monthly audience", artist.subtitle)
        val album = shelves.first { it.title == "Albums" }.cards.first()
        assertEquals(CardKind.Album to "Daft Punk", album.kind to album.subtitle)
        assertTrue(shelves.first { it.title == "Songs" }.cards.all { it.kind == CardKind.Song && it.subtitle.isNotEmpty() && "Song" !in it.subtitle })
    }

    @Test fun searchFilters() = runTest {
        val songs = service.search("daft punk", SearchFilter.Songs)
        val song = songs.items.single().cards.first()
        assertEquals("Songs", songs.items.single().title)
        assertEquals("Daft Punk, Julian Casablancas" to 338, song.subtitle to song.durationSeconds)
        assertEquals(2, song.artists.size)
        val more = service.searchMore(songs.continuation!!)
        assertEquals("Songs", more.items.single().title)
        assertNotNull(more.continuation)
        assertEquals("daft punk", server.seen.last().body["query"].string)
        assertEquals("Random Access Memories", service.search("ram", SearchFilter.Albums).items.single().cards[0].title)
        assertEquals("UCRr1xG_2WIDs18a6cIiCxeA", service.search("daft", SearchFilter.Artists).items.single().cards[0].id)
        val lists = service.search("daft", SearchFilter.Playlists).items.single()
        assertEquals("Playlists", lists.title)
        assertTrue(lists.cards.all { it.kind == CardKind.Playlist && !it.id.startsWith("VL") })
    }

    @Test fun album() = runTest {
        val page = service.album("MPREb_K8qWMWVqXGi")
        assertEquals("Random Access Memories", page.card.title)
        assertEquals("Daft Punk • 2013", page.card.subtitle)
        assertEquals("2013", page.year)
        assertEquals("OLAK5uy_kNhM2yaBTOVwrcZJepB1C9P3-n5_Sfy5c", page.audioPlaylistId)
        assertNull(page.saved)
        val track = page.tracks.first()
        assertEquals("Give Life Back to Music" to 276, track.title to track.durationSeconds)
        assertEquals("Random Access Memories" to "MPREb_K8qWMWVqXGi", track.album to track.albumId)
        assertEquals("Daft Punk", track.artist)
        assertEquals(page.card.artworkUrl, track.artworkUrl)
        check(page.card)
    }

    @Test fun playlist() = runTest {
        val page = service.playlist("OLAK5uy_lNVBcjNtiCwq-n95uoxJ-Gd4vsfMkyZNs")
        assertEquals("Top songs" to "Daft Punk • 150 songs", page.card.title to page.card.subtitle)
        assertFalse(page.owned)
        val track = page.tracks.items.first()
        assertEquals("Daft Punk, Julian Casablancas", track.artist)
        assertEquals("Random Access Memories", track.album)
        assertEquals(338, track.durationSeconds)
        assertNull(track.setVideoId)
        val more = service.playlistMore(page.tracks.continuation!!)
        assertTrue(more.items.isNotEmpty())
        assertTrue(server.seen.last().body["continuation"].string!!.startsWith("TOKEN_playlist_"))
    }

    @Test fun artist() = runTest {
        val page = service.artist("UCRr1xG_2WIDs18a6cIiCxeA")
        assertEquals("Daft Punk", page.card.title)
        assertNull(page.subscribed)
        assertTrue(page.description.startsWith("Daft Punk were"))
        assertEquals("Instant Crush (feat. Julian Casablancas)", page.topSongs.first().title)
        assertEquals("OLAK5uy_lNVBcjNtiCwq-n95uoxJ-Gd4vsfMkyZNs", page.songsPlaylistId)
        assertEquals(listOf("Albums", "Singles & EPs", "Videos", "Live performances", "Featured on", "Playlists by Daft Punk", "Fans might also like"), page.shelves.map { it.title })
        assertEquals("2023", page.shelves[0].cards[0].subtitle)
        assertEquals("Single • 2024", page.shelves[1].cards[0].subtitle)
        assertEquals("YouTube Music", page.shelves[4].cards[0].subtitle)
        assertEquals(CardKind.Artist, page.shelves[6].cards[0].kind)
        check(page.card)
    }

    @Test fun subscribingUsesTheChannelBehindTheArtist() = runTest {
        val signedIn = FakeServer { seen -> if (seen.endpoint == "browse") json(fixture("artist")) else json("{}") }
        val service = YouTubeMusicService(signedIn.client, FakeSession(true)) { false }
        service.setSubscribed("UCRr1xG_2WIDs18a6cIiCxeA", true)
        assertEquals("subscription/subscribe", signedIn.seen.last().endpoint)
        assertEquals("UC_kRDKYrUlrbtrSiyu5Tflg", signedIn.seen.last().body["channelIds"].at(0).string)
        service.setSubscribed("UCRr1xG_2WIDs18a6cIiCxeA", false)
        assertEquals(3, signedIn.seen.size)
    }

    @Test fun queue() = runTest {
        val radio = service.radio("khnokW3Mw24")
        assertTrue(radio.size >= 4 && radio.none { it.videoId == "khnokW3Mw24" })
        assertTrue(radio.all { it.artist.isNotEmpty() && it.durationSeconds != null && it.artworkUrl != null })
        assertTrue(server.seen.any { "ctoken=TOKEN_radio_" in it.url || "ctoken=TOKEN_next_more_" in it.url })
        val autoplay = service.autoplay("khnokW3Mw24", null, setOf(radio[0].videoId))
        assertTrue(autoplay.isNotEmpty() && autoplay.none { it.videoId == radio[0].videoId })
    }

    @Test fun lyrics() = runTest {
        val lyrics = assertNotNull(service.lyrics(Track("khnokW3Mw24", "x", "y")))
        assertTrue(lyrics.synced)
        assertEquals("Source: Musixmatch", lyrics.source)
        assertEquals(26_520L to 30_920L, lyrics.lines[1].startMs to lyrics.lines[1].endMs)
        val plain = assertNotNull(parseNativeLyrics(LenientJson.parseToJsonElement(fixture("lyrics_plain"))))
        assertFalse(plain.synced)
        assertEquals(listOf("Example line one", "Example line two", "Example line three"), plain.lines.map { it.text })
    }

    /** A page must survive any one of its items changing shape. */
    @Test fun survivesUnknownShapes() = runTest {
        for (name in listOf("home", "artist", "album", "playlist", "search_all", "explore", "next", "lyrics_timed")) {
            val original = fixture(name)
            for (key in listOf("text", "navigationEndpoint", "thumbnail", "flexColumns", "header", "title", "contents", "subtitle")) {
                for (replacement in listOf("\"renamed\":", "\"$key\":[1,null],\"renamed\":", "\"$key\":\"x\",\"renamed\":")) {
                    val json = LenientJson.parseToJsonElement(original.replace("\"$key\":", replacement))
                    val sections = sectionList(json)["contents"]
                    shelves(sections); parseSearch(sections); parseAlbum("MPREb_x", json); parsePlaylist("PLx", json)
                    parseArtist("UCx", json, true); categories(sections); parseNativeLyrics(json)
                    queueItems(json.first("playlistPanelRenderer")["contents"])
                }
            }
        }
    }
}
