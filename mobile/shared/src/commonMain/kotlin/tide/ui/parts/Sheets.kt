package tide.ui.parts

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.max
import kotlinx.coroutines.launch
import tide.ui.theme.Tide

/**
 * Shows [current] over the page from the bottom edge: a floating panel, closed by a tap outside,
 * a downward drag or back. It remembers the last one while it slides away.
 */
@Composable
fun <T : Any> SheetHost(current: T?, title: (T) -> String, onClose: () -> Unit, content: @Composable ColumnScope.(T) -> Unit) {
    var last by remember { mutableStateOf<T?>(null) }
    if (current != null) last = current
    val shown = last ?: return
    val open = remember { Slid(0f) }
    var height by remember { mutableFloatStateOf(1f) }
    val motion = Tide.motion
    val scope = rememberCoroutineScope()
    val close by rememberUpdatedState(onClose)
    LaunchedEffect(current != null, motion) {
        val target = if (current != null) 1f else 0f
        if (motion) open.to(target, tween(if (current != null) 240 else 180, easing = FastOutSlowInEasing)) else open.put(target)
        if (current == null) last = null
    }
    val here by rememberUpdatedState(current != null)
    fun settle(velocity: Float) { if (!here) return; if (open.value < .72f || velocity > 1100) close() else scope.launch { open.to(1f, tween(140)) } }
    // One that is already going away can't be held back.
    fun pull(by: Float) { if (here) open.put((open.value - by / height).coerceIn(0f, 1f)) }
    val scroll = remember {
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                if (available.y < 0 && open.value < 1f && source == NestedScrollSource.UserInput) { pull(available.y); return Offset(0f, available.y) }
                return Offset.Zero
            }
            override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
                if (available.y > 0 && source == NestedScrollSource.UserInput) { pull(available.y); return Offset(0f, available.y) }
                return Offset.Zero
            }
            override suspend fun onPreFling(available: Velocity): Velocity { if (open.value < 1f) { settle(available.y); return available }; return Velocity.Zero }
        }
    }
    val c = Tide.colors
    val shape = RoundedCornerShape(22.dp)
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val limit = maxHeight * .86f
        Box(
            Modifier.fillMaxSize().drawBehind { drawRect(c.scrim, alpha = open.value) }
                .clickable(remember { MutableInteractionSource() }, null, onClickLabel = "Close") { close() },
        )
        val bars = screenInsets()
        val keyboard = WindowInsets.ime.asPaddingValues()
        Column(
            Modifier.align(Alignment.BottomCenter).padding(start = 8.dp, end = 8.dp, bottom = max(max(bars.calculateBottomPadding(), keyboard.calculateBottomPadding()), 8.dp))
                .widthIn(max = 480.dp).fillMaxWidth().heightIn(max = limit)
                .onSizeChanged { height = it.height.coerceAtLeast(1).toFloat() }
                .graphicsLayer { translationY = (1f - open.value) * (size.height + 48.dp.toPx()) }
                .clip(shape).background(if (c.light) c.surface else c.raised).border(1.dp, c.outline, shape)
                .clickable(remember { MutableInteractionSource() }, null) {}
                .semantics { paneTitle = title(shown) }
                .draggable(rememberDraggableState { pull(it) }, Orientation.Vertical, onDragStopped = { settle(it) })
                .nestedScroll(scroll).verticalScroll(rememberScrollState()).padding(vertical = 10.dp),
        ) { content(shown) }
    }
}

@Composable
fun SheetTitle(text: String, detail: String? = null) = Column(Modifier.padding(start = 20.dp, end = 20.dp, top = 12.dp, bottom = 10.dp)) {
    Words(text, Tide.type.section, lines = 2)
    if (detail != null) Words(detail, Tide.type.meta, Modifier.padding(top = 3.dp), Tide.colors.muted, lines = 5)
}
