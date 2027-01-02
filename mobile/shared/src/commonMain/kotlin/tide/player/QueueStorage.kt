package tide.player

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import okio.FileSystem
import okio.Path
import tide.model.Track

/** What comes back after a restart. Holds songs, never stream addresses. */
@Serializable
data class SavedQueue(
    val tracks: List<Track>,
    /** While shuffled: positions in [tracks], in the order before shuffling. */
    val unshuffled: List<Int>? = null,
    val repeat: RepeatMode = RepeatMode.Off,
    val contextTitle: String = "",
    val contextPlaylistId: String? = null,
    /** Entries that are only a part of their song, by their place in [tracks]: from and to, in milliseconds. */
    val parts: Map<Int, List<Long>> = emptyMap(),
)

/** Kept apart from the queue because it changes every few seconds. */
@Serializable
data class SavedPosition(val index: Int, val videoId: String, val positionMs: Long)

interface QueueStorage {
    fun load(): Pair<SavedQueue, SavedPosition?>?
    fun save(queue: SavedQueue)
    fun save(position: SavedPosition)
}

class FileQueueStorage(
    files: FileSystem,
    directory: Path,
    scope: CoroutineScope,
    writer: CoroutineDispatcher = Dispatchers.Default,
) : QueueStorage {
    private val queueFile = JsonFile(files, directory / "queue.json", SavedQueue.serializer())
    private val positionFile = JsonFile(files, directory / "position.json", SavedPosition.serializer())
    private val queue = MutableStateFlow<SavedQueue?>(null)
    private val position = MutableStateFlow<SavedPosition?>(null)

    init {
        scope.launch(writer) { queue.filterNotNull().collect { queueFile.write(it) } }
        scope.launch(writer) { position.filterNotNull().collect { positionFile.write(it) } }
    }

    override fun load() = queueFile.read()?.let { it to positionFile.read() }
    override fun save(queue: SavedQueue) { this.queue.value = queue }
    override fun save(position: SavedPosition) { this.position.value = position }
}
