package tide.car

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import tide.data.MusicError
import tide.data.MusicService
import tide.model.Card
import tide.model.CardKind
import tide.model.Page
import tide.model.Track
import tide.player.DownloadStatus
import tide.player.Downloads
import tide.player.PlayerController
import tide.ui.state.LIKED_ID

/** What CarPlay browses. The same folders and choices as Android Auto's, plus Downloads. */
internal class CarLibrary(
    private val music: MusicService,
    private val downloads: Downloads,
    private val player: PlayerController,
    private val scope: CoroutineScope,
) {
    /** Songs that play together. [radio]: unrelated songs, so choosing one starts its radio. */
    class Songs(val title: String, val playlistId: String?, val tracks: Page<Track>, val radio: Boolean = false)

    sealed interface Choice {
        class Open(val node: String, val title: String) : Choice
        class Play(val songs: Songs, val index: Int) : Choice
        class Shuffle(val songs: Songs) : Choice
    }

    class Row(val title: String, val subtitle: String, val artworkUrl: String?, val choice: Choice) {
        val videoId get() = (choice as? Choice.Play)?.run { songs.tracks.items[index].videoId }
    }

    class Section(val title: String?, val rows: List<Row>)

    private var extending: Job? = null

    /** The rows of [node]. [limit] is how many the car can show. */
    suspend fun sections(node: String, limit: Int): List<Section> {
        val id = node.substringAfter('/')
        return when (node.substringBefore('/')) {
            "home" -> music.home().items.map { it.section() }
            "playlists" -> listOf(Section(null, playlists(limit).map { it.row() }))
            "downloads" -> songs(Songs("Downloads", null, Page(downloaded())))
            "playlist" -> music.playlist(id).let { songs(Songs(it.card.title, id, it.tracks)) }
            "album" -> music.album(id).let { songs(Songs(it.card.title, it.audioPlaylistId, Page(it.tracks))) }
            "artist" -> music.artist(id).let { songs(Songs(it.card.title, it.songsPlaylistId, Page(it.topSongs))) }
            else -> throw MusicError.Unexpected("Unknown folder")
        }.filter { it.rows.isNotEmpty() }
    }

    fun play(choice: Choice) {
        extending?.cancel()
        when (choice) {
            is Choice.Open -> return
            is Choice.Play -> if (choice.songs.radio) player.playRadio(choice.songs.tracks.items[choice.index]) else start(choice.songs, choice.index, false)
            is Choice.Shuffle -> start(choice.songs, 0, true)
        }
    }

    private fun start(songs: Songs, index: Int, shuffle: Boolean) {
        player.play(songs.tracks.items, index, songs.title, songs.playlistId, shuffle)
        var more = songs.tracks.continuation ?: return
        // A long list starts at once; the rest joins behind it.
        extending = scope.launch {
            val rest = mutableListOf<Track>()
            val asked = mutableSetOf<String>()
            try {
                while (asked.add(more)) {
                    val page = music.playlistMore(more)
                    rest += page.items
                    more = page.continuation ?: break
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // What did arrive still plays.
            }
            if (rest.isNotEmpty() && player.state.value.contextPlaylistId == songs.playlistId) player.extend(rest)
        }
    }

    private suspend fun playlists(limit: Int): List<Card> {
        val all = mutableListOf<Card>()
        val asked = mutableSetOf<String>()
        var more: String? = null
        do {
            val page = music.libraryPlaylists(more)
            // Liked songs have a tab of their own.
            all += page.items.filter { it.id != LIKED_ID }
            more = page.continuation
        } while (more != null && all.size < limit && asked.add(more))
        return all
    }

    private fun downloaded() = downloads.items.value.filter { it.status == DownloadStatus.Done }.map { it.track }

    private fun songs(songs: Songs): List<Section> {
        val tracks = songs.tracks.items
        val shuffle = Row("Shuffle", "", null, Choice.Shuffle(songs)).takeIf { tracks.size > 1 }
        return listOf(Section(null, listOfNotNull(shuffle) + tracks.mapIndexed { at, it -> Row(it.title, it.artist, it.artworkUrl, Choice.Play(songs, at)) }))
    }

    private fun tide.model.Shelf.section(): Section {
        val shown = cards.take(SHELF)
        val songs = Songs(title, null, Page(shown.filter { it.kind == CardKind.Song }.map { it.track() }), radio = true)
        var song = 0
        return Section(title, shown.map { if (it.kind == CardKind.Song) it.row(Choice.Play(songs, song++)) else it.row() })
    }

    private fun Card.row(choice: Choice = Choice.Open("${kind.name.lowercase()}/$id", title)) = Row(title, subtitle, artworkUrl, choice)

    private fun Card.track() = Track(
        id, title, artists.joinToString { it.name }.ifEmpty { subtitle }, artists,
        durationSeconds = durationSeconds, artworkUrl = artworkUrl, explicit = explicit,
    )

    private companion object { const val SHELF = 12 }
}

/** Cars limit what a list may hold. Later rows are left out; playing a song still plays its whole list. */
internal fun fit(sections: List<CarLibrary.Section>, maxSections: Int, maxRows: Int): List<CarLibrary.Section> {
    var left = maxRows
    return sections.take(maxSections).mapNotNull { section ->
        val rows = section.rows.take(left)
        left -= rows.size
        rows.takeIf { it.isNotEmpty() }?.let { CarLibrary.Section(section.title, it) }
    }
}

/** What a list says instead of rows. [retry]: tapping it may help. */
internal data class CarNotice(val title: String, val detail: String, val retry: Boolean = false)

internal val SignInNotice = CarNotice("Sign in to see your music", "Open Tide on your iPhone when you're parked")

internal fun emptyNotice(node: String) = when (node) {
    "home" -> CarNotice("Nothing here yet", "Play some music and suggestions will appear")
    "playlists" -> CarNotice("No playlists yet", "Playlists you make or save appear here")
    "playlist/$LIKED_ID" -> CarNotice("No liked songs yet", "Like a song while it plays and it appears here")
    "downloads" -> CarNotice("No downloads yet", "Download songs in Tide on your iPhone")
    else -> CarNotice("No songs here", "")
}

internal fun noticeFor(error: Throwable) = when (error) {
    is MusicError.SignedOut, is MusicError.NeedsSignIn -> CarNotice("Sign in again", SignInNotice.detail)
    is MusicError.Offline -> CarNotice("No connection", "Tap to try again. Downloads still play", retry = true)
    is MusicError -> CarNotice(error.message ?: "Couldn't load this", "Tap to try again", retry = true)
    else -> CarNotice("Couldn't load this", "Tap to try again", retry = true)
}
