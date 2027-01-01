package tide.player

import kotlinx.serialization.Serializable
import okio.FileSystem
import okio.Path
import tide.model.Track

@Serializable
internal data class SavedDownload(
    val track: Track,
    val status: DownloadStatus = DownloadStatus.Queued,
    val quality: AudioQuality,
    /** Which encoding the bytes on disk belong to. */
    val format: String? = null,
    val length: Long = 0,
    val gainDb: Float? = null,
    val reason: String? = null,
)

/**
 * The list of downloads on disk. The whole list can be long, so it is written only now and then;
 * what happened to a few songs since stands in a small file beside it.
 *
 * Both carry a revision, and the small file counts only for the list it was written after. So the
 * process may end at any point, also between the two. Give it its calls one at a time, in order.
 */
internal class DownloadIndex(private val files: FileSystem, directory: Path) {
    @Serializable
    private data class Saved(val songs: List<SavedDownload> = emptyList(), val revision: Long = 0)

    private val all = JsonFile(files, directory / "index.json", Saved.serializer())
    private val recentPath = directory / "recent.json"
    private val recent = JsonFile(files, recentPath, Saved.serializer())
    private var revision = 0L
    private val news = LinkedHashMap<String, SavedDownload>()

    /** [sizeOf] is the size of a song's finished file, or 0: one can be complete without its last note. */
    fun read(sizeOf: (videoId: String) -> Long): List<SavedDownload> {
        val saved = all.read() ?: return emptyList()
        revision = saved.revision
        news.clear()
        recent.read()?.takeIf { it.revision == revision }?.songs?.forEach { news[it.track.videoId] = it }
        return saved.songs.map { old ->
            val it = news[old.track.videoId] ?: return@map old
            val whole = it.status != DownloadStatus.Done && it.length > 0 && sizeOf(it.track.videoId) == it.length
            if (whole) it.copy(status = DownloadStatus.Done, reason = null) else it
        }
    }

    /** Remembers one song of the list in the small file. */
    fun note(song: SavedDownload) {
        news[song.track.videoId] = song
        recent.write(Saved(news.values.toList(), revision))
    }

    /** False when the disk refused: everything noted so far still counts. */
    fun write(songs: List<SavedDownload>): Boolean {
        if (!all.write(Saved(songs, revision + 1))) return false
        revision++
        news.clear()
        try { files.delete(recentPath, mustExist = false) } catch (_: okio.IOException) { }
        return true
    }
}
