package tide.ui.player

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import tide.ui.parts.*
import tide.ui.state.Sheet
import tide.ui.state.SongOrigin
import tide.ui.state.uniqueKeys
import tide.ui.state.newWords
import androidx.compose.animation.core.VisibilityThreshold
import androidx.compose.animation.core.spring
import androidx.compose.ui.unit.IntOffset
import tide.ui.theme.Icons
import tide.ui.theme.Tide

/** What plays now and after it. Autoplay's own additions sit under its switch. Places that already say what plays, and from where, leave that out. */
@Composable
fun QueuePanel(modifier: Modifier = Modifier, side: Dp = 20.dp, heading: Boolean = true, source: Boolean = true, current: Boolean = true) {
    val ui = LocalUi.current
    val state by ui.queue.collectAsState()
    val now by ui.now.collectAsState()
    val song = state.current.takeIf { current }
    val first = state.index + 1
    val coming = remember(state.queue, first) { state.queue.drop(first) }
    val keys = remember(coming) { uniqueKeys(coming) { it.videoId } }
    val list = rememberLazyListState()
    val reorder = rememberReorder(list, keys) { from, to -> ui.player.move(first + from, first + to) }
    val order = reorder.order?.takeIf { it.size == coming.size } ?: coming.indices.toList()
    val auto = order.indexOfFirst { coming[it].recommended }.let { if (it < 0) order.size else it }
    val c = Tide.colors
    CompositionLocalProvider(LocalEdges provides LocalEdges.current.copy(side = side)) {
        LazyColumn(modifier.fillMaxSize(), list, contentPadding = PaddingValues(bottom = 20.dp)) {
            item(key = " head") {
                Column { Row(Modifier.padding(start = side, end = side - 12.dp, top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        if (heading) Words(if (current) "Queue" else "Up next", Tide.type.page, Modifier.semantics { heading() })
                        if (source && state.contextTitle.isNotEmpty()) Words("Playing from ${state.contextTitle}", Tide.type.meta, Modifier.padding(top = 1.dp), c.muted)
                    }
                    if (!current) RepeatButton()
                    if (coming.isNotEmpty()) TextAction("Clear", color = c.text.copy(alpha = .74f)) { ui.player.clearUpcoming(); ui.say("Queue cleared") }
                }
                OrderChoice(state, Modifier.padding(start = side, end = side, top = 4.dp, bottom = 8.dp)) }
            }
            if (song != null) item(key = " now") {
                SongRow(
                    song, choosable = false, active = true, playing = now.playing, modifier = Modifier.padding(horizontal = side - 12.dp, vertical = 6.dp).clip(androidx.compose.foundation.shape.RoundedCornerShape(12.dp)).background(c.selected), side = 12.dp, showTime = true, mark = song.newWords,
                    onMenu = { ui.sheet = Sheet.Song(song, SongOrigin.Player) },
                ) { ui.player.togglePlay() }
            }
            if (auto > 0 && (current || !heading)) item(key = " next") { Words("Up next", Tide.type.label, Modifier.padding(start = side, top = 10.dp, bottom = 2.dp).semantics { heading() }, c.accentInk) }
            fun rows(range: IntRange) = itemsIndexed(order.subList(range.first, range.last + 1), key = { _, source -> keys[source] }) { offset, source ->
                val track = coming[source]
                val key = keys[source]
                val at = range.first + offset
                val moves = Modifier.semantics {
                    customActions = listOfNotNull(
                        if (at > 0) CustomAccessibilityAction("Move up") { ui.player.move(first + source, first + source - 1); true } else null,
                        if (at < order.lastIndex) CustomAccessibilityAction("Move down") { ui.player.move(first + source, first + source + 1); true } else null,
                        CustomAccessibilityAction("Remove from queue") { ui.player.removeAt(first + source); true },
                    )
                }
                val menu = { ui.sheet = Sheet.Song(track, SongOrigin.Queue(first + source)) }
                SwipeAway({ ui.player.removeAt(first + source) }, Modifier.then(if (reorder.heldKey == key || !Tide.motion) Modifier else Modifier.animateItem(placementSpec = spring(.9f, 320f, IntOffset.VisibilityThreshold))).lifted(reorder, key)) {
                    if (ui.isNew(track, state)) NewSongCard(track, Modifier.padding(horizontal = (side - 8.dp).coerceAtLeast(0.dp), vertical = 6.dp).then(moves), reorder, key, menu) { ui.player.jumpTo(first + source) }
                    else SongRow(
                        track, choosable = false, active = false, playing = false,
                        modifier = Modifier.background(if (reorder.heldKey == key) c.raised else androidx.compose.ui.graphics.Color.Transparent).then(moves),
                        onMenu = menu, title = Tide.type.strong.copy(fontSize = Tide.type.row.fontSize, lineHeight = Tide.type.row.lineHeight), corner = 11.dp,
                        trailing = { DragHandle(reorder, key, track.title) },
                    ) { ui.player.jumpTo(first + source) }
                }
            }
            if (auto > 0) rows(0 until auto)
            item(key = " auto") {
                Column(Modifier.padding(top = 8.dp)) {
                    Box(Modifier.padding(horizontal = side).fillMaxWidth().height(1.dp).background(c.text.copy(alpha = .09f)))
                    SwitchRow("Autoplay", "Similar songs keep playing when the queue ends", state.autoplay, Modifier.padding(horizontal = side - 16.dp)) { on -> ui.player.setAutoplay(on); ui.graph.settings.update { it.copy(autoplay = on) } }
                }
            }
            if (auto < order.size) rows(auto until order.size)
            if (coming.isEmpty() && !state.autoplay) item(key = " empty") { Words("Nothing after this song. Add more from any song's menu.", Tide.type.body, Modifier.padding(horizontal = side, vertical = 12.dp), c.muted, lines = 4) }
        }
    }
}
