package tide.ui.player

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.layout.*
import androidx.compose.material3.LocalContentColor
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import tide.model.Track
import tide.ui.parts.*
import tide.ui.state.NowPlaying
import tide.ui.state.PlayerPanel
import tide.ui.state.Sheet
import tide.ui.state.SongOrigin
import tide.ui.theme.Icons
import tide.ui.theme.LocalPalette
import tide.ui.theme.Tide
import tide.ui.theme.lyricsPalette

/** The words and almost nothing else: one flat colour from the cover, sung lines in white and the rest in the dark. */
@Composable
internal fun LyricsPage(track: Track, now: NowPlaying, modifier: Modifier = Modifier) {
    val ui = LocalUi.current
    val art = rememberArtColor(track.artworkUrl)
    val palette = remember(art) { lyricsPalette(art) }
    val ground by animateColorAsState(palette.window, if (Tide.motion) tween(500) else snap())
    CompositionLocalProvider(LocalPalette provides palette, LocalContentColor provides palette.text) {
        Column(modifier.fillMaxSize().background(ground).padding(screenInsets()), horizontalAlignment = Alignment.CenterHorizontally) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp).heightIn(min = 60.dp), verticalAlignment = Alignment.CenterVertically) {
                IconAction(Icons.Down, "Close the lyrics") { ui.panel = PlayerPanel.Art }
                Column(Modifier.weight(1f).padding(horizontal = 4.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Words(track.title, Tide.type.strong, if (Tide.motion) Modifier.basicMarquee(iterations = 1, initialDelayMillis = 2500) else Modifier, align = TextAlign.Center)
                    Words(track.artist, Tide.type.meta, color = palette.muted, align = TextAlign.Center)
                }
                IconAction(Icons.More, "Options for ${track.title}") { ui.sheet = Sheet.Song(track, SongOrigin.Player) }
            }
            LyricsPanel(track, Modifier.weight(1f).widthIn(max = 640.dp), side = 24.dp, inks = LyricInks(sung = Color.White.copy(alpha = .74f), now = Color.White, ahead = Color.Black.copy(alpha = .58f)))
            Column(Modifier.widthIn(max = 640.dp).padding(start = 24.dp, end = 24.dp, top = 4.dp, bottom = 14.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                WaveSeek()
                PlayCircle(now.playing, Modifier.padding(top = 6.dp), side = 64.dp) { ui.player.togglePlay() }
            }
        }
    }
}
