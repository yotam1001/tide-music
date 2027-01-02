package tide.ui.stats

import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import tide.data.Span
import tide.data.YourTide
import tide.ui.parts.LocalEdges
import tide.ui.parts.Words
import tide.ui.state.*
import tide.ui.theme.Tide

internal enum class ChartLook { Swell, Bars }

/** The listening of each day or month. One is always named; a tap or a finger drawn across names another. */
@Composable
internal fun TideChart(tide: YourTide, look: ChartLook, modifier: Modifier = Modifier) {
    val c = Tide.colors
    val side = LocalEdges.current.side
    val bars = tide.bars
    val highest = bars.maxOf { it.seconds }.coerceAtLeast(1).toFloat()
    val levels = remember(bars) { bars.map { it.seconds / highest } }
    var picked by remember(tide.span) { mutableStateOf<Int?>(null) }
    // No day is called the busiest unless it surely was.
    val named = picked ?: tide.best?.let { best -> bars.indexOfFirst { it.at == best.bar.at } } ?: -1
    val narrow = LocalDensity.current.fontScale > 1.2f
    Column(modifier) {
        Words(comparison(tide) ?: if (tide.span == Span.Year) "Month by month" else "Day by day", Tide.type.section, Modifier.padding(horizontal = side).semantics { heading() }, lines = 3)
        if (named >= 0) Row(Modifier.padding(horizontal = side).padding(top = 4.dp).clearAndSetSemantics { }) {
            Words((if (picked != null) "" else if (tide.span == Span.Year) "Most in " else "Most on ") + barName(tide.span, bars[named]), Tide.type.meta, Modifier.weight(1f), c.muted, lines = 2)
            Words(barLength(bars[named]), Tide.type.label, Modifier.padding(start = 12.dp))
        }
        else if (tide.seconds > 0) Words(if (tide.span == Span.Year) "Slide across to see each month" else "Slide across to see each day", Tide.type.meta, Modifier.padding(horizontal = side).padding(top = 4.dp).clearAndSetSemantics { }, c.muted)
        // Time runs from left to right in every language's charts.
        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
            val edge = with(LocalDensity.current) { side.toPx() }
            val dots = bars.size <= 12
            Box(
                Modifier.fillMaxWidth().height(if (look == ChartLook.Swell) 176.dp else 150.dp).padding(top = 14.dp)
                    .pointerInput(bars.size) { detectHorizontalDragGestures { change, _ -> picked = ((change.position.x - edge) / (size.width - 2 * edge) * bars.size).toInt().coerceIn(bars.indices) } },
            ) {
                // The water runs on to the edges of the page and fades there, because nothing is known beyond the last day.
                Spacer(Modifier.fillMaxSize().graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }.drawBehind {
                    val slot = (size.width - 2 * edge) / bars.size
                    fun x(i: Float) = edge + slot * (i + .5f)
                    if (look == ChartLook.Swell) {
                        // The lines all come down to one level, which is nothing at all: twice as high is twice as long.
                        val top = 9.dp.toPx(); val room = size.height - top - 1.dp.toPx()
                        water(levels, ::x, top, room, 0f, c.accentInk, c.accent.copy(alpha = .42f), lines = 8, line = 2.5.dp.toPx(), hair = 1.dp.toPx())
                        drawRect(Brush.horizontalGradient(0f to Color.Transparent, (edge / size.width) to Color.Black, 1f - edge / size.width to Color.Black, 1f to Color.Transparent), blendMode = BlendMode.DstIn)
                        fun point(i: Int) = Offset(x(i.toFloat()), top + room * (1 - levels[i]))
                        if (dots) bars.indices.forEach { i -> if (i != named && !bars[i].vague) { drawCircle(c.window, 5.dp.toPx(), point(i)); drawCircle(c.accentInk, 3.dp.toPx(), point(i)) } }
                        if (named >= 0) {
                            val at = point(named)
                            drawLine(c.accentInk.copy(alpha = .55f), at, Offset(at.x, size.height), 1.5.dp.toPx())
                            drawCircle(c.window, 8.5.dp.toPx(), at); drawCircle(c.text, 5.5.dp.toPx(), at)
                        }
                    } else {
                        drawLine(c.text.copy(alpha = .16f), Offset(edge, size.height), Offset(size.width - edge, size.height), 1.dp.toPx())
                        bars.indices.forEach { i -> pillar(x(i.toFloat()), slot, levels[i], if (i == named) c.accentInk else c.accentInk.copy(alpha = .42f)) }
                    }
                })
                Row(Modifier.fillMaxSize().padding(horizontal = side)) {
                    bars.forEachIndexed { i, bar ->
                        Box(Modifier.weight(1f).fillMaxHeight().selectable(i == named, remember { MutableInteractionSource() }, null, role = Role.RadioButton) { picked = i }
                            .semantics { contentDescription = "${barName(tide.span, bar)}, ${barLength(bar, spoken = true)}" })
                    }
                }
            }
            Row(Modifier.fillMaxWidth().padding(horizontal = side).padding(top = 8.dp).clearAndSetSemantics { }) {
                bars.indices.forEach { i ->
                    val last = tide.span == Span.Month && i == bars.lastIndex
                    Box(Modifier.weight(1f), Alignment.Center) { barLabel(tide, i, narrow)?.let { Words(it, Tide.type.tiny, Modifier.wrapContentWidth(if (last) Alignment.End else Alignment.CenterHorizontally, unbounded = true), if (i == named) c.text else c.muted) } }
                }
            }
        }
    }
}

/** Round at the top, square where it stands. A day without music keeps a mark of its own. */
private fun DrawScope.pillar(middle: Float, slot: Float, part: Float, ink: Color) {
    val wide = minOf(slot * .66f, 24.dp.toPx())
    val tall = (size.height * part).coerceAtLeast(2.dp.toPx())
    val round = CornerRadius(minOf(4.dp.toPx(), wide / 2, tall / 2))
    val at = Rect(Offset(middle - wide / 2, size.height - tall), Size(wide, tall))
    drawPath(Path().apply { addRoundRect(RoundRect(at, topLeft = round, topRight = round)) }, ink)
}
