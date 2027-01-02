package tide.ui.player

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.changedToUp
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import tide.model.Track
import tide.player.NewSongs
import tide.player.PlayerState
import tide.ui.parts.*
import tide.ui.path.dimFor
import tide.ui.state.TideUi
import tide.ui.theme.Icons
import tide.ui.theme.Tide
import tide.ui.theme.mix
import tide.ui.theme.playerPalette
import kotlin.math.abs
import kotlin.math.roundToInt

/** Ink on the white things that lie over a cover's colours. */
private val OnWhite = Color(0xFF151214)

/** How the coming songs are ordered. */
internal enum class Order(val label: String, val icon: ImageVector, val does: String) {
    Own("In order", Icons.InOrder, "The order you chose."),
    Shuffled("Shuffle", Icons.Shuffle, "Your songs, well mixed. What you just heard comes later."),
    Smart("Smart", Icons.Waves, "Your songs, and a new one now and then."),
}

internal val PlayerState.order get() = if (smart) Order.Smart else if (shuffle) Order.Shuffled else Order.Own

internal fun TideUi.choose(order: Order) = when (order) {
    Order.Own -> player.setShuffle(false)
    Order.Shuffled -> player.setSmartShuffle(false)
    Order.Smart -> player.setSmartShuffle(true)
}

/** A song that Smart shuffle brought, also after it was kept, for as long as that shuffle lasts. */
internal fun TideUi.isNew(track: Track, queue: PlayerState) = track.suggested || queue.smart && track.videoId in kept

/** The three orders side by side, with a white pill on the one that is on, and a line that says what it does. */
@Composable
internal fun OrderChoice(state: PlayerState, modifier: Modifier = Modifier) {
    val ui = LocalUi.current
    val c = Tide.colors
    val motion = Tide.motion
    val haptics = LocalHapticFeedback.current
    val chosen = state.order
    val looking = state.newSongs == NewSongs.Looking
    Column(modifier) {
        BoxWithConstraints(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(c.text.copy(alpha = if (c.light) .08f else .12f)).padding(4.dp)) {
            val each = maxWidth / Order.entries.size
            val at by animateFloatAsState(chosen.ordinal.toFloat(), if (motion) spring(.82f, 520f) else snap())
            val measure = rememberTextMeasurer()
            val density = LocalDensity.current
            // Very large letters take the glyphs' place first, and give way themselves only where a name would be cut.
            val (style, glyphs) = with(density) {
                val full = Tide.type.strong
                val widest = remember(full, this) { Order.entries.maxOf { measure.measure(it.label, full, maxLines = 1, softWrap = false).size.width }.toDp() }
                val room = each - 12.dp
                if (widest + 26.dp <= room) full to true else full.copy(fontSize = full.fontSize * (room / widest).coerceAtMost(1f)) to false
            }
            Box(Modifier.matchParentSize()) {
                Box(Modifier.offset { IntOffset((each.toPx() * at).roundToInt(), 0) }.width(each).fillMaxHeight().clip(RoundedCornerShape(12.dp)).background(Color.White))
            }
            Row(Modifier.fillMaxWidth().selectableGroup()) {
                Order.entries.forEach { order ->
                    val on = order == chosen
                    val ink by animateColorAsState(if (on) OnWhite else c.text.copy(alpha = .92f), if (motion) tween(180) else snap())
                    Row(
                        Modifier.width(each).heightIn(min = 44.dp).selectable(on, remember { MutableInteractionSource() }, null, role = Role.RadioButton) {
                            if (!on) { haptics.performHapticFeedback(HapticFeedbackType.SegmentTick); ui.choose(order) }
                        }.padding(vertical = 8.dp),
                        Arrangement.Center, Alignment.CenterVertically,
                    ) {
                        if (glyphs) { if (order == Order.Smart) MovingWaves(looking, ink, 18.dp) else Icon(order.icon, null, Modifier.size(18.dp), ink); Spacer(Modifier.width(8.dp)) }
                        Words(order.label, style, color = ink)
                    }
                }
            }
        }
        val line = when (state.newSongs) {
            NewSongs.Looking -> "Looking for songs that fit…"
            NewSongs.Offline -> "No connection, so only your own songs for now."
            NewSongs.Ready -> chosen.does
        }
        AnimatedContent(line, Modifier.padding(start = 2.dp, top = 10.dp).semantics { liveRegion = LiveRegionMode.Polite }, transitionSpec = {
            if (motion) fadeIn(tween(200, 60)) togetherWith fadeOut(tween(120)) else EnterTransition.None togetherWith ExitTransition.None
        }) { Words(it, Tide.type.meta, color = c.text.copy(alpha = .74f), lines = 3) }
    }
}

/** The sign of Smart shuffle. It sways while new songs are being looked for. */
@Composable
internal fun MovingWaves(moving: Boolean, ink: Color, side: Dp, modifier: Modifier = Modifier) {
    val sway = if (moving && Tide.motion) rememberInfiniteTransition().animateFloat(-1f, 1f, infiniteRepeatable(tween(900, easing = FastOutSlowInEasing), RepeatMode.Reverse)) else null
    Icon(Icons.Waves, null, modifier.size(side).graphicsLayer { val now = sway?.value ?: 0f; translationX = now * 2.dp.toPx(); translationY = -abs(now) * 1.dp.toPx() }, ink)
}

/** One swell, small enough to stand under a glyph. */
@Composable
internal fun SmallWave(modifier: Modifier = Modifier, ink: Color = Tide.colors.accentInk) = Spacer(modifier.size(16.dp, 5.dp).drawWithCache {
    val w = size.width; val middle = size.height / 2; val high = size.height * .8f
    val line = Path().apply { moveTo(0f, middle); for (i in 0..3) quadraticTo(w * (.125f + i * .25f), middle + if (i % 2 == 1) high else -high, w * (i + 1) / 4, middle) }
    onDrawBehind { drawPath(line, ink, style = Stroke(1.8.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)) }
})

/** Puts a new song into the listener's own music. Afterwards it says so, and does nothing more. */
@Composable
internal fun KeepButton(track: Track, modifier: Modifier = Modifier) {
    val ui = LocalUi.current
    val haptics = LocalHapticFeedback.current
    val motion = Tide.motion
    val kept = track.videoId in ui.kept
    val ground by animateColorAsState(if (kept) Color.White.copy(alpha = .18f) else Color.White, if (motion) tween(220) else snap())
    val ink = if (kept) Color.White else OnWhite
    // 38dp to look at, 48dp to touch.
    Box(
        modifier.heightIn(min = 48.dp).clickable(remember { MutableInteractionSource() }, null, enabled = !kept, role = Role.Button) { if (ui.keepSong(track)) haptics.performHapticFeedback(HapticFeedbackType.Confirm) }
            .clearAndSetSemanticsFor(track, kept) { if (ui.keepSong(track)) haptics.performHapticFeedback(HapticFeedbackType.Confirm) },
        Alignment.Center,
    ) {
        Row(Modifier.heightIn(min = 38.dp).clip(RoundedCornerShape(19.dp)).background(ground).padding(start = 12.dp, end = 15.dp, top = 6.dp, bottom = 6.dp), Arrangement.spacedBy(6.dp), Alignment.CenterVertically) {
            Icon(if (kept) Icons.Check else Icons.Plus, null, Modifier.size(18.dp), ink)
            Words(if (kept) "Kept" else "Keep", Tide.type.strong, color = ink)
        }
    }
}

private fun Modifier.clearAndSetSemanticsFor(track: Track, kept: Boolean, keep: () -> Unit) = clearAndSetSemantics {
    contentDescription = if (kept) "${track.title} is kept" else "Keep ${track.title}"
    role = Role.Button
    if (kept) disabled() else onClick { keep(); true }
}

private const val ACROSS = 24
private const val ROWS = 7

/** The middle of a cover that is far out of focus, dark enough for white words on its lightest part. Made once, and then only stretched. */
private fun cardGround(soft: ImageBitmap): ImageBitmap {
    val map = soft.toPixelMap()
    val top = (soft.height - ROWS) / 2
    val colours = List(ACROSS * ROWS) { i -> map[(i % ACROSS) * soft.width / ACROSS, top + i / ACROSS] }
    val dim = dimFor(colours, 6.0)
    val paint = Paint()
    return ImageBitmap(ACROSS, ROWS).also { bitmap ->
        val canvas = Canvas(bitmap)
        colours.forEachIndexed { i, colour ->
            val x = (i % ACROSS).toFloat(); val y = (i / ACROSS).toFloat()
            paint.color = Color(colour.red * (1 - dim), colour.green * (1 - dim), colour.blue * (1 - dim))
            canvas.drawRect(x, y, x + 1, y + 1, paint)
        }
    }
}

/**
 * A new song among the listener's own, on its cover's colours. Holding it opens its menu, and holding and moving it
 * puts it somewhere else.
 */
@Composable
internal fun NewSongCard(track: Track, modifier: Modifier, onMove: Reorder, key: Any, onMenu: () -> Unit, onClick: () -> Unit) {
    val soft = rememberSoftArt(track.artworkUrl)
    val ground = remember(soft) { soft?.let(::cardGround) }
    val art = rememberArtColor(track.artworkUrl)
    val tint = remember(art) { playerPalette(art).accent.mix(Color.White, .55f) }
    val haptics = LocalHapticFeedback.current
    val menu by rememberUpdatedState(onMenu)
    val shape = RoundedCornerShape(16.dp)
    Row(
        modifier.fillMaxWidth().clip(shape).background(Color(0xFF2A2529)).drawBehind {
            if (ground != null) drawImage(ground, dstSize = IntSize(size.width.roundToInt() + 1, size.height.roundToInt() + 1), filterQuality = FilterQuality.High)
        }.border(1.dp, Color.White.copy(alpha = .08f), shape).tap(onClick, onMenu, "Play").pointerInput(key) {
            var moved = 0f
            detectDragGesturesAfterLongPress(
                onDragStart = { moved = 0f; haptics.performHapticFeedback(HapticFeedbackType.LongPress) },
                onDragEnd = {
                    // Letting go is no tap.
                    currentEvent.changes.forEach { if (it.changedToUp()) it.consume() }
                    if (onMove.heldKey == key) onMove.end() else menu()
                },
                onDragCancel = { if (onMove.heldKey == key) onMove.end() },
            ) { change, by ->
                change.consume()
                moved += by.y
                if (onMove.heldKey == key) onMove.drag(by.y) else if (abs(moved) > 8.dp.toPx()) { onMove.start(key); onMove.drag(moved) }
            }
        }.heightIn(min = 84.dp).padding(start = 13.dp, end = 12.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TrackArt(track, 58.dp, corner = 12.dp)
        Column(Modifier.weight(1f).padding(start = 13.dp, end = 10.dp)) {
            Words("New for you", Tide.type.label, color = tint)
            Words(track.title, Tide.type.card, color = Color.White)
            Words(track.artist, Tide.type.meta, color = Color.White.copy(alpha = .82f))
        }
        KeepButton(track)
    }
}

/** Over the title of a new song while it plays. */
@Composable
internal fun NewSongRow(track: Track, modifier: Modifier = Modifier) {
    val ink = Tide.colors.accentInk.mix(Color.White, .55f)
    Row(modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Icon(Icons.Waves, null, Modifier.size(20.dp), ink)
        Words("New for you", Tide.type.label, Modifier.weight(1f).padding(start = 8.dp, end = 12.dp), ink)
        KeepButton(track)
    }
}
