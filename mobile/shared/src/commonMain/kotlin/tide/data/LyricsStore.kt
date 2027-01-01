package tide.data

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okio.FileSystem
import okio.Path
import tide.model.Lyrics
import tide.player.JsonFile

/**
 * The words of downloaded songs, one small file each in [directory], so they show without a connection.
 * One thing at a time on [disk], so that deleting a song's words also undoes a write just before it.
 */
class LyricsStore(
    private val files: FileSystem,
    private val directory: Path,
    private val disk: CoroutineDispatcher = Dispatchers.Default.limitedParallelism(1),
) {
    /** Null when there are none or the file is damaged. */
    suspend fun read(videoId: String): Lyrics? = withContext(disk) { file(videoId)?.read()?.takeIf { it.lines.isNotEmpty() } }

    suspend fun write(videoId: String, lyrics: Lyrics) { withContext(disk) { file(videoId)?.write(lyrics) } }

    suspend fun delete(videoId: String) = withContext(disk) {
        try { path(videoId)?.let { files.delete(it, mustExist = false) } } catch (_: okio.IOException) { }
    }

    /** Only YouTube's own ids become file names. */
    private fun path(videoId: String) = videoId(videoId)?.let { directory / "$it.lyrics" }
    private fun file(videoId: String) = path(videoId)?.let { JsonFile(files, it, Lyrics.serializer()) }
}
