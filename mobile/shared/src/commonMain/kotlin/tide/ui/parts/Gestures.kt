package tide.ui.parts

import androidx.compose.animation.core.spring
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.progressSemantics
import androidx.compose.material3.Icon
import androidx.compose.runtime.*
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import tide.ui.theme.Icons
import tide.ui.theme.Tide
import kotlin.math.abs

/**
 * A rail with a berry fill. [value] is read while drawing, so a moving song repaints this line and nothing else.
 * [onChange] follows the finger; [onDone] is where it was let go.
 */
@Composable
fun Rail(
    value: () -> Float, label: String, spoken: (Float) -> String, modifier: Modifier = Modifier, steps: Int = 0, thumb: Dp = 13.dp,
    paint: (DrawScope.(at: Float, held: Boolean) -> Unit)? = null, onChange: (Float) -> Unit = {}, onDone: (Float) -> Unit,
) {
    val c = Tide.colors
    var held by remember { mutableStateOf<Float?>(null) }
    val change by rememberUpdatedState(onChange)
    val done by rememberUpdatedState(onDone)
    fun snap(v: Float): Float = v.coerceIn(0f, 1f).let { if (steps > 0) kotlin.math.round(it * steps) / steps else it }
    val coarse by remember { derivedStateOf { (((held ?: value()).takeIf { !it.isNaN() } ?: 0f) * 100).toInt() / 100f } }
    Box(
        modifier.fillMaxWidth().height(48.dp)
            .semantics {
                contentDescription = label; stateDescription = spoken(coarse)
                setProgress { done(snap(it)); true }
            }
            .progressSemantics(coarse)
            .pointerInput(steps) {
                detectTapGestures { val v = snap(it.x / size.width); change(v); done(v) }
            }
            .pointerInput(steps) {
                detectHorizontalDragGestures(
                    onDragStart = { held = snap(it.x / size.width); change(held!!) },
                    onDragEnd = { held?.let(done); held = null },
                    onDragCancel = { held = null },
                ) { event, _ -> event.consume(); held = snap(event.position.x / size.width); change(held!!) }
            }
            .drawBehind {
                val v = (held ?: value()).let { if (it.isNaN()) 0f else it.coerceIn(0f, 1f) }
                if (paint != null) { paint(v, held != null); return@drawBehind }
                val h = 4.dp.toPx(); val y = (size.height - h) / 2; val r = CornerRadius(h / 2)
                drawRoundRect(c.rail, Offset(0f, y), Size(size.width, h), r)
                drawRoundRect(c.accent, Offset(0f, y), Size(size.width * v, h), r)
                val radius = thumb.toPx() / 2 * if (held != null) 1.35f else 1f
                drawCircle(c.accent, radius, Offset((size.width * v).coerceIn(radius, size.width - radius), size.height / 2))
            },
    )
}

/** Drag a handle to put a row somewhere else. Rows move as the finger passes them; [onMove] runs once, on release. */
@Stable
class Reorder(private val list: LazyListState, private val scope: CoroutineScope) {
    /** The order on screen while a row is held, as positions in the original list. */
    var order by mutableStateOf<List<Int>?>(null); private set
    var heldKey by mutableStateOf<Any?>(null); private set
    private var held = 0
    private var startTop = 0f
    private var dragged by mutableFloatStateOf(0f)
    private var edge: Job? = null
    internal var keys: List<Any> = emptyList()
    internal var onMove: (Int, Int) -> Unit = { _, _ -> }

    fun start(key: Any) {
        val row = list.layoutInfo.visibleItemsInfo.firstOrNull { it.key == key } ?: return
        held = keys.indexOf(key); if (held < 0) return
        heldKey = key; startTop = row.offset.toFloat(); dragged = 0f; order = keys.indices.toList()
        edge = scope.launch {
            while (isActive) {
                withFrameNanos { }
                val me = list.layoutInfo.visibleItemsInfo.firstOrNull { it.key == heldKey } ?: continue
                val top = startTop + dragged
                val info = list.layoutInfo
                val over = when {
                    top < info.viewportStartOffset + me.size * .6f -> top - (info.viewportStartOffset + me.size * .6f)
                    top + me.size > info.viewportEndOffset - info.afterContentPadding - me.size * .4f -> top + me.size - (info.viewportEndOffset - info.afterContentPadding - me.size * .4f)
                    else -> 0f
                }
                if (over != 0f && list.scrollBy((over / 6).coerceIn(-22f, 22f)) != 0f) settle()
            }
        }
    }

    fun drag(by: Float) { dragged += by; settle() }

    private fun settle() {
        val order = order ?: return
        val visible = list.layoutInfo.visibleItemsInfo
        val me = visible.firstOrNull { it.key == heldKey } ?: return
        val middle = startTop + dragged + me.size / 2f
        val over = visible.firstOrNull { it.key != heldKey && middle >= it.offset && middle < it.offset + it.size } ?: return
        val to = order.indexOfFirst { keys[it] == over.key }
        val from = order.indexOf(held)
        if (to < 0 || to == from) return
        // Passing the first row on screen must not drag the list along with it.
        if (me.index == list.firstVisibleItemIndex || over.index == list.firstVisibleItemIndex) list.requestScrollToItem(list.firstVisibleItemIndex, list.firstVisibleItemScrollOffset)
        this.order = order.toMutableList().apply { removeAt(from); add(to, held) }
    }

    fun end() {
        edge?.cancel(); edge = null
        val to = order?.indexOf(held) ?: -1
        val from = held
        heldKey = null; order = null
        if (to >= 0 && to != from) onMove(from, to)
    }

    fun shift(key: Any): Float {
        if (key != heldKey) return 0f
        val me = list.layoutInfo.visibleItemsInfo.firstOrNull { it.key == key } ?: return 0f
        return startTop + dragged - me.offset
    }
}

@Composable
fun rememberReorder(list: LazyListState, keys: List<Any>, onMove: (Int, Int) -> Unit): Reorder {
    val scope = rememberCoroutineScope()
    val state = remember(list) { Reorder(list, scope) }
    state.keys = keys
    state.onMove = onMove
    return state
}

fun Modifier.lifted(reorder: Reorder, key: Any): Modifier =
    if (reorder.heldKey == key) zIndex(2f).graphicsLayer { translationY = reorder.shift(key); shadowElevation = 12.dp.toPx() } else this

/** For the finger only: rows offer the same moves as accessibility actions. */
@Composable
fun DragHandle(reorder: Reorder, key: Any, title: String) {
    val haptics = LocalHapticFeedback.current
    Box(
        Modifier.size(44.dp, 48.dp).pointerInput(key) {
            detectVerticalDragGestures(
                onDragStart = { haptics.performHapticFeedback(HapticFeedbackType.LongPress); reorder.start(key) },
                onDragEnd = { reorder.end() }, onDragCancel = { reorder.end() },
            ) { change, by -> change.consume(); reorder.drag(by) }
        }.testTag("Move $title"),
        Alignment.Center,
    ) { Icon(Icons.Handle, null, Modifier.size(20.dp), Tide.colors.muted) }
}

/** Swipe a row away in either direction. */
@Composable
fun SwipeAway(onGone: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true, content: @Composable () -> Unit) {
    val scope = rememberCoroutineScope()
    val x = remember { Animatable(0f) }
    var width by remember { mutableIntStateOf(1) }
    val c = Tide.colors
    val gone by rememberUpdatedState(onGone)
    Box(
        modifier.onSizeChanged { width = it.width.coerceAtLeast(1) }.draggable(
            rememberDraggableState { scope.launch { x.snapTo(x.value + it) } }, Orientation.Horizontal, enabled,
            onDragStopped = { velocity ->
                if (abs(x.value) > width * .36f || (abs(velocity) > 1600 && velocity * x.value > 0)) {
                    x.animateTo(if (x.value > 0) width.toFloat() else -width.toFloat(), tween(140)); gone()
                } else x.animateTo(0f, tween(160))
            },
        ),
    ) {
        if (x.value != 0f) Row(Modifier.matchParentSize().background(c.selected).padding(horizontal = 24.dp), if (x.value > 0) Arrangement.Start else Arrangement.End, Alignment.CenterVertically) {
            Icon(Icons.Trash, null, Modifier.size(22.dp), c.selectedInk)
        }
        Box(Modifier.graphicsLayer { translationX = x.value }) { content() }
    }
}

/**
 * Pulling a song aside, from the start of the row, adds it to the queue. It gives a tick where letting go will count,
 * and hardly moves beyond that.
 */
@Composable
internal fun Modifier.pullToQueue(enabled: Boolean, onQueue: () -> Unit): Modifier {
    if (!enabled) return this
    val scope = rememberCoroutineScope()
    val x = remember { Animatable(0f) }
    // Where the finger is. [x] follows a moment later, and several moves can come at once.
    var at by remember { mutableFloatStateOf(0f) }
    val haptics = LocalHapticFeedback.current
    val way = if (LocalLayoutDirection.current == LayoutDirection.Ltr) 1f else -1f
    val far = with(LocalDensity.current) { 76.dp.toPx() }
    val queue by rememberUpdatedState(onQueue)
    val ink = Tide.colors.accentInk
    val motion = Tide.motion
    val pull = rememberDraggableState { moved ->
        val before = at
        val by = moved * way
        val to = (before + if (before >= far && by > 0) by * .2f else by).coerceAtLeast(0f)
        if (before < far && to >= far) haptics.performHapticFeedback(HapticFeedbackType.GestureThresholdActivate)
        at = to
        scope.launch { x.snapTo(at) }
    }
    return draggable(pull, Orientation.Horizontal, onDragStarted = { at = x.value }, onDragStopped = {
        if (at >= far) queue()
        at = 0f
        if (motion) x.animateTo(0f, spring(.8f, 500f)) else x.snapTo(0f)
    }).drawBehind {
        if (x.value <= 0f) return@drawBehind
        val near = (x.value / far).coerceAtMost(1f)
        val left = if (way > 0) 0f else size.width - x.value
        drawRect(ink.copy(alpha = if (near < 1f) .10f else .20f), Offset(left, 0f), Size(x.value, size.height))
        // A plus, drawn by hand: a painter for every row of a long list would cost more than the gesture is worth.
        val middle = Offset(left + x.value / 2, size.height / 2)
        val arm = 9.dp.toPx() * near
        for (end in listOf(Offset(arm, 0f), Offset(0f, arm))) drawLine(ink.copy(alpha = near), middle - end, middle + end, 2.4.dp.toPx(), StrokeCap.Round)
    }.graphicsLayer { translationX = x.value * way }
}

/** Whether the finger on the screen came down in a text field. There is one finger that counts, and one thread. */
private var inField = false

/** Goes on every text field, for [foldsKeyboard]. */
internal fun Modifier.holdsCursor() = pointerInput(Unit) { awaitEachGesture { awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial); inField = true } }

/** Puts the keyboard away when the page is swiped up or down, or tapped where nothing else answers. */
@Composable
internal fun Modifier.foldsKeyboard(): Modifier {
    val focus = LocalFocusManager.current
    return pointerInput(focus) {
        awaitEachGesture {
            // Only watches, so the swipe still scrolls what it is on.
            inField = false
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            while (true) {
                val finger = awaitPointerEvent(PointerEventPass.Initial).changes.firstOrNull { it.id == down.id } ?: break
                // A finger that rests in the text first is moving the cursor.
                if (inField && finger.uptimeMillis - down.uptimeMillis > 300) break
                val moved = finger.position - down.position
                if (abs(moved.y) > 24.dp.toPx() && abs(moved.y) > abs(moved.x)) { focus.clearFocus(); break }
                if (!finger.pressed) break
            }
        }
    }.pointerInput(focus) { detectTapGestures { focus.clearFocus() } }
}
