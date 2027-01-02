package tide.ui.player

import androidx.compose.ui.Alignment
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import kotlin.math.PI
import kotlin.math.sin
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableLongState
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChangedBy
import tide.ui.parts.LocalUi
import tide.ui.parts.Rail
import tide.ui.parts.Words
import tide.ui.state.spokenTime
import tide.ui.state.time
import tide.ui.theme.Tide

/** The beat of everything that moves slowly: 20 times a second. */
internal const val BEAT = 50L

/** How long to wait after a frame at [at] so that whatever waits [wait] or so moves in the same frame: two things that each redraw the screen on their own make it redraw twice as often. */
internal fun toBeat(at: Long, wait: Long = BEAT): Long = ((wait + BEAT / 2) / BEAT).coerceAtLeast(1) * BEAT - at.mod(BEAT)

/**
 * The playing position, for drawing. Read it inside draw or a derived state, never straight in composition.
 * [every] is how often it moves; 0 means each frame, but no more than about 60 a second. [rest] may ask for a pause
 * from the position reached. [shift] moves everything earlier or later, for lyrics and headphones that disagree. It rests while paused and while the app is hidden.
 */
@Composable
fun rememberPosition(every: Long, shift: Long = 0, rest: (Long) -> Long = { 0 }): MutableLongState {
    val ui = LocalUi.current
    val position = remember { mutableLongStateOf(ui.position() + shift) }
    val now by ui.now.collectAsState()
    LaunchedEffect(ui, shift) {
        // Seeks and engine reports land here even while paused.
        ui.player.state.distinctUntilChangedBy { it.engine.positionMs to it.engine.positionAtEpochMs }.collect { position.longValue = ui.position() + shift }
    }
    LaunchedEffect(ui, shift) { ui.scrubbed.collect { position.longValue = ui.position() + shift } }
    LaunchedEffect(ui, now.playing, now.buffering, now.index, every, shift) {
        position.longValue = ui.position() + shift
        var at = 0L
        if (now.playing && !now.buffering) while (true) {
            val wait = maxOf(every, rest(position.longValue))
            delay(if (wait < BEAT) maxOf(wait, 8) else toBeat(at, wait))
            // Inside the frame: a change just after it would draw the whole screen once more, in the next one.
            withFrameMillis { at = it; position.longValue = ui.position() + shift }
        }
    }
    return position
}

/**
 * The song as a tide: what has played ripples while the music does and lies flat while it rests.
 * Two swells at different speeds, so the line never quite repeats.
 */
@Composable
fun WaveSeek(modifier: Modifier = Modifier, between: @Composable () -> Unit = {}) {
    val ui = LocalUi.current
    val now by ui.now.collectAsState()
    val c = Tide.colors
    val position = rememberPosition(200)
    var finger by remember { mutableStateOf<Float?>(null) }
    val duration = now.durationMs
    val moving = Tide.motion && now.playing && !now.buffering && ui.playerOpen
    val swell by animateFloatAsState(if (moving) 1f else 0f, if (Tide.motion) tween(700) else snap())
    val phase = remember { mutableFloatStateOf(.15f) }
    LaunchedEffect(moving) {
        var last = 0L
        if (moving) while (true) {
            withFrameMillis { at -> if (last > 0) phase.floatValue += (at - last).coerceAtMost(90) / 1000f; last = at }
            delay(toBeat(last))
        }
    }
    val front = remember { Path() }
    val back = remember { Path() }
    // Time runs left to right in every language, as the transport buttons do.
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) { Box(modifier.padding(bottom = 4.dp)) {
        Rail(
            value = { if (duration > 0) position.longValue / duration.toFloat() else 0f },
            label = "Song position", spoken = { "${spokenTime((it * duration).toLong())} of ${spokenTime(duration)}" },
            paint = { at, held ->
                val middle = size.height / 2
                val x = (size.width * at).coerceIn(2.dp.toPx(), size.width - 2.dp.toPx())
                val line = 4.dp.toPx()
                val step = 2.dp.toPx()
                drawLine(c.rail, Offset(x, middle), Offset(size.width - line / 2, middle), line, StrokeCap.Round)
                fun wave(path: Path, length: Float, height: Float, turn: Float) {
                    path.rewind()
                    path.moveTo(line / 2, middle)
                    var px = line / 2
                    while (px < x) {
                        // Calm at both ends, so it meets the handle cleanly.
                        val calm = minOf(1f, px / 14.dp.toPx(), (x - px) / 22.dp.toPx())
                        path.lineTo(px, middle + sin((px / length - turn) * 2 * PI.toFloat()) * height * calm * swell)
                        px += step
                    }
                    path.lineTo(x, middle)
                }
                if (swell > .01f) {
                    wave(back, 52.dp.toPx(), 6.5.dp.toPx(), phase.floatValue * .34f + .3f)
                    drawPath(back, c.accent.copy(alpha = .34f * swell), style = Stroke(line, cap = StrokeCap.Round, join = StrokeJoin.Round))
                }
                wave(front, 36.dp.toPx(), 4.5.dp.toPx(), phase.floatValue * .62f)
                drawPath(front, c.accent, style = Stroke(line, cap = StrokeCap.Round, join = StrokeJoin.Round))
                val tall = (if (held) 28.dp else 20.dp).toPx(); val wide = (if (held) 7.dp else 5.dp).toPx()
                drawRoundRect(c.text, Offset(x - wide / 2, middle - tall / 2), Size(wide, tall), CornerRadius(wide / 2))
            },
            onChange = { finger = it }, onDone = { finger = null; if (duration > 0) { ui.player.seekTo((it * duration).toLong()); position.longValue = (it * duration).toLong() } },
        )
        Row(Modifier.fillMaxWidth().padding(top = 39.dp).clearAndSetSemantics { }, Arrangement.SpaceBetween) {
            val shown by remember(duration) { derivedStateOf { time(finger?.let { (it * duration).toLong() } ?: position.longValue) } }
            Words(shown, Tide.type.time, color = if (finger != null) c.text else c.muted)
            Words(if (duration > 0) time(duration) else "", Tide.type.time, color = c.muted)
        }
        // Between the times: what is unusual about this listening.
        Box(Modifier.align(Alignment.BottomCenter)) { between() }
    } }
}
