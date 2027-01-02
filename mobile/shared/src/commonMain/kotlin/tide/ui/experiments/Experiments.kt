package tide.ui.experiments

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.backhandler.BackHandler
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import tide.ui.DarkSystemBars
import tide.ui.parts.LocalEdges
import tide.ui.parts.LocalUi
import tide.ui.parts.Words
import tide.ui.parts.tap
import tide.ui.parts.tideLines
import tide.ui.state.TideUi
import tide.ui.theme.Tide

/** An idea that is being tried out: off until the listener switches it on in Settings. [name] is how the settings remember it. */
internal class Feature(
    val name: String, val title: String, val about: String, val icon: ImageVector, val invite: String, val from: Color, val to: Color,
    val begin: (TideUi, CoroutineScope) -> Experiment,
)

/** One that is open, over the whole screen. It plays through [tide.player.PlayerController.sample] only. */
internal interface Experiment {
    val title: String
    @Composable fun Screen()
}

/** Every experiment there is. Taking a line away takes the experiment away. */
internal val Features: List<Feature> = listOf(
    // To find music:
    DipFeature,

    // To play with music:
    GuessFeature,

)

/** Which experiment is open. */
@Stable
internal class Experiments(private val ui: TideUi) {
    var open by mutableStateOf<Experiment?>(null); private set
    private var work: CoroutineScope? = null

    fun start(feature: Feature) {
        if (open != null) return
        if (ui.graph.jams?.state?.value?.active == true) return ui.say("Leave the Jam first, or everyone in it would hear this")
        val scope = CoroutineScope(ui.scope.coroutineContext + SupervisorJob(ui.scope.coroutineContext.job))
        work = scope
        open = feature.begin(ui, scope)
    }

    /** The music from before comes back, unless something else was started meanwhile. */
    fun close() {
        if (open == null) return
        open = null
        work?.cancel(); work = null
        ui.player.endSample()
    }
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun ExperimentLayer(ui: TideUi, modifier: Modifier = Modifier) {
    val open = ui.experiments.open
    var last by remember { mutableStateOf<Experiment?>(null) }
    if (open != null) last = open
    if (open != null) {
        BackHandler(ui.sheet == null) { ui.experiments.close() }
        DarkSystemBars(true)
        // Going to an artist, or music started from a link or the car, leaves the experiment behind.
        LaunchedEffect(open) { val place = ui.place to ui.library.section; snapshotFlow { ui.place to ui.library.section }.first { it != place }; ui.experiments.close() }
        LaunchedEffect(open) { ui.player.state.first { it.sampling }; ui.player.state.first { !it.sampling }; ui.experiments.close() }
    }
    val motion = Tide.motion
    AnimatedVisibility(
        open != null, modifier,
        if (motion) fadeIn(tween(220)) + slideInVertically(tween(280)) { it / 10 } else EnterTransition.None,
        if (motion) fadeOut(tween(180)) + slideOutVertically(tween(240)) { it / 8 } else ExitTransition.None,
    ) { last?.let { one -> Box(Modifier.fillMaxSize().semantics { paneTitle = one.title }) { one.Screen() } } }
}

/** The way into each experiment that is switched on. Nothing at all while none is. */
@Composable
internal fun ExperimentDoors() {
    val ui = LocalUi.current
    val settings by ui.graph.settings.settings.collectAsState()
    val doors = Features.filter { it.name in settings.experiments }
    if (doors.isEmpty()) return
    val ink = Color(0xFFFFF8F6)
    Row(Modifier.padding(horizontal = LocalEdges.current.side, vertical = 6.dp).widthIn(max = 640.dp).height(IntrinsicSize.Min), Arrangement.spacedBy(12.dp)) {
        doors.forEachIndexed { i, one ->
            Box(Modifier.weight(1f).fillMaxHeight().heightIn(min = 104.dp).clip(RoundedCornerShape(18.dp)).background(Brush.linearGradient(listOf(one.from, one.to))).tap({ ui.experiments.start(one) }, null, "Open")) {
                Box(Modifier.matchParentSize().drawBehind { tideLines(ink, lines = 9, turn = .3f + i * .5f, strength = .24f) })
                Icon(one.icon, null, Modifier.align(Alignment.TopEnd).padding(14.dp).size(24.dp), ink.copy(alpha = .92f))
                Column(Modifier.align(Alignment.BottomStart).padding(start = 14.dp, end = 14.dp, top = 44.dp, bottom = 12.dp)) {
                    Words(one.title, Tide.type.card, color = ink, lines = 2)
                    Words(one.invite, Tide.type.meta, color = ink.copy(alpha = .84f), lines = 2)
                }
            }
        }
    }
}
