package tide.ui.path

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LocalContentColor
import androidx.compose.runtime.*
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.min
import tide.data.cleanTitle
import tide.model.Track
import tide.ui.parts.*
import tide.ui.tale.Loud
import tide.ui.tale.Pairs
import tide.ui.theme.*
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

// Three ways to show one journey on one screen, to choose from. Nothing moves yet and nothing can be pressed.

/** A strong ground and the light that lies on it. */
internal class Shore(val ground: Color, val ink: Color)

private fun hue(c: Color): Float {
    val top = maxOf(c.red, c.green, c.blue); val span = top - minOf(c.red, c.green, c.blue)
    if (span < .001f) return 0f
    return (when (top) { c.red -> ((c.green - c.blue) / span).mod(6f); c.green -> (c.blue - c.red) / span + 2; else -> (c.red - c.green) / span + 4 }) * 60f
}
private fun apart(a: Float, b: Float) = abs((a - b + 540f) % 360f - 180f)

/** A cover's own colour made loud, or one of the recap's pairs when it has none. Never the same colour as the [other] shore. */
private fun shore(art: Color?, spare: Int, other: Shore? = null): Shore {
    val own = art?.takeIf { !it.plain && it.vivid }?.let(::hue)?.takeIf { other == null || apart(it, hue(other.ground)) > 50f }
    if (own != null) {
        // Orange and gold turn brown when they are dark enough for white words, so they lean to a clear red.
        val clear = if (own in 9f..68f) 9f else own
        var light = .38f
        var ground = Color.hsl(clear, .88f, light)
        while (ground.luminance() > .125f) { light -= .01f; ground = Color.hsl(clear, .88f, light) }
        while (ground.luminance() < .032f) { light += .01f; ground = Color.hsl(clear, .76f, light) }
        // The light leans towards the sun, as in the recap's own pairs.
        return Shore(ground, Color.hsl((own + if (own in 200f..330f) 18f else 14f) % 360f, .97f, .80f))
    }
    val (ground, ink) = Pairs.indices.map { Pairs[(spare + it) % Pairs.size] }.first { other == null || apart(hue(it.first), hue(other.ground)) > 50f }
    return Shore(ground, ink)
}

@Composable
private fun shores(first: Track, last: Track): Pair<Shore, Shore> {
    val a = rememberArtColor(first.artworkUrl); val b = rememberArtColor(last.artworkUrl)
    return remember(a, b) { val from = shore(a, 2); from to shore(b, 0, from) }
}

/** What every take is told. */
internal class Journey(val songs: List<Track>, val focus: Int, val meets: Int?, val minutes: Int, val drive: String? = null) {
    /** When each song begins and the journey ends, as parts of the whole: by time, as it would be heard. */
    val starts = songs.runningFold(0f) { sum, song -> sum + (song.durationSeconds ?: 210) }.let { all -> all.map { it / all.last() } }
}

/** Water along [course]: a body, two bright banks and Tide's lines flowing between them. [half] is half its width at each part. */
private fun DrawScope.river(course: Course, from: Float, to: Float, shore: Shore, strength: Float, turn: Float, half: (Float) -> Float) {
    val body = Path(); course.body(body, from, to, half)
    drawPath(body, shore.ground.mix(shore.ink, 1 - .52f * strength))
    val lines = 7
    for (i in 1 until lines) {
        val lane = i / lines.toFloat() * 2 - 1
        val line = Path()
        // Each line wanders between its neighbours, so the water seems to run.
        course.strand(line, from, to) { part -> half(part) * (lane + .11f * sin((part * 5.2f + turn + i * .23f) * 2 * PI.toFloat())) * .96f }
        drawPath(line, shore.ink.copy(alpha = (.20f + .34f * (1 - abs(lane))) * (.4f + .6f * strength)), style = Stroke(1.3.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
    }
    for (side in listOf(-1f, 1f)) { val bank = Path(); course.strand(bank, from, to) { half(it) * side }; drawPath(bank, shore.ink.copy(alpha = .35f + .65f * strength), style = Stroke(2.6.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)) }
}

/** A swell from edge to edge. [height] says how high it stands at each part of the width. */
private fun DrawScope.surface(height: (Float) -> Float): Path = Path().apply {
    moveTo(-2f, height(0f)); val n = 96
    var before = Offset(-2f, height(0f))
    for (i in 1..n) { val x = i / n.toFloat(); val next = Offset(x * (size.width + 4) - 2, height(x)); quadraticTo(before.x, before.y, (before.x + next.x) / 2, (before.y + next.y) / 2); before = next }
    lineTo(before.x, before.y)
}
private fun DrawScope.under(top: Path) = Path().apply { addPath(top); lineTo(size.width + 2, size.height + 2); lineTo(-2f, size.height + 2); close() }

@Composable
private fun BoxScope.Head(text: String, bars: PaddingValues, ink: Color = Color.White) {
    Row(Modifier.align(Alignment.TopCenter).fillMaxWidth().padding(top = bars.calculateTopPadding() + 4.dp, start = 22.dp, end = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Words(text, Tide.type.card, Modifier.weight(1f), ink)
        CompositionLocalProvider(LocalOverPhoto provides true) { IconAction(Icons.Close, "Close", tint = Color.White) { } }
    }
}

/** One button, and two that keep quiet. */
@Composable
private fun Buttons(modifier: Modifier = Modifier) = CompositionLocalProvider(LocalPalette provides Tide.colors.copy(accent = Color.White, onAccent = Color(0xFF151214), text = Color.White)) {
    Row(modifier, Arrangement.spacedBy(4.dp), Alignment.CenterVertically) {
        MainButton("Play", icon = Icons.Play) { }
        Spacer(Modifier.width(6.dp))
        TextAction("Another way", color = Color.White) { }
        TextAction("Save", color = Color.White) { }
    }
}

/** A cover lying on the way, its middle at [at]. */
@Composable
private fun BoxScope.Lying(track: Track, at: Offset, side: Dp, focus: Boolean, ink: Color, lean: Float = 0f, round: Boolean = false) {
    val shape = if (round) CircleShape else RoundedCornerShape(side * .20f)
    val d = LocalDensity.current
    val x = with(d) { at.x.toDp() } - side / 2; val y = with(d) { at.y.toDp() } - side / 2
    Box(Modifier.align(AbsoluteAlignment.TopLeft).absoluteOffset(x, y).graphicsLayer { rotationZ = lean }) {
        if (focus) Box(Modifier.requiredSize(side + 14.dp).offset((-7).dp, (-7).dp).clip(if (round) CircleShape else RoundedCornerShape((side + 14.dp) * .22f)).background(ink))
        Box(Modifier.shadow(if (focus) 16.dp else 7.dp, shape).size(side).clip(shape).border(if (focus) 0.dp else 1.5.dp, if (focus) Color.Transparent else Color.White.copy(alpha = .9f), shape)) { TrackArt(track, side, corner = if (round) side / 2 else side * .20f) }
    }
}

@Composable
private fun Stage(content: @Composable BoxWithConstraintsScope.(PaddingValues) -> Unit) {
    val bars = screenInsets()
    CompositionLocalProvider(LocalContentColor provides Color.White) { BoxWithConstraints(Modifier.fillMaxSize()) { content(bars) } }
}

private val Journey.now get() = songs[focus]
private fun Journey.place() = when (focus) { 0 -> "You set out with"; songs.lastIndex -> "You arrive at"; meets -> "They meet at"; else -> "Stop $focus of ${songs.size - 2}" }

// 1. Two shores: the screen is the two songs' colours, met at a tide line, and the river runs through both.

@Composable
internal fun TakeShores(journey: Journey) = Stage { bars ->
    val (a, b) = shores(journey.songs.first(), journey.songs.last())
    val d = LocalDensity.current
    val w = constraints.maxWidth.toFloat(); val h = constraints.maxHeight.toFloat()
    val top = with(d) { (bars.calculateTopPadding() + 58.dp).toPx() }
    val low = h < w * 1.9f
    val foot = with(d) { (bars.calculateBottomPadding() + if (low) 166.dp else 244.dp).toPx() }
    val room = h - top - foot
    val end = with(d) { min(maxWidth * .31f, (room * .27f).toDp()) }
    val endPx = with(d) { end.toPx() }
    val course = remember(w, h) {
        val l = endPx * .5f + w * .055f; val r = w - l; val edge = w * .135f
        Course(listOf(
            Offset(l, top + endPx * .5f), Offset(w * .50f, top + room * .070f), Offset(w * .76f, top + room * .105f), Offset(w - edge, top + room * .225f), Offset(w * .76f, top + room * .345f),
            Offset(w * .50f, top + room * .405f), Offset(w * .24f, top + room * .465f), Offset(edge, top + room * .590f), Offset(w * .24f, top + room * .715f), Offset(w * .50f, top + room * .775f), Offset(r, top + room - endPx * .5f),
        ), w * .085f)
    }
    val n = journey.songs.size
    val from = endPx * .80f / course.length; val to = 1 - endPx * .80f / course.length
    val parts = List(n) { i -> if (i == 0) 0f else if (i == n - 1) 1f else from + (to - from) * (i - 1f) / (n - 3f).coerceAtLeast(1f) }
    val side = with(d) { min(maxWidth * .118f, (course.length * (to - from) / (n - 3) * .70f).toDp()) }
    Canvas(Modifier.fillMaxSize()) {
        drawRect(a.ground)
        val swell = { lift: Float, turn: Float -> surface { x -> top + room * .50f + lift + 20.dp.toPx() * (sin((x * 1.05f + .08f + turn) * 2 * PI.toFloat()) * .75f + sin((x * 2.1f + turn * 1.7f) * 2 * PI.toFloat()) * .25f) } }
        val line = swell(0f, 0f)
        val wide = { part: Float -> w * (.078f + .022f * part) }
        val lit = parts[journey.focus]
        river(course, 0f, lit, a, 1f, .1f, wide); river(course, lit, 1f, a, .34f, .1f, wide)
        val below = under(line)
        clipPath(below) {
            drawRect(b.ground)
            for (i in 1..6) drawPath(swell(i * 15.dp.toPx(), i * .028f), b.ink.copy(alpha = .34f - i * .045f), style = Stroke(1.2.dp.toPx()))
            river(course, 0f, lit, b, 1f, .1f, wide); river(course, lit, 1f, b, .40f, .1f, wide)
        }
        // Where the two meet, the line breaks for the river.
        val body = Path(); course.body(body, 0f, 1f, wide)
        clipPath(body, androidx.compose.ui.graphics.ClipOp.Difference) { drawPath(line, b.ink, style = Stroke(3.dp.toPx())) }
    }
    for (i in journey.songs.indices.sortedBy { if (it == journey.focus) 1 else 0 }) {
        val large = i == 0 || i == n - 1
        Lying(journey.songs[i], course.at(parts[i]), if (large) end else if (i == journey.focus) side * 1.34f else side, i == journey.focus, Color.White)
    }
    Head("${n} songs, ${journey.minutes} min", bars)
    Column(Modifier.align(Alignment.BottomStart).fillMaxWidth().padding(horizontal = 24.dp).padding(bottom = bars.calculateBottomPadding() + 14.dp)) {
        Words(journey.place(), Tide.type.card, color = b.ink)
        Loud(journey.now.cleanTitle, this@Stage.maxWidth - 48.dp, if (low) 40.dp else 54.dp, Modifier.fillMaxWidth().padding(top = 6.dp), lines = if (low) 1 else 2, align = androidx.compose.ui.text.style.TextAlign.Left)
        Words(journey.now.artist, Tide.type.section, Modifier.padding(top = 6.dp, bottom = if (low) 8.dp else 14.dp), Color.White.copy(alpha = .9f))
        Buttons()
    }
}

// 2. The swell: the journey is the water's own surface, and the songs ride on it from one side of the screen to the other.

@Composable
internal fun TakeSwell(journey: Journey) = Stage { bars ->
    val (a, b) = shores(journey.songs.first(), journey.songs.last())
    val d = LocalDensity.current
    val w = constraints.maxWidth.toFloat(); val h = constraints.maxHeight.toFloat()
    val low = h < w * 1.9f
    val n = journey.songs.size
    fun height(x: Float) = h * ((if (low) .635f else .60f) - .062f * sin((x * 1.06f - .03f) * 2 * PI.toFloat()) - .012f * sin((x * 2.3f + .2f) * 2 * PI.toFloat()))
    val course = remember(w, h) { Course(List(40) { i -> val x = i / 39f; Offset(w * x, height(x)) }, 1f) }
    // What is in focus stands large; what lies further off grows small, and everything is still there.
    fun large(i: Int): Float = if (i == journey.focus) .29f else maxOf(if (i == 0 || i == n - 1) .20f else 0f, when (abs(i - journey.focus)) { 1 -> .150f; 2 -> .118f; 3 -> .100f; else -> .088f })
    val sizes = List(n) { large(it) * w }
    val gaps = sizes.zipWithNext { p, q -> (p + q) / 2 * .80f }
    // Both ends stay whole; what lies between closes up as far as it must.
    val first = sizes.first() * .56f; val fit = (w - first - sizes.last() * .56f) / gaps.sum()
    val parts = gaps.runningFold(first) { sum, gap -> sum + gap * fit }.map { it / w }
    val at = parts.map { p -> var lo = 0f; var hi = 1f; repeat(18) { val m = (lo + hi) / 2; if (course.at(m).x < w * p) lo = m else hi = m }; lo }
    Canvas(Modifier.fillMaxSize()) {
        drawRect(a.ground)
        // The air over the water has its lines as well, faint, where the swell has been.
        for (i in 1..5) drawPath(surface { x -> height(x) - i * 26.dp.toPx() - i * i * 1.5.dp.toPx() }, a.ink.copy(alpha = .22f - i * .038f), style = Stroke(1.2.dp.toPx()))
        val line = surface(::height)
        clipPath(under(line)) {
            drawRect(b.ground)
            drawRect(Brush.verticalGradient(listOf(b.ink.copy(alpha = .46f), b.ink.copy(alpha = 0f)), h * .48f, h * .94f))
            for (i in 1..11) { val t = i / 11f; drawPath(surface { x -> height(x) * (1 - t * .42f) + h * t * .42f + i * 15.dp.toPx() }, b.ink.copy(alpha = .62f * (1 - t * .86f)), style = Stroke(1.3.dp.toPx())) }
        }
        val lit = Path(); course.strand(lit, 0f, at[journey.focus]) { 0f }; val rest = Path(); course.strand(rest, at[journey.focus], 1f) { 0f }
        drawPath(rest, b.ink.copy(alpha = .75f), style = Stroke(3.dp.toPx())); drawPath(lit, Color.White, style = Stroke(5.dp.toPx(), cap = StrokeCap.Round))
    }
    for (i in journey.songs.indices.sortedBy { -abs(it - journey.focus) }) {
        val way = course.heading(at[i])
        val on = course.at(at[i], -sizes[i] * .36f)
        Lying(journey.songs[i], on, with(d) { sizes[i].toDp() }, i == journey.focus, Color.White, lean = if (i == journey.focus) 0f else atan2(way.y, way.x) * 180 / PI.toFloat() * .5f)
    }
    Head("${n} songs, ${journey.minutes} min", bars)
    Column(Modifier.align(Alignment.TopStart).fillMaxWidth().padding(horizontal = 24.dp).padding(top = bars.calculateTopPadding() + if (low) 54.dp else 84.dp)) {
        Words(journey.place(), Tide.type.section, color = a.ink)
        Loud(journey.now.cleanTitle, this@Stage.maxWidth - 48.dp, if (low) 46.dp else 74.dp, Modifier.fillMaxWidth().padding(top = 8.dp), lines = 2, align = androidx.compose.ui.text.style.TextAlign.Left)
        Words(journey.now.artist, Tide.type.section, Modifier.padding(top = 8.dp), Color.White.copy(alpha = .9f))
    }
    Buttons(Modifier.align(Alignment.BottomStart).padding(horizontal = 24.dp).padding(bottom = bars.calculateBottomPadding() + 16.dp))
}

// 3. The drive: a real road seen from above. Each song lies where it would begin.

/** A made-up way out of a town, over the hills and along a coast, as a map would hand it over: many points, no grace. */
internal val MadeUpDrive = listOf(
    .300f to .060f, .318f to .083f, .352f to .090f, .371f to .112f, .366f to .139f, .402f to .156f, .447f to .152f, .480f to .171f, .533f to .168f, .588f to .182f, .640f to .176f,
    .698f to .190f, .741f to .221f, .752f to .262f, .731f to .301f, .742f to .338f, .717f to .372f, .668f to .391f, .611f to .386f, .566f to .404f, .533f to .437f, .484f to .451f, .430f to .442f,
    .384f to .458f, .357f to .493f, .361f to .532f, .333f to .566f, .288f to .581f, .262f to .613f, .271f to .653f, .304f to .684f, .352f to .697f, .391f to .724f, .441f to .737f, .497f to .729f,
    .548f to .747f, .590f to .781f, .644f to .792f, .689f to .822f, .701f to .862f, .739f to .893f, .760f to .935f,
)

@Composable
internal fun TakeDrive(journey: Journey) = Stage { bars ->
    val (a, b) = shores(journey.songs.first(), journey.songs.last())
    val d = LocalDensity.current
    val w = constraints.maxWidth.toFloat(); val h = constraints.maxHeight.toFloat()
    val low = h < w * 1.9f
    val n = journey.songs.size
    val top = with(d) { (bars.calculateTopPadding() + if (low) 60.dp else 66.dp).toPx() }
    val foot = with(d) { (bars.calculateBottomPadding() + if (low) 176.dp else 262.dp).toPx() }
    val room = h - top - foot
    val course = remember(w, h) { Course(MadeUpDrive.map { (x, y) -> Offset(w * (.5f + (x - .5f) * 1.42f), top + room * y) }, w * .030f) }
    val parts = journey.starts.dropLast(2) + 1f
    val end = with(d) { min(maxWidth * .25f, (room * .20f).toDp()) }
    val side = maxWidth * .118f
    Canvas(Modifier.fillMaxSize()) {
        drawRect(a.ground)
        // Hills, as a map draws them.
        fun hill(x: Float, y: Float, r: Float, rings: Int, seed: Float) { for (i in 1..rings) { val path = Path(); var before = Offset.Zero; val ring = r * i / rings
            fun on(k: Int): Offset { val t = k / 48f * 2 * PI.toFloat(); val out = ring * (1 + .16f * sin(t * 2 + seed) + .09f * sin(t * 3 - seed * 2 + i * .12f)); return Offset(w * x + cos(t) * out * 1.25f, h * y + sin(t) * out) }
            before = on(0); path.moveTo((before.x + on(47).x) / 2, (before.y + on(47).y) / 2)
            for (k in 1..48) { val next = on(k); path.quadraticTo(before.x, before.y, (before.x + next.x) / 2, (before.y + next.y) / 2); before = next }
            path.close(); drawPath(path, a.ink.copy(alpha = .30f - .17f * i / rings), style = Stroke(1.2.dp.toPx())) } }
        hill(.06f, .30f, w * .44f, 9, .4f); hill(1.02f, .47f, w * .30f, 6, 2.1f); hill(.94f, .05f, w * .26f, 5, 4f)
        // The sea comes in from below, and the road runs along it.
        fun coast(out: Float) = Course(listOf(Offset(-w * .05f, h * .455f), Offset(w * .05f, h * .500f), Offset(w * .085f, h * .570f), Offset(w * .22f, h * .610f), Offset(w * .42f, h * .622f), Offset(w * .58f, h * .665f), Offset(w * .78f, h * .690f), Offset(w * 1.06f, h * .676f)).map { it + Offset(-out * .35f, out) }, w * .04f)
        val shoreLine = Path().also { coast(0f).strand(it, 0f, 1f) { 0f } }
        val sea = Path().apply { addPath(shoreLine); lineTo(w * 1.1f, h * 1.1f); lineTo(-w * .1f, h * 1.1f); close() }
        drawPath(sea, b.ground)
        for (i in 1..9) { val line = Path(); coast(i * 17.dp.toPx() + i * i * .9.dp.toPx()).strand(line, 0f, 1f) { 0f }; drawPath(line, b.ink.copy(alpha = .44f - i * .042f), style = Stroke(1.2.dp.toPx())) }
        drawPath(shoreLine, b.ink, style = Stroke(3.dp.toPx()))
        // Other roads, that are not taken.
        for (road in listOf(listOf(-.05f to .17f, .16f to .15f, .30f to .10f, .48f to .04f, .55f to -.02f), listOf(1.05f to .30f, .84f to .30f, .72f to .33f, .55f to .30f, .34f to .33f, .20f to .42f, -.05f to .43f), listOf(.62f to -.02f, .70f to .12f, .74f to .20f, .92f to .24f, 1.05f to .20f), listOf(1.05f to .62f, .86f to .60f, .74f to .54f, .60f to .50f, .52f to .42f))) {
            val line = Path(); Course(road.map { (x, y) -> Offset(w * x, h * y) }, w * .03f).strand(line, 0f, 1f) { 0f }
            drawPath(line, a.ground.mix(Color.Black, .80f), style = Stroke(7.dp.toPx(), cap = StrokeCap.Round)); drawPath(line, a.ground.mix(a.ink, .74f), style = Stroke(4.dp.toPx(), cap = StrokeCap.Round))
        }
        val lit = parts[journey.focus]
        val half = w * .027f
        val body = Path(); course.body(body, 0f, 1f) { half + 5.dp.toPx() }
        drawPath(body, Color.Black.copy(alpha = .28f))
        val road = Shore(a.ground.mix(Color(0xFF17101A), .55f), Color(0xFFFFF1DE))
        river(course, lit, 1f, road, .42f, .1f) { half }; river(course, 0f, lit, road, 1.55f, .1f) { half }
    }
    for (i in journey.songs.indices.sortedBy { if (it == journey.focus) 1 else 0 }) {
        val large = i == 0 || i == n - 1
        Lying(journey.songs[i], course.at(parts[i]), if (large) end else if (i == journey.focus) side * 1.34f else side, i == journey.focus, Color.White, round = !large)
    }
    Head(journey.drive ?: "", bars)
    Column(Modifier.align(Alignment.BottomStart).fillMaxWidth().padding(horizontal = 24.dp).padding(bottom = bars.calculateBottomPadding() + 14.dp)) {
        Loud("${journey.minutes} min", this@Stage.maxWidth - 48.dp, if (low) 54.dp else 88.dp, color = b.ink)
        val after = (journey.starts[journey.focus] * journey.minutes).toInt()
        Words(if (after == 0) "As you set out" else "After $after min", Tide.type.label, Modifier.padding(top = if (low) 6.dp else 14.dp), b.ink)
        Words(journey.now.cleanTitle, Tide.type.page, Modifier.padding(top = 1.dp), Color.White)
        Words(journey.now.artist, Tide.type.body, Modifier.padding(top = 1.dp, bottom = if (low) 6.dp else 12.dp), Color.White.copy(alpha = .9f))
        Buttons()
    }
}
