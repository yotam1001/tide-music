package tide.ui.parts

import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.border
import androidx.compose.runtime.withFrameMillis
import androidx.compose.runtime.LaunchedEffect
import kotlinx.coroutines.delay
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import tide.model.Card
import tide.model.CardKind
import tide.model.Track
import tide.ui.state.time
import tide.ui.theme.Icons
import tide.ui.theme.Tide
import kotlin.math.PI
import kotlin.math.sin

/** Four bars that move while the song does. */
@Composable
fun LevelBars(moving: Boolean, side: Dp, ink: Color, modifier: Modifier = Modifier) {
    val ui = LocalUi.current
    val phase = remember { mutableFloatStateOf(0f) }
    // Nor while something else covers the whole page.
    val alive = moving && Tide.motion && !ui.playerOpen && ui.tale == null && ui.poster == null && ui.lyricDraft == null
    // Twenty steps a second are plenty for bars this small.
    LaunchedEffect(alive) { if (alive) while (true) { withFrameMillis { phase.floatValue = it % 1400 / 1400f }; delay(50) } }
    Canvas(modifier.size(side)) {
        val still = floatArrayOf(.45f, .9f, .6f, .35f)
        val w = size.width / 6.2f
        for (i in 0..3) {
            val level = if (moving) .3f + .65f * (sin((phase.floatValue * (1 + i % 2) + i * .27f) * 2 * PI.toFloat()) * .5f + .5f) else still[i]
            val h = size.height * level
            drawRoundRect(ink, Offset(w * .35f + i * w * 1.6f, (size.height + size.height * .9f) / 2 - h), Size(w, h), CornerRadius(w / 2))
        }
    }
}

/**
 * One song. [active] is the song being played; its row wears the accent and its cover the level bars.
 * [number] replaces the cover inside an album.
 */
@Composable
fun SongRow(
    track: Track, active: Boolean, playing: Boolean, modifier: Modifier = Modifier, number: Int? = null, showTime: Boolean = false, downloaded: Boolean = false,
    side: Dp = LocalEdges.current.side, detail: String = track.artist,
    /** Something about the song that stands in the accent before [detail]. */
    mark: String? = null,
    title: TextStyle = Tide.type.row, corner: Dp = 5.dp, trailing: (@Composable RowScope.() -> Unit)? = null,
    /** False where a row is not one of many to choose from, such as the queue. */
    choosable: Boolean = true,
    /** False inside something that is itself swiped sideways. */
    pulls: Boolean = choosable && trailing == null, onMenu: (() -> Unit)?, onClick: () -> Unit,
) {
    val c = Tide.colors
    val ui = LocalUi.current
    val choosing = choosable && ui.chosen != null
    val chosen = choosing && ui.chosen.orEmpty().any { it.videoId == track.videoId }
    Row(
        modifier.fillMaxWidth().pullToQueue(pulls && !choosing) { ui.addToQueue(listOf(track)) }.then(
            if (choosing) Modifier.background(if (chosen) c.accentInk.copy(alpha = .12f) else Color.Transparent).toggleable(chosen, role = Role.Checkbox) { ui.choose(track) }
            else Modifier.tap(onClick, onMenu, "Play"),
        ).semantics { if (active) stateDescription = if (playing) "Playing" else "Paused" }.heightIn(min = 64.dp).padding(start = side, end = if (onMenu != null || trailing != null) (side - 12.dp).coerceAtLeast(0.dp) else side),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (choosing) {
            Box(Modifier.width(if (number != null) 30.dp else 61.dp), Alignment.CenterStart) {
                Box(Modifier.size(26.dp).clip(CircleShape).then(if (chosen) Modifier.background(c.accent) else Modifier.border(2.dp, c.muted, CircleShape)), Alignment.Center) {
                    if (chosen) Icon(Icons.Check, null, Modifier.size(18.dp), c.onAccent)
                }
            }
        } else if (number != null) {
            Box(Modifier.width(30.dp), Alignment.CenterStart) { if (active) LevelBars(playing, 18.dp, c.accentInk) else Words("$number", Tide.type.time, color = c.muted) }
        } else {
            Box {
                TrackArt(track, 48.dp, corner = corner)
                if (active) Box(Modifier.size(48.dp).clip(RoundedCornerShape(corner)).background(Color.Black.copy(alpha = .55f)), Alignment.Center) { LevelBars(playing, 20.dp, Color.White) }
            }
            Spacer(Modifier.width(13.dp))
        }
        Column(Modifier.weight(1f).padding(vertical = 9.dp)) {
            val badges = track.explicit || downloaded
            Row(verticalAlignment = Alignment.CenterVertically) {
                Words(track.title, title, Modifier.weight(1f, fill = false), if (active) c.accentInk else c.text)
                if (detail.isEmpty() && badges) { Spacer(Modifier.width(8.dp)); Badges(track, downloaded) }
            }
            if (detail.isNotEmpty()) Row(Modifier.padding(top = 1.dp), verticalAlignment = Alignment.CenterVertically) {
                if (badges) { Badges(track, downloaded); Spacer(Modifier.width(6.dp)) }
                if (mark != null) { Words(mark, Tide.type.meta, color = c.accentInk); Words("  ·  ", Tide.type.meta, Modifier.clearAndSetSemantics { }, c.muted) }
                Words(detail, Tide.type.meta, color = c.muted)
            }
        }
        if (showTime && track.durationSeconds != null) Words(time(track.durationSeconds * 1000L), Tide.type.time, Modifier.padding(start = 10.dp), c.muted)
        if (choosing) Spacer(Modifier.width(12.dp)) else if (trailing != null) trailing() else if (onMenu != null) IconAction(Icons.More, "Options for ${track.title}", tint = c.muted, onClick = onMenu)
    }
}

@Composable
private fun Badges(track: Track, downloaded: Boolean) = Row(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalAlignment = Alignment.CenterVertically) {
    if (downloaded) Icon(Icons.Downloaded, "Downloaded", Modifier.size(14.dp), Tide.colors.accentInk)
    if (track.explicit) Explicit()
}

/** An album, playlist, artist or song as a row. */
@Composable
fun CardRow(card: Card, modifier: Modifier = Modifier, art: Dp = 52.dp, detail: String = card.subtitle, active: Boolean = false, playing: Boolean = false, onPull: (() -> Unit)? = null, onMenu: (() -> Unit)? = null, onClick: () -> Unit) {
    val side = LocalEdges.current.side
    Row(
        modifier.fillMaxWidth().pullToQueue(onPull != null) { onPull?.invoke() }.tap(onClick, onMenu, if (card.kind == CardKind.Song) "Play" else "Open").heightIn(min = art + 16.dp).padding(start = side, end = if (onMenu != null) side - 12.dp else side),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box {
            CardArt(card, art)
            if (active) Box(Modifier.size(art).clip(RoundedCornerShape(6.dp)).background(Color.Black.copy(alpha = .55f)), Alignment.Center) { LevelBars(playing, 20.dp, Color.White) }
        }
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f).padding(vertical = 8.dp)) {
            Words(card.title, Tide.type.row, color = if (active) Tide.colors.accentInk else Tide.colors.text)
            if (detail.isNotEmpty() || card.explicit) Row(Modifier.padding(top = 1.dp), verticalAlignment = Alignment.CenterVertically) {
                if (card.explicit) { Explicit(); Spacer(Modifier.width(6.dp)) }
                Words(detail, Tide.type.meta, color = Tide.colors.muted)
            }
        }
        if (onMenu != null) IconAction(Icons.More, "Options for ${card.title}", tint = Tide.colors.muted, onClick = onMenu)
    }
}

/** A cover with two lines under it, for shelves and grids. */
@Composable
fun CardTile(card: Card, side: Dp, modifier: Modifier = Modifier, onMenu: (() -> Unit)? = null, onClick: () -> Unit) {
    val artist = card.kind == CardKind.Artist
    Column(modifier.width(side).clip(RoundedCornerShape(12.dp)).tap(onClick, onMenu, if (card.kind == CardKind.Song) "Play" else "Open").padding(bottom = 6.dp), horizontalAlignment = if (artist) Alignment.CenterHorizontally else Alignment.Start) {
        CardArt(card, side, corner = 12.dp)
        Spacer(Modifier.height(9.dp))
        val centre = androidx.compose.ui.text.style.TextAlign.Center
        if (artist) {
            Words(card.title, Tide.type.strong, align = centre)
            if (card.subtitle.isNotEmpty()) Words(card.subtitle, Tide.type.meta, color = Tide.colors.muted, align = centre)
        } else {
            Words(card.title, Tide.type.strong, lines = 2)
            if (card.subtitle.isNotEmpty()) Words(card.subtitle, Tide.type.meta, Modifier.padding(top = 1.dp), Tide.colors.muted)
        }
    }
}
