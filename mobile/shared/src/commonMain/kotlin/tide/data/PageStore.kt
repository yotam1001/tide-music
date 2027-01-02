package tide.data

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import okio.FileSystem
import okio.Path
import tide.model.*
import tide.player.JsonFile

/** What Home showed last. */
@Serializable
data class SavedHome(val shelves: List<Shelf>, val explore: ExplorePage? = null, val playlists: List<Card> = emptyList())

@Serializable
data class SavedAlbum(val card: Card, val year: String, val tracks: List<Track>, val audioPlaylistId: String?) {
    constructor(page: AlbumPage) : this(page.card, page.year, page.tracks, page.audioPlaylistId)
    val page get() = AlbumPage(card, year, tracks, null, audioPlaylistId)
}

@Serializable
data class SavedPlaylist(val card: Card, val description: String, val tracks: List<Track>) {
    constructor(page: PlaylistPage) : this(page.card, page.description, page.tracks.items)
    val page get() = PlaylistPage(card, description, owned = false, saved = null, Page(tracks))
}

@Serializable
data class SavedArtist(val card: Card, val description: String, val topSongs: List<Track>, val songsPlaylistId: String?, val shelves: List<Shelf>) {
    constructor(page: ArtistPage) : this(page.card, page.description, page.topSongs, page.songsPlaylistId, page.shelves)
    val page get() = ArtistPage(card, description, null, topSongs, songsPlaylistId, shelves)
}

/** The last Home of each account, and the pages opened from it, in the system's cache [directory], so that it is there before the connection answers. */
class PageStore(
    private val files: FileSystem,
    private val directory: Path,
    private val disk: CoroutineDispatcher = Dispatchers.Default.limitedParallelism(1),
) {
    /** [who] is a number made from the account, never its name. */
    suspend fun home(who: String): SavedHome? = withContext(disk) { file(who).read()?.takeIf { it.shelves.isNotEmpty() } }
    suspend fun keepHome(who: String, home: SavedHome) { withContext(disk) { file(who).write(home) } }

    /** An album, playlist or artist as it was last seen, without what only the account can say: whether it is saved or may be edited. */
    suspend fun <T> page(who: String, kind: String, id: String, type: KSerializer<T>): T? = withContext(disk) { path(who, kind, id)?.let { JsonFile(files, it, type).read() } }

    suspend fun <T> keep(who: String, kind: String, id: String, type: KSerializer<T>, page: T) {
        withContext(disk) {
            JsonFile(files, path(who, kind, id) ?: return@withContext, type).write(page)
            // The ones seen longest ago make room.
            files.listOrNull(directory).orEmpty().filter { it.name.startsWith("page-") }.takeIf { it.size > MOST }
                ?.sortedByDescending { files.metadataOrNull(it)?.lastModifiedAtMillis ?: 0 }?.drop(MOST * 3 / 4)
                ?.forEach { try { files.delete(it) } catch (_: okio.IOException) { } }
        }
    }

    /** The recaps YouTube has shown so far. It puts them on Home some days and not on others. */
    suspend fun recaps(who: String): List<Card> = withContext(disk) { recapFile(who).read().orEmpty() }
    suspend fun sawRecaps(who: String, cards: List<Card>) = withContext(disk) {
        val before = recapFile(who).read().orEmpty()
        val all = (cards + before).distinctBy { it.id }.take(12)
        if (all != before) recapFile(who).write(all)
    }

    /** Only ids made of plain letters become file names. */
    private fun path(who: String, kind: String, id: String) = if (PLAIN.matches(id)) directory / "page-$who-$kind-$id.json" else null

    suspend fun clear() = withContext(disk) { try { files.deleteRecursively(directory, mustExist = false) } catch (_: okio.IOException) { } }

    // Not one of the pages, which make room for each other.
    private fun recapFile(who: String) = JsonFile(files, directory / "recaps-$who.json", ListSerializer(Card.serializer()))
    private fun file(who: String) = JsonFile(files, directory / "home-$who.json", SavedHome.serializer())

    private companion object {
        const val MOST = 80
        val PLAIN = Regex("[A-Za-z0-9_-]{1,128}")
    }
}
