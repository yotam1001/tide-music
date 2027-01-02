package tide.ui.moments

import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.progressSemantics
import androidx.compose.runtime.*
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import tide.data.LONGEST_MS
import tide.data.Moment
import tide.data.SHORTEST_MS
import tide.data.edges
import tide.model.Lyrics
import tide.ui.parts.Words
import tide.ui.player.rememberPosition
import tide.ui.state.spokenTime
import tide.ui.state.time
import tide.ui.theme.Tide
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sin

/** What of the song the line shows while a part is trimmed: closer than usual, or its ends would lie under one finger. */
internal fun window(moment: Moment, durationMs: Long): LongRange {
    val wide = maxOf(64_000L, moment.lengthMs * 2).let { if (durationMs > 0) it.coerceAtMost(durationMs) else it }
    val from = ((moment.fromMs + moment.toMs - wide) / 2).let { if (durationMs > 0) it.coerceAtMost(durationMs - wide) else it }.coerceAtLeast(0)
    return from..from + wide
}

/** Where an end lands when it is let go of at [at]: on the edge of a line when there is one near. */
internal fun settled(at: Long, edges: List<Long>): Long = edges.minByOrNull { abs(it - at) }?.takeIf { abs(it - at) <= 1_200 } ?: at

/** Keeps a part between its shortest and longest while one of its ends is moved to [at]. */
internal fun moved(part: LongRange, begin: Boolean, at: Long, within: LongRange): LongRange =
    if (begin) at.coerceIn(maxOf(within.first, part.last - LONGEST_MS)..maxOf(within.first, part.last - SHORTEST_MS))..part.last
    else part.first..at.coerceIn(minOf(within.last, part.first + SHORTEST_MS)..minOf(within.last, part.first + LONGEST_MS))

/** The seek line, drawn closer, with an end to drag on either side of the part. It is as high as the one it stands for. */
@Composable
internal fun TrimLine(moment: Moment, lyrics: Lyrics?, durationMs: Long, modifier: Modifier = Modifier, playhead: Boolean = true, onTouch: () -> Unit = {}, onTrim: (LongRange) -> Unit) {
    val c = Tide.colors
    val haptics = LocalHapticFeedback.current
    val within = remember(moment.id, durationMs) { window(moment, durationMs) }
    val edges = remember(lyrics) { edges(lyrics) }
    var held by remember { mutableStateOf<Boolean?>(null) }
    var part by remember(moment) { mutableStateOf(moment.fromMs..moment.toMs) }
    val latest by rememberUpdatedState(onTrim)
    val touched by rememberUpdatedState(onTouch)
    val position = rememberPosition(100)
    val wave = remember { Path() }
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
        BoxWithConstraints(modifier.fillMaxWidth().padding(bottom = 4.dp)) {
            val whole = (within.last - within.first).toFloat()
            fun at(ms: Long) = (ms - within.first) / whole
            val wide = maxWidth
            Box(
                Modifier.fillMaxWidth().height(48.dp).pointerInput(moment.id, within, edges) {
                    detectHorizontalDragGestures(
                        onDragStart = { down -> val ms = within.first + (down.x / size.width * whole).toLong(); held = abs(ms - part.first) <= abs(ms - part.last); touched() },
                        onDragEnd = { if (held != null) { held = null; latest(part) } }, onDragCancel = { held = null },
                    ) { event, _ ->
                        event.consume(); touched()
                        val begin = held ?: return@detectHorizontalDragGestures
                        val to = settled(within.first + (event.position.x / size.width * whole).toLong(), edges)
                        val next = moved(part, begin, to, within)
                        if (next != part && to in edges) haptics.performHapticFeedback(HapticFeedbackType.SegmentTick)
                        part = next
                    }
                }.drawBehind {
                    val y = size.height / 2; val line = 4.dp.toPx()
                    val a = size.width * at(part.first); val b = size.width * at(part.last)
                    drawLine(c.rail, Offset(line / 2, y), Offset(size.width - line / 2, y), line, StrokeCap.Round)
                    // Where lines begin and end: the places it lands on.
                    edges.forEach { if (it in within) drawCircle(c.text.copy(alpha = .42f), 1.6.dp.toPx(), Offset(size.width * at(it), y + 11.dp.toPx())) }
                    drawRoundRect(c.accent.copy(alpha = .20f), Offset(a, y - 15.dp.toPx()), Size(b - a, 30.dp.toPx()), CornerRadius(9.dp.toPx()))
                    wave.rewind(); wave.moveTo(a, y)
                    var x = a
                    while (x < b) { val calm = minOf(1f, (x - a) / 14.dp.toPx(), (b - x) / 14.dp.toPx()); wave.lineTo(x, y + sin(x / 30.dp.toPx() * 2 * PI.toFloat()) * 5.dp.toPx() * calm); x += 2.dp.toPx() }
                    wave.lineTo(b, y)
                    drawPath(wave, c.accent, style = Stroke(line, cap = StrokeCap.Round, join = StrokeJoin.Round))
                    if (playhead && position.longValue in within) { val now = size.width * at(position.longValue); drawLine(Color.White, Offset(now, y - 11.dp.toPx()), Offset(now, y + 11.dp.toPx()), 2.dp.toPx(), StrokeCap.Round) }
                    for ((x0, on) in listOf(a to (held == true), b to (held == false))) {
                        val tall = (if (on) 42.dp else 36.dp).toPx(); val thick = (if (on) 12.dp else 10.dp).toPx()
                        drawRoundRect(c.accent, Offset(x0 - thick / 2, y - tall / 2), Size(thick, tall), CornerRadius(thick / 2))
                        drawLine(c.onAccent.copy(alpha = .7f), Offset(x0, y - 5.dp.toPx()), Offset(x0, y + 5.dp.toPx()), 1.6.dp.toPx(), StrokeCap.Round)
                    }
                },
            )
            // For whoever can't see or drag: two ends that can be moved a second at a time.
            for (begin in listOf(true, false)) {
                val ms = if (begin) part.first else part.last
                Box(Modifier.align(AbsoluteAlignment.TopLeft).absoluteOffset(wide * at(ms) - 24.dp).size(48.dp).semantics {
                    contentDescription = if (begin) "Where it begins" else "Where it ends"; stateDescription = spokenTime(ms)
                    setProgress { to -> latest(moved(part, begin, to.roundToInt() * 1000L, within)); true }
                }.progressSemantics(ms / 1000f, within.first / 1000f..within.last / 1000f, ((within.last - within.first) / 1000 - 1).toInt().coerceAtLeast(0)))
                val tag = 52.dp
                Words(time(ms), Tide.type.time, Modifier.align(AbsoluteAlignment.TopLeft).padding(top = 42.dp).absoluteOffset((wide * at(ms) - if (begin) tag - 8.dp else 8.dp).coerceIn(0.dp, wide - tag)).width(tag).clearAndSetSemantics { }, c.text, align = if (begin) androidx.compose.ui.text.style.TextAlign.Right else androidx.compose.ui.text.style.TextAlign.Left)
            }
        }
    }
}
