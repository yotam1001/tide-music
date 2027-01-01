package tide.stream

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okio.FileSystem
import okio.IOException
import okio.Path
import tide.data.MusicError

/**
 * Keeps reduced player scripts between launches. They hold no account data, so the app's private cache
 * folder is the right [directory].
 */
class PlayerScriptCache(private val files: FileSystem, private val directory: Path) {
    internal fun read(name: String): String? = try {
        files.read(directory / name) { readUtf8() }
    } catch (_: IOException) {
        null
    }

    /** A full disk only costs the next launch a few seconds. */
    internal fun write(name: String, text: String) {
        try {
            files.createDirectories(directory)
            val partial = directory / "$name.partial"
            files.write(partial) { writeUtf8(text) }
            files.atomicMove(partial, directory / name)
            files.list(directory).filter { it.name.endsWith(".js") }
                .sortedByDescending { files.metadataOrNull(it)?.lastModifiedAtMillis ?: 0 }
                .drop(MAX_SCRIPTS)
                .forEach { files.delete(it) }
        } catch (_: IOException) {
        }
    }

    internal fun delete(name: String) {
        try {
            files.delete(directory / name)
        } catch (_: IOException) {
        }
    }

    private companion object {
        const val MAX_SCRIPTS = 4
    }
}

internal class PlayerScript(val name: String, val signatureTimestamp: Int, val preprocessed: String)

/** YouTube's current player script, downloaded and reduced once per version. */
internal class PlayerScripts(
    private val download: suspend (url: String) -> String,
    private val solver: ChallengeSolver,
    private val cache: PlayerScriptCache,
    private val clock: () -> Long,
) {
    private val lock = Mutex()
    private var current: Current? = null
    /** Players the solver couldn't read, and when: each try costs a three-megabyte download. */
    private val unreadable = mutableMapOf<String, Long>()

    private class Current(val id: String, val checkedAt: Long)

    suspend fun get(variant: ScriptVariant): PlayerScript = lock.withLock {
        val id = currentId(CHECK_EVERY_MS)
        val name = "$id-${variant.name.lowercase()}-${ChallengeSolver.VERSION}.js"
        cache.read(name)?.let { saved ->
            val timestamp = saved.substringBefore('\n').removePrefix(HEADER).toIntOrNull()
            if (timestamp != null) return PlayerScript(name, timestamp, saved.substringAfter('\n'))
        }
        unreadable[name]?.let { if (clock() - it < RETRY_UNREADABLE_MS) throw SolverException("This player can't be read") }
        val source = download("$YOUTUBE_ORIGIN/s/player/$id/${variant.path}")
        val (timestamp, preprocessed) = try {
            (signatureTimestamp(source) ?: throw SolverException("The player has no timestamp")) to solver.preprocess(source)
        } catch (error: SolverException) {
            unreadable[name] = clock()
            throw error
        }
        cache.write(name, "$HEADER$timestamp\n$preprocessed")
        PlayerScript(name, timestamp, preprocessed)
    }

    /** Looks for a newer player, unless that was done moments ago. */
    suspend fun refresh() {
        lock.withLock { currentId(RECHECK_AFTER_MS) }
    }

    /** Drops a script that gave no answer. [forGood] also stops downloading it again for a while. */
    suspend fun discard(script: PlayerScript, forGood: Boolean) = lock.withLock {
        cache.delete(script.name)
        if (forGood) unreadable[script.name] = clock()
    }

    private suspend fun currentId(maxAgeMs: Long): String {
        val known = current ?: cache.read(CURRENT)?.split(' ')?.let { (id, at) ->
            at.toLongOrNull()?.takeIf { PLAYER_ID.matches(id) }?.let { Current(id, it) }
        }
        current = known
        if (known != null && clock() - known.checkedAt in 0 until maxAgeMs) return known.id
        val id = try {
            IFRAME_PLAYER.find(download("$YOUTUBE_ORIGIN/iframe_api"))?.groupValues?.get(1)
        } catch (error: CancellationException) {
            throw error
        } catch (error: MusicError) {
            if (known == null || error is MusicError.RateLimited) throw error
            null
        } ?: known?.id ?: throw MusicError.Unexpected("YouTube's player could not be found")
        current = Current(id, clock())
        cache.write(CURRENT, "$id ${clock()}")
        return id
    }

    internal companion object {
        private const val CURRENT = "current"
        private const val HEADER = "//sts="
        private const val CHECK_EVERY_MS = 12 * 60 * 60 * 1000L
        private const val RECHECK_AFTER_MS = 10 * 60 * 1000L
        private const val RETRY_UNREADABLE_MS = 15 * 60 * 1000L
        private val PLAYER_ID = Regex("[0-9a-fA-F]{8,}")
        private val IFRAME_PLAYER = Regex("""player\\?/([0-9a-fA-F]{8,})""")
        private val TIMESTAMP = Regex("""^(?:signatureTimestamp|sts)\s*:\s*([0-9]{5,8})""")

        /** Searches by hand: a regular expression over three megabytes is slow on phones. */
        fun signatureTimestamp(source: String): Int? = listOf("signatureTimestamp", "sts").firstNotNullOfOrNull { word ->
            generateSequence(source.indexOf(word)) { source.indexOf(word, it + 1) }
                .takeWhile { it >= 0 }
                .firstNotNullOfOrNull { at ->
                    TIMESTAMP.find(source.substring(at, minOf(at + 48, source.length)))?.groupValues?.get(1)?.toInt()
                }
        }
    }
}
