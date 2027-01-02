package tide.ui.card

import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.ResolvedTextDirection
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.sp

/** Lines of lyrics laid out as one block. [gap] is the air between two of them, so that a wrapped line still reads as one. */
internal class Verse(val lines: List<TextLayoutResult>, val gap: Float, val size: Int) {
    val height = lines.sumOf { it.size.height }.toFloat() + gap * (lines.size - 1)
}

private const val SMALLEST = 9

/** Sets [lines] as large as they go into [wide] by [high] pixels, no larger than [most] sp. */
internal fun TextMeasurer.fit(lines: List<String>, style: TextStyle, wide: Int, high: Float, most: Int, perSp: Float, rightToLeft: Boolean): Verse {
    fun at(size: Int): Verse {
        val sized = style.copy(fontSize = size.sp, lineHeight = (size * 1.16f).sp, textAlign = if (rightToLeft) TextAlign.Right else TextAlign.Left)
        return Verse(lines.map { measure(it, sized, constraints = Constraints(maxWidth = wide)) }, size * .34f * perSp, size)
    }
    // A word longer than the card would be broken in the middle.
    fun Verse.fits() = height <= high && this.lines.all { it.multiParagraph.minIntrinsicWidth <= wide }
    var low = SMALLEST; var top = most
    while (low < top) { val middle = (low + top + 1) / 2; if (at(middle).fits()) low = middle else top = middle - 1 }
    // A little smaller is better than a word alone on a row.
    fun set(size: Int) = at(size).let { verse -> Verse(verse.lines.map { balanced(it, wide) }, verse.gap, size) }
    return (low downTo maxOf(SMALLEST, low * 3 / 4)).firstNotNullOfOrNull { size -> set(size).takeIf { verse -> verse.lines.none(::lonely) } } ?: set(low)
}

private fun lonely(line: TextLayoutResult): Boolean {
    val rows = line.layoutInput.text.text.split('\n')
    return rows.size > 1 && rows.sumOf { it.split(' ').size } > 3 && rows.any { ' ' !in it }
}

/** The same number of rows, made about equally long and rather ending where the singer breathes. */
private fun TextMeasurer.balanced(line: TextLayoutResult, wide: Int): TextLayoutResult {
    val words = line.layoutInput.text.text.split(' ').filter(String::isNotEmpty)
    if (line.lineCount < 2 || words.size < line.lineCount) return line
    val style = line.layoutInput.style
    // Each row would otherwise choose a direction of its own, and a Hebrew line may well break before an English word.
    val settled = style.copy(textDirection = if (line.getParagraphDirection(0) == ResolvedTextDirection.Rtl) TextDirection.Rtl else TextDirection.Ltr)
    fun width(text: String) = measure(text, style, softWrap = false).size.width.toFloat()
    val space = width("n n") - width("nn")
    val breaks = breaks(words.map(::width), words.map { it.last() in ",.;:!?…—" }, space, line.lineCount, wide * .99f) ?: return line
    val rows = (listOf(0) + breaks).zip(breaks + words.size) { from, to -> words.subList(from, to).joinToString(" ") }
    return measure(rows.joinToString("\n"), settled, constraints = Constraints(maxWidth = wide)).takeIf { it.lineCount == rows.size } ?: line
}

/** Before which words to break, for [rows] rows as alike as can be. Null when the words don't go into them. */
internal fun breaks(widths: List<Float>, pauses: List<Boolean>, space: Float, rows: Int, wide: Float): List<Int>? {
    val count = widths.size
    val ideal = (widths.sum() + space * (count - rows)) / rows
    val cost = Array(rows + 1) { FloatArray(count + 1) { Float.POSITIVE_INFINITY } }
    val came = Array(rows + 1) { IntArray(count + 1) }
    cost[0][0] = 0f
    for (row in 1..rows) for (to in row..count) {
        var long = -space
        for (from in to - 1 downTo row - 1) {
            long += widths[from] + space
            if (long > wide) break
            val off = (long - ideal) / wide
            val here = cost[row - 1][from] + off * off - if (to < count && pauses[to - 1]) .03f else 0f
            if (here < cost[row][to]) { cost[row][to] = here; came[row][to] = from }
        }
    }
    if (cost[rows][count].isInfinite()) return null
    val found = ArrayDeque<Int>()
    var at = count
    for (row in rows downTo 2) { at = came[row][at]; found.addFirst(at) }
    return found.toList()
}

/** Hebrew and Arabic words turn the whole card around, its cover and credit too. The first line with a letter decides. */
internal fun rightToLeft(lines: List<String>): Boolean {
    val letter = lines.firstNotNullOfOrNull { line -> line.firstOrNull(Char::isLetter) } ?: return false
    return letter in '\u0590'..'\u08FF' || letter in '\uFB1D'..'\uFDFF' || letter in '\uFE70'..'\uFEFC'
}
