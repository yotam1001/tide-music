package tide.ui.player

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import tide.model.Track
import tide.ui.parts.LocalUi
import tide.ui.parts.rememberSoftArt
import tide.ui.state.TideUi
import tide.ui.theme.Icons
import tide.ui.theme.Tide
import tide.ui.theme.mix
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.sin

/** Degrees a second. A real record's 200 would jump ten degrees at every beat; this is as calm and can be followed by eye. */
private const val PACE = 50f
/** The cover's part of the record, across. The rest is vinyl. */
private const val LABEL = .62f
/** A song is this many turns of the finger, so a turn is worth about twenty seconds. */
private const val TURNS = 10
private const val SHORTEST_TURN = 10_000.0
/** The steps felt in one turn. */
private const val NOTCHES = 24
/** Inside this part of the radius the finger pushes the record along, and doesn't turn it. */
private const val GRIP = .30f

private fun lerp(from: Float, to: Float, t: Float) = from + (to - from) * t

/** How much of a record the cover is: 0 is the cover, 1 the record. On its way to the mini player it is a cover again. */
@Stable
internal class RecordLook(private val chosen: State<Float>, private val progress: () -> Float) {
    val round: Float get() = chosen.value * ((progress() - .35f) / .65f).coerceIn(0f, 1f)
}

@Composable
internal fun rememberRecordLook(progress: () -> Float): RecordLook {
    val settings by LocalUi.current.graph.settings.settings.collectAsState()
    val chosen = animateFloatAsState(if (settings.record) 1f else 0f, if (Tide.motion) tween(620, easing = FastOutSlowInEasing) else snap())
    return remember(chosen) { RecordLook(chosen, progress) }
}

private class Spin {
    var angle by mutableFloatStateOf(0f)
    var speed by mutableFloatStateOf(0f)
    fun turn(by: Float) { angle = (angle + by).mod(360f) }
}

/**
 * A cover that can turn into a record: it gathers into the middle of a disc pressed in its own colours, which turns while
 * the song plays. [wide] and [tall] are its parent's size, [across] the record's and [middle] how far down it lies.
 * [front] is the song that plays, and [shown] whether nothing covers it; [away] is how many widths the page lies aside, to the right when positive.
 */
@Composable
internal fun BoxScope.RecordCover(track: Track, look: RecordLook, front: Boolean, wide: Dp, tall: Dp, across: Dp, middle: Dp, corner: Dp = 0.dp, shown: Boolean = true, away: () -> Float, art: @Composable () -> Unit) {
    val ui = LocalUi.current
    val now by ui.now.collectAsState()
    val haptics = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    val on by remember(look) { derivedStateOf { look.round > 0f } }
    val whole by remember(look) { derivedStateOf { look.round >= 1f } }
    val spin = remember(track.videoId) { Spin() }
    val hand = remember(track.videoId) { Turner(ui, spin, scope, haptics, track.videoId) }
    hand.motion = Tide.motion
    LaunchedEffect(hand, front, whole) { if (!front || !whole) hand.finish() }
    // The player can be closed while a flick still carries on; the song goes to where it had got.
    DisposableEffect(hand) { onDispose { hand.finish() } }

    val seen = on && whole && Tide.motion && ui.playerOpen && shown
    val playing = front && now.playing && !now.buffering
    LaunchedEffect(spin, seen, playing, hand.held) {
        if (!seen || hand.held) { spin.speed = 0f; return@LaunchedEffect }
        var last = 0L
        while (playing || spin.speed > 0f) {
            withFrameMillis { at ->
                if (last > 0) {
                    val step = (at - last).coerceAtMost(90) / 1000f
                    // A heavy platter: it takes a moment to get going, and another to stop.
                    val to = if (playing) PACE else 0f
                    val speed = to + (spin.speed - to) * exp(-step * 2.6f)
                    spin.speed = if (abs(speed - to) < .8f) to else speed
                    spin.turn(spin.speed * step)
                }
                last = at
            }
            delay(toBeat(last))
        }
    }

    // Pushed aside, it rolls.
    fun rolled() = away() * 2 * wide.value / across.value * 180f / PI.toFloat()
    val place = Modifier.align(Alignment.TopCenter).offset(y = middle - across / 2).requiredSize(across)
    if (on) Vinyl(track, look, spin, { rolled() }, front, place)
    val picture = maxOf(wide, tall)
    Box(
        Modifier.align(Alignment.Center).requiredSize(picture).graphicsLayer {
            val round = look.round
            val scale = lerp(1f, across.toPx() * LABEL / size.width, round)
            scaleX = scale; scaleY = scale
            translationY = (middle - tall / 2).toPx() * round
            if (round > 0f) {
                // By the shortest way, or it would spin as it changes.
                rotationZ = ((spin.angle + rolled() + 180f).mod(360f) - 180f) * round
                clip = true; shape = Pane(wide.toPx(), tall.toPx(), corner.toPx(), round)
            }
        },
    ) { art() }
    if (on) Shine(look, place.testTag("Record").turnedBy(hand, front && whole))
}

/** What is left to see of a square picture on its way from a cover of [wide] by [tall] to a round label. */
private class Pane(val wide: Float, val tall: Float, val corner: Float, val round: Float) : Shape {
    override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density): Outline {
        val w = lerp(wide, size.width, round); val h = lerp(tall, size.height, round)
        return Outline.Rounded(RoundRect(Rect(Offset((size.width - w) / 2, (size.height - h) / 2), Size(w, h)), CornerRadius(lerp(corner, size.width / 2, round))))
    }
}

/** The part that turns: vinyl in the cover's colours. Its grooves are lit as far as the song has played, and the last of them moves like the seek line. */
@Composable
private fun Vinyl(track: Track, look: RecordLook, spin: Spin, rolled: () -> Float, front: Boolean, modifier: Modifier) {
    val ui = LocalUi.current
    val now by ui.now.collectAsState()
    val soft = rememberSoftArt(track.artworkUrl)
    val c = Tide.colors
    val position = rememberPosition(1000)
    val disc = remember { Path() }
    val wave = remember { Path() }
    fun there() = (look.round * 1.6f - .6f).coerceIn(0f, 1f)
    Spacer(modifier.drawBehind {
        // It lies on the page, lit from above. Not in the layer, which would cut it off while it fades in.
        val r = size.width / 2 * lerp(.72f, 1f, look.round)
        val low = center + Offset(0f, r * .07f)
        drawCircle(Brush.radialGradient(.80f to Color.Black.copy(alpha = .50f * there()), .90f to Color.Black.copy(alpha = .20f * there()), 1f to Color.Transparent, center = low, radius = r * 1.12f), r * 1.12f, low)
    }.graphicsLayer {
        alpha = there()
        scaleX = lerp(.72f, 1f, look.round); scaleY = scaleX
        rotationZ = (spin.angle + rolled()) * look.round
    }.drawBehind {
        val r = size.width / 2
        disc.rewind(); disc.addOval(Rect(center, r))
        clipPath(disc) {
            drawRect(c.window.mix(Color.Black, .5f))
            if (soft != null) drawImage(soft, dstSize = IntSize(size.width.toInt() + 1, size.height.toInt() + 1), filterQuality = FilterQuality.High, alpha = .62f)
            drawRect(Color.Black.copy(alpha = .52f))
        }
        if (front && now.durationMs > 0) {
            val outer = r * .955f; val inner = r * (LABEL + .045f)
            val at = lerp(outer, inner, (position.longValue / now.durationMs.toFloat()).coerceIn(0f, 1f))
            if (outer - at > 1f) drawCircle(c.accent.copy(alpha = .13f), (outer + at) / 2, style = Stroke(outer - at))
            val swell = (spin.speed / PACE).coerceIn(0f, 1f) * 1.5.dp.toPx()
            wave.rewind()
            for (i in 0..WAVE_STEPS) {
                val turn = i * 2 * PI.toFloat() / WAVE_STEPS
                val d = at + sin(turn * 30) * swell * (.82f + .18f * sin(turn * 4))
                val x = center.x + cos(turn) * d; val y = center.y + sin(turn) * d
                if (i == 0) wave.moveTo(x, y) else wave.lineTo(x, y)
            }
            wave.close()
            drawPath(wave, c.accent.copy(alpha = .92f), style = Stroke(1.6.dp.toPx(), join = StrokeJoin.Round))
        }
    })
}

private const val WAVE_STEPS = 264

/** The part that stays still while the record turns under it: its grooves, which look the same from every side, and the light on them. */
@Composable
private fun Shine(look: RecordLook, modifier: Modifier) {
    Spacer(modifier.graphicsLayer {
        // The label has to have its size before there is an edge round it.
        alpha = ((look.round - .86f) / .14f).coerceIn(0f, 1f)
        // Kept as a picture, so that what turns below it doesn't have it drawn again.
        compositingStrategy = CompositingStrategy.Offscreen
    }.drawWithCache {
        val r = size.width / 2
        val middle = Offset(r, r)
        val label = r * LABEL
        val thin = .75.dp.toPx()
        fun light(strong: Float) = Brush.sweepGradient(
            // Two beams across from each other, as a lamp makes them on vinyl. They begin and end in nothing.
            0f to Color.Transparent, .08f to Color.Transparent, .145f to Color.White.copy(alpha = strong * .45f), .18f to Color.White.copy(alpha = strong * .22f), .25f to Color.Transparent,
            .56f to Color.Transparent, .625f to Color.White.copy(alpha = strong * .55f), .655f to Color.White.copy(alpha = strong), .69f to Color.White.copy(alpha = strong * .4f), .77f to Color.Transparent, 1f to Color.Transparent, center = middle,
        )
        val beam = light(.34f); val faint = light(.10f)
        val gap = 2.5.dp.toPx()
        onDrawBehind {
            var d = label + gap * 1.6f; var i = 0
            while (d < r * .965f) {
                // Every so often a wider gap, as between two songs.
                val quiet = i % 9 == 8
                drawCircle(Color.Black.copy(alpha = if (quiet) .40f else .26f), d, middle, style = Stroke(if (quiet) thin * 2 else thin))
                drawCircle(Color.White.copy(alpha = if (i % 3 == 0) .085f else .045f), d + thin, middle, style = Stroke(thin))
                d += gap; i++
            }
            val band = r - label
            drawCircle(beam, label + band / 2, middle, style = Stroke(band))
            drawCircle(faint, label, middle)
            drawCircle(Color.Black.copy(alpha = .55f), label + thin, middle, style = Stroke(thin * 2.4f))
            drawCircle(Color.White.copy(alpha = .20f), label - thin, middle, style = Stroke(thin))
            drawCircle(Color.White.copy(alpha = .16f), r - thin, middle, style = Stroke(thin * 1.4f))
            // The hole the record sits on.
            drawCircle(Color.Black.copy(alpha = .28f), 9.dp.toPx(), middle)
            drawCircle(Color(0xFF0B0B0D), 5.dp.toPx(), middle)
            drawCircle(Color.White.copy(alpha = .42f), 5.dp.toPx(), middle, style = Stroke(thin * 1.2f))
        }
    })
}

/**
 * The finger on the record. It moves the song on screen at once, and the real one when it lets go.
 * A flick carries on, slows down, and then counts as letting go.
 */
@Stable
private class Turner(val ui: TideUi, val spin: Spin, val scope: CoroutineScope, val haptics: HapticFeedback, val videoId: String) {
    var held by mutableStateOf(false); private set
    var motion = true
    private var at = 0.0
    private var notch = 0
    private var ticked = 0L
    private var stopped = false
    private var coast: Job? = null
    private val length get() = ui.now.value.durationMs
    private val turn get() = (length.toDouble() / TURNS).coerceAtLeast(SHORTEST_TURN)
    val ready get() = length > 0
    private fun notchAt() = floor(at / turn * NOTCHES).toInt()

    /** Stops a record that still runs from a flick. */
    fun caught(): Boolean { if (!held) return false; coast?.cancel(); return true }

    fun start() {
        at = ui.position().toDouble(); notch = notchAt(); stopped = false; held = true
        ui.scrubbed.value = at.toLong()
    }

    fun turn(degrees: Float, time: Long) {
        if (!held) return
        // The very end would be the next song.
        val to = (at + degrees / 360 * turn).coerceIn(0.0, (length - 1000).coerceAtLeast(0).toDouble())
        val end = to != at + degrees / 360 * turn
        // At either end of the song the record goes no further, whatever the finger does.
        spin.turn(((to - at) / turn * 360).toFloat())
        at = to
        ui.scrubbed.value = at.toLong()
        if (end && !stopped) haptics.performHapticFeedback(HapticFeedbackType.GestureThresholdActivate)
        else if (notchAt() != notch && time - ticked >= 40) { ticked = time; haptics.performHapticFeedback(HapticFeedbackType.SegmentFrequentTick) }
        notch = notchAt(); stopped = end
    }

    /** [speed] is in degrees a second. */
    fun letGo(speed: Float) {
        if (!held) return
        if (!motion || abs(speed) < 120) return finish()
        coast = scope.launch {
            var left = speed.coerceIn(-1800f, 1800f)
            var last = 0L
            while (abs(left) > 40 && !stopped) withFrameMillis { time ->
                if (last > 0) { val step = (time - last).coerceAtMost(50) / 1000f; turn(left * step, time); left *= exp(-step * 2.4f) }
                last = time
            }
            finish()
        }
    }

    fun finish() {
        if (!held) return
        held = false
        coast?.cancel(); coast = null
        // Another song may have begun under the finger.
        if (ui.currentId.value == videoId) ui.player.seekTo(at.toLong())
        ui.scrubbed.value = null
    }
}

/**
 * Turns the record with a finger that moves round it. One that moves towards the middle, away from it or on the label
 * is left to the pages, for another song, and to the sheet.
 */
private fun Modifier.turnedBy(hand: Turner, on: Boolean): Modifier = if (!on) this else pointerInput(hand) {
    val middle = Offset(size.width / 2f, size.height / 2f)
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false)
        val from = down.position - middle
        if (down.isConsumed || !hand.ready || from.getDistance() !in middle.x * GRIP..middle.x * 1.04f) return@awaitEachGesture
        var turning = hand.caught()
        if (turning) down.consume()
        var last = from
        val trail = ArrayDeque<Pair<Long, Float>>()
        while (true) {
            val finger = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
            val at = finger.position - middle
            if (!turning) {
                if (finger.isConsumed) return@awaitEachGesture
                val moved = at - from
                if (moved.getDistance() > viewConfiguration.touchSlop) {
                    if (abs(from.x * moved.y - from.y * moved.x) <= abs(from.x * moved.x + from.y * moved.y)) return@awaitEachGesture
                    turning = true; last = at
                    hand.start()
                }
            }
            if (turning) {
                finger.consume()
                // Right in the middle a hair's breadth is half a turn.
                if (at.getDistance() > middle.x * .14f) {
                    val by = (atan2(at.y, at.x) - atan2(last.y, last.x)) * 180 / PI.toFloat()
                    val way = (by + 540f).mod(360f) - 180f
                    hand.turn(way, finger.uptimeMillis)
                    trail.addLast(finger.uptimeMillis to way)
                }
                last = at
            }
            if (!finger.pressed) {
                while (trail.isNotEmpty() && finger.uptimeMillis - trail.first().first > 110) trail.removeFirst()
                val ms = if (trail.size > 1) trail.last().first - trail.first().first else 0
                if (turning) hand.letGo(if (ms > 0) trail.drop(1).sumOf { it.second.toDouble() }.toFloat() / ms * 1000 else 0f)
                return@awaitEachGesture
            }
        }
        if (turning) hand.letGo(0f)
    }
}

/** From the cover to the record and back, on the same ground as the way out of the player. */
@Composable
internal fun RecordSwitch(modifier: Modifier) {
    val ui = LocalUi.current
    val settings by ui.graph.settings.settings.collectAsState()
    Box(
        modifier.size(52.dp).clickable(remember { MutableInteractionSource() }, null, role = Role.Button) { ui.graph.settings.update { it.copy(record = !it.record) } }
            .semantics { contentDescription = if (settings.record) "Show the cover" else "Show as a record" },
        Alignment.Center,
    ) {
        Box(Modifier.size(40.dp).clip(CircleShape).background(Color.Black.copy(alpha = .46f)).border(1.dp, Color.White.copy(alpha = .16f), CircleShape), Alignment.Center) {
            Icon(if (settings.record) Icons.Picture else Icons.Disc, null, Modifier.size(22.dp), Color.White)
        }
    }
}
