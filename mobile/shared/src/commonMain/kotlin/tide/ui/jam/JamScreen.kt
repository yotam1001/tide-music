package tide.ui.jam

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import kotlinx.coroutines.delay
import tide.jam.InviteCode
import tide.jam.JamController
import tide.jam.JamPhase
import tide.jam.JamRole
import tide.jam.JamState
import tide.jam.SHARED_RELAY
import tide.model.Track
import tide.player.PlayerState

/** Everything the Jams screen can ask for. */
class JamActions(
    val start: (endpoint: String, serverKey: String) -> Unit,
    val join: (code: String) -> Unit,
    val leave: () -> Unit,
    val copyInvite: (InviteCode) -> Unit,
    val shareInvite: (InviteCode) -> Unit,
    val setOpen: (Boolean) -> Unit,
    val replaceInvite: () -> Unit,
    val remove: (listener: Int) -> Unit,
    val addSongs: () -> Unit,
)

/** The usual actions. [copy] puts text on the clipboard, [share] opens the share sheet, [addSongs] opens search. */
fun jamActions(jams: JamController, copy: (String) -> Unit, share: (String) -> Unit, addSongs: () -> Unit) = JamActions(
    start = { endpoint, key -> jams.start(endpoint, key) },
    join = jams::join,
    leave = { jams.leave() },
    copyInvite = { copy(it.text) },
    shareInvite = { share(it.text) },
    setOpen = jams::setOpen,
    replaceInvite = jams::replaceInvite,
    remove = jams::removeListener,
    addSongs = addSongs,
)

/** [player] is the Jam-aware player's state, so a guest sees the shared queue. */
@Composable
fun JamScreen(jam: JamState, player: PlayerState, actions: JamActions, modifier: Modifier = Modifier, padding: PaddingValues = PaddingValues(20.dp)) {
    if (jam.active) ActiveJam(jam, player, actions, modifier, padding) else Lobby(jam, actions, modifier, padding)
}

/** A strip for above the mini player: a Jam must be visible, and easy to leave, from every page. */
@Composable
fun JamBar(jam: JamState, onOpen: () -> Unit, onLeave: () -> Unit, modifier: Modifier = Modifier) {
    if (!jam.active) return
    Row(
        modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surface).clickable(onClickLabel = "Open Jam", role = Role.Button, onClick = onOpen).heightIn(min = 48.dp).padding(start = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(8.dp).background(MaterialTheme.colorScheme.primary, CircleShape))
        Text(jam.notice.ifEmpty { jam.status }, Modifier.weight(1f).padding(horizontal = 10.dp).semantics { liveRegion = LiveRegionMode.Polite }, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
        TextButton(onLeave) { Text(leaveWord(jam), color = MaterialTheme.colorScheme.error) }
    }
}

private fun leaveWord(jam: JamState) = if (jam.role == JamRole.Guest) "Leave Jam" else "End Jam"

@Composable
private fun Lobby(jam: JamState, actions: JamActions, modifier: Modifier, padding: PaddingValues) {
    // Not rememberSaveable: an invite or key must not reach the saved state on disk.
    var code by remember { mutableStateOf("") }
    var key by remember { mutableStateOf("") }
    var advanced by remember { mutableStateOf(false) }
    var endpoint by remember { mutableStateOf(SHARED_RELAY) }
    val join = { if (code.isNotBlank()) actions.join(code) }

    LazyColumn(modifier.fillMaxSize().imePadding(), contentPadding = padding, verticalArrangement = Arrangement.spacedBy(14.dp)) {
        item {
            Text("Same song, same second.", Modifier.semantics { heading() }, style = MaterialTheme.typography.headlineLarge, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(8.dp))
            Text("Start a Jam and your friends hear your queue with you. Everyone can add songs.", color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        item { Button({ actions.start(if (advanced) endpoint else SHARED_RELAY, if (advanced) key else ""); key = "" }, Modifier.fillMaxWidth().heightIn(min = 52.dp)) { Text("Start a Jam") } }
        if (jam.status != JamState.IDLE) item { Status(jam.status) }
        item {
            Panel {
                Text("Got an invite?", Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Text("Paste the code your friend sent you.", color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
                Row(Modifier.padding(top = 8.dp), Arrangement.spacedBy(10.dp), Alignment.CenterVertically) {
                    OutlinedTextField(
                        code, { code = it }, Modifier.weight(1f), singleLine = true, label = { Text("Invite code") },
                        // A full invite is case-sensitive, so the keyboard must not change what is typed.
                        keyboardOptions = KeyboardOptions(KeyboardCapitalization.None, autoCorrectEnabled = false, keyboardType = KeyboardType.Ascii, imeAction = ImeAction.Go),
                        keyboardActions = KeyboardActions { join() },
                    )
                    FilledTonalButton(join, enabled = code.isNotBlank()) { Text("Join") }
                }
            }
        }
        item {
            TextButton({ advanced = !advanced }) { Text(if (advanced) "Hide advanced setup" else "Advanced setup") }
            if (advanced) Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    endpoint, { endpoint = it }, Modifier.fillMaxWidth(), singleLine = true, label = { Text("Jam server") }, placeholder = { Text("https://your-jam-server.example") },
                    keyboardOptions = KeyboardOptions(KeyboardCapitalization.None, autoCorrectEnabled = false, keyboardType = KeyboardType.Uri),
                )
                OutlinedTextField(
                    key, { key = it }, Modifier.fillMaxWidth(), singleLine = true, label = { Text("Server key, if it asks for one") },
                    visualTransformation = PasswordVisualTransformation(), keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Password),
                )
            }
        }
        item {
            Text(
                "The free server runs two Jams at a time. If it is full, try again later or use your own server under Advanced setup. Your account stays on your phone.",
                color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}

@Composable
private fun ActiveJam(jam: JamState, player: PlayerState, actions: JamActions, modifier: Modifier, padding: PaddingValues) {
    val guest = jam.role == JamRole.Guest
    val upNext = remember(player.queue, player.index) { player.queue.drop(player.index + 1) }
    LazyColumn(modifier.fillMaxSize(), contentPadding = padding, verticalArrangement = Arrangement.spacedBy(14.dp)) {
        item {
            Text("Listening together", Modifier.semantics { heading() }, style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
            Status(jam.status)
            when (jam.phase) {
                JamPhase.Waking -> Waking()
                JamPhase.Connecting, JamPhase.Reconnecting -> LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 10.dp))
                else -> Unit
            }
            if (jam.notice != "") Text(jam.notice, Modifier.padding(top = 8.dp).semantics { liveRegion = LiveRegionMode.Polite }, style = MaterialTheme.typography.bodySmall)
        }
        player.current?.let { song -> item { NowTogether(song) } }
        if (!guest && (jam.phase == JamPhase.Live || jam.phase == JamPhase.Reconnecting)) {
            item { InviteCard(jam, actions) }
            item { Text("In this Jam (${jam.listeners.size + 1})", Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold) }
            item { Person("You", "Host") }
            items(jam.listeners, key = { "listener-$it" }) { Listener(it, actions.remove) }
        }
        if (guest && jam.phase != JamPhase.Ended) item {
            Text("${jam.number?.let { "You are Listener $it. " }.orEmpty()}The host controls playback. Press Next to ask everyone to skip.", color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
        }
        item {
            Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.CenterVertically) {
                Text("Up next (${upNext.size})", Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                TextButton(actions.addSongs) { Text("Add songs") }
            }
            if (upNext.isEmpty()) Text("Nothing queued yet. Use Add songs; everyone hears them next.", color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
        }
        itemsIndexed(upNext, key = { i, song -> "$i-${song.videoId}" }) { _, song -> Song(song) }
        item { OutlinedButton(actions.leave, Modifier.fillMaxWidth().padding(top = 8.dp).heightIn(min = 48.dp)) { Text(leaveWord(jam), color = MaterialTheme.colorScheme.error) } }
    }
}

/** The free relay needs about a minute, so show that something moves and how long is normal. */
@Composable
private fun Waking() {
    var seconds by remember { mutableIntStateOf(0) }
    LaunchedEffect(Unit) { while (true) { delay(1_000); seconds++ } }
    Column(Modifier.padding(top = 10.dp)) {
        LinearProgressIndicator({ (seconds / 60f).coerceAtMost(.95f) }, Modifier.fillMaxWidth())
        Text("$seconds seconds so far", Modifier.padding(top = 6.dp), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun InviteCard(jam: JamState, actions: JamActions) = Panel {
    val invite = jam.invite
    Text("Send the invite to friends. They paste it on their Jams page and listen with their own account.", color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
    if (invite != null) SelectionContainer {
        val short = invite.text.length <= 8
        Text(
            invite.text, Modifier.padding(vertical = 8.dp), fontFamily = FontFamily.Monospace, maxLines = 2, overflow = TextOverflow.Ellipsis,
            style = if (short) MaterialTheme.typography.displaySmall else MaterialTheme.typography.bodySmall,
        )
    }
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Button({ invite?.let(actions.shareInvite) }, enabled = invite != null) { Text("Share invite") }
        FilledTonalButton({ invite?.let(actions.copyInvite) }, enabled = invite != null) { Text("Copy") }
    }
    Row(Modifier.fillMaxWidth().padding(top = 6.dp), Arrangement.SpaceBetween, Alignment.CenterVertically) {
        Text("New listeners can join", Modifier.weight(1f))
        Switch(jam.open, actions.setOpen, enabled = jam.phase == JamPhase.Live)
    }
    TextButton(actions.replaceInvite, enabled = jam.phase == JamPhase.Live) { Text("Replace invite") }
}

@Composable
private fun Listener(number: Int, remove: (Int) -> Unit) {
    var asking by remember { mutableStateOf(false) }
    val name = "Listener $number"
    if (!asking) Person(name, null) { TextButton({ asking = true }) { Text("Remove", color = MaterialTheme.colorScheme.error) } }
    else Person("Remove $name? Their invite stops working.", null) {
        TextButton({ asking = false }) { Text("Keep") }
        TextButton({ asking = false; remove(number) }) { Text("Remove", color = MaterialTheme.colorScheme.error) }
    }
}

@Composable
private fun Person(name: String, detail: String?, trailing: @Composable RowScope.() -> Unit = {}) = Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
    Text(name, Modifier.weight(1f))
    if (detail != null) Text(detail, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
    trailing()
}

@Composable
private fun NowTogether(song: Track) = Panel {
    Row(verticalAlignment = Alignment.CenterVertically) {
        AsyncImage(song.artworkUrl, null, Modifier.size(64.dp).clip(RoundedCornerShape(8.dp)).background(MaterialTheme.colorScheme.outline))
        Column(Modifier.padding(start = 14.dp)) {
            Text("NOW PLAYING TOGETHER", color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.SemiBold)
            Text(song.title, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            Text(song.artist, maxLines = 1, overflow = TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
        }
    }
}

@Composable
private fun Song(song: Track) = Row(Modifier.fillMaxWidth().heightIn(min = 52.dp), verticalAlignment = Alignment.CenterVertically) {
    AsyncImage(song.artworkUrl, null, Modifier.size(44.dp).clip(RoundedCornerShape(6.dp)).background(MaterialTheme.colorScheme.outline))
    Column(Modifier.padding(start = 12.dp)) {
        Text(song.title, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(song.artist, maxLines = 1, overflow = TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun Status(text: String) = Text(text, Modifier.padding(top = 4.dp).semantics { liveRegion = LiveRegionMode.Polite }, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)

@Composable
private fun Panel(content: @Composable ColumnScope.() -> Unit) =
    Column(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceContainerHigh, RoundedCornerShape(14.dp)).padding(16.dp), content = content)
