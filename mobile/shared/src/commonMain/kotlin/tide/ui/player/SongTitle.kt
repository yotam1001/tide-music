package tide.ui.player

import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.ResolvedTextDirection
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import tide.ui.parts.Words
import tide.ui.theme.Tide

private fun TextStyle.times(by: Float) = copy(fontSize = fontSize * by, lineHeight = lineHeight * by)

/**
 * A song's whole name rather than the first half of it: a little smaller when that makes it fit, then over two [lines]
 * where there is room for them. Only what is longer still moves past, and sinks away at the edge instead of being cut.
 */
@Composable
internal fun SongTitle(text: String, style: TextStyle, lines: Int = 1, modifier: Modifier = Modifier) = BoxWithConstraints {
    val measure = rememberTextMeasurer(cacheSize = 2)
    val room = constraints.maxWidth
    val (size, rows) = remember(text, style, room, lines) {
        fun fits(by: Float, rows: Int) = !measure.measure(text, style.times(by), maxLines = rows, constraints = Constraints(maxWidth = room)).hasVisualOverflow
        listOf(1f, .9f, SMALLEST).firstOrNull { fits(it, 1) }?.let { it to 1 } ?: if (lines > 1 && fits(SMALLEST, lines)) SMALLEST to lines else 1f to 0
    }
    val look = style.times(size)
    if (rows > 0) return@BoxWithConstraints Words(text, look, modifier, lines = rows)
    val rtl = remember(text, look) { measure.measure(text, look, maxLines = 1).getParagraphDirection(0) == ResolvedTextDirection.Rtl }
    Words(
        text, look,
        modifier.graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }.drawWithContent {
            drawContent()
            val edge = 22.dp.toPx().coerceAtMost(this.size.width / 2)
            drawRect(if (rtl) Brush.horizontalGradient(listOf(Color.Transparent, Color.Black), 0f, edge) else Brush.horizontalGradient(listOf(Color.Black, Color.Transparent), this.size.width - edge, this.size.width), blendMode = BlendMode.DstIn)
        }.then(if (Tide.motion) Modifier.basicMarquee(iterations = 2, initialDelayMillis = 2500) else Modifier),
    )
}

/** Smaller than this, the artist's name below would look just as important. */
private const val SMALLEST = .82f
