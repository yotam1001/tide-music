package tide.ui.parts

import androidx.compose.animation.core.AnimationSpec
import androidx.compose.animation.core.animate
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

/**
 * Something that lies under a finger and comes to rest by itself. A finger moves it at once, and whatever moves it last
 * wins. With an animation that is asked to jump to each touch, a touch could be carried out after the finger had gone:
 * it then stopped the way home, and the player's card stayed a little open behind the tabs.
 */
internal class Slid(at: Float) {
    var value by mutableFloatStateOf(at); private set
    private var way: Job? = null

    fun put(at: Float) { way?.cancel(); value = at }

    /** Whether it got there, and nothing else has moved it meanwhile. */
    suspend fun to(target: Float, how: AnimationSpec<Float>, speed: Float = 0f): Boolean {
        way?.cancel()
        var there = false
        coroutineScope { way = launch { animate(value, target, speed, how) { now, _ -> value = now }; there = true } }
        return there
    }
}
