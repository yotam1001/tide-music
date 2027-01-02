package tide.ui.tale

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.FirstBaseline
import androidx.compose.ui.layout.LastBaseline
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.min
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import tide.model.Track
import tide.ui.DarkSystemBars
import tide.ui.card.Mark
import tide.ui.card.PosterPicture
import tide.ui.parts.*
import tide.ui.screens.day
import tide.ui.state.Period
import tide.ui.state.TideUi
import tide.ui.state.grouped
import tide.ui.state.hourName
import tide.ui.stats.facing
import tide.ui.stats.shortName
import tide.ui.theme.*
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin

/** "Your tide" told as a story. Lies over everything while there is a [TideUi.tale]. */
@Composable
internal fun TaleStory(ui: TideUi, modifier: Modifier = Modifier) {
    var last by remember { mutableStateOf<Tale?>(null) }
    ui.tale?.let { last = it }
    val motion = Tide.motion
    AnimatedVisibility(
        ui.tale != null, modifier,
        if (motion) fadeIn(tween(220)) else EnterTransition.None,
        if (motion) fadeOut(tween(180)) + slideOutVertically(tween(240)) { it / 8 } else ExitTransition.None,
    ) { last?.let { tale -> key(tale.period) { Told(ui, tale) } } }
}

/** How long a scene stays, in seconds. The last one stays until it is left. */
private fun lasts(scene: Scene) = when (scene) { is Opening -> 4.5f; is Amount -> 6f; is Star -> 7f; is Five -> 7.5f; is HighWater -> 6.5f; is Ending -> 3f }
/** A moment at which everything in a scene has come to rest. */
private const val AT_REST = 60f
private val Arrive = CubicBezierEasing(.16f, 1f, .3f, 1f)

/** How far something has come that sets out [at] seconds into a scene. */
private fun since(time: Float, at: Float, takes: Float = .7f) = Arrive.transform(((time - at) / takes).coerceIn(0f, 1f))

private fun Modifier.arrives(time: () -> Float, at: Float, from: Dp = 28.dp) = graphicsLayer { val part = since(time(), at); alpha = (part * 1.4f).coerceAtMost(1f); translationY = (1 - part) * from.toPx() }

@Composable
private fun Told(ui: TideUi, tale: Tale) {
    val scenes = tale.scenes
    val motion = Tide.motion
    var index by remember { mutableStateOf(tale.start) }
    val at = index.coerceAtMost(scenes.lastIndex)
    val scene = scenes[at]
    val time = remember { mutableFloatStateOf(0f) }
    var held by remember { mutableStateOf(false) }
    // The scene that is being left, whether the next one comes in over it, and how far the water is.
    var leaving by remember { mutableStateOf<Int?>(null) }
    var forward by remember { mutableStateOf(true) }
    var flood by remember { mutableFloatStateOf(1f) }
    // Where the scene that is being left stood, so that nothing in it jumps on its way out.
    var leftAt by remember { mutableFloatStateOf(0f) }
    var flooding by remember { mutableStateOf<Job?>(null) }
    val scope = rememberCoroutineScope()
    fun go(to: Int) {
        if (to > scenes.lastIndex) return
        if (to < 0) { if (motion) time.floatValue = 0f; return }
        val from = index.coerceAtMost(scenes.lastIndex)
        leftAt = time.floatValue
        forward = to > from; index = to
        if (!motion) return
        // All in one go, or the new scene would show whole for a frame.
        time.floatValue = 0f; leaving = from; flood = 0f
        flooding?.cancel()
        flooding = scope.launch { Animatable(0f).animateTo(1f, tween(760, easing = FastOutSlowInEasing)) { flood = value }; leaving = null }
    }
    // Someone who has it read out, or works it with switches, needs longer; the phone knows how much.
    val patience = LocalAccessibilityManager.current
    val long = remember(scene) { (lasts(scene) * 1000).toLong().let { patience?.calculateRecommendedTimeoutMillis(it, true, true, true) ?: it } / 1000f }
    LaunchedEffect(at, motion, long) {
        if (!motion) { time.floatValue = AT_REST; return@LaunchedEffect }
        var before = 0L
        while (time.floatValue < long) withFrameNanos { now ->
            // A frame that took long is not skipped over.
            if (before != 0L && !held) time.floatValue += ((now - before) / 1e9f).coerceAtMost(.05f)
            before = now
        }
        if (at < scenes.lastIndex) go(at + 1)
    }

    val colour = rememberArtColor(scene.cover)
    val palette = remember(colour) { playerPalette(colour) }
    val picture = rememberGraphicsLayer()
    var sending by remember { mutableStateOf(false) }
    val mirrored = LocalLayoutDirection.current == LayoutDirection.Rtl
    DarkSystemBars(true)
    CompositionLocalProvider(LocalPalette provides palette, LocalContentColor provides palette.text) {
        BoxWithConstraints(
            Modifier.fillMaxSize().background(Color(0xFF0E0A0C)).clipToBounds()
                .semantics { paneTitle = "Your tide"; customActions = listOf(CustomAccessibilityAction("Next") { go(at + 1); true }, CustomAccessibilityAction("Back") { go(at - 1); true }) }
                .pointerInput(scenes.size, mirrored) {
                    detectTapGestures(
                        onPress = { held = true; try { tryAwaitRelease() } finally { held = false } },
                        // A long press only holds the scene still.
                        onLongPress = { },
                        onTap = { val part = if (mirrored) 1 - it.x / size.width else it.x / size.width; go(index.coerceAtMost(scenes.lastIndex) + if (part < .3f) -1 else 1) },
                    )
                }
                .pointerInput(Unit) { var down = 0f; detectVerticalDragGestures({ down = 0f }, { if (down > 90.dp.toPx()) ui.tale = null }) { _, by -> down += by } },
        ) {
            val room = Room(maxWidth, maxHeight, screenInsets())
            Box(Modifier.fillMaxSize().drawWithContent { picture.record { this@drawWithContent.drawContent() }; drawLayer(picture) }) {
                // The one on top comes last: the next scene floods in, and on the way back the old one ebbs away.
                val order = listOfNotNull(leaving.takeIf { forward && it != at }, at, leaving.takeIf { !forward && it != at })
                for (i in order) key(i) {
                    val over = leaving != null && (i == at) == forward
                    Box(Modifier.fillMaxSize().then(if (over) Modifier.flooded { if (forward) flood else 1 - flood } else Modifier)) {
                        SceneOf(ui, tale, scenes[i], room, i, if (i == at) ({ time.floatValue }) else ({ leftAt }))
                    }
                }
            }
            Column(Modifier.fillMaxWidth().padding(top = room.bars.calculateTopPadding() + 8.dp).padding(horizontal = 12.dp)) {
                Canvas(Modifier.fillMaxWidth().height(3.dp).clearAndSetSemantics { }) {
                    val gap = 4.dp.toPx(); val wide = (size.width - gap * (scenes.size - 1)) / scenes.size; val round = CornerRadius(size.height / 2)
                    scenes.indices.forEach { i ->
                        val x = (wide + gap) * if (mirrored) scenes.lastIndex - i else i
                        drawRoundRect(Color.White.copy(alpha = .34f), Offset(x, 0f), Size(wide, size.height), round)
                        val done = if (i < at) 1f else if (i > at) 0f else (time.floatValue / long).coerceIn(0f, 1f)
                        if (done > 0f) drawRoundRect(Color.White, Offset(if (mirrored) x + wide * (1 - done) else x, 0f), Size(wide * done, size.height), round)
                    }
                }
                Row(Modifier.fillMaxWidth().padding(top = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                    Words("Your tide", Tide.type.card, Modifier.weight(1f).padding(start = 8.dp).semantics { heading() }, Color.White)
                    CompositionLocalProvider(LocalOverPhoto provides true) {
                        if (scene !is Ending && scene !is Opening) IconAction(Icons.Share, "Share this", tint = Color.White, glyph = 20.dp, enabled = !sending) {
                            sending = true; held = true
                            ui.act("Couldn't make the picture") { try { ui.graph.platform.sharePicture(picture.toImageBitmap()) } finally { sending = false; held = false } }
                        }
                        IconAction(Icons.Close, "Close the story", tint = Color.White) { ui.tale = null }
                    }
                }
            }
        }
    }
}

/** The screen a scene has. [unit] is what its large things are measured by, so they fit a small phone and a wide one. */
private class Room(val wide: Dp, val high: Dp, val bars: PaddingValues) {
    val unit = min(wide, high * .52f)
    val top = bars.calculateTopPadding() + 72.dp
    val foot = bars.calculateBottomPadding() + 64.dp
    val side = 24.dp
    /** A line of words doesn't get wider than a tablet can be read. */
    val inner = min(wide, 620.dp)
}

/** A cover's colour, made deep enough for white words; without one, a colour of Tide's own. */
private fun ground(art: Color?, number: Int): Color {
    var ground = art?.takeIf { !it.plain } ?: listOf(Color(0xFF9C2F52), Color(0xFF146B66), Color(0xFF6B45B0), Color(0xFFA8502F), Color(0xFF2C58A8))[number % 5]
    // A dull cover's colour is too tired for a whole screen.
    val grey = (ground.red + ground.green + ground.blue) / 3
    val strength = (.30f / (maxOf(ground.red, ground.green, ground.blue) - minOf(ground.red, ground.green, ground.blue))).coerceIn(1f, 2.2f)
    fun louder(part: Float) = (grey + (part - grey) * strength).coerceIn(0f, 1f)
    ground = Color(louder(ground.red), louder(ground.green), louder(ground.blue))
    while (ground.luminance() > .13f) ground = ground.mix(Color.Black, .92f)
    // And never so dark that the colour is gone.
    while (ground.luminance() < .035f) ground = ground.mix(Color.White, .94f)
    return ground
}

/** The edge of the water at [level] of the height, counted from below. */
private fun DrawScope.edge(level: Float, turn: Float, swell: Float): Path = Path().apply {
    val y = size.height * (1 - level)
    fun at(x: Float) = y + swell * (sin((x * 1.15f + turn) * 2 * PI.toFloat()) * .7f + sin((x * 2.1f - turn * 1.6f) * 2 * PI.toFloat()) * .3f)
    moveTo(0f, at(0f)); for (i in 1..36) lineTo(size.width * i / 36f, at(i / 36f))
}

/** Lets in only what lies under water that rises with [part], with Tide's contour lines at its edge. */
private fun Modifier.flooded(part: () -> Float) = drawWithContent {
    val now = part()
    if (now >= 1f) { drawContent(); return@drawWithContent }
    if (now <= 0f) return@drawWithContent
    val swell = 34.dp.toPx()
    // From wholly under the screen to wholly over it.
    val level = -swell / size.height + now * (1 + 2.6f * swell / size.height)
    val edge = edge(level, now * .8f, swell)
    val inside = Path().apply { addPath(edge); lineTo(size.width, size.height); lineTo(0f, size.height); close() }
    clipPath(inside) { this@drawWithContent.drawContent() }
    for (i in 0..4) drawPath(edge(level + i * .012f, now * .8f + i * .03f, swell), Color.White.copy(alpha = .8f - i * .16f), style = Stroke((if (i == 0) 2.5f else 1.2f).dp.toPx()))
}

/** Water standing at [level], swaying with [time]. */
private fun DrawScope.water(level: Float, time: Float, ink: Color) {
    if (level <= 0f) return
    val sway = if (time >= AT_REST) .3f else time * .09f
    val swell = 16.dp.toPx()
    val top = edge(level, sway, swell)
    drawPath(Path().apply { addPath(top); lineTo(size.width, size.height); lineTo(0f, size.height); close() }, Brush.verticalGradient(listOf(ink.copy(alpha = .46f), ink.copy(alpha = .10f)), startY = size.height * (1 - level)))
    for (i in 0..8) drawPath(edge(level * (1 - i * .095f), sway + i * .045f, swell * (1 - i * .07f)), ink.copy(alpha = .9f - i * .09f), style = Stroke((if (i == 0) 3f else 1.1f).dp.toPx()))
}

@Composable
private fun SceneOf(ui: TideUi, tale: Tale, scene: Scene, room: Room, number: Int, time: () -> Float) {
    val art = rememberArtColor(scene.cover)
    val ground = remember(art, number) { ground(art, number) }
    val ink = ground.mix(Color.White, .48f)
    Box(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(ground.mix(Color.White, .93f), ground.mix(Color.Black, .74f)))), Alignment.BottomCenter) {
        when (scene) {
            is Opening -> OpeningScene(ui, tale, scene, room, ground, ink, time)
            is Amount -> AmountScene(scene, room, ink, time)
            is Star -> StarScene(ui, scene, room, ground, ink, time)
            is Five -> FiveScene(ui, scene, room, ink, time)
            is HighWater -> HighWaterScene(scene, room, ground, time)
            is Ending -> EndingScene(ui, scene, room, time)
        }
        // Whoever gets a picture of a scene should know where it is from.
        if (scene !is Ending) Box(Modifier.width(room.inner).padding(horizontal = room.side).padding(bottom = room.bars.calculateBottomPadding() + 18.dp).clearAndSetSemantics { }) { Mark() }
    }
}

/** Cuts off the air a font keeps over its capitals and under its baseline, which at these sizes is as high as a line of words. */
private fun Modifier.tight(size: androidx.compose.ui.unit.TextUnit, under: Float = .26f) = layout { text, limits ->
    val placed = text.measure(limits)
    val em = size.toPx()
    val top = (placed[FirstBaseline] - em * .78f).roundToInt()
    val high = (placed[LastBaseline] + em * under).roundToInt() - top
    layout(placed.width, high) { placed.place(0, -top) }
}

/** Words as large as [wide] allows, and not larger than [most]. */
@Composable
private fun Loud(text: String, wide: Dp, most: Dp, modifier: Modifier = Modifier, lines: Int = 1, color: Color = Color.White) {
    // Measured and not guessed, so that no word is ever broken.
    val measure = rememberTextMeasurer()
    val style = Tide.type.hero.copy(letterSpacing = (-.03f).em)
    val size = with(LocalDensity.current) {
        val (part, whole) = remember(text, lines, style, this) {
            val trial = style.copy(fontSize = 100.dp.toSp())
            fun wide(words: String) = measure.measure(words, trial, maxLines = 1, softWrap = false).size.width / 100.dp.toPx()
            if (lines == 1) wide(text) to 0f else text.split(" ").maxOf(::wide) to wide(text)
        }
        // A long name also has to fit its lines, with some room lost where they break.
        min(most, wide * .985f / maxOf(part, whole / lines * 1.18f, .1f)).toSp()
    }
    Text(text, modifier.tight(size), color, style = Tide.type.hero.copy(fontSize = size, lineHeight = size * 1.02f, letterSpacing = (-.03f).em), maxLines = lines, softWrap = lines > 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
}

@Composable
private fun OpeningScene(ui: TideUi, tale: Tale, scene: Opening, room: Room, ground: Color, ink: Color, time: () -> Float) {
    // What was played, drifting by.
    val side = room.unit * .40f
    Box(Modifier.fillMaxSize().clearAndSetSemantics { }.drawWithContent {
        drawContent()
        drawRect(Brush.verticalGradient(0f to Color.Black.copy(alpha = .42f), .16f to Color.Black.copy(alpha = .10f), .30f to ground.copy(alpha = .12f), .60f to ground.copy(alpha = .90f), .74f to ground))
    }.graphicsLayer { rotationZ = -11f; scaleX = 1.22f; scaleY = 1.22f }, Alignment.TopCenter) {
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.wrapContentWidth(unbounded = true)) {
            val columns = if (room.wide > 700.dp) 6 else 3
            if (scene.covers.isNotEmpty()) repeat(columns) { column ->
                Column(Modifier.wrapContentHeight(Alignment.Top, unbounded = true).graphicsLayer { translationY = (time().coerceAtMost(9f) * (if (column % 2 == 0) -13f else 13f) - if (column % 2 == 0) 20f else 110f).dp.toPx() }, Arrangement.spacedBy(10.dp)) {
                    repeat(5) { row -> val url = scene.covers[(column + row * columns) % scene.covers.size]; Art(url, url, Cover.Song, side, shape = RoundedCornerShape(12.dp)) }
                }
            }
        }
    }
    Canvas(Modifier.fillMaxWidth().height(room.high * .17f)) { water(.62f * since(time(), .5f, 1.6f), time(), ink.copy(alpha = .55f)) }
    Column(Modifier.width(room.inner).padding(horizontal = room.side).padding(bottom = room.foot + 20.dp)) {
        Column(Modifier.semantics(mergeDescendants = true) { heading() }) {
            scene.lines.forEachIndexed { i, line -> Loud(line, room.inner - room.side * 2, room.unit * .36f, Modifier.arrives(time, .15f + i * .16f, 60.dp)) }
        }
        Words(scene.dates, Tide.type.card, Modifier.padding(top = 10.dp).arrives(time, .6f), Color.White.copy(alpha = .88f), lines = 2)
        if (tale.offered.size > 1) Row(Modifier.padding(top = 14.dp).arrives(time, .8f), Arrangement.spacedBy(8.dp)) {
            CompositionLocalProvider(LocalPalette provides Tide.colors.copy(accent = Color.White, onAccent = Color(0xFF151214), accentInk = Color.White)) {
                tale.offered.forEach { Chip(it.label, it == tale.period) { ui.pickTide(it) } }
            }
        }
    }
}

@Composable
private fun AmountScene(scene: Amount, room: Room, ink: Color, time: () -> Float) {
    Canvas(Modifier.fillMaxSize()) { water(.32f * since(time(), .5f, 2.2f), time(), ink) }
    Column(Modifier.fillMaxSize().wrapContentWidth().width(room.inner).padding(horizontal = room.side).padding(top = room.top + room.high * .07f).semantics(mergeDescendants = true) { contentDescription = "${scene.before} ${scene.number} ${scene.unit}. ${scene.after}" }) {
        val wide = room.inner - room.side * 2
        Words(scene.before, Tide.type.page, Modifier.arrives(time, .1f).clearAndSetSemantics { }, Color.White.copy(alpha = .90f), lines = 3)
        val whole = grouped(scene.number)
        val rising by remember(scene) { derivedStateOf { grouped((scene.number * since(time(), .6f, 1.9f)).roundToInt()) } }
        // As large as the whole number lets it be from the first digit on.
        val size = with(LocalDensity.current) { min(room.unit * .50f, wide / (whole.length * .62f)).toSp() }
        Text(rising, Modifier.padding(top = 22.dp, bottom = 4.dp).arrives(time, .5f, 50.dp).clearAndSetSemantics { }.tight(size, .10f), Color.White, style = Tide.type.hero.copy(fontSize = size, lineHeight = size * 1.02f, letterSpacing = (-.03f).em), maxLines = 1, softWrap = false)
        Loud(scene.unit, wide, room.unit * .15f, Modifier.arrives(time, .8f).clearAndSetSemantics { })
        Words(scene.after, Tide.type.section, Modifier.padding(top = 18.dp).arrives(time, 2.1f).clearAndSetSemantics { }, Color.White.copy(alpha = .90f), lines = 4)
    }
}

/** When the picture of a [StarScene] comes in. */
private const val REVEAL = 1.35f

@Composable
private fun StarScene(ui: TideUi, scene: Star, room: Room, ground: Color, ink: Color, time: () -> Float) {
    val pictured = scene.plays.isNotEmpty() || scene.artist != null
    // First only the question.
    Box(Modifier.fillMaxSize().padding(horizontal = room.side).graphicsLayer { alpha = 1 - since(time(), REVEAL, .35f); translationY = -since(time(), REVEAL, .5f) * 60.dp.toPx() }.clearAndSetSemantics { }, Alignment.Center) {
        Loud(scene.before, room.inner - room.side * 2, room.unit * .15f, Modifier.width(room.inner - room.side * 2).arrives(time, .1f, 40.dp), lines = 3)
    }
    // Covers are square, and a face is easier to find in a square as well.
    val high = minOf(room.wide * 1.14f, room.high * .66f)
    if (pictured) Box(Modifier.fillMaxSize().flooded { since(time(), REVEAL - .2f, 1.1f) }.clearAndSetSemantics { }) {
        Box(Modifier.fillMaxWidth().height(high).clipToBounds().drawWithContent {
            drawContent()
            drawRect(Brush.verticalGradient(0f to Color.Black.copy(alpha = .46f), .20f to Color.Transparent, .54f to ground.copy(alpha = 0f), .84f to ground.copy(alpha = .80f), 1f to ground))
        }.graphicsLayer { val near = 1.16f - .16f * ((time() - REVEAL) / 5f).coerceIn(0f, 1f); scaleX = near; scaleY = near }) {
            ArtFill(scene.cover?.let { if (scene.kind == Cover.Artist) facing(it) else it }, scene.name, scene.kind, maxOf(room.wide, high), ratio = room.wide / high)
        }
        Spacer(Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(room.high - high + 1.dp).background(Brush.verticalGradient(listOf(ground, ground.mix(Color.Black, .74f)))))
    } else Canvas(Modifier.fillMaxSize()) { water(.46f * since(time(), REVEAL, 1.4f), time(), ink) }
    Column(Modifier.width(room.inner).padding(horizontal = room.side).padding(bottom = room.foot + if (pictured) 10.dp else room.high * .28f)) {
        Column(Modifier.semantics(mergeDescendants = true) { contentDescription = "${scene.before} ${scene.name}. ${scene.detail}" }) {
            Words(scene.before, Tide.type.card, Modifier.arrives(time, REVEAL + .35f).clearAndSetSemantics { }, Color.White.copy(alpha = .88f))
            Loud(shortName(scene.name), room.inner - room.side * 2, room.unit * .20f, Modifier.padding(top = 4.dp).arrives(time, REVEAL + .45f, 70.dp).clearAndSetSemantics { }, lines = 3)
            Words(scene.detail, Tide.type.section, Modifier.padding(top = 8.dp).arrives(time, REVEAL + .8f).clearAndSetSemantics { }, Color.White.copy(alpha = .90f), lines = 2)
        }
        if (scene.plays.isNotEmpty()) PlayIt(ui, if (scene.kind == Cover.Artist) "Play ${shortName(scene.name)}" else if (scene.kind == Cover.Album) "Play these songs" else "Play it", scene.plays, scene.name, Modifier.arrives(time, REVEAL + 1.1f))
    }
}

/** Plays without leaving the story. */
@Composable
private fun PlayIt(ui: TideUi, label: String, songs: List<Track>, context: String, modifier: Modifier) =
    CompositionLocalProvider(LocalPalette provides Tide.colors.copy(accent = Color.White, onAccent = Color(0xFF151214))) { MainButton(label, modifier.padding(top = 16.dp), Icons.Play) { ui.play(songs, 0, context) } }

@Composable
private fun FiveScene(ui: TideUi, scene: Five, room: Room, ink: Color, time: () -> Float) {
    Canvas(Modifier.fillMaxSize()) { water(.16f * since(time(), .2f, 1.6f), time(), ink.copy(alpha = .6f)) }
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    BoxWithConstraints(Modifier.fillMaxHeight().width(room.inner).padding(horizontal = room.side).padding(top = room.top + 4.dp, bottom = room.foot)) {
        val wide = maxWidth
        // The first is half as large again as the others, and all of them fit.
        val each = ((maxHeight - 130.dp) / (scene.rows.size + .6f)).coerceIn(44.dp, 92.dp)
        Column(Modifier.fillMaxHeight(), Arrangement.Center) {
            Loud(scene.title, wide, room.unit * .115f, Modifier.arrives(time, .1f).semantics { heading() }, lines = 2)
            Spacer(Modifier.height(14.dp))
            scene.rows.forEachIndexed { i, row ->
                // From the last to the first, which keeps the others waiting a little.
                val at = .5f + (scene.rows.lastIndex - i) * .42f + if (i == 0) .45f else 0f
                val side = if (i == 0) each * 1.34f else each * .84f
                Row(
                    Modifier.fillMaxWidth().height(if (i == 0) each * 1.6f else each).graphicsLayer { val part = since(time(), at, .8f); alpha = (part * 1.5f).coerceAtMost(1f); translationX = (1 - part) * size.width * if (rtl) -.5f else .5f }
                        .semantics(mergeDescendants = true) { contentDescription = "${if (row.place != null) "Number ${row.place}, " else ""}${row.name}, ${row.detail}" },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (row.place != null) Loud("${row.place}", 200.dp, if (i == 0) each * .74f else each * .48f, Modifier.width(each * .62f).clearAndSetSemantics { })
                    val round = if (row.kind == Cover.Artist) CircleShape else RoundedCornerShape(if (i == 0) 14.dp else 9.dp)
                    Art(row.url, row.name, row.kind, side, Modifier.shadow(if (i == 0) 18.dp else 6.dp, round), round)
                    Column(Modifier.weight(1f).padding(start = 14.dp).clearAndSetSemantics { }) {
                        Words(shortName(row.name), if (i == 0) Tide.type.page else Tide.type.card, color = Color.White, lines = if (i == 0) 2 else 1)
                        Words(row.detail, if (i == 0) Tide.type.body else Tide.type.meta, color = Color.White.copy(alpha = .84f))
                    }
                }
            }
            if (scene.plays.isNotEmpty()) PlayIt(ui, "Play them all", scene.plays, scene.title, Modifier.arrives(time, 3.4f))
        }
    }
}

@Composable
private fun HighWaterScene(scene: HighWater, room: Room, ground: Color, time: () -> Float) {
    val c = Tide.colors
    Column(Modifier.fillMaxSize().wrapContentWidth().width(room.inner).padding(horizontal = room.side).padding(top = room.top + room.high * .05f).semantics(mergeDescendants = true) { }) {
        Words("High tide", Tide.type.page, Modifier.arrives(time, .1f), Color.White.copy(alpha = .90f))
        Loud(hourName(scene.peak), room.inner - room.side * 2, room.unit * .24f, Modifier.padding(top = 6.dp).arrives(time, .9f, 60.dp), lines = 3)
        Words(scene.detail, Tide.type.section, Modifier.padding(top = 10.dp).arrives(time, 1.5f), Color.White.copy(alpha = .90f), lines = 3)
    }
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
        Column(Modifier.fillMaxWidth().padding(bottom = room.foot).clearAndSetSemantics { }) {
            Canvas(Modifier.fillMaxWidth().height(room.high * .36f)) { day(scene.hours, scene.peak, c, ground, room.side, since(time(), .4f, 2f)) }
            Row(Modifier.fillMaxWidth().padding(horizontal = room.side).padding(top = 6.dp), Arrangement.SpaceBetween) { listOf("Midnight", "6", "Noon", "6", "Midnight").forEach { Words(it, Tide.type.label, color = Color.White.copy(alpha = .84f)) } }
        }
    }
}

@Composable
private fun EndingScene(ui: TideUi, scene: Ending, room: Room, time: () -> Float) {
    val layer = rememberGraphicsLayer()
    var ready by remember { mutableStateOf(false) }
    var sending by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxHeight().width(room.inner).padding(horizontal = room.side).padding(top = room.top, bottom = room.bars.calculateBottomPadding() + 10.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Loud(scene.title, room.inner - room.side * 2, room.unit * .085f, Modifier.arrives(time, .1f).semantics { heading() }, lines = 2)
        Box(Modifier.weight(1f).fillMaxWidth().padding(vertical = 12.dp).graphicsLayer { val part = since(time(), .35f, 1f); alpha = (part * 1.5f).coerceAtMost(1f); translationY = (1 - part) * size.height * .5f; rotationZ = (1 - part) * -9f }, Alignment.Center) {
            PosterPicture(ui, scene.poster, layer) { ready = it }
        }
        CompositionLocalProvider(LocalPalette provides Tide.colors.copy(accent = Color.White, onAccent = Color(0xFF151214), accentInk = Color.White)) {
            MainButton("Share picture", Modifier.fillMaxWidth().arrives(time, .9f), Icons.Share, enabled = ready && !sending) {
                sending = true
                ui.act("Couldn't make the picture") { try { ui.graph.platform.sharePicture(layer.toImageBitmap()) } finally { sending = false } }
            }
            TextAction("See all the numbers", Modifier.arrives(time, 1.1f)) { ui.tale = null }
        }
    }
}
