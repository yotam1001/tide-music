package tide.ui.player

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import tide.model.Track
import tide.ui.parts.LocalUi
import tide.ui.parts.Words
import tide.ui.state.LyricDraft
import tide.ui.state.PlayerPanel
import tide.ui.state.placeOf
import tide.ui.theme.Icons
import tide.ui.theme.Tide

/**
 * The line being sung, large and lit word by word, on the player itself. It is also the way to the lyrics, so words that
 * aren't timed get a button in its place; a song without any gets nothing.
 */
@Composable
internal fun Stage(track: Track, modifier: Modifier = Modifier) {
    val ui = LocalUi.current
    val loader = remember(track.videoId) { ui.lyrics(track) }
    // Skipping through songs should not ask for the words of each.
    LaunchedEffect(loader, ui.playerOpen) { if (ui.playerOpen) { delay(700); loader.ensure() } }
    val lyrics = loader.value?.lyrics ?: return
    val open = { ui.panel = PlayerPanel.Lyrics }
    if (!lyrics.synced) {
        if (lyrics.lines.any { it.text.isNotBlank() }) Row(
            modifier.fillMaxWidth().padding(horizontal = 12.dp).wrapContentWidth(Alignment.Start).clip(RoundedCornerShape(14.dp)).clickable(role = Role.Button, onClick = open).semantics { contentDescription = "Lyrics" }.padding(horizontal = 12.dp, vertical = 12.dp),
            Arrangement.spacedBy(10.dp), Alignment.CenterVertically,
        ) { Icon(Icons.Lyrics, null, Modifier.size(20.dp), Tide.colors.text); Words("Show lyrics", Tide.type.card, Modifier.clearAndSetSemantics { }) }
        return
    }
    val lines = remember(lyrics) { lyrics.lines.inParts { it.length <= 42 }.withPauses() }
    val rests = remember(lines) { Rests(lines) }
    val settings by ui.graph.settings.settings.collectAsState()
    // Every second frame: here the words are a glance and not the page, and drawing each frame for them took two thirds of the player's power.
    val position = rememberPosition(if (Tide.motion) 25 else 100, settings.lyricsShiftMs.toLong()) { rests.at(it) }
    val at by remember(lines) { derivedStateOf { lines.indexOfLast { (it.startMs ?: Long.MAX_VALUE) <= position.longValue + 60 } } }
    val motion = Tide.motion
    // At the edge where the song's name stands under it, whatever the language.
    val style = Tide.type.lyric.copy(fontSize = 27.sp, lineHeight = 33.sp, textAlign = if (LocalLayoutDirection.current == LayoutDirection.Ltr) TextAlign.Left else TextAlign.Right)
    // The Lyrics page reads the words out; here they would interrupt at every line, and it is one button.
    Box(modifier.fillMaxWidth().clearAndSetSemantics { contentDescription = "Lyrics"; role = Role.Button; onClick { open(); true } }, Alignment.BottomStart) {
        AnimatedContent(at, contentAlignment = Alignment.BottomStart, transitionSpec = {
            if (motion) (fadeIn(tween(260, 60)) + slideInVertically(tween(340)) { it / 2 }) togetherWith (fadeOut(tween(200)) + slideOutVertically(tween(300)) { -it / 2 })
            else EnterTransition.None togetherWith ExitTransition.None
        }) { i ->
            val line = lines.getOrNull(i) ?: return@AnimatedContent
            Line(line, lines.getOrNull(i + 1)?.startMs, true, 0, true, false, style, position, 24.dp, { 0f }, { 1f }, { ui.lyricDraft = LyricDraft(track, lyrics.placeOf(line, i)) }) { open() }
        }
    }
}
