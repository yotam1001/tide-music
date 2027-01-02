package tide.ui.player

import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import tide.ui.parts.Slid
import tide.ui.theme.Tide

/** A list that a finger can take down once it is at its first row, and the way back from it. */
internal class TakenDown(private val far: Float, private val motion: () -> Boolean, private val close: () -> Unit) {
    private val at = Slid(0f)

    fun pull(by: Float) { at.put((at.value + by).coerceAtLeast(0f)) }

    suspend fun letGo(speed: Float) {
        if (at.value <= 0f) return
        if (speed > 900 || speed > -900 && at.value > far) {
            if (motion()) at.to(at.value + far, tween(90), speed.coerceAtLeast(0f))
            close(); at.put(0f)
        } else if (motion()) at.to(0f, spring(stiffness = 500f)) else at.put(0f)
    }

    /** For the list itself: first it scrolls, and what is left over takes it down. */
    val scroll = object : NestedScrollConnection {
        override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
            if (available.y >= 0 || at.value <= 0f || source != NestedScrollSource.UserInput) return Offset.Zero
            val back = available.y.coerceAtLeast(-at.value); pull(back); return Offset(0f, back)
        }
        override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
            if (available.y <= 0 || source != NestedScrollSource.UserInput) return Offset.Zero
            pull(available.y); return Offset(0f, available.y)
        }
        override suspend fun onPreFling(available: Velocity): Velocity { if (at.value <= 0f) return Velocity.Zero; letGo(available.y); return available }
    }

    fun Modifier.follows() = nestedScroll(scroll).graphicsLayer { translationY = at.value; alpha = (1f - at.value / (far * 4)).coerceIn(0f, 1f) }
}

@Composable
internal fun rememberTakenDown(onClose: () -> Unit): TakenDown {
    val close by rememberUpdatedState(onClose)
    val motion by rememberUpdatedState(Tide.motion)
    val far = with(LocalDensity.current) { 72.dp.toPx() }
    return remember(far) { TakenDown(far, { motion }) { close() } }
}

/** The same from anywhere beside the list. */
@Composable
internal fun Modifier.takesDown(taken: TakenDown): Modifier = draggable(rememberDraggableState { taken.pull(it) }, Orientation.Vertical, onDragStopped = { taken.letGo(it) })
