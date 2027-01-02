package tide.ui.experiments

import tide.model.Lyrics

private const val TAIL_MS = 25_000L
private const val LEAD_MS = 900L
private const val BLOCK_MS = 20_000L
/** Lines that come back sooner than this are an echo, not a chorus. */
private const val APART_MS = 15_000L

/**
 * Where a song shows best what it is: at its chorus when the timed [lyrics] give it away, otherwise about a third in,
 * which is where most songs have got going. Never so late that it is over at once.
 */
internal fun hookOf(lyrics: Lyrics?, durationMs: Long): Long {
    if (durationMs <= 0) return 0
    val last = (durationMs - TAIL_MS).coerceAtLeast(0)
    val start = lyrics?.let(::chorusOf)?.let { it - LEAD_MS } ?: (durationMs * .32f).toLong().coerceAtMost(75_000)
    return start.coerceIn(0, last)
}

/** When the chorus is first sung: the lines that come round again most, however they are spelled. Null when none do. */
internal fun chorusOf(lyrics: Lyrics): Long? {
    if (!lyrics.synced) return null
    class Sung(val at: Long, val words: String)
    val lines = lyrics.lines.mapNotNull { line ->
        val words = line.text.lowercase().filter { it.isLetterOrDigit() }
        line.startMs?.takeIf { words.isNotEmpty() }?.let { Sung(it, words) }
    }
    val returns = lines.groupBy { it.words }.mapValues { (_, all) ->
        var times = 0; var before = Long.MIN_VALUE / 2
        all.forEach { if (it.at - before >= APART_MS) times++; before = it.at }
        times - 1
    }
    // A long line says more about being the chorus than an "oh" does.
    fun weight(line: Sung) = returns.getValue(line.words) * line.words.length.coerceAtMost(40)
    var best = 0; var first: Long? = null
    lines.forEachIndexed { i, line ->
        if (weight(line) == 0) return@forEachIndexed
        val block = lines.drop(i).take(4).takeWhile { it.at - line.at <= BLOCK_MS }.sumOf(::weight)
        if (block > best) { best = block; first = line.at }
    }
    return first
}
