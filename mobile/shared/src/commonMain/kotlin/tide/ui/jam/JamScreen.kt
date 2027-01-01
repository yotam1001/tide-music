package tide.ui.jam

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import tide.jam.InviteCode
import tide.jam.JamController
import tide.jam.JamPhase
import tide.jam.JamRole
import tide.jam.JamState
import tide.jam.SHARED_RELAY
import tide.model.Track
import tide.player.PlayerState
import tide.ui.parts.*
import tide.ui.state.count
import tide.ui.theme.Icons
import tide.ui.theme.Tide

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
fun JamScreen(jam: JamState, player: PlayerState, actions: JamActions, modifier: Modifier = Modifier, padding: PaddingValues = PaddingValues(0.dp)) {
    if (jam.active) ActiveJam(jam, player, actions, modifier, padding) else Lobby(jam, player.current, actions, modifier, padding)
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

private val Wide = 560.dp

/** Lines up with the page, and stays readable on a tablet. */
@Composable
private fun Modifier.onPage() = fillMaxWidth().wrapContentWidth(Alignment.CenterHorizontally).widthIn(max = Wide).fillMaxWidth().padding(horizontal = LocalEdges.current.side)

/** The song in the middle and its sound going out to everyone: what a Jam is, without a word. */
@Composable
private fun Hero(song: Track?, top: Dp, live: Boolean, around: @Composable BoxScope.() -> Unit) {
    val c = Tide.colors
    val motion = Tide.motion && live
    val art = rememberArtColor(song?.artworkUrl)
    val ink = (art ?: c.accent).let { if (c.light) it else lerp(it, Color.White, .35f) }
    val out = if (motion) rememberInfiniteTransition().animateFloat(0f, 1f, infiniteRepeatable(tween(5200, easing = LinearEasing))) else null
    Box(Modifier.softTop(song?.artworkUrl, c.window, 440.dp).fillMaxWidth().padding(top = top).height(292.dp), Alignment.Center) {
        for (i in 0..2) Box(
            Modifier.size(276.dp).graphicsLayer {
                val t = ((out?.value ?: .22f) + i / 3f) % 1f
                val size = .48f + .62f * t
                scaleX = size; scaleY = size
                alpha = (1f - t) * minOf(1f, t * 6f) * .55f
            }.border(1.5.dp, ink, CircleShape),
        )
        Box(Modifier.shadow(26.dp, CircleShape).size(140.dp).clip(CircleShape)) {
            if (song != null) ArtFill(song.artworkUrl, song.album.ifEmpty { song.title }, Cover.Song, 140.dp)
            else Box(Modifier.fillMaxSize().background(c.accent), Alignment.Center) { Icon(Icons.People, null, Modifier.size(52.dp), c.onAccent) }
        }
        around()
    }
}

/** A listener as a round chip: a number is all a Jam knows about anyone. */
@Composable
private fun Seat(text: String, modifier: Modifier = Modifier, strong: Boolean = false, glyph: ImageVector? = null) {
    val c = Tide.colors
    Box(modifier.size(46.dp).shadow(10.dp, CircleShape).clip(CircleShape).background(if (strong) c.accent else c.raised).border(2.dp, c.window, CircleShape), Alignment.Center) {
        if (glyph != null) Icon(glyph, null, Modifier.size(20.dp), if (strong) c.onAccent else c.text)
        else Words(text, Tide.type.label, color = if (strong) c.onAccent else c.text)
    }
}

@Composable
private fun Lobby(jam: JamState, song: Track?, actions: JamActions, modifier: Modifier, padding: PaddingValues) {
    // Not rememberSaveable: an invite or key must not reach the saved state on disk.
    var code by remember { mutableStateOf("") }
    var key by remember { mutableStateOf("") }
    var advanced by remember { mutableStateOf(false) }
    var endpoint by remember { mutableStateOf(SHARED_RELAY) }
    val join = { if (code.isNotBlank()) actions.join(code) }
    val c = Tide.colors

    LazyColumn(modifier.fillMaxSize().imePadding(), contentPadding = PaddingValues(bottom = padding.calculateBottomPadding())) {
        item {
            Hero(song, padding.calculateTopPadding(), live = true) {
                Seat("", Modifier.offset((-92).dp, 54.dp), strong = true, glyph = Icons.PeopleOn)
                Seat("", Modifier.offset(96.dp, (-46).dp), glyph = Icons.Plus)
            }
        }
        item {
            Column(Modifier.onPage(), horizontalAlignment = Alignment.CenterHorizontally) {
                Words("Same song, same second.", Tide.type.hero, Modifier.semantics { heading() }, lines = 2, align = TextAlign.Center)
                Words("Start a Jam and your friends hear your queue with you. Everyone can add songs.", Tide.type.body, Modifier.padding(top = 6.dp).widthIn(max = 340.dp), c.muted, lines = 5, align = TextAlign.Center)
                MainButton("Start a Jam", Modifier.padding(top = 20.dp).fillMaxWidth()) { actions.start(if (advanced) endpoint else SHARED_RELAY, if (advanced) key else ""); key = "" }
                if (jam.status != JamState.IDLE) Status(jam.status)
            }
        }
        item {
            Column(Modifier.onPage().padding(top = 26.dp)) {
                Words("Got an invite?", Tide.type.section, Modifier.semantics { heading() })
                Row(Modifier.padding(top = 10.dp), Arrangement.spacedBy(10.dp), Alignment.CenterVertically) {
                    // A full invite is case-sensitive, so the keyboard must not change what is typed.
                    Field(code, { code = it }, "Invite code", Modifier.weight(1f), ime = ImeAction.Go, onDone = { join() }, keyboard = KeyboardType.Ascii)
                    QuietButton("Join", enabled = code.isNotBlank()) { join() }
                }
                TextAction(if (advanced) "Hide my own server" else "Use my own server", Modifier.padding(top = 8.dp).offset(x = (-12).dp), c.muted) { advanced = !advanced }
                if (advanced) {
                    Field(endpoint, { endpoint = it }, "Jam server address", Modifier.fillMaxWidth(), keyboard = KeyboardType.Uri)
                    Field(key, { key = it }, "Server key, if it asks for one", Modifier.fillMaxWidth().padding(top = 10.dp), keyboard = KeyboardType.Password)
                }
                Words(
                    "The free server runs two Jams at a time. If it is full, try again later or use your own. Your account stays on your phone.",
                    Tide.type.meta, Modifier.padding(top = 6.dp), c.muted, lines = 6,
                )
            }
        }
    }
}

@Composable
private fun ActiveJam(jam: JamState, player: PlayerState, actions: JamActions, modifier: Modifier, padding: PaddingValues) {
    val guest = jam.role == JamRole.Guest
    val c = Tide.colors
    val upNext = remember(player.queue, player.index) { player.queue.drop(player.index + 1) }
    val song = player.current
    LazyColumn(modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = padding.calculateBottomPadding())) {
        item {
            Hero(song, padding.calculateTopPadding(), live = jam.phase == JamPhase.Live) {
                // Everyone sits around the song: the host first, then the others as they came.
                val seats = if (guest) listOf("" to Icons.PeopleOn) + listOfNotNull(jam.number?.let { "$it" to null }) else listOf("" to Icons.PeopleOn) + jam.listeners.take(5).map { "$it" to null }
                val places = listOf((-92).dp to 54.dp, 96.dp to (-46).dp, 88.dp to 62.dp, (-98).dp to (-38).dp, 4.dp to (-104).dp, 2.dp to 108.dp)
                seats.forEachIndexed { i, (text, glyph) -> Seat(text, Modifier.offset(places[i].first, places[i].second), strong = i == (if (guest) 1 else 0), glyph = glyph) }
            }
        }
        item {
            Column(Modifier.onPage(), horizontalAlignment = Alignment.CenterHorizontally) {
                Words(if (song != null) song.title else "Listening together", Tide.type.hero, Modifier.semantics { heading() }, lines = 2, align = TextAlign.Center)
                if (song != null) Words(song.artist, Tide.type.row, Modifier.padding(top = 2.dp), c.muted, align = TextAlign.Center)
                Status(jam.status)
                when (jam.phase) {
                    JamPhase.Waking -> Waking()
                    JamPhase.Connecting, JamPhase.Reconnecting -> LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 12.dp), c.accent, c.rail)
                    else -> Unit
                }
                if (jam.notice != "") Words(jam.notice, Tide.type.meta, Modifier.padding(top = 8.dp).semantics { liveRegion = LiveRegionMode.Polite }, lines = 4, align = TextAlign.Center)
                if (guest && jam.phase != JamPhase.Ended) Words(
                    "${jam.number?.let { "You are Listener $it. " }.orEmpty()}The host controls playback. Press Next to ask everyone to skip.", Tide.type.body, Modifier.padding(top = 10.dp), c.muted, lines = 5, align = TextAlign.Center,
                )
            }
        }
        if (!guest && (jam.phase == JamPhase.Live || jam.phase == JamPhase.Reconnecting)) {
            item { InviteCard(jam, actions, Modifier.onPage().padding(top = 20.dp)) }
            if (jam.listeners.isNotEmpty()) {
                item { Words("Listening with you", Tide.type.section, Modifier.onPage().padding(top = 24.dp, bottom = 4.dp).semantics { heading() }) }
                items(jam.listeners, key = { "listener-$it" }) { Listener(it, actions.remove, Modifier.onPage()) }
            }
        }
        item {
            Column(Modifier.onPage().padding(top = 18.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Words("Up next", Tide.type.section, Modifier.weight(1f).semantics { heading() })
                    TextAction("Add songs", Modifier.offset(x = 12.dp), onClick = actions.addSongs)
                }
                if (upNext.isEmpty()) Words("Nothing queued yet. Whatever anyone adds, everyone hears next.", Tide.type.body, color = c.muted, lines = 4)
            }
        }
        itemsIndexed(upNext, key = { i, next -> "$i-${next.videoId}" }) { _, next -> Song(next, Modifier.onPage()) }
        item { Box(Modifier.onPage().padding(top = 18.dp)) { QuietButton(leaveWord(jam), Modifier.fillMaxWidth(), onClick = actions.leave) } }
    }
}

/** The free relay needs about a minute, so show that something moves and how long is normal. */
@Composable
private fun Waking() {
    var seconds by remember { mutableIntStateOf(0) }
    LaunchedEffect(Unit) { while (true) { delay(1_000); seconds++ } }
    Column(Modifier.padding(top = 12.dp)) {
        LinearProgressIndicator({ (seconds / 60f).coerceAtMost(.95f) }, Modifier.fillMaxWidth(), Tide.colors.accent, Tide.colors.rail)
        Words("${count(seconds, "second")} so far", Tide.type.meta, Modifier.padding(top = 6.dp).fillMaxWidth(), Tide.colors.muted, align = TextAlign.Center)
    }
}

@Composable
private fun InviteCard(jam: JamState, actions: JamActions, modifier: Modifier) = Column(modifier) {
    val invite = jam.invite
    val c = Tide.colors
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(22.dp)).background(c.text.copy(alpha = .07f)).padding(18.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Words("Invite code", Tide.type.label, color = c.muted, align = TextAlign.Center)
        if (invite != null) SelectionContainer {
            // A short code is read out loud; a long one is only ever sent.
            val short = invite.text.length <= 8
            Text(
                invite.text, Modifier.padding(vertical = 8.dp), c.text, fontFamily = FontFamily.Monospace, maxLines = 2, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center,
                style = if (short) Tide.type.hero.copy(fontSize = 38.sp, lineHeight = 46.sp, letterSpacing = .12.em) else Tide.type.meta,
            )
        }
        Row(Modifier.padding(top = 6.dp), Arrangement.spacedBy(10.dp)) {
            MainButton("Share invite", enabled = invite != null, icon = Icons.Share) { invite?.let(actions.shareInvite) }
            QuietButton("Copy", enabled = invite != null) { invite?.let(actions.copyInvite) }
        }
        Words("Friends paste it on their Jams page and listen with their own account.", Tide.type.meta, Modifier.padding(top = 12.dp), c.muted, lines = 4, align = TextAlign.Center)
    }
    SwitchRow("New listeners can join", null, jam.open, Modifier.padding(top = 6.dp), enabled = jam.phase == JamPhase.Live, onChange = actions.setOpen)
    if (jam.phase == JamPhase.Live) TextAction("Replace invite", Modifier.padding(start = 4.dp), c.muted, actions.replaceInvite)
}

@Composable
private fun Listener(number: Int, remove: (Int) -> Unit, modifier: Modifier) {
    var asking by remember { mutableStateOf(false) }
    val name = "Listener $number"
    Row(modifier.heightIn(min = 58.dp), verticalAlignment = Alignment.CenterVertically) {
        Seat("$number")
        Words(if (asking) "Remove $name? Their invite stops working." else name, Tide.type.row, Modifier.weight(1f).padding(horizontal = 14.dp), lines = 3)
        if (asking) TextAction("Keep", color = Tide.colors.muted) { asking = false }
        TextAction("Remove", color = if (asking) Tide.colors.accentInk else Tide.colors.muted) { if (asking) { asking = false; remove(number) } else asking = true }
    }
}

@Composable
private fun Song(song: Track, modifier: Modifier) = Row(modifier.heightIn(min = 60.dp), verticalAlignment = Alignment.CenterVertically) {
    TrackArt(song, 46.dp)
    Column(Modifier.padding(start = 14.dp)) {
        Words(song.title, Tide.type.row)
        Words(song.artist, Tide.type.meta, color = Tide.colors.muted)
    }
}

@Composable
private fun Status(text: String) = Words(text, Tide.type.body, Modifier.padding(top = 10.dp).semantics { liveRegion = LiveRegionMode.Polite }, Tide.colors.muted, lines = 4, align = TextAlign.Center)
