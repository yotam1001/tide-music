package tide.ui.parts

import androidx.compose.animation.core.AnimationSpec
import androidx.compose.animation.core.animate
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.setValue

/**
 * Something that lies under a finger and comes to rest by itself. A finger moves it at once: several moves can come
 * within one frame, and an animation that is asked to jump to each of them only keeps the last, so that it trails behind.
 */
internal class Slid(at: Float) {
    var value by mutableFloatStateOf(at)
    suspend fun to(target: Float, how: AnimationSpec<Float>, speed: Float = 0f) = animate(value, target, speed, how) { now, _ -> value = now }
}
