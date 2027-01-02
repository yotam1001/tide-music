package tide.ui.player

import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.*
import androidx.compose.material3.LocalContentColor
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import tide.model.Track
import tide.ui.parts.*
import tide.ui.state.LyricDraft
import tide.ui.state.NowPlaying
import tide.ui.state.PlayerPanel
import tide.ui.state.Sheet
import tide.ui.state.SongOrigin
import tide.ui.theme.Icons
import tide.ui.theme.LocalPalette
import tide.ui.theme.Tide
import tide.ui.theme.lyricsPalette

/** A finger taking the lyrics page down: how far it moved, and how fast it let go. */
internal class Pull(val by: (Float) -> Unit, val end: (Float) -> Unit)

/** The words and almost nothing else, over the cover's colours as they drift with the music. */
@Composable
internal fun LyricsPage(track: Track, now: NowPlaying, pull: Pull, modifier: Modifier = Modifier) {
    val ui = LocalUi.current
    val art = rememberArtColor(track.artworkUrl)
    val palette = remember(art) { lyricsPalette(art) }
    val ground by animateColorAsState(palette.window, if (Tide.motion) tween(500) else snap())
    CompositionLocalProvider(LocalPalette provides palette, LocalContentColor provides palette.text) {
        Box(modifier.fillMaxSize().draggable(rememberDraggableState { pull.by(it) }, Orientation.Vertical, onDragStopped = { pull.end(it) })) { Drift(track.artworkUrl, now.playing && ui.playerOpen, ground)
        Column(Modifier.fillMaxSize().padding(screenInsets()), horizontalAlignment = Alignment.CenterHorizontally) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp).heightIn(min = 60.dp), verticalAlignment = Alignment.CenterVertically) {
                IconAction(Icons.Down, "Close the lyrics") { ui.panel = PlayerPanel.Art }
                TrackArt(track, 42.dp, Modifier.padding(start = 2.dp), corner = 8.dp)
                Column(Modifier.weight(1f).padding(start = 12.dp, end = 4.dp)) {
                    SongTitle(track.title, Tide.type.strong)
                    Words(track.artist, Tide.type.meta, color = palette.muted)
                }
                // Holding a line does the same, but nobody would guess that.
                if (ui.lyrics(track).value?.lyrics?.lines?.any { it.text.isNotBlank() } == true) IconAction(Icons.Share, "Share lyrics") { ui.lyricDraft = LyricDraft(track) }
                IconAction(Icons.More, "Options for ${track.title}") { ui.sheet = Sheet.Song(track, SongOrigin.Player) }
            }
            LyricsPanel(track, Modifier.weight(1f).widthIn(max = 640.dp), side = 24.dp, page = true, pull = pull)
            Column(Modifier.widthIn(max = 640.dp).padding(start = 24.dp, end = 24.dp, top = 4.dp, bottom = 14.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                WaveSeek()
                // In the same order in every language, as on the player.
                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                    Row(Modifier.padding(top = 6.dp), Arrangement.spacedBy(30.dp), Alignment.CenterVertically) {
                        IconAction(Icons.Previous, "Previous song", Modifier.size(60.dp), glyph = 32.dp) { ui.player.previous() }
                        PlayCircle(now.playing, side = 64.dp) { ui.player.togglePlay() }
                        IconAction(Icons.Next, "Next song", Modifier.size(60.dp), glyph = 32.dp) { ui.player.next() }
                    }
                }
            }
        } }
    }
}
