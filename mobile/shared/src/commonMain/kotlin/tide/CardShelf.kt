package tide

import okio.BufferedSink
import okio.FileSystem
import okio.Path

/**
 * Where a shared lyrics picture waits for the app it was shared with. Other apps read it in their own time, so it can't go
 * at once; it goes after a day. [now] is also in its name, because not every phone keeps a file's date reliably.
 */
class CardShelf(private val files: FileSystem, private val folder: Path, private val now: () -> Long) {
    fun keep(write: BufferedSink.() -> Unit): Path {
        sweep()
        files.createDirectories(folder)
        return (folder / "$NAME${now()}$TYPE").also { path -> files.write(path) { write() } }
    }

    /** Only ever touches files it named itself. One that can't be deleted is tried again the next time. */
    fun sweep() = files.listOrNull(folder).orEmpty().forEach { path ->
        val made = path.name.takeIf { it.startsWith(NAME) }?.removePrefix(NAME)?.removeSuffix(TYPE)?.toLongOrNull()
        if (made != null && now() - made >= DAY_MS) runCatching { files.delete(path) }
    }

    private companion object {
        const val NAME = "tide-lyrics-"
        const val TYPE = ".png"
        const val DAY_MS = 24 * 60 * 60_000L
    }
}
