package tide.data

import tide.model.LyricLine
import tide.model.LyricWord

private const val MAX_TEXT = 128_000
private val OFFSET = Regex("\\[offset:[+-]?[1-9]", RegexOption.IGNORE_CASE)
private val STAMP = Regex("\\[(\\d{1,3}):([0-5]\\d)(?:[.:](\\d{1,3}))?]")

/** Reads LRC text. Null when it is unusable or runs past the song. */
internal fun lrcLines(raw: String?, durationSeconds: Int): List<LyricLine>? {
    if (raw == null || raw.length > MAX_TEXT || OFFSET.containsMatchIn(raw)) return null
    val lines = mutableListOf<LyricLine>()
    for (row in raw.lineSequence().take(2000)) {
        val times = mutableListOf<Long>()
        var position = 0
        while (true) {
            val match = STAMP.find(row, position)?.takeIf { it.range.first == position } ?: break
            val (minutes, seconds, fraction) = match.destructured
            val at = (minutes.toLong() * 60 + seconds.toLong()) * 1000 + fraction.ifEmpty { "0" }.padEnd(3, '0').toLong()
            if (at > (durationSeconds + 5) * 1000L) return null
            times += at
            position = match.range.last + 1
        }
        val text = clean(row.substring(position), 500)
        times.mapTo(lines) { LyricLine(text, it) }
        if (lines.size > 1000) return null
    }
    return lines.sortedBy { it.startMs }.takeIf { it.isNotEmpty() }
}

private class WordRow(var text: String? = null, var start: Long? = null)
private class LineRow(var text: String? = null, var start: Long? = null, var end: Long? = null, val words: MutableList<WordRow> = mutableListOf())

/**
 * Reads LRCLIB's word-timed "lyricsfile". It is YAML, of which this accepts only the plain layout LRCLIB
 * writes (a `lines` list of text, start_ms, end_ms and words); anything else returns null and the
 * line-timed lyrics are used instead.
 */
internal fun wordTimedLines(raw: String?, durationSeconds: Int): List<LyricLine>? {
    if (raw == null || raw.length > MAX_TEXT) return null
    val rows = readRows(raw)?.takeIf { it.size in 1..1000 } ?: return null
    val limit = (durationSeconds + 5) * 1000L
    val lines = mutableListOf<LyricLine>()
    var previous = 0L
    rows.forEachIndexed { index, row ->
        val text = row.text ?: return null
        val start = row.start ?: return null
        val end = row.end
        if (text.length > 500 || text.any { it.isISOControl() } || start !in previous..limit || (end != null && end !in start..limit)) return null
        previous = start
        if (row.words.size > 100) return null
        var last = start
        for (word in row.words) {
            val at = word.start ?: return null
            if (word.text.isNullOrEmpty() || at !in last..(end ?: limit)) return null
            last = at
        }
        // The highlight sweeps left to right, so lines with right-to-left text stay line-timed, as on desktop.
        val usable = row.words.isNotEmpty() && row.words.joinToString("") { it.text!! } == text && text.none(::isRightToLeft)
        val finish = end ?: rows.getOrNull(index + 1)?.start?.coerceAtLeast(last) ?: limit
        val words = if (!usable) emptyList() else row.words.mapIndexed { i, word ->
            LyricWord(word.text!!, word.start!!, row.words.getOrNull(i + 1)?.start ?: finish)
        }
        lines += LyricLine(text, start, end, words)
    }
    return lines
}

internal fun isRightToLeft(char: Char) =
    char in '\u0590'..'\u08FF' || char in '\uFB1D'..'\uFDFF' || char in '\uFE70'..'\uFEFF'

private fun readRows(raw: String): List<LineRow>? {
    val rows = mutableListOf<LineRow>()
    var inLines = false
    var lineDash = -1
    var wordDash = -1
    for (source in raw.lineSequence()) {
        val line = source.trimEnd('\r')
        if (line.isBlank()) continue
        var indent = line.indexOfFirst { it != ' ' }
        val isItem = line.startsWith("- ", indent)
        if (indent == 0 && !isItem) {
            // A top-level key: only `lines` matters.
            inLines = line.trimEnd() == "lines:"
            if (!inLines && line.startsWith("lines:")) return null
            continue
        }
        if (!inLines) continue
        var inWord = false
        if (isItem) {
            when {
                lineDash == -1 || indent == lineDash -> { lineDash = indent; wordDash = -1; rows += LineRow() }
                indent > lineDash || indent == wordDash -> {
                    if (wordDash == -1) wordDash = indent
                    if (indent != wordDash) return null
                    rows.last().words += WordRow()
                }
                else -> return null
            }
            inWord = indent == wordDash
            indent += 2
        } else {
            inWord = wordDash != -1 && indent == wordDash + 2
            if (!inWord && indent != lineDash + 2) return null
        }
        val field = line.substring(indent)
        val colon = field.indexOf(':')
        if (colon <= 0 || (colon + 1 < field.length && field[colon + 1] != ' ')) return null
        val key = field.substring(0, colon)
        val value = field.substring(colon + 1).trim()
        val row = rows.lastOrNull() ?: return null
        if (inWord) {
            val word = row.words.lastOrNull() ?: return null
            when (key) {
                "text" -> word.text = scalar(value) ?: return null
                "start_ms" -> word.start = value.toLongOrNull() ?: return null
            }
        } else when (key) {
            "text" -> row.text = scalar(value) ?: return null
            "start_ms" -> row.start = value.toLongOrNull() ?: return null
            "end_ms" -> if (value != "null" && value != "~" && value.isNotEmpty()) row.end = value.toLongOrNull() ?: return null
            "words" -> if (value.isNotEmpty() && value != "[]") return null else wordDash = -1
        }
    }
    return rows
}

/** A one-line YAML string; null for anything with special meaning (tags, anchors, blocks, comments). */
private fun scalar(value: String): String? = when {
    value.startsWith('\'') -> value.takeIf { it.length >= 2 && it.endsWith('\'') }?.substring(1, value.length - 1)
        ?.let { inner -> inner.replace("''", "").takeIf { '\'' !in it }?.let { inner.replace("''", "'") } }
    value.startsWith('"') -> try {
        // YAML's double-quoted escapes used here are the JSON ones.
        LenientJson.parseToJsonElement(value).string
    } catch (_: IllegalArgumentException) { null }
    value.isEmpty() || value[0] in "&*!|>%@`{}[],#?" || " #" in value || ": " in value -> null
    else -> value
}
