package tide.ui.card

import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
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
    val best = at(low)
    return Verse(best.lines.map { balanced(it, wide) }, best.gap, best.size)
}

/** The same rows made about equally long, so that no line ends in one lost word. */
private fun TextMeasurer.balanced(line: TextLayoutResult, wide: Int): TextLayoutResult {
    if (line.lineCount < 2) return line
    fun at(width: Int) = measure(line.layoutInput.text, line.layoutInput.style, constraints = Constraints(maxWidth = width))
    var narrow = maxOf(wide / 2, line.multiParagraph.minIntrinsicWidth.toInt() + 1).coerceAtMost(wide); var enough = wide
    while (enough - narrow > 4) { val middle = (narrow + enough) / 2; if (at(middle).lineCount > line.lineCount) narrow = middle else enough = middle }
    return at(enough)
}

/** Hebrew and Arabic words turn the whole card around, its cover and credit too. The first line with a letter decides. */
internal fun rightToLeft(lines: List<String>): Boolean {
    val letter = lines.firstNotNullOfOrNull { line -> line.firstOrNull(Char::isLetter) } ?: return false
    return letter in '\u0590'..'\u08FF' || letter in '\uFB1D'..'\uFDFF' || letter in '\uFE70'..'\uFEFC'
}
