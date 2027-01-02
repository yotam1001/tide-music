package tide.ui.moments

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import tide.model.Track
import tide.ui.parts.IconAction
import tide.ui.parts.LocalUi
import tide.ui.parts.Words
import tide.ui.theme.Icons
import tide.ui.theme.Tide
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/** Two taps on the cover keep the part that is playing. A drop falls where the finger was, and its rings run out over the picture. */
@Composable
internal fun Modifier.keepsMoments(here: Boolean): Modifier {
    val ui = LocalUi.current
    val model = ui.moments
    if (!model.on || !here) return this
    val haptics = LocalHapticFeedback.current
    val motion = Tide.motion
    var at by remember { mutableStateOf<Offset?>(null) }
    val run = remember { Animatable(1f) }
    val first = remember { model.marked }
    LaunchedEffect(model.marked) { if (model.marked != first && motion) { run.snapTo(0f); run.animateTo(1f, tween(1500, easing = LinearOutSlowInEasing)) } }
    val ring = remember { Path() }
    return pointerInput(model) { detectTapGestures(onDoubleTap = { at = it; haptics.performHapticFeedback(HapticFeedbackType.LongPress); model.mark() }) }
        .semantics { customActions = listOf(CustomAccessibilityAction("Keep this part") { model.mark(); true }) }
        .drawWithContent {
            drawContent()
            val part = run.value
            if (part >= 1f) return@drawWithContent
            val centre = at ?: Offset(size.width / 2, size.height * .42f)
            val far = hypot(size.width, size.height) * .8f
            drawRect(Color.Black, alpha = .26f * (1f - part))
            for (i in 0..5) {
                val out = (part - i * .075f) / (1f - i * .075f)
                if (out <= 0f) continue
                // Rings on water are never quite round.
                ring.rewind()
                for (step in 0..60) {
                    val turn = step / 60f * 2 * PI.toFloat()
                    val r = far * out * (1f + .011f * sin(turn * 5 + i) + .010f * sin(turn * 3 - part * 6))
                    val x = centre.x + cos(turn) * r; val y = centre.y + sin(turn) * r
                    if (step == 0) ring.moveTo(x, y) else ring.lineTo(x, y)
                }
                drawPath(ring, Color.White.copy(alpha = (.95f - i * .13f) * (1f - out)), style = Stroke((if (i == 0) 4f else 2f).dp.toPx()))
            }
        }
}

/** The song's name, or for a few seconds what was just kept of it. */
@Composable
internal fun KeptOr(track: Track, modifier: Modifier, title: @Composable () -> Unit) {
    val ui = LocalUi.current
    val model = ui.moments
    val moment = model.editing?.takeIf { it.track.videoId == track.videoId }
    val motion = Tide.motion
    AnimatedContent(moment != null, transitionSpec = { (if (motion) fadeIn(tween(220, 60)) togetherWith fadeOut(tween(120)) else EnterTransition.None togetherWith ExitTransition.None) using null }, contentAlignment = Alignment.BottomStart) { kept ->
        if (!kept) title() else {
            var last by remember { mutableStateOf(moment) }
            if (moment != null) last = moment
            val one = last ?: return@AnimatedContent
            val c = Tide.colors
            Row(modifier.fillMaxWidth().heightIn(min = 60.dp).semantics { liveRegion = LiveRegionMode.Polite }, verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f).padding(end = 8.dp)) {
                    Words(if (model.old) "One of your moments" else "Kept in Moments", Tide.type.label, color = c.accentInk)
                    Words(one.line.ifEmpty { "${(one.lengthMs + 500) / 1000} seconds of ${track.title}" }, if (one.line.length > 34) Tide.type.section else Tide.type.page, Modifier.padding(top = 2.dp), lines = 3)
                }
                IconAction(Icons.Trash, if (model.old) "Remove it" else "Don't keep it", tint = c.muted) { model.remove(one) }
                Box(Modifier.size(48.dp).clip(CircleShape).background(c.accent), Alignment.Center) { IconAction(Icons.Check, "Done", tint = c.onAccent) { model.done() } }
            }
        }
    }
}

/** The seek line, or the same line drawn closer with the part's two ends on it. */
@Composable
internal fun TrimOr(track: Track, modifier: Modifier, seek: @Composable () -> Unit) {
    val ui = LocalUi.current
    val model = ui.moments
    val now by ui.now.collectAsState()
    val moment = model.editing?.takeIf { it.track.videoId == track.videoId }
    if (moment == null) {
        Box { seek(); KeptMarks(track, modifier.matchParentSize()) }
        return
    }
    val lyrics = remember(track.videoId) { ui.lyrics(track) }.value?.lyrics
    var touches by remember(moment.id) { mutableStateOf(0) }
    val patience = LocalAccessibilityManager.current
    // Left alone it goes away: the two taps were enough.
    LaunchedEffect(moment.id, touches) { delay(patience?.calculateRecommendedTimeoutMillis(8_000, true, true, true) ?: 8_000); if (model.editing?.id == moment.id) model.done() }
    DisposableEffect(track.videoId) { onDispose { if (model.editing?.track?.videoId == track.videoId && ui.currentId.value != track.videoId) model.done() } }
    TrimLine(moment, lyrics, now.durationMs, modifier, onTouch = { touches++ }) { touches++; model.trim(model.editing ?: moment, it.first, it.last, lyrics) }
}

/** What is kept of this song already, as light on its seek line. */
@Composable
private fun KeptMarks(track: Track, modifier: Modifier) {
    val ui = LocalUi.current
    val kept = ui.moments.of(track)
    if (kept.isEmpty()) return
    val now by ui.now.collectAsState()
    val c = Tide.colors
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
        Spacer(modifier.clearAndSetSemantics { }.drawBehind {
            if (now.durationMs > 0) kept.forEach {
                val from = size.width * (it.fromMs / now.durationMs.toFloat()).coerceIn(0f, 1f); val to = size.width * (it.toMs / now.durationMs.toFloat()).coerceIn(0f, 1f)
                drawRoundRect(c.accent, Offset(from, 7.dp.toPx()), Size((to - from).coerceAtLeast(5.dp.toPx()), 3.5.dp.toPx()), CornerRadius(2.dp.toPx()))
            }
        })
    }
}

/** Says once in a while how it is done, until it has been done. */
@Composable
internal fun MomentHint(track: Track, modifier: Modifier = Modifier) {
    val ui = LocalUi.current
    val now by ui.now.collectAsState()
    var shown by remember { mutableStateOf(false) }
    var said by remember { mutableStateOf(false) }
    LaunchedEffect(track.videoId, now.playing, ui.playerOpen) {
        if (!ui.moments.on || said || !ui.playerOpen || !now.playing || ui.graph.settings.settings.value.momentHints <= 0) return@LaunchedEffect
        // Not on arrival: someone who stays with a song is who it is for.
        while (ui.position() < 30_000) delay(1_000)
        delay(1_200)
        ui.graph.settings.update { it.copy(momentHints = it.momentHints - 1) }
        said = true; shown = true
        delay(9_000); shown = false
    }
    val motion = Tide.motion
    AnimatedVisibility(shown && ui.moments.marked == 0, modifier, if (motion) fadeIn(tween(400)) else EnterTransition.None, if (motion) fadeOut(tween(300)) else ExitTransition.None) {
        Row(Modifier.clip(CircleShape).background(Color.Black.copy(alpha = .62f)).padding(start = 14.dp, end = 18.dp, top = 10.dp, bottom = 10.dp), Arrangement.spacedBy(9.dp), Alignment.CenterVertically) {
            Icon(Icons.Drop, null, Modifier.size(19.dp), Color.White)
            Words("Tap the cover twice to keep this part", Tide.type.label, color = Color.White, lines = 2, align = TextAlign.Center)
        }
    }
}
