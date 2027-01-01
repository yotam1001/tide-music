package tide.ui.player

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

/**
 * The playing position, for drawing. Read it inside draw or a derived state, never straight in composition.
 * [every] is how often it moves; 0 means each frame. It rests while paused and while the app is hidden.
 */
@Composable
fun rememberPosition(every: Long): MutableLongState {
    val ui = LocalUi.current
    val position = remember { mutableLongStateOf(ui.position()) }
    val now by ui.now.collectAsState()
    LaunchedEffect(ui) {
        // Seeks and engine reports land here even while paused.
        ui.player.state.distinctUntilChangedBy { it.engine.positionMs to it.engine.positionAtEpochMs }.collect { position.longValue = ui.position() }
    }
    LaunchedEffect(ui, now.playing, now.buffering, now.index, every) {
        position.longValue = ui.position()
        if (now.playing && !now.buffering) while (true) {
            if (every > 0) delay(every)
            withFrameMillis { }
            position.longValue = ui.position()
        }
    }
    return position
}

@Composable
fun SeekBar(modifier: Modifier = Modifier, times: Boolean = true) {
    val ui = LocalUi.current
    val now by ui.now.collectAsState()
    val position = rememberPosition(200)
    var finger by remember { mutableStateOf<Float?>(null) }
    val duration = now.durationMs
    // The rail is taller than it looks, for the finger; the times tuck up under what is drawn.
    // Time runs left to right in every language, as the transport buttons do.
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) { Box(modifier.padding(bottom = if (times) 8.dp else 0.dp)) {
        Rail(
            value = { if (duration > 0) position.longValue / duration.toFloat() else 0f },
            label = "Song position", spoken = { "${spokenTime((it * duration).toLong())} of ${spokenTime(duration)}" },
            onChange = { finger = it }, onDone = { finger = null; if (duration > 0) { ui.player.seekTo((it * duration).toLong()); position.longValue = (it * duration).toLong() } },
        )
        if (times) Row(Modifier.fillMaxWidth().padding(top = 35.dp).clearAndSetSemantics { }, Arrangement.SpaceBetween) {
            val shown by remember(duration) { derivedStateOf { time(finger?.let { (it * duration).toLong() } ?: position.longValue) } }
            Words(shown, Tide.type.time, color = if (finger != null) Tide.colors.text else Tide.colors.muted)
            Words(if (duration > 0) time(duration) else "", Tide.type.time, color = Tide.colors.muted)
        }
    } }
}
