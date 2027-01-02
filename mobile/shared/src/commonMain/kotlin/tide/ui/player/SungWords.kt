package tide.ui.player

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.GraphicsContext
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.layer.CompositingStrategy
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.style.ResolvedTextDirection
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import tide.model.LyricLine
import kotlin.math.ceil
import kotlin.math.roundToInt

internal class WordSpan(val from: Int, val to: Int, val startMs: Long, val endMs: Long)

/** The longest that light takes through a line timed as a whole, its last word included. */
internal const val SWEEP_MS = 700L

/** How long a word takes to come to rest after it is sung. */
internal const val SETTLE = 460L

/**
 * How long a word is sung at most. Lyrics say when a word starts and not when it ends; the next start is a good guess
 * inside a phrase, but before a breath or at the end of a line it would let one short word fill for seconds.
 */
internal fun sungFor(word: String): Long = (180L + 95L * word.count(Char::isLetterOrDigit)).coerceIn(320, 1300)

/** Finds each timed word inside the line's text, in order. */
internal fun wordSpans(line: LyricLine): List<WordSpan> {
    var at = 0
    return line.words.mapNotNull { word ->
        val text = word.text.trim()
        val from = if (text.isEmpty()) -1 else line.text.indexOf(text, at)
        if (from < 0) null else WordSpan(from, from + text.length, word.startMs, minOf(word.endMs, word.startMs + sungFor(text))).also { at = it.to }
    }
}

/**
 * For a line timed only as a whole: it lights up at once, with just enough of a ripple to feel alive. Any slower and
 * it would look like words being timed, and be wrong.
 */
internal fun sweep(line: LyricLine, until: Long?): List<WordSpan> {
    val start = line.startMs ?: return emptyList()
    val length = ((listOfNotNull(line.endMs, until).filter { it > start }.minOrNull() ?: (start + 3000)) - start)
    val run = (length * .2f).toLong().coerceIn(120, SWEEP_MS - 320)
    val words = Regex("\\S+").findAll(line.text).map { it.range }.toList()
    return words.map { word ->
        val at = start + run * word.first / line.text.length.coerceAtLeast(1)
        WordSpan(word.first, word.last + 1, at, at + 320)
    }
}

private const val INTRO = 4000L
private const val GAP = 3500L
private const val OUTRO = 1500L

/** When a line's singing is over, and whether that is known or only likely. */
private fun LyricLine.over(): Pair<Long, Boolean>? {
    val start = startMs ?: return null
    val last = wordSpans(this).lastOrNull()?.endMs
    return when {
        endMs != null -> endMs to true
        last != null -> last to true
        else -> start + 1_200 + 100L * text.length to false
    }
}

/**
 * Adds an empty line wherever nobody sings for a while, before the first line too, and one after the last, so that a
 * verse or the song itself ends instead of staying lit.
 */
internal fun List<LyricLine>.withPauses(): List<LyricLine> = buildList {
    val all = this@withPauses
    val first = all.firstOrNull { it.startMs != null }?.startMs ?: 0
    if (first >= INTRO && all.first().text.isNotBlank()) add(LyricLine("", 0, first))
    all.forEachIndexed { i, line ->
        add(line)
        if (line.text.isBlank()) return@forEachIndexed
        val (end, known) = line.over() ?: return@forEachIndexed
        val next = all.getOrNull(i + 1)
        if (next == null) { add(LyricLine("", end + OUTRO, end + OUTRO + 1)); return@forEachIndexed }
        val resumes = next.startMs ?: return@forEachIndexed
        // A guess has to be well clear of the next line before it counts as a silence.
        if (next.text.isNotBlank() && resumes - end >= if (known) GAP else GAP * 2) add(LyricLine("", end, resumes))
    }
}

/** One word laid out by itself, so it can move, grow and glow without its neighbours. */
internal class Single(val text: TextLayoutResult, val at: Offset, val rightToLeft: Boolean, val startMs: Long, val endMs: Long) {
    /** Kept pictures of the word and its glow. Moving those is far cheaper than drawing and blurring letters in every frame. */
    var body: GraphicsLayer? = null
    var glow: GraphicsLayer? = null
    var filled = false

    fun release(graphics: GraphicsContext) { listOfNotNull(body, glow).forEach(graphics::releaseGraphicsLayer); body = null; glow = null; filled = false }
}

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

/**
 * How much a word grows at its fullest. It grows from its middle, so a long word is held back: each side may take
 * part of the space next to it and never reach the neighbour.
 */
internal fun growth(wide: Float, tall: Float, held: Float): Float = minOf(.03f + .07f * held, .14f * tall / wide.coerceAtLeast(1f))

/** A word fills in the direction it is read, rising and glowing while it is sung; held notes do so the most. */
internal fun DrawScope.word(word: Single, graphics: GraphicsContext, now: Long, ink: Color, rest: Float, glows: Boolean, lifts: Boolean) {
    val passed = now - word.startMs
    if (passed <= 0) { drawText(word.text, ink, word.at, rest); return }
    val length = (word.endMs - word.startMs).coerceAtLeast(120)
    val done = (passed / length.toFloat()).coerceAtMost(1f)
    val awake = if (lifts) smooth(passed / minOf(length, 380L).toFloat()) * (1f - smooth((passed - length) / SETTLE.toFloat())) else 0f
    if (done >= 1f && awake == 0f) { word.release(graphics); drawText(word.text, ink, word.at); return }
    val held = ((length - 450) / 1400f).coerceIn(0f, 1f)
    val wide = word.text.size.width.toFloat(); val tall = word.text.size.height.toFloat()
    val grown = 1f + growth(wide, tall, held) * awake
    val lift = -tall * (.05f + .03f * held) * awake
    val room = ceil(tall * .6f).toInt()
    val frame = IntSize(word.text.size.width + room * 2, word.text.size.height + room * 2)
    val corner = IntOffset(word.at.x.roundToInt() - room, word.at.y.roundToInt() - room)
    fun GraphicsLayer.place(strength: Float) {
        topLeft = corner; alpha = strength; translationY = lift; scaleX = grown; scaleY = grown
        pivotOffset = Offset(room + wide / 2, room + tall * .75f)
    }
    if (glows && awake > .01f) {
        val glow = word.glow ?: graphics.createGraphicsLayer().also {
            it.record(this, layoutDirection, frame) { drawText(word.text, ink, Offset(room.toFloat(), room.toFloat())) }
            val reach = tall * (.10f + .10f * held)
            it.renderEffect = BlurEffect(reach, reach, TileMode.Decal)
            word.glow = it
        }
        glow.place((.60f + .40f * held) * awake)
        drawLayer(glow)
    }
    val body = word.body ?: graphics.createGraphicsLayer().also { it.compositingStrategy = CompositingStrategy.Offscreen; word.body = it }
    if (!word.filled) body.record(this, layoutDirection, frame) {
        val at = Offset(room.toFloat(), room.toFloat())
        if (done >= 1f) drawText(word.text, ink, at)
        else {
            // A soft front instead of an edge that cuts through letters.
            val soft = .38f
            val front = done * (1f + soft)
            fun x(part: Float) = if (word.rightToLeft) wide * (1f - part) else wide * part
            drawText(word.text, Brush.linearGradient(listOf(ink, ink.copy(alpha = ink.alpha * rest)), Offset(x(front - soft), 0f), Offset(x(front), 0f)), at)
        }
    }
    word.filled = done >= 1f
    body.place(1f)
    drawLayer(body)
}
