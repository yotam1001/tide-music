package tide.car

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import platform.MediaPlayer.MPRemoteCommandCenter
import platform.MediaPlayer.MPRepeatType
import platform.MediaPlayer.MPShuffleType
import tide.car.CarLibrary.Choice
import tide.data.MusicError
import tide.data.MusicService
import tide.data.Ratings
import tide.data.SessionStore
import tide.model.Account
import tide.model.Card
import tide.model.CardKind
import tide.model.Page
import tide.model.PlaylistPage
import tide.model.Rating
import tide.model.Shelf
import tide.model.Track
import tide.player.Download
import tide.player.DownloadStatus
import tide.player.Downloads
import tide.player.FakeMusic
import tide.player.Likes
import tide.player.PlayerController
import tide.player.PlayerState
import tide.player.RemoteModes
import tide.player.RepeatMode
import tide.player.artworkAt
import tide.player.mode
import tide.player.track
import tide.player.tracks
import tide.player.type
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

internal class Service : MusicService by FakeMusic() {
    val rated = mutableListOf<Pair<String, Rating>>()
    var known = Rating.None
    var refuse = false
    var asked = 0
    var shelves = emptyList<Shelf>()
    var library = mapOf<String?, Page<Card>>()
    var songs = Page(tracks("a", "b"), "more")
    var more = mapOf<String, Page<Track>>()

    var offline = false
    override suspend fun home(continuation: String?) = if (offline) throw MusicError.Offline() else Page(shelves)
    override suspend fun libraryPlaylists(continuation: String?) = library.getValue(continuation)
    override suspend fun playlist(id: String) = PlaylistPage(card(CardKind.Playlist, id), "", false, null, songs)
    override suspend fun playlistMore(continuation: String) = more[continuation] ?: throw MusicError.Offline()
    override suspend fun rating(videoId: String): Rating { asked++; return known }
    override suspend fun rate(videoId: String, rating: Rating) {
        if (refuse) throw MusicError.Offline()
        rated += videoId to rating
    }
}

internal class Player : PlayerController {
    override val state = MutableStateFlow(PlayerState())
    val calls = mutableListOf<String>()
    override fun play(tracks: List<Track>, startIndex: Int, contextTitle: String, playlistId: String?, shuffle: Boolean) {
        calls += "play ${tracks.joinToString("") { it.videoId }} $startIndex $contextTitle $playlistId $shuffle"
        state.value = PlayerState(tracks, startIndex, contextPlaylistId = playlistId)
    }
    override fun playRadio(seed: Track) { calls += "radio ${seed.videoId}" }
    override fun extend(tracks: List<Track>) { calls += "extend ${tracks.joinToString("") { it.videoId }}" }
    override fun setShuffle(on: Boolean) { state.value = state.value.copy(shuffle = on) }
    override fun setRepeat(mode: RepeatMode) { state.value = state.value.copy(repeat = mode) }
    override fun playNext(tracks: List<Track>) = Unit
    override fun addToQueue(tracks: List<Track>) = Unit
    override fun jumpTo(index: Int) { calls += "jump $index" }
    override fun move(from: Int, to: Int) = Unit
    override fun removeAt(index: Int) = Unit
    override fun clearUpcoming() = Unit
    override fun togglePlay() = Unit
    override fun next() = Unit
    override fun previous() = Unit
    override fun seekTo(ms: Long) = Unit
    override fun setAutoplay(on: Boolean) = Unit
    override fun sleepIn(minutes: Int?) = Unit
    override fun sleepAfterTrack(on: Boolean) = Unit
    override fun stop() = Unit
}

internal class Kept(vararg items: Download) : Downloads {
    override val items = MutableStateFlow(items.toList())
    override fun add(tracks: List<Track>) = Unit
    override fun remove(videoIds: Set<String>) = Unit
    override suspend fun usage() = 0L to 0L
    override suspend fun clearCache() = Unit
}

internal class Session : SessionStore {
    override val account = MutableStateFlow<Account?>(Account("Ann", "@ann"))
    override val rejected = MutableStateFlow(false)
    override suspend fun adopt(cookieHeader: String, userAgent: String) = error("unused")
    override suspend fun accounts() = emptyList<Account>()
    override suspend fun switchTo(account: Account) = Unit
    override suspend fun signOut() = Unit
}

internal fun card(kind: CardKind, id: String) = Card(kind, id, "Title $id", "By someone")

@OptIn(ExperimentalCoroutinesApi::class, ExperimentalForeignApi::class)
class CarTest {
    private val music = Service()
    private val player = Player()
    private val session = Session()
    private val ratings = Ratings()
    private fun TestScope.library(downloads: Downloads = Kept()) = CarLibrary(music, downloads, player, backgroundScope)
    private fun TestScope.likes() = Likes(music, session, ratings, player, backgroundScope)
    private fun carTest(body: suspend TestScope.() -> Unit) = runTest(UnconfinedTestDispatcher()) { body() }

    @Test fun home_keeps_its_shelves_and_a_song_there_starts_a_radio() = carTest {
        music.shelves = listOf(
            Shelf("Mixed", listOf(card(CardKind.Album, "al"), card(CardKind.Song, "s1"), card(CardKind.Artist, "ar"), card(CardKind.Song, "s2"))),
            Shelf("Empty", emptyList()),
            Shelf("Long", List(30) { card(CardKind.Playlist, "p$it") }),
        )
        val library = library()
        val shown = library.sections("home", 100)
        assertEquals(listOf<String?>("Mixed", "Long"), shown.map { it.title })
        assertEquals(12, shown[1].rows.size)
        assertEquals("album/al", (shown[0].rows[0].choice as Choice.Open).node)
        assertEquals(listOf(null, "s1", null, "s2"), shown[0].rows.map { it.videoId })
        library.play(shown[0].rows[3].choice)
        assertEquals(listOf("radio s2"), player.calls)
    }

    @Test fun a_song_plays_its_whole_list_and_the_rest_joins_behind() = carTest {
        music.more = mapOf("more" to Page(tracks("c"), "last"), "last" to Page(tracks("d")))
        val library = library()
        val rows = library.sections("playlist/P", 100).single().rows
        assertEquals(listOf("Shuffle", "Song a", "Song b"), rows.map { it.title })
        library.play(rows[2].choice)
        assertEquals(listOf("play ab 1 Title P P false", "extend cd"), player.calls)
        player.calls.clear()
        library.play(rows[0].choice)
        assertEquals("play ab 0 Title P P true", player.calls.first())
    }

    @Test fun a_broken_second_page_keeps_the_first_playing() = carTest {
        val library = library()
        library.play(library.sections("playlist/P", 100).single().rows[1].choice)
        assertEquals(listOf("play ab 0 Title P P false"), player.calls)
    }

    @Test fun playlists_leave_out_liked_songs_and_stop_at_the_cars_limit() = carTest {
        music.library = mapOf(
            null to Page(listOf(card(CardKind.Playlist, "LM"), card(CardKind.Playlist, "1")), "x"),
            "x" to Page(listOf(card(CardKind.Playlist, "2")), "y"),
        )
        assertEquals(listOf("Title 1", "Title 2"), library().sections("playlists", 2).single().rows.map { it.title })
    }

    @Test fun downloads_show_only_finished_songs() = carTest {
        val kept = Kept(Download(track("a"), DownloadStatus.Done, 1f), Download(track("b"), DownloadStatus.Downloading, .5f))
        val library = library(kept)
        val rows = library.sections("downloads", 100).single().rows
        assertEquals(listOf("Song a"), rows.map { it.title }, "one song needs no Shuffle")
        kept.items.value = emptyList()
        assertTrue(library.sections("downloads", 100).isEmpty())
    }

    @Test fun lists_fit_the_car() {
        fun section(size: Int) = CarLibrary.Section("$size", List(size) { CarLibrary.Row("", "", null, Choice.Open("", "")) })
        val all = listOf(section(5), section(5), section(5))
        assertEquals(listOf(5, 3), fit(all, 3, 8).map { it.rows.size })
        assertEquals(listOf(5), fit(all, 1, 100).map { it.rows.size })
        assertEquals(1, fit(all, 3, 5).size, "no empty section may be left")
    }

    @Test fun notices_say_what_to_do() {
        assertTrue(noticeFor(MusicError.Offline()).retry)
        assertFalse(noticeFor(MusicError.SignedOut()).retry)
        assertEquals("Couldn't load this", noticeFor(IllegalStateException("secret")).title)
        assertEquals("No liked songs yet", emptyNotice("playlist/LM").title)
    }

    @Test fun a_like_from_the_car_is_sent_once_and_taken_back_when_refused() = carTest {
        val likes = likes()
        assertNull(likes.liked.value)
        likes.set(true)
        player.play(tracks("a"))
        assertEquals(false, likes.liked.value)
        likes.set(true)
        likes.set(true)
        assertEquals(true, likes.liked.value)
        assertEquals(listOf("a" to Rating.Liked), music.rated)
        music.refuse = true
        likes.toggle()
        assertEquals(true, likes.liked.value, "the heart lied about a refused change")
        session.account.value = null
        assertNull(likes.liked.value)
        assertTrue(ratings.values.value.isEmpty())
    }

    @Test fun ratings_are_asked_for_only_when_a_song_stays() = carTest {
        music.known = Rating.Liked
        val likes = likes()
        player.play(tracks("a"))
        advanceTimeBy(1_000)
        player.play(tracks("b"))
        advanceTimeBy(3_100)
        assertEquals(1, music.asked)
        assertEquals(true, likes.liked.value)
    }

    @Test fun the_cars_buttons_follow_the_player() = carTest {
        val center = MPRemoteCommandCenter.sharedCommandCenter()
        RemoteModes(player, likes(), backgroundScope)
        assertFalse(center.likeCommand.enabled || center.changeShuffleModeCommand.enabled || center.changeRepeatModeCommand.enabled)
        player.play(tracks("a"))
        player.setShuffle(true)
        player.setRepeat(RepeatMode.One)
        ratings.put("a", Rating.Liked)
        assertTrue(center.likeCommand.enabled && center.likeCommand.active)
        assertEquals(MPShuffleType.MPShuffleTypeItems, center.changeShuffleModeCommand.currentShuffleType)
        assertEquals(MPRepeatType.MPRepeatTypeOne, center.changeRepeatModeCommand.currentRepeatType)
        RepeatMode.entries.forEach { assertEquals(it, it.type.mode) }
        session.account.value = null
        assertFalse(center.likeCommand.enabled)
    }

    @Test fun covers_are_asked_for_at_the_size_shown() {
        assertEquals("https://lh3.googleusercontent.com/x=w120-h120-l90", artworkAt("https://lh3.googleusercontent.com/x=w544-h544-l90", 120))
    }
}
