package tide.player

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import tide.data.MusicError
import tide.data.MusicService
import tide.model.Card
import tide.model.CardKind
import tide.model.SearchFilter
import tide.model.Track

/** What a browsing client asked to hear. [rest] finds the songs of a long list that have not been loaded yet. */
internal class PlayRequest(
    val tracks: List<Track>, val start: Int = 0, val title: String = "", val playlistId: String? = null,
    val radio: Boolean = false, val shuffle: Boolean = false, val rest: (suspend () -> List<Track>)? = null,
)

/** Starts at once with the songs at hand, then adds the rest of a long list behind them. */
internal fun PlayerController.start(request: PlayRequest, scope: CoroutineScope): Job? {
    if (request.radio) playRadio(request.tracks.first())
    else play(request.tracks, request.start, request.title, request.playlistId, request.shuffle)
    val rest = request.rest ?: return null
    return scope.launch {
        val more = try { rest() } catch (stop: CancellationException) { throw stop } catch (_: Exception) { return@launch }
        val now = state.value
        // Something else may play by now, or the phone may have added these itself.
        if (now.contextPlaylistId != request.playlistId) return@launch
        val queued = now.queue.mapTo(HashSet()) { it.videoId }
        more.filter { it.videoId !in queued }.takeIf { it.isNotEmpty() }?.let(::extend)
    }
}

internal enum class CarKind { Root, Home, Playlists, Liked, Downloads, Shuffle, Song, Album, Playlist, Artist }

/** One row or cover in a car. [group] is the heading it stands under. */
internal data class CarItem(
    val id: String, val kind: CarKind, val title: String, val subtitle: String = "", val artworkUrl: String? = null,
    val group: String? = null, val explicit: Boolean = false, val downloaded: Boolean = false,
) {
    val playable get() = kind == CarKind.Song || kind == CarKind.Shuffle
    /** Whether what is inside is shown as covers rather than rows. */
    val covers get() = kind == CarKind.Home || kind == CarKind.Playlists
}

/** A spoken "play …". Assistants fill in what they understood; the words alone are always there. */
internal class Spoken(
    val words: String, val about: About = About.Anything,
    val title: String? = null, val artist: String? = null, val album: String? = null, val playlist: String? = null,
) {
    enum class About { Anything, Song, Artist, Album, Playlist }

    val query = words.ifBlank { listOfNotNull(playlist ?: title ?: album, artist).joinToString(" ") }.trim()
}

/**
 * What a car browses: Home, playlists, liked songs, downloads and search. Main thread only.
 *
 * A node is `kind/id`. A song inside one is `song|node|videoId`, so choosing it plays the whole list
 * from there; songs on Home and in search results start a radio instead.
 */
internal class CarLibrary(
    private val music: MusicService,
    private val downloads: () -> List<Track>,
    private val titles: Titles,
    private val clock: () -> Long,
) {
    class Titles(val home: String, val playlists: String, val likedSongs: String, val downloads: String, val shuffle: String, val songs: String)
    private class Songs(val title: String, val playlistId: String?, val tracks: List<Track>, val next: String? = null)
    private class Kept(val songs: Songs, val at: Long)
    private class Found(val query: String, val items: List<CarItem>, val at: Long)

    private val songs = LinkedHashMap<String, Kept>()
    private var found: Found? = null
    private var generation = 0

    /** Another listener: nothing seen or on its way may be shown to them. */
    fun clear() {
        generation++
        songs.clear()
        found = null
    }

    /** The list changed elsewhere. */
    fun forget(node: String) { songs.remove(node) }

    fun root() = CarItem("root", CarKind.Root, "Tide")

    /** A car has room for a few tabs only, four unless it says otherwise. */
    fun tabs(limit: Int = 4): List<CarItem> = listOf(
        CarItem("home", CarKind.Home, titles.home),
        CarItem("playlists", CarKind.Playlists, titles.playlists),
        CarItem(LIKED, CarKind.Liked, titles.likedSongs),
        CarItem(DOWNLOADS, CarKind.Downloads, titles.downloads),
    ).take(limit.coerceAtLeast(1))

    /** Describes an item without asking YouTube. Null when there can be no such thing. */
    fun item(id: String): CarItem? {
        if (id == "root") return root()
        tabs().firstOrNull { it.id == id }?.let { return it }
        if (id.startsWith("song|")) {
            val (node, videoId) = place(id)
            val track = (if (node == DOWNLOADS) downloads() else songs[node]?.songs?.tracks.orEmpty()).firstOrNull { it.videoId == videoId }
            return track?.item(node, saved())
        }
        val kind = when (id.substringBefore('/')) {
            "playlist" -> CarKind.Playlist
            "album" -> CarKind.Album
            "artist" -> CarKind.Artist
            else -> return null
        }
        return CarItem(id, kind, songs[id]?.songs?.title.orEmpty())
    }

    /** At least the first [wanted] items, if there are that many. */
    suspend fun children(node: String, wanted: Int = SHOWN, tabs: Int = 4): List<CarItem> = settled {
        when (node) {
            "root" -> tabs(tabs)
            "home" -> {
                val asked = generation
                val shelves = music.home().items
                keep("home", Songs("", null, shelves.flatMap { it.cards }.songs()), asked)
                val saved = saved()
                shelves.flatMap { shelf -> shelf.cards.take(12).map { it.item("home", shelf.title, saved) } }
            }
            "playlists" -> {
                var page = music.libraryPlaylists()
                val cards = page.items.toMutableList()
                while (cards.size < wanted) {
                    page = try { music.libraryPlaylists(page.continuation ?: break) } catch (_: MusicError) { break }
                    if (page.items.isEmpty()) break
                    cards += page.items
                }
                // Liked songs have a tab of their own.
                cards.filter { it.node != LIKED }.distinctBy { it.id }.map { it.item(node, null, emptySet()) }
            }
            else -> {
                var list = songsIn(node)
                while (list.tracks.size < wanted) list = try { more(node, list) ?: break } catch (_: MusicError) { break }
                val saved = saved()
                listOf(CarItem("shuffle|$node", CarKind.Shuffle, titles.shuffle)).takeIf { list.tracks.size > 1 }.orEmpty() +
                    list.tracks.distinctBy { it.videoId }.map { it.item(node, saved) }
            }
        }
    }

    /** Songs first, then the artists, albums and playlists. Without a connection, what is downloaded. */
    suspend fun search(query: String): List<CarItem> = settled {
        val text = query.trim()
        if (text.isEmpty()) return@settled emptyList()
        found?.takeIf { it.query == text && clock() - it.at < KEPT_MS }?.let { return@settled it.items }
        val asked = generation
        val node = "search/$text"
        val saved = saved()
        val list = try { songsIn(node).tracks } catch (error: MusicError) {
            return@settled downloaded(text).map { it.item(DOWNLOADS, saved) }.ifEmpty { throw error }
        }
        val others = try { music.search(text, SearchFilter.All).items } catch (_: MusicError) { null }
        val items = list.map { it.item(node, saved, titles.songs) } +
            others.orEmpty().flatMap { shelf -> shelf.cards.filter { it.kind != CardKind.Song }.map { it.item(node, shelf.title, saved) } }.distinctBy { it.id }
        if (asked == generation && others != null) found = Found(text, items, clock())
        items
    }

    /** What to play for a chosen item. Null when it is no longer there. */
    suspend fun request(id: String): PlayRequest? = settled {
        if (id.startsWith("shuffle|")) {
            val node = id.substringAfter('|')
            return@settled songsIn(node, shown = true).takeIf { it.tracks.isNotEmpty() }?.request(node, 0, shuffle = true)
        }
        if (!id.startsWith("song|")) return@settled null
        val (node, videoId) = place(id)
        var list = songsIn(node, shown = true)
        while (list.tracks.none { it.videoId == videoId }) list = more(node, list) ?: return@settled null
        val at = list.tracks.indexOfFirst { it.videoId == videoId }
        if (node == "home" || node.startsWith("search/")) PlayRequest(listOf(list.tracks[at]), radio = true) else list.request(node, at)
    }

    /** What to play for a spoken request. Null when nothing matches. */
    suspend fun request(spoken: Spoken): PlayRequest? = settled {
        val query = spoken.query
        if (query.isEmpty()) return@settled anything()
        try {
            if (query.equals(titles.likedSongs, true)) return@settled collection(LIKED)
            val filter = when (spoken.about) {
                Spoken.About.Anything -> SearchFilter.All
                Spoken.About.Song -> SearchFilter.Songs
                Spoken.About.Artist -> SearchFilter.Artists
                Spoken.About.Album -> SearchFilter.Albums
                Spoken.About.Playlist -> SearchFilter.Playlists
            }
            if (filter == SearchFilter.Playlists) own(spoken.playlist ?: query)?.let { return@settled collection(it.node) }
            val best = music.search(query, filter).items.firstNotNullOfOrNull { it.cards.firstOrNull() }
                ?: (if (filter == SearchFilter.All) null else music.search(query, SearchFilter.All).items.firstNotNullOfOrNull { it.cards.firstOrNull() })
                ?: return@settled null
            if (best.kind == CardKind.Song) PlayRequest(listOf(best.track()), radio = true) else collection(best.node)
        } catch (error: MusicError) {
            downloaded(query).takeIf { it.isNotEmpty() }?.let { PlayRequest(it, 0, titles.downloads) } ?: throw error
        }
    }

    /** "Play music", with nothing to carry on with. */
    private suspend fun anything(): PlayRequest? {
        var trouble: MusicError? = null
        for (node in listOf(LIKED, "home", DOWNLOADS)) {
            val list = try { songsIn(node) } catch (error: MusicError) { trouble = trouble ?: error; continue }
            if (list.tracks.isNotEmpty()) return list.request(node, 0, shuffle = node != "home")
        }
        throw trouble ?: return null
    }

    private suspend fun own(name: String): Card? {
        val mine = try { music.libraryPlaylists().items } catch (_: MusicError) { return null }
        return mine.firstOrNull { it.title.equals(name, true) } ?: mine.firstOrNull { it.title.contains(name, true) }
    }

    private suspend fun collection(node: String) = songsIn(node).takeIf { it.tracks.isNotEmpty() }?.request(node, 0)

    private fun downloaded(query: String): List<Track> {
        val words = query.lowercase().split(' ').filter { it.isNotEmpty() }
        return downloads().filter { track -> "${track.title} ${track.artist} ${track.album}".lowercase().let { text -> words.all { it in text } } }
    }

    private fun Songs.request(node: String, at: Int, shuffle: Boolean = false): PlayRequest {
        val asked = generation
        return PlayRequest(tracks, at, title, playlistId, shuffle = shuffle, rest = if (next == null) null else {
            {
                var list = this
                while (asked == generation) list = try { more(node, list) ?: break } catch (_: MusicError) { break }
                // The next listener's songs have no place in this one's queue.
                if (asked == generation) list.tracks.drop(tracks.size) else emptyList()
            }
        })
    }

    /** [shown] asks for the list a car already has on its screen, however old. */
    private suspend fun songsIn(node: String, shown: Boolean = false): Songs {
        if (node == DOWNLOADS) return Songs(titles.downloads, null, downloads())
        val asked = generation
        songs[node]?.takeIf { shown || clock() - it.at < KEPT_MS }?.let {
            keep(node, it.songs, asked, it.at)
            return it.songs
        }
        return load(node).also { keep(node, it, asked) }
    }

    /** [list] with its next page, or null when it is complete. */
    private suspend fun more(node: String, list: Songs): Songs? {
        val next = list.next ?: return null
        if (list.tracks.size >= LONGEST) return null
        val asked = generation
        val page = music.playlistMore(next)
        if (page.items.isEmpty()) return null
        val longer = Songs(list.title, list.playlistId, list.tracks + page.items, page.continuation.takeIf { it != next })
        if (songs[node]?.songs === list) keep(node, longer, asked)
        return longer
    }

    private fun keep(node: String, list: Songs, asked: Int, at: Long = clock()) {
        if (asked != generation) return
        songs.remove(node)
        songs[node] = Kept(list, at)
        if (songs.size > 8) songs.remove(songs.keys.first())
    }

    /** An answer that the account changed under belongs to the one before, so it is asked for again. */
    private suspend fun <T> settled(load: suspend () -> T): T {
        while (true) {
            val asked = generation
            val answer = try { load() } catch (error: MusicError) { if (asked != generation) continue else throw error }
            if (asked == generation) return answer
        }
    }

    private suspend fun load(node: String): Songs {
        val id = node.substringAfter('/')
        return when (node.substringBefore('/')) {
            "playlist" -> music.playlist(id).let { Songs(if (node == LIKED) titles.likedSongs else it.card.title, id, it.tracks.items, it.tracks.continuation) }
            "album" -> music.album(id).let { Songs(it.card.title, it.audioPlaylistId, it.tracks) }
            "artist" -> music.artist(id).let { Songs(it.card.title, it.songsPlaylistId, it.topSongs) }
            "search" -> Songs(id, null, music.search(id, SearchFilter.Songs).items.flatMap { it.cards }.songs())
            "home" -> Songs("", null, music.home().items.flatMap { it.cards }.songs())
            else -> throw MusicError.Unexpected("Unknown folder")
        }
    }

    private fun saved() = downloads().mapTo(HashSet()) { it.videoId }

    /** A search can hold any character, a video id cannot. */
    private fun place(id: String) = id.substringAfter('|').let { it.substringBeforeLast('|') to it.substringAfterLast('|') }

    private fun List<Card>.songs() = filter { it.kind == CardKind.Song }.map { it.track() }.distinctBy { it.videoId }

    private val Card.node get() = "${kind.name.lowercase()}/$id"

    private fun Card.track() = Track(
        id, title, artists.joinToString { it.name }.ifEmpty { subtitle }, artists,
        durationSeconds = durationSeconds, artworkUrl = artworkUrl, explicit = explicit,
    )

    private fun Track.item(node: String, saved: Set<String>, group: String? = null) =
        CarItem("song|$node|$videoId", CarKind.Song, title, artist, artworkUrl, group, explicit, videoId in saved)

    private fun Card.item(parent: String, group: String?, saved: Set<String>): CarItem {
        val song = kind == CardKind.Song
        return CarItem(
            if (song) "song|$parent|$id" else node, CarKind.valueOf(kind.name), title, subtitle, artworkUrl, group, explicit, song && id in saved,
        )
    }

    companion object {
        const val LIKED = "playlist/LM"
        const val DOWNLOADS = "downloads"
        /** Folders whose contents belong to the account. */
        val OWN = listOf("home", "playlists", LIKED)
        /** Cars don't ask for pages, and everything must fit in one message to them. */
        const val SHOWN = 200
        private const val LONGEST = 5_000
        private const val KEPT_MS = 10 * 60_000L
    }
}

/** True for the errors that only signing in can solve, as the player words them. */
internal fun asksForSignIn(message: String?) = message != null && (message == MusicError.SignedOut().message || message == MusicError.NeedsSignIn().message)
