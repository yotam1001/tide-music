package tide.data

import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.delay
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import tide.model.*
import kotlin.test.*

/** Signed-in replies here are written by hand from ytmusicapi's known shapes; nothing comes from a real account. */
class ServiceTest {
    private fun service(server: FakeServer, session: SessionHeaders = FakeSession(true), external: Boolean = false) =
        YouTubeMusicService(server.client, session) { external }

    private fun page(contents: String, loggedIn: Int = 1) = """{"responseContext":{"serviceTrackingParams":[{"params":[{"key":"logged_in","value":"$loggedIn"}]}]},
        "contents":{"singleColumnBrowseResultsRenderer":{"tabs":[{"tabRenderer":{"content":{"sectionListRenderer":{"contents":[$contents]}}}}]}}}"""

    private fun row(id: String, title: String, artist: String = "Someone", extra: String = "") = """{"musicResponsiveListItemRenderer":{
        "flexColumns":[{"musicResponsiveListItemFlexColumnRenderer":{"text":{"runs":[{"text":"$title","navigationEndpoint":{"watchEndpoint":{"videoId":"$id"}}}]}}},
        {"musicResponsiveListItemFlexColumnRenderer":{"text":{"runs":[{"text":"$artist"}]}}},
        {"musicResponsiveListItemFlexColumnRenderer":{"text":{"runs":[{"text":"Some Album"}]}}}],
        "fixedColumns":[{"musicResponsiveListItemFixedColumnRenderer":{"text":{"simpleText":"1:02:03"}}}]$extra}}"""

    private fun queue(vararg items: String) = """{"contents":{"singleColumnMusicWatchNextResultsRenderer":{"tabbedRenderer":{"watchNextTabbedResultsRenderer":{"tabs":[
        {"tabRenderer":{"content":{"musicQueueRenderer":{"content":{"playlistPanelRenderer":{"contents":[${items.joinToString(",")}]}}}}}}]}}}}}"""

    private fun song(id: String, artist: String = "A $id", type: String = TYPE_SONG, menu: String = "") =
        """"playlistPanelVideoRenderer":{"videoId":"$id","title":{"runs":[{"text":"Song $id"}]},"longBylineText":{"runs":[{"text":"$artist"}]},
        "lengthText":{"runs":[{"text":"3:20"}]},$menu"navigationEndpoint":{"watchEndpoint":{"videoId":"$id","watchEndpointMusicSupportedConfigs":{"watchEndpointMusicConfig":{"musicVideoType":"$type"}}}}}"""

    private fun id(n: Int) = "video" + n.toString().padStart(6, '0')

    @Test fun aListenIsSentOnceAndOnlyToYouTubesRecordOfPlays() = runTest {
        suspend fun sent(address: String): List<Seen> {
            val server = FakeServer { if ("/player" in it.url) json("""{"playbackTracking":{"videostatsPlaybackUrl":{"baseUrl":"$address"}}}""") else json("", 204) }
            runCatching { service(server).markHeard(id(1)) }
            return server.seen.filter { "/player" !in it.url }
        }
        val visit = sent("https://s.youtube.com/api/stats/playback?docid=x").single()
        assertEquals("s.youtube.com", visit.host)
        assertTrue("&ver=2&c=WEB_REMIX&cpn=" in visit.url)
        for (bad in listOf("http://s.youtube.com/api/stats/playback?a=1", "https://youtube.com.evil.test/api/stats/playback?a=1", "https://user@s.youtube.com/api/stats/playback?a=1",
            "https://s.youtube.com:444/api/stats/playback?a=1", "https://s.youtube.com/other?a=1", "https://s.youtube.com/api/stats/playback?a=1#b", "https://127.0.0.1/api/stats/playback?a=1", "https://s.youtube.com/api/stats/playback"))
            assertTrue(sent(bad).isEmpty(), bad)
    }

    @Test fun libraryPagesAndContinuation() = runTest {
        fun tile(title: String, browse: String) = """{"musicTwoRowItemRenderer":{"title":{"runs":[{"text":"$title","navigationEndpoint":{"browseEndpoint":{"browseId":"$browse"}}}]},
            "subtitle":{"runs":[{"text":"Example"},{"text":" • "},{"text":"12 songs"}]}}}"""
        val server = FakeServer {
            if ("ctoken" in it.url) json("""{"continuationContents":{"gridContinuation":{"items":[${tile("Second", "VLPLsecond")}]}}}""")
            else json(page("""{"itemSectionRenderer":{"contents":[{"gridRenderer":{"items":[{"musicTwoRowItemRenderer":{"title":{"runs":[{"text":"New playlist"}]},"navigationEndpoint":{"createPlaylistEndpoint":{}}}},
                ${tile("Liked Music", "VLLM")},{"unknownRenderer":{}}],"continuations":[{"nextContinuationData":{"continuation":"abc%3D"}}]}}]}}"""))
        }
        val service = service(server)
        val first = service.libraryPlaylists()
        assertEquals(listOf("LM"), first.items.map { it.id })
        assertEquals("Example • 12 songs", first.items[0].subtitle)
        val second = service.libraryPlaylists(first.continuation)
        assertEquals(listOf("PLsecond"), second.items.map { it.id })
        assertNull(second.continuation)
        assertTrue(server.seen.last().url.endsWith("&ctoken=abc%3D&continuation=abc%3D"), server.seen.last().url)
        assertEquals("FEmusic_liked_playlists", server.seen.last().browseId)
        assertEquals("SAPISIDHASH 1_fake", server.seen.last().header("Authorization"))
    }

    @Test fun libraryListsInAnotherTab() = runTest {
        val artist = """{"musicResponsiveListItemRenderer":{"navigationEndpoint":{"browseEndpoint":{"browseId":"UCaaaaaaaaaaaaaaaaaaaaaa"}},
            "flexColumns":[{"musicResponsiveListItemFlexColumnRenderer":{"text":{"runs":[{"text":"Band"}]}}},{"musicResponsiveListItemFlexColumnRenderer":{"text":{"runs":[{"text":"9 songs"}]}}}]}}"""
        val server = FakeServer { json("""{"contents":{"singleColumnBrowseResultsRenderer":{"tabs":[{"tabRenderer":{}},{"tabRenderer":{"content":{"sectionListRenderer":{"contents":[{"musicShelfRenderer":{"contents":[$artist]}}]}}}}]}}}""") }
        val artists = service(server).libraryArtists().items
        assertEquals("Band", artists.single().title)
        assertEquals("9 songs", artists.single().subtitle)
    }

    @Test fun historyKeepsItsDays() = runTest {
        val server = FakeServer { json(page("""{"musicShelfRenderer":{"title":{"runs":[{"text":"Today"}]},"contents":[${row(id(1), "One")}]}},
            {"musicNotifierShelfRenderer":{"title":{"runs":[{"text":"Paused"}]}}},
            {"musicShelfRenderer":{"title":{"runs":[{"text":"Yesterday"}]},"contents":[${row(id(2), "Two")},${row(id(3), "Song deleted")}]}}""")) }
        val history = service(server).history()
        assertEquals(listOf("Today", "Yesterday"), history.map { it.first })
        val track = history[1].second.single()
        assertEquals(Track(id(2), "Two", "Someone", album = "Some Album", durationSeconds = 3723), track)
    }

    @Test fun ownedPlaylistInBothLayouts() = runTest {
        val edit = ""","menu":{"menuRenderer":{"items":[{"menuServiceItemRenderer":{"serviceEndpoint":{"playlistEditEndpoint":{"playlistId":"PLmine","actions":[{"action":"ACTION_REMOVE_VIDEO","setVideoId":"ENTRY1","removedVideoId":"${id(1)}"}]}}}}]}}"""
        val header = """{"musicEditablePlaylistDetailHeaderRenderer":{"playlistId":"PLmine","header":{"musicResponsiveHeaderRenderer":{"title":{"runs":[{"text":"Mine"}]},
            "description":{"musicDescriptionShelfRenderer":{"description":{"runs":[{"text":"Line one\nline two"}]}}},
            "secondSubtitle":{"runs":[{"text":"5 views"},{"text":" • "},{"text":"1 song"},{"text":" • "},{"text":"3 minutes"}]}}}}}"""
        val shelf = """{"musicPlaylistShelfRenderer":{"contents":[${row(id(1), "One", extra = edit)},
            {"continuationItemRenderer":{"continuationEndpoint":{"commandExecutorCommand":{"commands":[{"playlistVotingRefreshPopupCommand":{}},{"continuationCommand":{"request":"CONTINUATION_REQUEST_TYPE_BROWSE","token":"next1"}}]}}}}]}}"""
        val two = """{"contents":{"twoColumnBrowseResultsRenderer":{"tabs":[{"tabRenderer":{"content":{"sectionListRenderer":{"contents":[$header]}}}}],"secondaryContents":{"sectionListRenderer":{"contents":[$shelf]}}}}}"""
        val one = """{"header":{"musicDetailHeaderRenderer":{"title":{"runs":[{"text":"Old"}]},"description":{"runs":[{"text":"About"}]}}},"contents":{"singleColumnBrowseResultsRenderer":{"tabs":[{"tabRenderer":{"content":{"sectionListRenderer":{"contents":[{"musicPlaylistShelfRenderer":{"contents":[${row(id(4), "Four")}]}}]}}}}]}}}"""
        val more = """{"onResponseReceivedActions":[{"appendContinuationItemsAction":{"continuationItems":[${row(id(2), "Two")}]}}]}"""
        val server = FakeServer { json(if (it.body["continuation"] != null) more else if (it.browseId == "VLPLmine") two else one) }
        val service = service(server)
        val mine = service.playlist("PLmine")
        assertTrue(mine.owned)
        assertNull(mine.saved)
        assertEquals("Mine", mine.card.title)
        assertEquals("1 song", mine.card.subtitle)
        assertEquals("Line one\nline two", mine.description)
        assertEquals("ENTRY1", mine.tracks.items.single().setVideoId)
        assertEquals(listOf("Two"), service.playlistMore(mine.tracks.continuation!!).items.map { it.title })
        assertEquals("next1", server.seen.last().body["continuation"].string)
        val old = service.playlist("VLPLold")
        assertFalse(old.owned)
        assertEquals("Old" to "About", old.card.title to old.description)
        assertEquals(1, old.tracks.items.size)
    }

    @Test fun savedStateReadsTheToggle() {
        fun saved(offered: String, toggled: Boolean) = Heading(LenientJson.parseToJsonElement("""{"buttons":[{"toggleButtonRenderer":{"isToggled":$toggled,"defaultServiceEndpoint":{"likeEndpoint":{"status":"$offered"}}}}]}"""), false).saved
        assertEquals(false, saved("LIKE", false))
        assertEquals(true, saved("LIKE", true))
        assertEquals(true, saved("INDIFFERENT", false))
    }

    @Test fun autoplaySkipsPlayedAndMixesInThePlaylist() = runTest {
        val dislike = """"menu":{"menuRenderer":{"topLevelButtons":[{"likeButtonRenderer":{"likeStatus":"DISLIKE"}}]}},"""
        val server = FakeServer {
            when (it.body["playlistId"].string) {
                "RDAMPLPLlist" -> json(queue("{${song(id(1))}}", "{${song(id(7))}}", "{${song(id(3))}}"))
                else -> json(queue(
                    "{${song(id(1))}}", "{${song(id(2))}}", "{${song(id(3))}}", "{${song(id(4), menu = dislike)}}",
                    "{${song(id(5), type = TYPE_EPISODE)}}",
                    """{"playlistPanelVideoWrapperRenderer":{"primaryRenderer":{${song(id(8), type = "MUSIC_VIDEO_TYPE_OMV")}},"counterpart":[{"counterpartRenderer":{${song(id(9))}}}]}}""",
                    """{"automixPreviewVideoRenderer":{}}""",
                ))
            }
        }
        val service = service(server)
        val picks = service.autoplay(id(1), "VLPLlist", setOf(id(2)))
        assertEquals(listOf(id(7), id(3), id(9)), picks.map { it.videoId })
        assertTrue(picks.all { it.recommended })
        assertEquals(200, picks[0].durationSeconds)
        assertTrue(server.seen.none { it.body["params"] != null })
        server.seen.clear()
        assertEquals(listOf(id(2), id(3), id(9)), service.radio(id(1)).map { it.videoId })
        assertEquals("wAEB", server.seen.single().body["params"].string)
    }

    @Test fun whatIsNearSaysWhoseRecordingItIs() = runTest {
        val server = FakeServer { json(queue("{${song(id(1))}}", "{${song(id(2))}}", "{${song(id(3), type = "MUSIC_VIDEO_TYPE_OMV")}}", "{${song(id(4), type = "MUSIC_VIDEO_TYPE_UGC")}}", *(10..45).map { "{${song(id(it))}}" }.toTypedArray())) }
        val near = service(server).nearby(id(1))
        assertEquals(listOf(Recording.Song, Recording.Clip, Recording.Upload), near.take(3).map { it.recording }); assertEquals(listOf(id(2), id(3), id(4)), near.take(3).map { it.track.videoId })
        assertEquals(39, near.size, "All of the answer, and not only what a queue needs"); assertEquals(1, server.seen.size)
    }

    @Test fun autoplayFallsBackToTheRadio() = runTest {
        val server = FakeServer { json(queue(if (it.body["params"] != null) "{${song(id(6))}}" else "{${song(id(1))}}")) }
        assertEquals(listOf(id(6)), service(server).autoplay(id(1), null, emptySet()).map { it.videoId })
    }

    @Test fun listeningShelfIsItsOwnPage() = runTest {
        val tile = """{"musicCarouselShelfRenderer":{"header":{"musicCarouselShelfBasicHeaderRenderer":{"title":{"runs":[{"text":"Quick picks"}]}}},"contents":[${row(id(50), "Quick")}]}}"""
        val server = FakeServer { seen ->
            when {
                seen.endpoint == "next" -> json(queue(*(10..18).map { "{${song(id(it), artist = "Same")}}" }.toTypedArray(), "{${song(id(30))}}", "{${song(id(1))}}"))
                seen.browseId == "FEmusic_history" -> json(page("""{"musicShelfRenderer":{"title":{"runs":[{"text":"Today"}]},"contents":[${row(id(1), "One")},${row(id(2), "Two", "Other")}]}}"""))
                else -> json(page(tile))
            }
        }
        val service = service(server)
        val first = service.home()
        assertEquals(listOf("Quick picks"), first.items.map { it.title })
        assertEquals(1, server.seen.size)
        val second = service.home(first.continuation)
        assertEquals("Based on your recent listening", second.items.single().title)
        assertEquals(listOf(id(10), id(11), id(30)), second.items.single().cards.map { it.id })
        assertNull(second.continuation)
    }

    @Test fun rejectionNeedsTheAccountsOwnAnswer() = runTest {
        var menuStatus = 200
        var menu = ACCOUNT_MENU
        val server = FakeServer { if (it.endpoint == "account/account_menu") json(menu, menuStatus) else json("{}", 403) }
        val session = FakeSession(true)
        val service = service(server, session)
        assertFailsWith<MusicError.Unavailable> { service.album("MPREb_example") }
        menu = "<html>"; menuStatus = 500
        assertFailsWith<MusicError.Unavailable> { service.album("MPREb_example") }
        assertEquals(0, session.rejections)
        menu = ANONYMOUS_MENU; menuStatus = 200
        assertFailsWith<MusicError.SignedOut> { service.album("MPREb_example") }
        menu = "{}"; menuStatus = 401
        assertFailsWith<MusicError.SignedOut> { service.album("MPREb_example") }
        assertEquals(2, session.rejections)
    }

    @Test fun failuresBecomePlainErrors() = runTest {
        var status = 429
        val server = FakeServer { seen ->
            when (status) {
                302 -> respond("", HttpStatusCode.Found, headersOf("Location", "https://www.google.com/sorry/index"))
                -1 -> throw RuntimeException("https://music.youtube.com/?secret=1")
                else -> json("not json", status, "Retry-After" to "30")
            }
        }
        val service = service(server, FakeSession(false))
        assertEquals(30, assertFailsWith<MusicError.RateLimited> { service.explore() }.retryAfterSeconds)
        status = 302
        server.seen.clear()
        assertFailsWith<MusicError.RateLimited> { service.search("x y", SearchFilter.All) }
        assertEquals(listOf("music.youtube.com"), server.seen.map { it.host }, "redirects are never followed")
        status = -1
        assertEquals("No connection", assertFailsWith<MusicError.Offline> { service.mood("abc") }.message)
        status = 200
        assertFailsWith<MusicError.Unexpected> { service.mood("abc") }
        server.seen.clear()
        assertFailsWith<MusicError.NeedsSignIn> { service.librarySongs() }
        assertFailsWith<MusicError.NeedsSignIn> { service.rate(id(1), Rating.Liked) }
        assertFailsWith<MusicError.Unavailable> { service.playlistMore("tampered") }
        assertTrue(server.seen.isEmpty())
    }

    @Test fun accountChangesAreSentOnce() = runTest {
        var reply = """{"status":"STATUS_SUCCEEDED"}"""
        var status = 200
        val server = FakeServer { json(reply, status, "Set-Cookie" to "SIDCC=new; Domain=.youtube.com") }
        val session = FakeSession(true).apply { pageId = "42" }
        val service = service(server, session)
        fun last() = server.seen.last()

        service.rate(id(1), Rating.Disliked)
        assertEquals("like/dislike", last().endpoint)
        assertEquals(id(1), last().body["target"]["videoId"].string)
        assertEquals("42", last().body["context"]["user"]["onBehalfOfUser"].string)
        assertEquals(1, session.renewals.size)
        service.setAlbumSaved("OLAK5uy_x", false)
        assertEquals("like/removelike" to "OLAK5uy_x", last().endpoint to last().body["target"]["playlistId"].string)
        service.addToPlaylist("VLPLmine", listOf(id(1), "bad"))
        assertEquals("PLmine", last().body["playlistId"].string)
        assertEquals(id(1), last().body["actions"].items.single()["addedVideoId"].string)
        service.moveInPlaylist("PLmine", "A1", null)
        assertNull(last().body["actions"].at(0)["movedSetVideoIdSuccessor"])
        service.moveInPlaylist("PLmine", "A1", "B2")
        assertEquals("B2", last().body["actions"].at(0)["movedSetVideoIdSuccessor"].string)
        service.removeFromPlaylist("PLmine", listOf(Track(id(1), "", "", setVideoId = "A1")))
        assertEquals("ACTION_REMOVE_VIDEO", last().body["actions"].at(0)["action"].string)
        service.renamePlaylist("PLmine", " New name ")
        assertEquals("New name", last().body["actions"].at(0)["playlistName"].string)
        service.deletePlaylist("PLmine")
        assertEquals("playlist/delete", last().endpoint)
        assertFailsWith<MusicError.Unavailable> { service.createPlaylist("<b>") }
        reply = """{"playlistId":"PLnew"}"""
        assertEquals("PLnew", service.createPlaylist("Road trip", listOf(id(1))))
        assertEquals("PRIVATE", last().body["privacyStatus"].string)

        server.seen.clear()
        reply = """{"status":"STATUS_FAILED","actions":[{"confirmDialogEndpoint":{"dedupeOption":"DEDUPE_OPTION_SKIP"}}]}"""
        assertEquals("Already in this playlist", assertFailsWith<MusicError.Unavailable> { service.addToPlaylist("PLmine", listOf(id(1))) }.message)
        reply = """{"actions":[{"showEngagementPanelEndpoint":{}}]}"""
        assertFailsWith<MusicError.Unavailable> { service.rate(id(1), Rating.Liked) }
        status = 500
        assertEquals(UNCONFIRMED, assertFailsWith<MusicError.Unexpected> { service.rate(id(1), Rating.Liked) }.message)
        assertEquals(3, server.seen.size)
    }

    @Test fun ratingReadsTheSongsOwnMenu() = runTest {
        fun menu(offered: String, toggled: Boolean) = """"menu":{"menuRenderer":{"items":[{"toggleMenuServiceItemRenderer":{"isToggled":$toggled,"defaultServiceEndpoint":{"likeEndpoint":{"status":"$offered"}}}}]}},"""
        var current = menu("LIKE", false)
        fun fresh() = service(FakeServer { json(queue("{${song(id(1), menu = current)}}")) })
        assertEquals(Rating.None, fresh().rating(id(1)))
        current = menu("INDIFFERENT", false)
        assertEquals(Rating.Liked, fresh().rating(id(1)))
        current = menu("LIKE", true)
        assertEquals(Rating.Liked, fresh().rating(id(1)))
    }

    @Test fun aSongIsAskedAboutOnce() = runTest {
        var status = 200
        val server = FakeServer { seen ->
            delay(50)
            if (seen.endpoint == "next") json(queue("{${song(seen.body["videoId"].string!!)}}"), status) else json("{}")
        }
        val session = FakeSession(true)
        val service = service(server, session)
        fun asked() = server.seen.count { it.endpoint == "next" }
        // As a song begins: the heart on the screen, the one in the notification and the words, before the first answer is there.
        listOf(launch { service.rating(id(1)) }, launch { service.rating(id(1)) }, launch { service.lyrics(Track(id(1), "", "")) }).joinAll()
        assertEquals(1, asked())
        assertEquals(id(1), service.trackOf(id(1))?.videoId)
        assertEquals(1, asked())
        service.rate(id(1), Rating.Liked)
        service.rating(id(1))
        assertEquals(2, asked(), "A rating that was changed is read again")
        session.pageId = "42"
        service.rating(id(1))
        assertEquals(3, asked(), "Another channel has ratings of its own")
        status = 500
        repeat(2) { assertFailsWith<MusicError> { service.rating(id(2)) } }
        assertEquals(5, asked(), "A failure is not an answer")
    }
}
