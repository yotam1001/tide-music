package tide.ui.stats

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.BiasAlignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import tide.data.Bar
import tide.data.Known
import tide.data.Span
import tide.data.YourTide
import tide.ui.parts.LocalEdges
import tide.ui.parts.Words
import tide.ui.state.*
import tide.ui.theme.Tide
import kotlin.math.roundToInt

/** Two days are a line and not a shape: until there are three, the page says since when it knows instead. */
internal val YourTide.hasShape get() = bars.count { it.known != Known.No } >= 3

/** From 0 to 1 once, when this is first shown; at rest from then on, and always without motion. */
@Composable
internal fun rememberRise(millis: Int = 800): State<Float> {
    var risen by rememberSaveable { mutableStateOf(false) }
    val motion = Tide.motion
    val rise = remember { Animatable(if (risen || !motion) 1f else 0f) }
    LaunchedEffect(Unit) { risen = true; if (rise.value < 1f) rise.animateTo(1f, tween(millis, easing = FastOutSlowInEasing)) }
    return rise.asState()
}

/** The water as it stands now: it rises once, and another span's turns into it. */
@Composable
private fun rememberSwell(bars: List<Bar>): State<Swell> {
    val goal = remember(bars) { swellOf(bars) }
    val motion = Tide.motion
    var risen by rememberSaveable { mutableStateOf(false) }
    val shown = remember { mutableStateOf(if (risen || !motion) goal else Swell(Swell.Flat.heights, goal.from)) }
    LaunchedEffect(goal) {
        risen = true
        val before = shown.value
        if (!motion || before === goal) shown.value = goal
        else Animatable(0f).animateTo(1f, tween(700, easing = FastOutSlowInEasing)) { shown.value = before.towards(goal, value) }
    }
    return shown
}

/** The listening of each day or month as water. Its busiest day is named when that is known; a tap or a finger drawn across names another. */
@Composable
internal fun TideChart(tide: YourTide, today: Long, modifier: Modifier = Modifier) {
    val c = Tide.colors
    val side = LocalEdges.current.side
    val bars = tide.bars
    val last = bars.lastIndex
    var picked by remember(tide.span) { mutableStateOf<Int?>(null) }
    val named = picked ?: tide.best?.let { best -> bars.indexOfFirst { it.at == best.bar.at } } ?: -1
    val narrow = LocalDensity.current.fontScale > 1.2f
    val year = tide.span == Span.Year
    fun part(i: Int) = i / last.toFloat()
    Column(modifier) {
        Words(comparison(tide) ?: if (year) "Month by month" else "Day by day", Tide.type.section, Modifier.padding(horizontal = side).semantics { heading() }, lines = 3)
        if (named >= 0) Row(Modifier.padding(horizontal = side).padding(top = 4.dp).clearAndSetSemantics { }) {
            Words((if (picked != null) "" else if (year) "Most in " else "Most on ") + barName(tide.span, bars[named]), Tide.type.meta, Modifier.weight(1f), c.muted, lines = 2)
            Words(barLength(bars[named]), Tide.type.label, Modifier.padding(start = 12.dp))
        } else Words(if (year) "Slide across to see each month" else "Slide across to see each day", Tide.type.meta, Modifier.padding(horizontal = side).padding(top = 4.dp).clearAndSetSemantics { }, c.muted)
        // Time runs from left to right in every language's charts.
        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
            val edge = with(LocalDensity.current) { (side + 4.dp).toPx() }
            val swell by rememberSwell(bars)
            val calm = bars.any { it.known == Known.About }
            BoxWithConstraints(
                Modifier.fillMaxWidth().height(184.dp).padding(top = 14.dp)
                    .pointerInput(bars.size) { detectTapGestures { picked = ((it.x - edge) / (size.width - 2 * edge) * last).roundToInt().coerceIn(bars.indices) } }
                    .pointerInput(bars.size) { detectHorizontalDragGestures { change, _ -> picked = ((change.position.x - edge) / (size.width - 2 * edge) * last).roundToInt().coerceIn(bars.indices) } },
            ) {
                // Under everything, where days are only known together: a quiet level without lines or points, which would claim more.
                if (calm) Spacer(Modifier.fillMaxSize().drawBehind { water(swell, { edge + (size.width - 2 * edge) * it }, 9.dp.toPx(), size.height - 1.dp.toPx(), c.accentInk.copy(alpha = .42f), c.accent.copy(alpha = .20f), 1, 2.dp.toPx(), 0f) })
                Spacer(Modifier.fillMaxSize().graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }.drawBehind {
                    fun x(at: Float) = edge + (size.width - 2 * edge) * at
                    val top = 9.dp.toPx(); val floor = size.height - 1.dp.toPx()
                    water(swell, ::x, top, floor, c.accentInk, c.accent.copy(alpha = .42f), lines = 8, line = 2.5.dp.toPx(), hair = 1.dp.toPx())
                    if (calm) drawRect(Brush.horizontalGradient(*Array(bars.size) { i -> x(part(i)) / size.width to if (bars[i].known == Known.About) Color.Transparent else Color.Black }), blendMode = BlendMode.DstIn)
                    fun point(i: Int) = Offset(x(part(i)), floor - (floor - top) * swell.at(part(i)))
                    if (bars.size <= 12) bars.indices.forEach { i -> if (i != named && bars[i].known == Known.Yes) { drawCircle(c.window, 5.dp.toPx(), point(i)); drawCircle(c.accentInk, 3.dp.toPx(), point(i)) } }
                })
                if (named >= 0) Spacer(Modifier.fillMaxSize().drawBehind {
                    val x = edge + (size.width - 2 * edge) * part(named)
                    val top = 9.dp.toPx(); val floor = size.height - 1.dp.toPx()
                    if (bars[named].known == Known.No) { drawLine(c.muted.copy(alpha = .5f), Offset(x, floor - 18.dp.toPx()), Offset(x, floor), 1.5.dp.toPx()); return@drawBehind }
                    val at = Offset(x, floor - (floor - top) * swell.at(part(named)))
                    drawLine(c.accentInk.copy(alpha = .55f), at, Offset(x, floor), 1.5.dp.toPx())
                    drawCircle(c.window, 8.5.dp.toPx(), at); drawCircle(c.text, 5.5.dp.toPx(), at)
                })
                val wide = maxWidth - (side + 4.dp) * 2
                @Composable fun over(from: Int, to: Int, text: String) {
                    val room = wide * (part(to) - part(from))
                    if (room >= 96.dp) Words(text, Tide.type.tiny, Modifier.align(Alignment.BottomStart).padding(start = side + 4.dp + wide * part(from), bottom = 12.dp).width(room).clearAndSetSemantics { }, c.muted, lines = 2, align = TextAlign.Center)
                }
                val begun = bars.indexOfFirst { it.known != Known.No }
                if (begun > 0) over(0, begun, "Not known")
                bars.indices.filter { bars[it].group != null }.groupBy { bars[it].group!! }.forEach { (days, at) -> over(at.first(), at.last(), stretchName(days, today)) }
                Row(Modifier.fillMaxSize().padding(horizontal = side)) {
                    bars.forEachIndexed { i, bar ->
                        // Only for a screen reader; fingers are heard by the chart as a whole.
                        Spacer(Modifier.weight(1f).fillMaxHeight().semantics { contentDescription = "${barName(tide.span, bar)}, ${barLength(bar, spoken = true)}"; role = Role.RadioButton; selected = i == named; onClick { picked = i; true } })
                    }
                }
            }
            Box(Modifier.fillMaxWidth().padding(horizontal = side).padding(top = 8.dp).clearAndSetSemantics { }) {
                bars.indices.forEach { i ->
                    barLabel(tide, i, narrow)?.let { Words(it, Tide.type.tiny, Modifier.align(BiasAlignment(part(i) * 2 - 1, 0f)), if (i == named) c.text else if (bars[i].known == Known.No) c.muted.copy(alpha = .55f) else c.muted) }
                }
            }
        }
    }
}
