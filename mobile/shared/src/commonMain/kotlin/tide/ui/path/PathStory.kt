package tide.ui.path

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterExitState
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.gestures.rememberScrollableState
import androidx.compose.foundation.gestures.scrollable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.GraphicsLayerScope
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import tide.data.cleanTitle
import tide.model.Track
import tide.ui.DarkSystemBars
import tide.ui.parts.*
import tide.ui.state.Fix
import tide.ui.state.Sheet
import tide.ui.state.TideUi
import tide.ui.state.count
import tide.ui.state.length
import tide.ui.state.problem
import tide.ui.theme.*
import kotlin.math.abs
import kotlin.math.roundToInt

/** A path on the screen, or the question where it should go while there is no [to]. [unfolded] shows its songs from the start, as from the player. */
@Stable
internal class PathStage(val from: Track, val to: Track? = null, val before: PathStage? = null, private val unfolded: Boolean = false) {
    var open by mutableStateOf(unfolded)
    /** How far it is pulled down, and whether it has come in all the way. */
    val away = Slid(0f)
    var there by mutableStateOf(false)
    /** Nothing under it can be seen, so nothing under it has to be drawn. Read this while drawing. */
    val covers get() = there && away.value == 0f
    /** What back leads to: first the songs fold up again, if they were unfolded here. */
    fun back(): PathStage? = if (open && !unfolded) { open = false; this } else before
}

/** Lies over everything while there is a [TideUi.path]. */
@OptIn(androidx.compose.animation.ExperimentalAnimationApi::class)
@Composable
internal fun PathStory(ui: TideUi, modifier: Modifier = Modifier) {
    var last by remember { mutableStateOf<PathStage?>(null) }
    ui.path?.let { last = it }
    val motion = Tide.motion
    AnimatedVisibility(
        ui.path != null, modifier,
        if (motion) fadeIn(tween(220)) + slideInVertically(tween(300)) { it / 12 } else EnterTransition.None,
        if (motion) fadeOut(tween(180)) + slideOutVertically(tween(240)) { it / 8 } else ExitTransition.None,
    ) {
        val colours = remember { playerPalette(null).copy(accent = Color.White, accentInk = Color.White, onAccent = Color(0xFF151214), window = Ground) }
        DarkSystemBars(true)
        CompositionLocalProvider(LocalPalette provides colours, LocalContentColor provides Color.White) {
            // The first cover stands in the same place in both, so only what is under it changes.
            val come = transition.currentState == EnterExitState.Visible && transition.targetState == EnterExitState.Visible
            last?.let { stage -> LaunchedEffect(stage, come) { if (come && motion) delay(260); stage.there = come }; DisposableEffect(stage) { onDispose { stage.there = false } } }
            AnimatedContent(last, Modifier.semantics { paneTitle = "Path" }, { if (motion) fadeIn(tween(240)) togetherWith fadeOut(tween(240)) else EnterTransition.None togetherWith ExitTransition.None }, contentKey = { it?.from?.videoId to it?.to?.videoId }) { stage ->
                if (stage?.to != null) key(stage) { Journey(ui, stage, ui.path(stage.from, stage.to)) } else if (stage != null) WhereTo(ui, stage)
            }
        }
    }
}

internal val Ground = Color(0xFF0D0B0E)
private val Settle = spring<Float>(dampingRatio = .92f, stiffness = 260f)
private const val SEARCHING = 11
/** The part of a far out of focus cover that a band shows: its middle, so that nothing is squashed. */
private const val SLICE_FROM = 8
private const val SLICE = 9

/** One song between the two, and how much of its stripe is there yet. */
private class Band(val track: Track, val late: Boolean, start: Float) { val there = Animatable(start); var leaving by mutableStateOf(false) }

/** A name as large as its place allows, in two lines at most and without breaking a word. */
@Composable
internal fun large(text: String, wide: Dp, most: Dp): Pair<TextStyle, Float> {
    val measure = rememberTextMeasurer()
    val base = Tide.type.hero.copy(letterSpacing = (-.03f).em)
    val density = LocalDensity.current
    return remember(text, wide, most, base, density) {
        with(density) {
            val room = wide.roundToPx()
            fun style(size: Dp) = base.copy(fontSize = size.toSp(), lineHeight = (size * 1.06f).toSp())
            val size = generateSequence(most) { it * .93f }.take(14).firstOrNull { size ->
                val laid = measure.measure(text, style(size), constraints = Constraints(maxWidth = room))
                laid.lineCount <= 2 && text.split(' ').all { measure.measure(it, style(size), maxLines = 1, softWrap = false).size.width <= room }
            } ?: (most * .4f)
            val laid = measure.measure(text, style(size), maxLines = 2, constraints = Constraints(maxWidth = room))
            style(size) to laid.size.height.toFloat()
        }
    }
}

@Composable
internal fun LargeName(text: String, style: TextStyle, modifier: Modifier = Modifier) =
    Text(text, modifier, Color.White, style = style, maxLines = 2, overflow = TextOverflow.Ellipsis, textAlign = if (LocalLayoutDirection.current == LayoutDirection.Ltr) TextAlign.Left else TextAlign.Right)

/** Two songs and the way between them, folded into stripes or unfolded into names. */
@Composable
private fun Journey(ui: TideUi, stage: PathStage, model: PathModel) = BoxWithConstraints(Modifier.fillMaxSize()) {
    val motion = Tide.motion
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()
    val haptics = LocalHapticFeedback.current
    val bars = screenInsets()
    val direction = LocalLayoutDirection.current
    val rtl = direction == LayoutDirection.Rtl
    val from = model.from; val to = stage.to!!
    LaunchedEffect(model) { model.ensure() }

    // What is between the two covers: what was found, or how far the search has come from either side.
    val stops = model.stops
    val bands = remember(model) { mutableStateListOf<Band>().apply { stops?.let { all -> val mid = middle(all.size - 2); addAll(all.drop(1).dropLast(1).mapIndexed { i, stop -> Band(stop.track, i >= mid, 1f) }) } } }
    val wide = maxWidth; val highDp = maxHeight
    val stripe = with(density) { 11.dp.toPx() }
    val apart = model.missing || model.error != null
    val low = highDp < 480.dp
    val message = with(density) { minOf(230.dp, highDp * .36f).toPx() }
    val slack = remember(model) { Animatable(if (stops != null) 0f else SEARCHING * stripe) }
    LaunchedEffect(model, stops, model.near, model.far, apart) {
        val early: List<Track>; val late: List<Track>
        if (stops != null) { val all = stops.drop(1).dropLast(1).map { it.track }; val mid = middle(all.size); early = all.take(mid); late = all.drop(mid) }
        // When they don't meet, nothing of what was tried stays between them.
        else if (apart) { early = emptyList(); late = emptyList() }
        else { early = model.near.drop(1).takeLast(5); late = model.far.drop(1).takeLast(5).asReversed() }
        val wanted = early.map { it to false } + late.map { it to true }
        val ids = wanted.mapTo(HashSet()) { it.first.videoId }
        val old = bands.associateBy { it.track.videoId }
        val gone = bands.filter { it.track.videoId !in ids }.onEach { it.leaving = true }
        val next = wanted.distinctBy { it.first.videoId }.map { (track, side) -> Band(track, side, old[track.videoId]?.there?.value ?: 0f) }
        // What leaves does so at the edge it came from, while the others take its place.
        bands.clear(); bands += gone.filter { !it.late } + next + gone.filter { it.late }
        val empty = if (apart) message else if (stops != null) 0f else ((SEARCHING - next.size) * stripe).coerceAtLeast(stripe)
        if (!motion) { next.forEach { it.there.snapTo(1f) }; bands.removeAll(gone); slack.snapTo(empty); return@LaunchedEffect }
        coroutineScope {
            launch { slack.animateTo(empty, Settle) }
            gone.forEach { launch { it.there.animateTo(0f, tween(260)) } }
            next.forEachIndexed { i, band -> launch { if (band.there.value < 1f) { delay(minOf(i, next.lastIndex - i) * 55L); band.there.animateTo(1f, spring(.78f, 220f)) } } }
        }
        bands.removeAll(gone)
    }
    val settled = bands.count { !it.leaving }

    // Names, at the size they have folded and the one they shrink to.
    val side = maxOf(24.dp, bars.calculateStartPadding(direction), bars.calculateEndPadding(direction))
    val inner = minOf(wide - side * 2, 720.dp)
    val most = minOf(46.dp, highDp * .072f).coerceAtLeast(24.dp)
    val (nameA, tallA) = large(from.cleanTitle, inner, most); val (nameB, tallB) = large(to.cleanTitle, inner, most)
    val small = with(density) { 28.dp.toPx() }
    fun shrunk(style: TextStyle) = with(density) { (small / style.fontSize.toPx()).coerceAtMost(1f) }
    val scaleA = shrunk(nameA); val scaleB = shrunk(nameB)
    val line = with(density) { (Tide.type.body.lineHeight.toPx()) }
    val folds = with(density) {
        val least = maxOf(42.dp.toPx(), Tide.type.section.lineHeight.toPx() + 14.dp.toPx())
        val head = (bars.calculateTopPadding().toPx() + tallA * scaleA + line + 34.dp.toPx()).coerceAtLeast(highDp.toPx() * .15f)
        val foot = bars.calculateBottomPadding().toPx() + tallB * scaleB + line + 18.dp.toPx() + 84.dp.toPx()
        // On a low screen the covers give way further, or nothing would be left for the songs.
        val squeeze = ((highDp.toPx() - least * 2.5f) / (head + foot)).coerceAtMost(1f)
        Folds(highDp.toPx(), stripe, least, 64.dp.toPx(), head * squeeze, foot * squeeze, settled)
    }

    // Asked once and not watched: what opens and closes it must not make the whole screen anew just as it begins to move.
    val begun = remember(stage) { Snapshot.withoutReadObservation { stage.open } }
    val fold = remember(stage) { Slid(if (begun) 1f else 0f) }
    val scrolled = remember(stage) { mutableFloatStateOf(0f) }
    val away = stage.away
    // Where the fold is on its way to.
    var aim by remember(stage) { mutableStateOf(begun) }
    // What can be pressed changes when the movement has come to an end, and not in its first frame.
    var opened by remember(stage) { mutableStateOf(begun) }
    LaunchedEffect(stage) { snapshotFlow { if (fold.value >= 1f) true else if (fold.value <= 0f) false else null }.collect { if (it != null) opened = it } }
    fun settle(open: Boolean, speed: Float = 0f) {
        if (open != stage.open) haptics.performHapticFeedback(HapticFeedbackType.SegmentTick)
        stage.open = open; aim = open
        val end = if (open) 1f else 0f
        scope.launch { if (motion) fold.to(end, Settle, speed) else fold.put(end); if (fold.value == 0f) scrolled.floatValue = 0f }
    }
    // Back, or the player, opened or closed it.
    LaunchedEffect(stage) { snapshotFlow { stage.open }.collect { if (aim != it) settle(it) } }
    val there = { var sum = 0f; for (band in bands) sum += band.there.value; sum }
    val upper = { folds.top(fold.value, there(), slack.value) }
    val lower = { folds.bottom(fold.value, there(), slack.value) }
    val able = stops != null && settled > 0

    // One finger for everything: the stripes unfold and fold with it, and anywhere else a pull down puts the screen away.
    val pull = remember(stage) { object { var folding = false; var sign = 0f; var begun = 0f; var far = 0f } }
    val finger = rememberDraggableState { by ->
        if (pull.folding) {
            if (pull.sign == 0f) pull.sign = if (by < 0) -1f else 1f
            pull.far += by * pull.sign
            val part = pull.far / folds.travel
            val now = (if (pull.begun > .5f) pull.begun - part else pull.begun + part).coerceIn(0f, 1f)
            fold.put(now)
        } else away.put((away.value + by).coerceAtLeast(0f))
    }
    Box(
        Modifier.fillMaxSize().graphicsLayer { translationY = away.value; clip = away.value > 0f; shape = androidx.compose.foundation.shape.RoundedCornerShape(28.dp) }.background(Ground)
            .draggable(
                finger, Orientation.Vertical,
                onDragStarted = { at ->
                    val near = 26.dp.toPx(density.density)
                    pull.folding = able && (stage.open || fold.value > .02f || at.y in upper() - near..lower() + near)
                    pull.sign = 0f; pull.far = 0f; pull.begun = fold.value
                },
                onDragStopped = { speed ->
                    if (pull.folding) {
                        // Towards unfolding is ahead, whichever way the finger went.
                        val ahead = (if (pull.begun > .5f) -speed else speed) * pull.sign / folds.travel
                        settle(if (abs(ahead) > 1.1f) ahead > 0 else fold.value > if (pull.begun > .5f) .75f else .25f, ahead)
                    } else if (away.value > folds.high * .22f || speed > 1400f) ui.path = null
                    else scope.launch { if (motion) away.to(0f, Settle, speed) else away.put(0f) }
                },
            ),
    ) {
        // Everything below is drawn once and then only moved: while it unfolds, no picture, text or gradient is made again.
        // Dark under the two names only as far as each cover needs it.
        val needA = rememberNeed(from.artworkUrl, 12..21); val needB = rememberNeed(to.artworkUrl, 0..8)
        val tallTop = highDp * .50f; val tallBottom = highDp * .68f
        // The first cover ends at its edge, or the dimmed bands would let it through. As it gives way it moves at half the speed of that edge.
        Box(Modifier.fillMaxWidth().height(tallTop).graphicsLayer { translationY = upper() - size.height; clip = true }) {
            Box(Modifier.fillMaxSize().graphicsLayer { translationY = ((size.height - upper()) * .58f).coerceAtLeast(0f) }) { ArtFill(from.artworkUrl, from.album.ifEmpty { from.title }, Cover.Song, maxOf(wide, tallTop), ratio = 1f) }
            Shade(with(density) { ((tallA + line) * 1.35f).toDp() } + 80.dp, Modifier.align(Alignment.BottomCenter)) { Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = needA * .8f), Color.Black.copy(alpha = needA))) }
        }
        Shade(84.dp, Modifier) { Brush.verticalGradient(listOf(Color.Black.copy(alpha = .34f), Color.Transparent)) }
        Bands(bands, folds, { fold.value }, upper, { slack.value }, there, { scrolled.floatValue }, side, inner, rtl)
        // And the last one in front, its upper edge cutting off the bands.
        val rest = remember(folds, density) { folds.high * .468f + settled * stripe / 2 }
        Box(Modifier.fillMaxWidth().height(tallBottom).graphicsLayer { translationY = lower(); clip = true }) {
            Box(Modifier.fillMaxWidth().height(highDp * .56f).graphicsLayer { translationY = ((rest - lower()) * .42f).coerceAtMost(0f) }) { ArtFill(to.artworkUrl, to.album.ifEmpty { to.title }, Cover.Song, maxOf(wide, highDp * .56f), ratio = 1f) }
            Shade(with(density) { ((tallB + line) * 1.5f).toDp() } + 60.dp, Modifier) { Brush.verticalGradient(0f to Color.Black.copy(alpha = needB), .55f to Color.Black.copy(alpha = needB * .8f), 1f to Color.Transparent) }
        }
        Shade(minOf(130.dp, with(density) { (folds.high - folds.openBottom).toDp() }), Modifier.align(Alignment.BottomCenter)) { Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = .46f))) }

        // A name that changes its size is a picture of itself meanwhile: written at every size, each letter would be made again in every frame.
        fun GraphicsLayerScope.named(scale: Float, origin: Float) { val s = between(1f, scale, fold.value); scaleX = s; scaleY = s; val edge = Margin.toPx(); transformOrigin = TransformOrigin((if (rtl) size.width - edge else edge) / size.width, (if (origin > 0f) size.height - edge else edge) / size.height); compositingStrategy = if (fold.value > 0f && fold.value < 1f) CompositingStrategy.Offscreen else CompositingStrategy.Auto }
        Column(Modifier.padding(horizontal = side).widthIn(max = inner).graphicsLayer { translationY = upper() - size.height - 20.dp.toPx() }.semantics(mergeDescendants = true) { heading(); contentDescription = "From ${from.cleanTitle}, ${from.artist}" }) {
            LargeName(from.cleanTitle, nameA, Modifier.clearAndSetSemantics { }.margined { named(scaleA, 1f) })
            Words(from.artist, Tide.type.body, Modifier.padding(top = 3.dp).clearAndSetSemantics { }, Color.White.copy(alpha = .88f))
        }
        Column(Modifier.padding(horizontal = side).widthIn(max = inner).graphicsLayer { translationY = lower() + 18.dp.toPx() }.semantics(mergeDescendants = true) { heading(); contentDescription = "To ${to.cleanTitle}, ${to.artist}" }) {
            LargeName(to.cleanTitle, nameB, Modifier.clearAndSetSemantics { }.margined { named(scaleB, 0f) })
            Words(to.artist, Tide.type.body, Modifier.padding(top = 3.dp).graphicsLayer { translationY = -tallB * (1f - between(1f, scaleB, fold.value)) }.clearAndSetSemantics { }, Color.White.copy(alpha = .88f))
        }

        // What can be pressed has nothing to draw. Folded, all the stripes are one button.
        if (able && !opened) Box(
            Modifier.fillMaxWidth().height(with(density) { (settled * stripe).toDp() } + 20.dp).graphicsLayer { translationY = upper() - 10.dp.toPx() }
                .clickable(remember { MutableInteractionSource() }, null, role = Role.Button) { settle(true) }.semantics { contentDescription = "Show the ${count(settled, "song")} between" },
        )
        val now by ui.now.collectAsState()
        val lit = if (rememberTravel(ui) != null) now.track?.videoId else null
        val roll = rememberScrollableState { by -> val before = scrolled.floatValue; scrolled.floatValue = (before - by).coerceIn(0f, folds.spare); before - scrolled.floatValue }
        if (opened && able) Box(Modifier.fillMaxSize().then(if (folds.spare > 0f) Modifier.scrollable(roll, Orientation.Vertical) else Modifier)) {
            bands.toList().forEach { band -> if (!band.leaving) key(band.track.videoId) {
                val number = model.songs.indexOfFirst { it.videoId == band.track.videoId } + 1
                val on = band.track.videoId == lit
                Box(
                    Modifier.fillMaxWidth().height(with(density) { folds.band.toDp() }).graphicsLayer { translationY = bands.edgeOf(band, folds, fold.value, there(), slack.value, scrolled.floatValue) }
                        .tap({ travel(ui, model, number - 1) }, { ui.sheet = Sheet.Song(band.track) }, "Play from here")
                        .semantics(mergeDescendants = true) { contentDescription = "Song $number of ${model.songs.size}, ${band.track.cleanTitle}, ${band.track.artist}"; if (on) stateDescription = if (now.playing) "Playing" else "Paused" },
                    Alignment.CenterEnd,
                ) { if (on) LevelBars(now.playing, 22.dp, Color.White, Modifier.padding(end = side).graphicsLayer { alpha = ((fold.value - .6f) / .4f).coerceIn(0f, 1f); compositingStrategy = CompositingStrategy.ModulateAlpha }) }
            } }
        }
        // Unfolded, what is left of either cover folds the songs up again.
        if (opened && able) for (above in listOf(true, false)) Box(
            Modifier.align(if (above) Alignment.TopCenter else Alignment.BottomCenter).fillMaxWidth().height(with(density) { (if (above) folds.openTop else folds.high - folds.openBottom).toDp() })
                .clickable(remember { MutableInteractionSource() }, null, onClickLabel = "Fold the songs") { settle(false) }.then(if (above) Modifier.semantics { contentDescription = "Fold the songs" } else Modifier.clearAndSetSemantics { }),
        )
        if (apart) Box(Modifier.fillMaxWidth().height(with(density) { message.toDp() }).graphicsLayer { translationY = upper(); alpha = ((lower() - upper()) / size.height * 3f - 2f).coerceIn(0f, 1f) }.semantics { liveRegion = LiveRegionMode.Polite }, Alignment.Center) {
            val error = model.error
            if (error != null) {
                ComesBack(error) { model.look(false) }
                val what = problem(error)
                Column(Modifier.padding(horizontal = side), horizontalAlignment = Alignment.CenterHorizontally) {
                    Words(what.title, Tide.type.hero, Modifier.semantics { heading() }, lines = 2, align = TextAlign.Center)
                    if (!low) Words(what.body, Tide.type.body, Modifier.padding(top = 6.dp).widthIn(max = 360.dp), Color.White.copy(alpha = .8f), lines = 3, align = TextAlign.Center)
                    if (what.fix == Fix.SignIn) MainButton("Sign in", Modifier.padding(top = 14.dp)) { ui.signIn() } else MainButton("Try again", Modifier.padding(top = 14.dp)) { model.look(false) }
                }
            } else Column(Modifier.padding(horizontal = side), horizontalAlignment = Alignment.CenterHorizontally) {
                Words("These two don't meet", Tide.type.hero, Modifier.semantics { heading() }, lines = 2, align = TextAlign.Center)
                FlowRow(Modifier.padding(top = 18.dp), Arrangement.spacedBy(10.dp, Alignment.CenterHorizontally), Arrangement.spacedBy(8.dp)) { MainButton("Look again") { model.look(another = true) }; QuietButton("Pick another song") { ui.path = PathStage(from) } }
            }
        }

        // On a phone lying on its side there is no height for it under the name, so it stands beside it.
        Row(Modifier.align(Alignment.BottomEnd).fillMaxWidth(if (low) .5f else 1f).padding(start = if (low) 0.dp else side, end = side - 12.dp, bottom = bars.calculateBottomPadding() + 16.dp).heightIn(min = 50.dp), verticalAlignment = Alignment.CenterVertically) {
            if (stops != null) {
                val now by ui.now.collectAsState()
                val here = rememberTravel(ui)?.map { it.videoId } == model.songs.map { it.videoId }
                MainButton(if (here && now.playing) "Pause" else "Play", icon = if (here && now.playing) Icons.Pause else Icons.Play) { if (here) ui.player.togglePlay() else travel(ui, model, 0) }
                val before = remember { mutableFloatStateOf(0f) }
                val minutes = length(stops.sumOf { it.track.durationSeconds ?: 210 })
                // These words are English, and keep their order in every language.
                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) { Row(Modifier.weight(1f).padding(horizontal = 18.dp).semantics(mergeDescendants = true) { }, if (rtl) Arrangement.End else Arrangement.Start) {
                    Words("${count(stops.size, "song")},", Tide.type.strong, Modifier.onSizeChanged { before.floatValue = it.width.toFloat() + 4.dp.toPx(density.density) }.graphicsLayer { alpha = (1f - fold.value * 5f).coerceIn(0f, 1f); compositingStrategy = CompositingStrategy.ModulateAlpha }, Color.White)
                    Words(minutes, Tide.type.strong, Modifier.padding(start = 4.dp).graphicsLayer { translationX = if (rtl) 0f else -before.floatValue * ((fold.value - .2f) / .8f).coerceIn(0f, 1f) }, Color.White)
                } }
                IconAction(Icons.More, "More for this path", tint = Color.White) { ui.sheet = Sheet.OfPath(from, to) }
            } else if (!apart) {
                LevelBars(true, 20.dp, Color.White)
                Words("Looking for the songs between", Tide.type.strong, Modifier.padding(start = 12.dp).semantics { liveRegion = LiveRegionMode.Polite }, Color.White)
            }
        }
        CompositionLocalProvider(LocalOverPhoto provides true) { IconAction(Icons.Close, "Close the path", Modifier.align(Alignment.TopEnd).padding(top = bars.calculateTopPadding() + 8.dp, end = side - 12.dp), Color.White) { ui.path = null } }
    }
}

private fun Dp.toPx(density: Float) = value * density
/** Where the ones from the beginning end and the ones from the other side begin. */
private fun middle(count: Int) = (count + 1) / 2

private val Margin = 12.dp

/** A layer with a margin that takes no room: as a picture, a name would lose the tails of its letters, which reach out of their line. */
private fun Modifier.margined(layer: GraphicsLayerScope.() -> Unit) = layout { text, limits ->
    val edge = Margin.roundToPx()
    val placed = text.measure(limits.copy(minWidth = 0, minHeight = 0, maxWidth = if (limits.hasBoundedWidth) limits.maxWidth + 2 * edge else limits.maxWidth))
    layout(placed.width - 2 * edge, placed.height - 2 * edge) { placed.place(-edge, -edge) }
}.graphicsLayer(layer).padding(Margin)

/** Darkness that is made once and then only moved. */
@Composable
private fun Shade(tall: Dp, modifier: Modifier, brush: () -> Brush) = Spacer(modifier.fillMaxWidth().height(tall).drawWithCache { val made = brush(); onDrawBehind { drawRect(made) } })

/** How dark a cover has to be made where a name lies on it, over these [rows] of its far out of focus copy. Never nothing: what is out of focus hides its light lines. */
@Composable
internal fun rememberNeed(url: String?, rows: IntRange): Float {
    val soft = rememberSoftArt(url)
    return remember(soft) { if (soft == null) .5f else (dimFor(soft.rows(rows)) + .14f).coerceIn(.30f, .68f) }
}

private fun ImageBitmap.rows(rows: IntRange): List<Color> { val map = toPixelMap(); return rows.filter { it < height }.flatMap { y -> (0 until width).map { map[it, y] } } }

/** The upper edge of [band]. Asked while drawing, when there may already be fewer than a moment ago: so it is looked for, and never counted on. */
private fun List<Band>.edgeOf(band: Band, folds: Folds, part: Float, there: Float, slack: Float, scrolled: Float): Float {
    var before = 0f
    for (one in this) { if (one.track.videoId == band.track.videoId) break; before += one.there.value }
    return folds.edge(part, before, there, slack, band.late, scrolled)
}

/** What a band is filled with, ready to be stretched: a few hundred pixels, richer than the cover. And how much white letters need it dimmed. */
private class Filling(val picture: ImageBitmap, val dim: Float)

private fun filling(soft: ImageBitmap): Filling {
    val map = soft.toPixelMap()
    val all = List(SLICE * soft.width) { i -> map[i % soft.width, SLICE_FROM + i / soft.width].let { c ->
        val grey = .213f * c.red + .715f * c.green + .072f * c.blue
        fun rich(v: Float) = (grey + (v - grey) * 1.28f).coerceIn(0f, 1f)
        Color(rich(c.red), rich(c.green), rich(c.blue))
    } }
    val picture = ImageBitmap(soft.width, SLICE); val canvas = Canvas(picture); val paint = Paint()
    all.forEachIndexed { i, colour -> paint.color = colour; val x = (i % soft.width).toFloat(); val y = (i / soft.width).toFloat(); canvas.drawRect(x, y, x + 1, y + 1, paint) }
    return Filling(picture, dimFor(all))
}

/** A song's picture and its name, made once when it comes in. */
private class Painted(val band: Band, val filling: Filling?, val plain: Brush, val name: TextLayoutResult)

/**
 * All the songs on one canvas. In a frame that is one small picture stretched and one ready line of text for each of
 * them, with no layer of their own: a name comes out of the middle as soon as its band is high enough to hold it.
 */
@Composable
private fun Bands(bands: List<Band>, folds: Folds, part: () -> Float, upper: () -> Float, slack: () -> Float, there: () -> Float, scrolled: () -> Float, side: Dp, inner: Dp, rtl: Boolean) {
    val measure = rememberTextMeasurer(0)
    val style = Tide.type.section
    val room = with(LocalDensity.current) { (inner - 34.dp).roundToPx() }
    val all = bands.toList().map { band -> key(band.track.videoId) {
        val soft = rememberSoftArt(band.track.artworkUrl)
        val filling = remember(soft) { soft?.let(::filling) }
        val plain = remember { ArtGradients[stableSeed(band.track.album.ifEmpty { band.track.title }) % ArtGradients.size].let { Brush.horizontalGradient(listOf(it.first, it.second)) } }
        val name = remember(style, room, measure) { measure.measure(band.track.cleanTitle, style, TextOverflow.Ellipsis, maxLines = 1, constraints = Constraints(maxWidth = room)) }
        remember(band, filling, name) { Painted(band, filling, plain, name) }
    } }
    val edgeAt = with(LocalDensity.current) { side.toPx() }
    Canvas(Modifier.fillMaxSize()) {
        val now = part(); val sum = there(); val empty = slack(); val gone = scrolled()
        // Only bands that are scrolled can come under the first cover.
        clipRect(top = if (gone > 0f) upper() else 0f) {
            for (one in all) {
                val tall = folds.tall(now, one.band.there.value)
                if (tall < .5f) continue
                val top = bands.edgeOf(one.band, folds, now, sum, empty, gone)
                if (top > size.height || top + tall < 0f) continue
                // From one whole pixel to the next band's, so that no line of the ground shows between them.
                val from = top.roundToInt(); val high = (top + tall).roundToInt() - from
                val filling = one.filling
                if (filling != null) drawImage(filling.picture, dstOffset = IntOffset(0, from), dstSize = IntSize(size.width.roundToInt() + 1, high), alpha = 1f - filling.dim * now, filterQuality = FilterQuality.Medium)
                else drawRect(one.plain, Offset(0f, from.toFloat()), Size(size.width, high.toFloat()))
                val letters = one.name.size.height
                val seen = ((tall - letters) / ((folds.band - letters) * .55f).coerceAtLeast(1f)).coerceIn(0f, 1f) * ((now - .15f) * 4f).coerceIn(0f, 1f)
                if (seen > 0f) drawText(one.name, Color.White, Offset(if (rtl) size.width - edgeAt - one.name.size.width else edgeAt, top + (tall - letters) / 2), seen)
            }
        }
    }
}
