package tide.data

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import okio.FileSystem
import okio.Path
import tide.model.Lyrics
import tide.model.Track
import tide.player.JsonFile
import kotlin.math.abs

/** The part of a song the listener wants to keep, and the [line] sung there, if anyone knows it. */
@Serializable
data class Moment(val id: Long, val track: Track, val fromMs: Long, val toMs: Long, val line: String = "") { val lengthMs get() = toMs - fromMs }

internal const val SHORTEST_MS = 5_000L
internal const val LONGEST_MS = 60_000L

/** Every place at which a part can begin or end without cutting a line in two. */
internal fun edges(lyrics: Lyrics?): List<Long> = if (lyrics?.synced != true) emptyList() else
    lyrics.lines.flatMapIndexed { i, line -> listOfNotNull(line.startMs, line.endMs?.takeIf { end -> end <= (lyrics.lines.getOrNull(i + 1)?.startMs ?: Long.MAX_VALUE) }) }.distinct().sorted()

/**
 * The part around [at], where the listener said "this". They say it once they have heard it, so more of it lies before
 * than after. Whole lines where those are timed, otherwise about twenty seconds.
 */
internal fun partAround(lyrics: Lyrics?, at: Long, durationMs: Long): LongRange {
    val end = if (durationMs > 0) durationMs else Long.MAX_VALUE
    val edges = edges(lyrics)
    fun near(wanted: Long, within: LongRange) = edges.filter { it in within }.minByOrNull { abs(it - wanted) } ?: wanted
    val from = near(at - 12_000, at - 18_000..at - 4_000).coerceAtLeast(0)
    val to = near(at + 8_000, at + 3_000..at + 15_000).coerceAtMost(end)
    return if (to - from >= SHORTEST_MS) from..to else (to - SHORTEST_MS).coerceAtLeast(0)..maxOf(to, SHORTEST_MS.coerceAtMost(end))
}

/** The line that stands for a part: the one sung at [at], or else the first that begins in it. */
internal fun lineIn(lyrics: Lyrics?, part: LongRange, at: Long): String {
    if (lyrics?.synced != true) return ""
    val spoken = lyrics.lines.filter { line -> line.startMs != null && line.text.any(Char::isLetterOrDigit) }
    return (spoken.lastOrNull { it.startMs!! <= at && it.startMs >= part.first - 500 } ?: spoken.firstOrNull { it.startMs!! in part })?.text?.trim().orEmpty()
}

/** Kept in [directory] on this phone, one small file for each listener, and never sent anywhere. */
class MomentStore(private val files: FileSystem, private val directory: Path, private val disk: CoroutineDispatcher = Dispatchers.Default.limitedParallelism(1)) {
    private val changed = MutableStateFlow(0)
    /** Goes up whenever something was added, changed or removed. */
    val changes: StateFlow<Int> = changed.asStateFlow()

    private fun file(who: String) = JsonFile(files, directory / "$who.json", ListSerializer(Moment.serializer()))

    /** The newest first. */
    suspend fun all(who: String): List<Moment> = withContext(disk) { file(who).read().orEmpty() }

    /** Adds [moment], or brings up to date the one with its id. */
    suspend fun keep(who: String, moment: Moment) = change(who) { all -> if (all.any { it.id == moment.id }) all.map { if (it.id == moment.id) moment else it } else (listOf(moment) + all).sortedByDescending { it.id }.take(MOST) }
    suspend fun remove(who: String, id: Long) = change(who) { all -> all.filter { it.id != id } }

    private suspend fun change(who: String, how: (List<Moment>) -> List<Moment>): Unit = withContext(disk) {
        file(who).write(how(file(who).read().orEmpty()))
        changed.update { it + 1 }
    }

    /** Everyone's. */
    suspend fun clear(): Unit = withContext(disk) {
        // Only what it wrote itself.
        files.listOrNull(directory).orEmpty().filter { it.name.endsWith(".json") || it.name.endsWith(".json.new") }.forEach { try { files.delete(it, mustExist = false) } catch (_: okio.IOException) { } }
        changed.update { it + 1 }
    }

    private companion object { const val MOST = 500 }
}

/** Signing out takes the moments along, as it does everything else that belongs to the account. */
fun forgetMoments(store: MomentStore, session: SessionStore, scope: CoroutineScope) {
    scope.launch { session.account.map { it != null }.distinctUntilChanged().drop(1).collect { signedIn -> if (!signedIn) store.clear() } }
}
