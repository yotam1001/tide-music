package tide.ui.player

import tide.model.LyricLine

private val Pause = setOf(',', '.', ';', ':', '!', '?', '…', ')', '-', '–', '—')

/**
 * Cuts a line that is too long into parts that [fits], at a pause in the sentence when there is one near.
 * Each part gets its own time: from its words when they are timed, otherwise its share of the line's.
 * [until] is when the next line starts.
 */
internal fun splitLine(line: LyricLine, until: Long?, fits: (String) -> Boolean): List<LyricLine> {
    val text = line.text.trim()
    if (text.isEmpty() || fits(text)) return listOf(line)
    val words = Regex("\\S+").findAll(text).map { it.range }.toList()
    val cuts = mutableListOf(0)
    while (true) {
        val from = cuts.last()
        fun reaches(to: Int) = fits(text.substring(words[from].first, words[to].last + 1))
        if (reaches(words.lastIndex)) break
        var last = from
        while (last + 1 < words.size && reaches(last + 1)) last++
        // Rather a short part that ends where the singer breathes than a full one that ends anywhere.
        val breath = (last downTo from + (last - from + 1) / 2).firstOrNull { text[words[it].last] in Pause }
        cuts += (breath ?: last) + 1
        if (cuts.last() >= words.size) { cuts.removeLast(); break }
    }
    if (cuts.size == 1) return listOf(line)
    val start = line.startMs
    val end = listOfNotNull(line.endMs, until).minOrNull()?.takeIf { start != null && it > start }
    val spans = wordSpans(line.copy(text = text))
    val timed = spans.size == line.words.count { it.text.isNotBlank() } && spans.isNotEmpty()
    fun time(cut: Int): Long? = when {
        cut >= cuts.size -> end
        cut == 0 || start == null -> start
        timed -> spans.firstOrNull { it.from >= words[cuts[cut]].first }?.startMs ?: end
        end != null -> start + (end - start) * words[cuts[cut]].first / text.length
        // Without an end, a usual singing pace.
        else -> start + words[cuts[cut]].first * 75L
    }
    return cuts.indices.map { i ->
        val from = words[cuts[i]].first
        val to = words[(cuts.getOrNull(i + 1) ?: words.size) - 1].last + 1
        LyricLine(text.substring(from, to), time(i), time(i + 1), if (timed) line.words.filter { it.text.isNotBlank() }.filterIndexed { n, _ -> spans[n].from in from until to } else emptyList())
    }
}

/** Every line of a song, the long ones in parts. */
internal fun List<LyricLine>.inParts(fits: (String) -> Boolean): List<LyricLine> =
    flatMapIndexed { i, line -> splitLine(line, getOrNull(i + 1)?.startMs, fits) }
