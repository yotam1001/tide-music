package tide.ui.player

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import tide.cast.CastKind
import tide.cast.CastPhase
import tide.ui.parts.*
import tide.ui.state.*
import tide.ui.theme.Icons
import tide.ui.theme.Tide
import kotlin.math.roundToInt

/** The name of the device the music plays on, or null while that is this phone. */
@Composable
internal fun castingTo(): String? {
    val state by (LocalUi.current.graph.casting ?: return null).state.collectAsState()
    return state.device?.name?.takeIf { state.away }
}

/** Opens the list of speakers and TVs. Filled while the music is on one of them. False where there is no such thing. */
@Composable
internal fun CastButton(modifier: Modifier): Boolean {
    val ui = LocalUi.current
    val casting = ui.graph.casting ?: return false
    val state by casting.state.collectAsState()
    val c = Tide.colors
    val busy = state.phase == CastPhase.Connecting || state.phase == CastPhase.Returning
    Box(
        modifier.background(if (state.away) c.accentInk.copy(alpha = .18f) else Color.Transparent).clickable(role = Role.Button) { ui.sheet = Sheet.Cast }.semantics {
            contentDescription = "Play on another device"
            state.device?.let { stateDescription = if (state.away) "Plays on ${it.name}" else "Connecting to ${it.name}" }
        },
        Alignment.Center,
    ) {
        val pulse = if (busy && Tide.motion) rememberInfiniteTransition().animateFloat(1f, .35f, infiniteRepeatable(tween(700, easing = LinearEasing), RepeatMode.Reverse)) else null
        Icon(if (state.away) Icons.CastOn else Icons.Cast, null, Modifier.size(24.dp).graphicsLayer { alpha = pulse?.value ?: 1f }, if (state.phase != CastPhase.Here) c.accentInk else c.text)
    }
    return true
}

private val CastKind.icon get() = when (this) { CastKind.Screen -> Icons.Screen; CastKind.Speaker -> Icons.Speaker; CastKind.Group -> Icons.Speakers }

@Composable
internal fun ColumnScope.CastSheet() {
    val ui = LocalUi.current
    val casting = ui.graph.casting ?: return
    val state by casting.state.collectAsState()
    val c = Tide.colors
    DisposableEffect(casting) { casting.look(true); onDispose { casting.look(false) } }
    SheetTitle("Play on", "Speakers and TVs with Google Cast on your Wi-Fi")
    state.problem?.let { Words(it, Tide.type.label, Modifier.padding(start = 20.dp, end = 20.dp, bottom = 8.dp).semantics { liveRegion = LiveRegionMode.Polite }, c.accentInk, lines = 3) }
    Place(Icons.Phone, "This phone", if (state.phase == CastPhase.Here) "Plays here" else null, on = state.phase == CastPhase.Here, busy = false) { if (state.phase != CastPhase.Here) casting.playHere() }
    val picked = state.device
    // The one that plays stays in the list, even if it isn't heard from for a moment.
    val devices = if (picked == null || state.devices.any { it.id == picked.id }) state.devices else listOf(picked) + state.devices
    devices.forEach { device ->
        key(device.id) {
            val on = picked?.id == device.id
            val said = when {
                !on -> device.model.takeIf { it != device.name && it.isNotEmpty() }
                state.phase == CastPhase.Connecting -> "Connecting…"
                state.phase == CastPhase.Returning -> "Connection lost. Trying again…"
                else -> "Plays here"
            }
            Place(device.kind.icon, device.name, said, on = on && state.away, busy = on && state.phase != CastPhase.There, more = state.volume?.takeIf { on && state.away }?.let { level -> { Volume(level, device.name) { casting.setVolume(it) } } }) { casting.playOn(device) }
        }
    }
    when {
        state.denied -> Hint(
            "Tide may not look around your network", "Allow it in the phone's settings for Tide, under Local Network, and open this list again.",
            if (ui.graph.platform.canOpenSettings) "Open settings" else null,
        ) { ui.graph.platform.openSettings() }
        devices.isEmpty() && state.late -> Hint("Nothing found", "The device and this phone have to be on the same Wi-Fi. Guest networks and VPNs often keep them apart.", if (state.looking) null else "Look again") { casting.look(true) }
        state.looking && !(devices.isNotEmpty() && state.late) -> Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(horizontal = 20.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(40.dp), Alignment.Center) { CircularProgressIndicator(Modifier.size(20.dp), c.muted, 2.dp) }
            Words(if (devices.isEmpty()) "Looking for devices…" else "Looking for more…", Tide.type.row, Modifier.padding(start = 14.dp), c.muted)
        }
    }
    if (state.away) Words(ONLY_HERE, Tide.type.meta, Modifier.padding(start = 20.dp, end = 20.dp, top = 10.dp, bottom = 8.dp), c.muted, lines = 4)
}

private const val ONLY_HERE = "Crossfade, the equalizer, even volume and skip silence are made by this phone, so they don't apply there."

/** One place the music can play. The one it plays on stands on ground of its own, with its volume. */
@Composable
private fun Place(icon: ImageVector, name: String, detail: String?, on: Boolean, busy: Boolean, more: (@Composable () -> Unit)? = null, onClick: () -> Unit) {
    val c = Tide.colors
    val shape = RoundedCornerShape(16.dp)
    Column(
        Modifier.padding(horizontal = 10.dp, vertical = 2.dp).fillMaxWidth().clip(shape)
            .then(if (on) Modifier.background(c.accentInk.copy(alpha = .11f)).border(1.dp, c.accentInk.copy(alpha = .16f), shape) else Modifier),
    ) {
        Row(Modifier.fillMaxWidth().selectable(on, role = Role.RadioButton, onClick = onClick).heightIn(min = 60.dp).padding(horizontal = 10.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(40.dp).clip(RoundedCornerShape(12.dp)).background(if (on) c.accent else c.text.copy(alpha = .08f)), Alignment.Center) { Icon(icon, null, Modifier.size(22.dp), if (on) c.onAccent else c.text) }
            Column(Modifier.weight(1f).padding(horizontal = 14.dp)) {
                Words(name, if (on) Tide.type.strong.copy(fontSize = Tide.type.row.fontSize, lineHeight = Tide.type.row.lineHeight) else Tide.type.row, lines = 2)
                if (detail != null) Words(detail, Tide.type.meta, Modifier.padding(top = 1.dp), if (on) c.accentInk else c.muted, lines = 2)
            }
            if (busy) CircularProgressIndicator(Modifier.size(20.dp), c.accentInk, 2.dp)
            else if (on) Icon(Icons.Check, null, Modifier.size(22.dp), c.accentInk)
        }
        more?.invoke()
    }
}

@Composable
private fun Volume(level: Float, name: String, onChange: (Float) -> Unit) {
    val c = Tide.colors
    Row(Modifier.fillMaxWidth().padding(start = 19.dp, end = 16.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(Icons.VolumeLow, null, Modifier.size(22.dp), c.muted)
        Rail({ level }, "Volume of $name", { "${(it * 100).roundToInt()} percent" }, Modifier.weight(1f).padding(horizontal = 12.dp), onChange = onChange, onDone = onChange)
        Icon(Icons.VolumeHigh, null, Modifier.size(22.dp), c.muted)
    }
}

@Composable
private fun Hint(title: String, text: String, action: String?, onClick: () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, top = 14.dp, bottom = 8.dp).semantics { liveRegion = LiveRegionMode.Polite }) {
        Words(title, Tide.type.strong)
        Words(text, Tide.type.meta, Modifier.padding(top = 3.dp), Tide.colors.muted, lines = 5)
        if (action != null) QuietButton(action, Modifier.padding(top = 12.dp), onClick = onClick)
    }
}

/** On the pages with sound settings: what of them doesn't reach the device. */
@Composable
internal fun CastNote() {
    val device = castingTo() ?: return
    Words("The music plays on $device. $ONLY_HERE", Tide.type.meta, Modifier.padding(horizontal = 16.dp, vertical = 8.dp), Tide.colors.accentInk, lines = 5)
}

/** What happens to the device while nobody looks at the list, which tells of it by itself. */
@Composable
internal fun CastNotices(ui: TideUi) {
    val casting = ui.graph.casting ?: return
    LaunchedEffect(casting) { casting.notices.collect { if (ui.sheet != Sheet.Cast) ui.say(it) } }
}
