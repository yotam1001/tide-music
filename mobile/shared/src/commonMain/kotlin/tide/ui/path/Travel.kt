package tide.ui.path

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import tide.data.cleanTitle
import tide.model.Track
import tide.player.PlayerState
import tide.ui.parts.LocalUi
import tide.ui.parts.TrackArt
import tide.ui.parts.Words
import tide.ui.state.PlayerPanel
import tide.ui.state.TideUi
import tide.ui.state.count
import tide.ui.theme.Tide

/** Plays a path from its song [at], and shows the player. On a path that is playing already it only goes there. */
internal fun travel(ui: TideUi, model: PathModel, at: Int) {
    val songs = model.songs
    if (songs.isEmpty()) return
    val ids = songs.map { it.videoId }
    if (traveling(ui.queue.value, ui.graph.settings.settings.value.path)?.map { it.videoId } == ids) ui.player.jumpTo(at)
    else {
        ui.play(songs, at, model.title)
        // Kept with the settings, as the queue is kept: both are still there after a restart.
        ui.graph.settings.update { it.copy(path = ids) }
    }
    ui.path = null; ui.panel = PlayerPanel.Art; ui.playerOpen = true
}

/** The songs of the path that is playing, or null: once anything else was put into the queue, or the music went on past its end, it is a queue like any other. */
internal fun traveling(queue: PlayerState, path: List<String>): List<Track>? {
    if (path.size < 3 || queue.index !in path.indices || queue.shuffle) return null
    val own = queue.queue.filter { !it.recommended }
    return own.takeIf { songs -> songs.size == path.size && songs.indices.all { songs[it].videoId == path[it] } }
}

@Composable
internal fun rememberTravel(ui: TideUi): List<Track>? {
    val queue by ui.queue.collectAsState(); val settings by ui.graph.settings.settings.collectAsState()
    return remember(queue, settings.path) { traveling(queue, settings.path) }
}

internal fun remaining(songs: List<Track>, at: Int) = if (at >= songs.lastIndex) "You've arrived" else "${count(songs.lastIndex - at, "song")} until ${songs.last().cleanTitle}"

/** The way so far, in the player's strip: where it began, a dot for each song, and where it leads. */
@Composable
internal fun TravelStrip(songs: List<Track>, modifier: Modifier = Modifier) {
    val ui = LocalUi.current
    val queue by ui.queue.collectAsState()
    val at = queue.index.coerceIn(songs.indices)
    val c = Tide.colors
    Row(
        modifier.clickable(role = Role.Button) {
            ui.path(songs.first(), songs.last()).adopt(songs)
            ui.path = PathStage(songs.first(), songs.last(), unfolded = true)
        }.semantics { contentDescription = "Your path. ${remaining(songs, at)}. Show its songs" }.padding(start = 10.dp, end = 4.dp),
        Arrangement.spacedBy(10.dp), Alignment.CenterVertically,
    ) {
        TrackArt(songs.first(), 36.dp, corner = 9.dp)
        Column(Modifier.weight(1f).clearAndSetSemantics { }, horizontalAlignment = Alignment.CenterHorizontally) {
            Canvas(Modifier.fillMaxWidth().padding(horizontal = 2.dp).height(10.dp)) {
                val dots = songs.size - 2
                if (dots <= 0) return@Canvas
                val small = 5.dp.toPx(); val long = 18.dp.toPx(); val now = at - 1
                val wide = dots * small + if (now in 0 until dots) long - small else 0f
                val gap = if (dots > 1) ((size.width - wide) / (dots - 1)).coerceAtMost(13.dp.toPx()) else 0f
                var x = (size.width - wide - gap * (dots - 1)) / 2
                for (i in 0 until dots) {
                    val w = if (i == now) long else small
                    val left = if (layoutDirection == LayoutDirection.Rtl) size.width - x - w else x
                    drawRoundRect(c.text.copy(alpha = if (i <= now) 1f else .34f), Offset(left, (size.height - small) / 2), Size(w, small), CornerRadius(small / 2))
                    x += w + gap
                }
            }
            Words(remaining(songs, at), Tide.type.label.copy(fontSize = 12.sp, lineHeight = 15.sp), Modifier.padding(top = 3.dp), c.text.copy(alpha = .86f), align = TextAlign.Center)
        }
        TrackArt(songs.last(), 36.dp, corner = 9.dp)
    }
}
