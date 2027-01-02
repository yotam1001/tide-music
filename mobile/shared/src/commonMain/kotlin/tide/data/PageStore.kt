package tide.data

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import okio.FileSystem
import okio.Path
import tide.model.Card
import tide.model.ExplorePage
import tide.model.Shelf
import tide.player.JsonFile

/** What Home showed last. */
@Serializable
data class SavedHome(val shelves: List<Shelf>, val explore: ExplorePage? = null, val playlists: List<Card> = emptyList())

/** The last Home of each account, in the system's cache [directory], so that it is there before the connection answers. */
class PageStore(
    private val files: FileSystem,
    private val directory: Path,
    private val disk: CoroutineDispatcher = Dispatchers.Default.limitedParallelism(1),
) {
    /** [who] is a number made from the account, never its name. */
    suspend fun home(who: String): SavedHome? = withContext(disk) { file(who).read()?.takeIf { it.shelves.isNotEmpty() } }
    suspend fun keepHome(who: String, home: SavedHome) { withContext(disk) { file(who).write(home) } }
    suspend fun clear() = withContext(disk) { try { files.deleteRecursively(directory, mustExist = false) } catch (_: okio.IOException) { } }

    private fun file(who: String) = JsonFile(files, directory / "home-$who.json", SavedHome.serializer())
}
