package tide.ui.path

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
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
import androidx.compose.ui.text.TextStyle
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
    /** What back leads to: first the songs fold up again, if they were unfolded here. */
    fun back(): PathStage? = if (open && !unfolded) { open = false; this } else before
}

/** Lies over everything while there is a [TideUi.path]. */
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

    val fold = remember(stage) { Slid(if (stage.open) 1f else 0f) }
    val scrolled = remember(stage) { mutableFloatStateOf(0f) }
    val away = remember(stage) { Slid(0f) }
    // Where the fold is on its way to.
    var aim by remember(stage) { mutableStateOf(stage.open) }
    fun settle(open: Boolean, speed: Float = 0f) {
        if (open != stage.open) haptics.performHapticFeedback(HapticFeedbackType.SegmentTick)
        stage.open = open; aim = open
        val end = if (open) 1f else 0f
        scope.launch { if (motion) fold.to(end, Settle, speed) else fold.put(end); if (fold.value == 0f) scrolled.floatValue = 0f }
    }
    // Back, or the player, opened or closed it.
    LaunchedEffect(stage.open) { if (aim != stage.open) settle(stage.open) }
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
        val scrolls = folds.spare > 0f && stage.open
        // The songs. Each is as high as it will be when unfolded; only what is drawn of it changes, so nothing is measured again on the way.
        Box(Modifier.fillMaxSize().then(if (scrolls) Modifier.scrollable(rememberScrollableState { by -> val before = scrolled.floatValue; scrolled.floatValue = (before - by).coerceIn(0f, folds.spare); before - scrolled.floatValue }, Orientation.Vertical) else Modifier)) {
            val now by ui.now.collectAsState()
            val journey = rememberTravel(ui)
            bands.toList().forEachIndexed { i, band ->
                val number = if (stops == null) i + 1 else stops.indexOfFirst { it.track.videoId == band.track.videoId } + 1
                key(band.track.videoId) {
                    Stripe(band, folds, { fold.value }, {
                        // Asked while drawing, when there may already be fewer than when this was made: counted up to itself, and never by number.
                        var before = 0f; for (one in bands) { if (one.track.videoId == band.track.videoId) break; before += one.there.value }
                        folds.edge(fold.value, before, there(), slack.value, band.late, scrolled.floatValue)
                    }, side, rtl, lit = journey != null && now.track?.videoId == band.track.videoId, playing = now.playing,
                        if (stage.open && !band.leaving) Modifier.tap({ travel(ui, model, number - 1) }, { ui.sheet = Sheet.Song(band.track) }, "Play from here")
                            .semantics(mergeDescendants = true) { contentDescription = "Song $number of ${model.songs.size}, ${band.track.cleanTitle}, ${band.track.artist}" } else Modifier.clearAndSetSemantics { })
                }
            }
        }

        // Dark under the two names only as far as each cover needs it.
        val needA = rememberNeed(from.artworkUrl, 12..21); val needB = rememberNeed(to.artworkUrl, 0..8)
        // The two songs it is about. Their covers are opaque, so the bands can pass under them.
        val tallTop = highDp * .62f; val tallBottom = highDp * .68f
        Box(Modifier.fillMaxWidth().height(tallTop).drawWithContent { val edge = upper(); if (edge > 0f) clipRect(bottom = edge.coerceAtMost(size.height)) { this@drawWithContent.drawContent(); shade(edge, tallA + line, fold.value, needA) } }) {
            // As the cover gives way it moves at half the speed of its edge, like something lying behind it.
            Box(Modifier.fillMaxWidth().height(highDp * .50f).graphicsLayer { translationY = ((upper() - size.height) * .42f).coerceAtMost(0f) }) { ArtFill(from.artworkUrl, from.album.ifEmpty { from.title }, Cover.Song, maxOf(wide, highDp * .5f), ratio = 1f) }
        }
        Column(Modifier.padding(horizontal = side).widthIn(max = inner).heightIn(min = 0.dp).graphicsLayer { translationY = upper() - size.height - 20.dp.toPx() }.semantics(mergeDescendants = true) { heading(); contentDescription = "From ${from.cleanTitle}, ${from.artist}" }) {
            LargeName(from.cleanTitle, nameA, Modifier.clearAndSetSemantics { }.graphicsLayer { val s = between(1f, scaleA, fold.value); scaleX = s; scaleY = s; transformOrigin = TransformOrigin(if (rtl) 1f else 0f, 1f) })
            Words(from.artist, Tide.type.body, Modifier.padding(top = 3.dp).clearAndSetSemantics { }, Color.White.copy(alpha = .88f))
        }
        val rest = remember(folds, density) { folds.high * .468f + settled * stripe / 2 }
        Box(Modifier.fillMaxWidth().height(tallBottom).graphicsLayer { translationY = lower() }.drawWithContent { clipRect { this@drawWithContent.drawContent(); val dark = tallB + line + 40.dp.toPx(); drawRect(Brush.verticalGradient(0f to Color.Black.copy(alpha = needB), .55f to Color.Black.copy(alpha = needB * .8f), 1f to Color.Transparent, endY = dark * 1.5f), size = Size(size.width, dark * 1.5f)); val end = folds.high - lower(); drawRect(Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = .46f)), end - 130.dp.toPx(), end)) } }) {
            Box(Modifier.fillMaxWidth().height(highDp * .56f).graphicsLayer { translationY = ((rest - lower()) * .42f).coerceAtMost(0f) }) { ArtFill(to.artworkUrl, to.album.ifEmpty { to.title }, Cover.Song, maxOf(wide, highDp * .56f), ratio = 1f) }
        }
        Column(Modifier.padding(horizontal = side).widthIn(max = inner).graphicsLayer { translationY = lower() + 18.dp.toPx() }.semantics(mergeDescendants = true) { heading(); contentDescription = "To ${to.cleanTitle}, ${to.artist}" }) {
            LargeName(to.cleanTitle, nameB, Modifier.clearAndSetSemantics { }.graphicsLayer { val s = between(1f, scaleB, fold.value); scaleX = s; scaleY = s; transformOrigin = TransformOrigin(if (rtl) 1f else 0f, 0f) })
            Words(to.artist, Tide.type.body, Modifier.padding(top = 3.dp).graphicsLayer { translationY = -tallB * (1f - between(1f, scaleB, fold.value)) }.clearAndSetSemantics { }, Color.White.copy(alpha = .88f))
        }

        // Unfolded, what is left of either cover folds the songs up again.
        if (stage.open && able) for (above in listOf(true, false)) Box(
            Modifier.align(if (above) Alignment.TopCenter else Alignment.BottomCenter).fillMaxWidth().height(with(density) { (if (above) folds.openTop else folds.high - folds.openBottom).toDp() })
                .clickable(remember { MutableInteractionSource() }, null, onClickLabel = "Fold the songs") { settle(false) }.then(if (above) Modifier.semantics { contentDescription = "Fold the songs" } else Modifier.clearAndSetSemantics { }),
        )
        // Folded, all the stripes are one button.
        if (able && !stage.open) Box(
            Modifier.fillMaxWidth().height(with(density) { (settled * stripe).toDp() } + 20.dp).graphicsLayer { translationY = upper() - 10.dp.toPx() }
                .clickable(remember { MutableInteractionSource() }, null, role = Role.Button) { settle(true) }.semantics { contentDescription = "Show the ${count(settled, "song")} between" },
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
                    Words("${count(stops.size, "song")},", Tide.type.strong, Modifier.onSizeChanged { before.floatValue = it.width.toFloat() + 4.dp.toPx(density.density) }.graphicsLayer { alpha = (1f - fold.value * 5f).coerceIn(0f, 1f) }, Color.White)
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

/** Darkness under the name on the first cover, whatever the cover is, and a little under the clock. */
private fun androidx.compose.ui.graphics.drawscope.DrawScope.shade(edge: Float, words: Float, part: Float, need: Float) {
    val tall = (words + 60.dp.toPx()) * between(1.35f, 1.1f, part)
    drawRect(Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = need * .8f), Color.Black.copy(alpha = need)), edge - tall, edge))
    drawRect(Brush.verticalGradient(listOf(Color.Black.copy(alpha = .34f), Color.Transparent), endY = 84.dp.toPx()))
}

/** How dark a cover has to be made where a name lies on it, over these [rows] of its far out of focus copy. Never nothing: what is out of focus hides its light lines. */
@Composable
internal fun rememberNeed(url: String?, rows: IntRange): Float {
    val soft = rememberSoftArt(url)
    return remember(soft) { if (soft == null) .5f else (dimFor(soft.rows(rows)) + .14f).coerceIn(.30f, .68f) }
}

private fun ImageBitmap.rows(rows: IntRange): List<Color> { val map = toPixelMap(); return rows.filter { it < height }.flatMap { y -> (0 until width).map { map[it, y] } } }

private val Richer = ColorFilter.colorMatrix(ColorMatrix().apply { setToSaturation(1.28f) })

/** One song: its own cover far out of focus, with its name coming out of the middle as it opens. */
@Composable
private fun Stripe(band: Band, folds: Folds, part: () -> Float, edge: () -> Float, side: Dp, rtl: Boolean, lit: Boolean, playing: Boolean, modifier: Modifier) {
    val track = band.track
    val soft = rememberSoftArt(track.artworkUrl)
    val dim = remember(soft) { soft?.let { dimFor(it.slice()) } ?: 0f }
    val plain = remember(track.videoId) { ArtGradients[stableSeed(track.album.ifEmpty { track.title }) % ArtGradients.size] }
    Box(
        Modifier.fillMaxWidth().height(with(LocalDensity.current) { folds.band.toDp() }).graphicsLayer { translationY = edge() }.drawWithContent {
            val now = part(); val tall = folds.tall(now, band.there.value)
            if (tall <= 0f) return@drawWithContent
            // A hair over, so that no line of the ground shows between two of them.
            clipRect(bottom = tall + 1f) {
                if (soft != null) drawImage(soft, IntOffset(0, SLICE_FROM), IntSize(soft.width, SLICE), IntOffset.Zero, IntSize(size.width.roundToInt() + 1, tall.roundToInt() + 2), colorFilter = Richer, filterQuality = FilterQuality.High)
                else drawRect(Brush.horizontalGradient(listOf(plain.first, plain.second)))
                if (dim > 0f) drawRect(Color.Black, alpha = dim * now)
                translate(top = (tall - size.height) / 2) { this@drawWithContent.drawContent() }
            }
        }.then(modifier),
        Alignment.CenterStart,
    ) {
        Row(Modifier.fillMaxWidth().padding(horizontal = side).graphicsLayer { alpha = ((part() - .22f) / .5f).coerceIn(0f, 1f) }, verticalAlignment = Alignment.CenterVertically) {
            Words(track.cleanTitle, Tide.type.section, Modifier.weight(1f).clearAndSetSemantics { }, Color.White)
            if (lit) LevelBars(playing, 22.dp, Color.White, Modifier.padding(start = 12.dp).semantics { stateDescription = if (playing) "Playing" else "Paused" })
        }
    }
}

private fun ImageBitmap.slice(): List<Color> { val map = toPixelMap(); return (SLICE_FROM until SLICE_FROM + SLICE).flatMap { y -> (0 until width).map { x -> map[x, y].let { c ->
    // As it will be drawn, so a little richer.
    val grey = .213f * c.red + .715f * c.green + .072f * c.blue
    Color((grey + (c.red - grey) * 1.28f).coerceIn(0f, 1f), (grey + (c.green - grey) * 1.28f).coerceIn(0f, 1f), (grey + (c.blue - grey) * 1.28f).coerceIn(0f, 1f))
} } } }
