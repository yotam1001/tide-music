package tide.ui.player

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.style.ResolvedTextDirection
import androidx.compose.ui.text.style.TextDirection
import tide.model.LyricLine

internal class WordSpan(val from: Int, val to: Int, val startMs: Long, val endMs: Long)

/** How long a word takes to come to rest after it is sung. */
internal const val SETTLE = 460L

/** Finds each timed word inside the line's text, in order. */
internal fun wordSpans(line: LyricLine): List<WordSpan> {
    var at = 0
    return line.words.mapNotNull { word ->
        val text = word.text.trim()
        val from = if (text.isEmpty()) -1 else line.text.indexOf(text, at)
        if (from < 0) null else WordSpan(from, from + text.length, word.startMs, word.endMs).also { at = it.to }
    }
}

/**
 * For a line timed only as a whole: light runs through its words as it begins. It is quick, so that it reads as the
 * line waking up and never as a claim about when each word is sung.
 */
internal fun sweep(line: LyricLine, until: Long?): List<WordSpan> {
    val start = line.startMs ?: return emptyList()
    val length = ((listOfNotNull(line.endMs, until).filter { it > start }.minOrNull() ?: (start + 3000)) - start)
    val run = (length * .4f).toLong().coerceIn(200, 1100)
    val words = Regex("\\S+").findAll(line.text).map { it.range }.toList()
    return words.map { word ->
        val at = start + run * word.first / line.text.length.coerceAtLeast(1)
        WordSpan(word.first, word.last + 1, at, at + (run * 2 / words.size.coerceAtLeast(1)).coerceIn(160, 420))
    }
}

private const val INTRO = 4000L
private const val GAP = 3500L

/** Adds an empty line wherever nobody sings for a while, before the first line too. */
internal fun List<LyricLine>.withPauses(): List<LyricLine> = buildList {
    val first = this@withPauses.firstOrNull { it.startMs != null }?.startMs ?: 0
    if (first >= INTRO && this@withPauses.first().text.isNotBlank()) add(LyricLine("", 0, first))
    this@withPauses.forEachIndexed { i, line ->
        add(line)
        val end = line.endMs ?: return@forEachIndexed
        val next = this@withPauses.getOrNull(i + 1) ?: return@forEachIndexed
        val resumes = next.startMs ?: return@forEachIndexed
        if (line.text.isNotBlank() && next.text.isNotBlank() && resumes - end >= GAP) add(LyricLine("", end, resumes))
    }
}

/** One word laid out by itself, so it can move, grow and glow without its neighbours. */
internal class Single(val text: TextLayoutResult, val at: Offset, val rightToLeft: Boolean, val startMs: Long, val endMs: Long)

/** Null when a piece runs over two rows; the line then lights up as a whole. */
internal fun singled(line: TextLayoutResult, spans: List<WordSpan>, measure: TextMeasurer, style: TextStyle): List<Single>? = spans.mapIndexed { n, span ->
    val all = line.layoutInput.text.text
    // Whatever stands between two timed words goes with the first of them.
    val from = if (n == 0) all.indexOfFirst { !it.isWhitespace() }.coerceAtLeast(0) else span.from
    val piece = all.substring(from, spans.getOrNull(n + 1)?.from ?: all.length).trimEnd()
    if (piece.isEmpty()) return null
    val row = line.getLineForOffset(from)
    if (line.getLineForOffset(from + piece.length - 1) != row) return null
    val left = (from until from + piece.length).minOf { line.getBoundingBox(it).left }
    val right = line.getBidiRunDirection(span.from) == ResolvedTextDirection.Rtl
    val own = measure.measure(piece, style.copy(textDirection = if (right) TextDirection.Rtl else TextDirection.Ltr), softWrap = false, maxLines = 1)
    Single(own, Offset(left, line.getLineTop(row) - own.getLineTop(0)), right, span.startMs, span.endMs)
}

private fun smooth(t: Float) = t.coerceIn(0f, 1f).let { it * it * (3 - 2 * it) }

/** A word fills in the direction it is read, rising and glowing while it is sung; held notes do so the most. */
internal fun DrawScope.word(word: Single, now: Long, ink: Color, rest: Float, glows: Boolean, lifts: Boolean) {
    val passed = now - word.startMs
    if (passed <= 0) { drawText(word.text, ink, word.at, rest); return }
    val length = (word.endMs - word.startMs).coerceAtLeast(120)
    val done = (passed / length.toFloat()).coerceAtMost(1f)
    val awake = if (lifts) smooth(passed / minOf(length, 380L).toFloat()) * (1f - smooth((passed - length) / SETTLE.toFloat())) else 0f
    if (done >= 1f && awake == 0f) { drawText(word.text, ink, word.at); return }
    val held = ((length - 450) / 1400f).coerceIn(0f, 1f)
    val wide = word.text.size.width.toFloat(); val tall = word.text.size.height.toFloat()
    val grown = 1f + (.03f + .07f * held) * awake
    val glow = if (glows && awake > .01f) Shadow(ink.copy(alpha = (.45f + .45f * held) * awake), blurRadius = tall * (.22f + .22f * held)) else null
    withTransform({ translate(word.at.x, word.at.y - tall * (.05f + .03f * held) * awake); scale(grown, grown, Offset(wide / 2, tall * .75f)) }) {
        if (done >= 1f) drawText(word.text, ink, shadow = glow)
        else {
            // A soft front instead of an edge that cuts through letters.
            val soft = .38f
            val front = done * (1f + soft)
            fun x(part: Float) = if (word.rightToLeft) wide * (1f - part) else wide * part
            drawText(word.text, Brush.linearGradient(listOf(ink, ink.copy(alpha = ink.alpha * rest)), Offset(x(front - soft), 0f), Offset(x(front), 0f)), shadow = glow)
        }
    }
}
