package tide.ui.parts

import androidx.compose.runtime.LaunchedEffect
import tide.data.MusicError
import kotlinx.coroutines.delay
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import tide.ui.state.Fix
import tide.ui.state.LibrarySection
import tide.ui.state.Tab
import tide.ui.state.problem
import tide.ui.theme.Icons
import tide.ui.theme.Tide

/** A quiet pulse shared by everything inside it. */
@Composable
fun Loading(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    val pulse: State<Float> = if (Tide.motion) rememberInfiniteTransition().animateFloat(1f, .5f, infiniteRepeatable(tween(850), RepeatMode.Reverse)) else remember { mutableFloatStateOf(.8f) }
    Column(modifier.clearAndSetSemantics { contentDescription = "Loading" }.graphicsLayer { alpha = pulse.value }, content = content)
}

@Composable
fun Bone(width: Dp, height: Dp, modifier: Modifier = Modifier, round: Boolean = false) =
    Box(modifier.size(width, height).clip(if (round) CircleShape else RoundedCornerShape(5.dp)).background(Tide.colors.text.copy(alpha = .085f)))

@Composable
fun RowBones(count: Int, art: Dp = 48.dp, round: Boolean = false) = Loading(Modifier.padding(horizontal = LocalEdges.current.side)) {
    repeat(count) { i ->
        Row(Modifier.height(art + 16.dp), verticalAlignment = Alignment.CenterVertically) {
            Bone(art, art, round = round)
            Spacer(Modifier.width(13.dp))
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) { Bone((150 + i * 37 % 80).dp, 13.dp); Bone((90 + i * 23 % 60).dp, 11.dp) }
        }
    }
}

@Composable
fun ShelfBones(count: Int, side: Dp) = Loading(Modifier.padding(start = LocalEdges.current.side)) {
    repeat(count) {
        Bone(150.dp, 20.dp, Modifier.padding(top = 26.dp, bottom = 14.dp))
        Row(Modifier.wrapContentWidth(Alignment.Start, unbounded = true), Arrangement.spacedBy(14.dp)) {
            repeat(4) { Column { Bone(side, side); Bone(side * .7f, 13.dp, Modifier.padding(top = 10.dp)); Bone(side * .45f, 11.dp, Modifier.padding(top = 7.dp)) } }
        }
    }
}

@Composable
fun Notice(icon: ImageVector, title: String, body: String, modifier: Modifier = Modifier, actions: @Composable ColumnScope.() -> Unit = {}) {
    val c = Tide.colors
    Column(modifier.fillMaxWidth().padding(horizontal = 32.dp, vertical = 36.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Box(Modifier.size(64.dp).clip(CircleShape).background(c.selected), Alignment.Center) { Icon(icon, null, Modifier.size(28.dp), c.selectedInk) }
        Words(title, Tide.type.section, Modifier.padding(top = 18.dp).semantics { heading() }, lines = 3, align = TextAlign.Center)
        Words(body, Tide.type.body, Modifier.padding(top = 6.dp).widthIn(max = 340.dp), c.muted, lines = 6, align = TextAlign.Center)
        Spacer(Modifier.height(20.dp))
        actions()
    }
}

/** Why a page is not there, and the one thing that fixes it. */
@Composable
fun Failed(error: Throwable, modifier: Modifier = Modifier, onRetry: () -> Unit) {
    val ui = LocalUi.current
    ComesBack(error, onRetry)
    val what = problem(error)
    Notice(when (what.fix) { Fix.Downloads -> Icons.Offline; Fix.SignIn -> Icons.Lock; Fix.Retry -> Icons.Refresh }, what.title, what.body, modifier) {
        if (what.fix == Fix.SignIn) MainButton("Sign in") { ui.signIn() } else MainButton("Try again") { ui.quietRetries = 0; onRetry() }
        if (what.fix == Fix.Downloads) TextAction("Open downloads", Modifier.padding(top = 4.dp)) { ui.library.section = LibrarySection.Downloads; if (ui.tab != Tab.Library) ui.select(Tab.Library) }
    }
}

/** A page that failed for want of a connection tries again by itself, less and less often. */
@Composable
internal fun ComesBack(error: Throwable, onRetry: () -> Unit) {
    val ui = LocalUi.current
    if (error is MusicError.Offline) LaunchedEffect(error) {
        delay((4_000L shl ui.quietRetries.coerceAtMost(3)))
        ui.quietRetries++
        onRetry()
    }
}

/** A failed page inside a list that already has content. [itself] is false where the page around it sees to trying again. */
@Composable
fun FailedRow(error: Throwable, itself: Boolean = true, onRetry: () -> Unit) {
    if (itself) ComesBack(error, onRetry)
    Row(Modifier.fillMaxWidth().padding(horizontal = LocalEdges.current.side, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Words(problem(error).title, Tide.type.meta, Modifier.weight(1f), Tide.colors.muted, lines = 2)
        TextAction("Try again", onClick = onRetry)
    }
}

@Composable
fun SignInNotice(title: String, body: String, modifier: Modifier = Modifier) {
    val ui = LocalUi.current
    Notice(Icons.Person, title, body, modifier) { MainButton(if (ui.signingIn) "Signing in" else "Sign in", enabled = !ui.signingIn) { ui.signIn() } }
}
