package tide.ui.experiments

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.min
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import tide.model.Track
import tide.ui.parts.*
import tide.ui.player.rememberPosition
import tide.ui.state.TideUi
import tide.ui.state.count
import tide.ui.theme.*
import kotlin.math.PI
import kotlin.math.sin

internal val GuessFeature = Feature(
    "guess", "Guess the song", "Ten songs you know, each from its first second. Name it before the tide comes in.",
    Icons.Note, "Ten songs, one rising tide", Color(0xFF7A3FA0), Color(0xFF2B1748),
) { ui, scope -> Guess(ui, scope) }

private class Guess(private val ui: TideUi, scope: CoroutineScope) : Experiment {
    override val title = "Guess the song"
    private val model = GuessModel(ui, scope)
    @Composable override fun Screen() = GuessScreen(ui, model)
}

private val Dusk = Color(0xFF7A3FA0)
private val Right = Color(0xFF8FE0B0)
private val Wrong = Color(0xFFFF9C93)

/** Seconds with one decimal, as "1.4 s". */
private fun seconds(ms: Long) = "${ms / 1000}.${ms % 1000 / 100} s"

@Composable
internal fun GuessScreen(ui: TideUi, model: GuessModel) {
    val round = model.round
    // The colour is part of the answer, so it only comes with it.
    val art = rememberArtColor(round?.song?.artworkUrl)
    val mood by animateColorAsState(if (model.revealed && !model.over && art != null && !art.plain) art else Dusk, if (Tide.motion) tween(700) else snap())
    val palette = remember(mood) { playerPalette(mood) }
    CompositionLocalProvider(LocalPalette provides palette, LocalContentColor provides palette.text) {
        Box(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(mood.mix(Color(0xFF0B0B0D), .34f), mood.mix(Color(0xFF0B0B0D), .14f)))).drawBehind { drawRect(Grain) }) {
            val error = model.error
            if (error == null && round != null && !model.over) Water(ui, model, mood)
            Column(Modifier.fillMaxSize().padding(screenInsets())) {
                Head(ui, model)
                when {
                    error != null -> Box(Modifier.fillMaxSize(), Alignment.Center) { Failed(error) { model.begin() } }
                    model.over -> Result(ui, model)
                    round != null -> Playing(model, round)
                    model.rounds != null -> Box(Modifier.fillMaxSize(), Alignment.Center) {
                        Notice(Icons.Note, "Tide doesn't know your songs yet", "Play or like a few more songs and come back. It takes $ENOUGH to play.") { MainButton("Close") { ui.experiments.close() } }
                    }
                    else -> Box(Modifier.fillMaxSize(), Alignment.Center) { LevelBars(true, 34.dp, palette.accent) }
                }
            }
        }
    }
}

@Composable
private fun Head(ui: TideUi, model: GuessModel) {
    val c = Tide.colors
    val total = model.rounds?.size ?: 0
    Row(Modifier.fillMaxWidth().padding(top = 4.dp, start = 20.dp, end = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Words(if (model.over || total == 0) "Guess the song" else "Song ${model.at + 1} of $total", Tide.type.card, Modifier.semantics { heading() })
            if (!model.over && total > 0) Row(Modifier.padding(top = 6.dp).clearAndSetSemantics { }, Arrangement.spacedBy(5.dp)) {
                repeat(total - model.skipped) { i ->
                    val went = model.results.getOrNull(i)
                    Box(Modifier.size(if (i == model.results.size && !model.revealed) 16.dp else 7.dp, 7.dp).clip(CircleShape).background(if (went == null) c.text.copy(alpha = if (i == model.results.size && !model.revealed) .9f else .24f) else if (went.right) Right else Wrong))
                }
            }
        }
        if (!model.over && total > 0) Words(count(model.points, "point"), Tide.type.strong, Modifier.padding(horizontal = 10.dp), c.text)
        CompositionLocalProvider(LocalOverPhoto provides true) { IconAction(Icons.Close, "Close the game", tint = Color.White) { ui.experiments.close() } }
    }
}

/** The tide that comes in while the song plays, and covers everything when time is up. It ebbs away with the answer. */
@Composable
private fun Water(ui: TideUi, model: GuessModel, mood: Color) {
    val motion = Tide.motion
    val now by ui.now.collectAsState()
    val position = rememberPosition(if (motion) 30 else 250)
    val ebb by animateFloatAsState(if (model.revealed) 1f else 0f, if (motion) tween(900) else snap())
    val phase = remember { mutableFloatStateOf(.2f) }
    LaunchedEffect(motion, now.playing) {
        var last = 0L
        if (motion && now.playing) while (true) { withFrameMillis { t -> if (last > 0) phase.floatValue += (t - last).coerceAtMost(90) / 1000f; last = t }; delay(30) }
    }
    val path = remember { Path() }
    val loading = now.buffering
    Canvas(Modifier.fillMaxSize().clearAndSetSemantics { }) {
        val part = if (loading) 0f else (position.longValue / ROUND_MS.toFloat()).coerceIn(0f, 1f)
        val from = if (model.revealed) ((model.results.lastOrNull()?.afterMs ?: ROUND_MS) / ROUND_MS.toFloat()) else part
        val level = (.03f + .97f * from) * (1 - ebb) + .05f * ebb
        water(path, level - .014f, phase.floatValue * .16f + .3f, mood.mix(Color.White, .74f).copy(alpha = .30f))
        water(path, level, phase.floatValue * .11f, mood.mix(Color.White, .88f).copy(alpha = .46f))
    }
}

private fun DrawScope.water(path: Path, level: Float, turn: Float, ink: Color) {
    val y = size.height * (1 - level); val swell = 9.dp.toPx()
    fun at(x: Float) = y + swell * (sin((x * 1.15f + turn) * 2 * PI.toFloat()) * .7f + sin((x * 2.1f - turn * 1.6f) * 2 * PI.toFloat()) * .3f)
    path.rewind(); path.moveTo(0f, at(0f))
    for (i in 1..36) path.lineTo(size.width * i / 36f, at(i / 36f))
    path.lineTo(size.width, size.height); path.lineTo(0f, size.height); path.close()
    drawPath(path, ink)
}

@Composable
private fun ColumnScope.Playing(model: GuessModel, round: Round) = BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
    val wide = maxWidth > maxHeight
    if (wide) Row(Modifier.fillMaxSize().padding(horizontal = 24.dp, vertical = 4.dp), Arrangement.spacedBy(28.dp), Alignment.CenterVertically) {
        BoxWithConstraints(Modifier.weight(1f).fillMaxHeight(), Alignment.Center) { Middle(model, round, maxWidth, maxHeight) }
        val low = this@BoxWithConstraints.maxHeight < 360.dp
        Column(Modifier.weight(1.1f).widthIn(max = 560.dp)) { Box(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())) { Answers(model, round, low) }; Foot(model, low) }
    } else Column(Modifier.fillMaxSize().padding(horizontal = 20.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth(), Alignment.Center) { Middle(model, round, maxWidth, maxHeight) }
        Column(Modifier.widthIn(max = 560.dp)) { Answers(model, round); Foot(model) }
    }
}

/** What the song is worth right now, and then the song itself. */
@Composable
private fun Middle(model: GuessModel, round: Round, wide: Dp, high: Dp) {
    val room = min(wide, high)
    val motion = Tide.motion
    val c = Tide.colors
    val position = rememberPosition(100)
    val ui = LocalUi.current
    val now by ui.now.collectAsState()
    AnimatedContent(model.revealed, contentAlignment = Alignment.Center, transitionSpec = {
        // At its own size from the first frame: growing into it would cut the lines under the cover.
        (if (motion) (fadeIn(tween(260)) + scaleIn(tween(420), .82f)) togetherWith fadeOut(tween(140)) else EnterTransition.None togetherWith ExitTransition.None) using null
    }) { shown ->
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            if (!shown) {
                val worth by remember { derivedStateOf { position.longValue; pointsAt(model.heard()) } }
                val size = (room.value * .42f).coerceIn(56f, 150f).sp
                Words("$worth", Tide.type.hero.copy(fontSize = size, lineHeight = size, fontFeatureSettings = "tnum"), Modifier.clearAndSetSemantics { }, align = TextAlign.Center)
                // A phone call, or the headphones coming off.
                if (now.playing || now.buffering) Words("Which song is this?", Tide.type.section, Modifier.padding(top = 6.dp), align = TextAlign.Center)
                else QuietButton("Go on", Modifier.padding(top = 6.dp), Icons.Play) { ui.player.togglePlay() }
            } else {
                val went = model.results.last()
                // The cover takes what the two lines under it leave, with room around it for its shadow.
                val under = 72.dp * LocalDensity.current.fontScale + 30.dp
                val side = min(high - under - 20.dp, wide - 48.dp).coerceIn(56.dp, 260.dp)
                TrackArt(round.song, side, Modifier.padding(horizontal = 24.dp).padding(top = 16.dp).shadow(18.dp, RoundedCornerShape(16.dp)), corner = 16.dp)
                val words = when { went.right -> "${went.points} points"; went.afterMs == null -> "The tide came in"; else -> "Not this time" }
                Words(words, Tide.type.page, Modifier.padding(top = 14.dp).semantics { liveRegion = LiveRegionMode.Polite }, if (went.right) Right else c.text, align = TextAlign.Center)
                Words(if (went.right) "You knew it after ${seconds(went.afterMs ?: 0)}" else "It was ${round.song.title}", Tide.type.meta, Modifier.padding(top = 2.dp), c.muted, align = TextAlign.Center)
            }
        }
    }
}

@Composable
private fun Answers(model: GuessModel, round: Round, low: Boolean = false) {
    val c = Tide.colors
    val shown = model.revealed
    val shape = RoundedCornerShape(16.dp)
    Column(verticalArrangement = Arrangement.spacedBy(if (low) 6.dp else 8.dp)) {
        round.answers.forEach { one ->
            val right = shown && one === round.song
            val wrong = shown && one === model.answer && !right
            val edge = if (right) Right else if (wrong) Wrong else Color.White.copy(alpha = .12f)
            Row(
                Modifier.fillMaxWidth().alpha(if (shown && !right && !wrong) .45f else 1f).clip(shape).background(Color.Black.copy(alpha = .36f)).border(if (right || wrong) 2.dp else 1.dp, edge, shape)
                    .clickable(enabled = !shown, role = Role.Button) { model.guess(one) }.semantics { if (right) stateDescription = "The right answer" else if (wrong) stateDescription = "Your answer, wrong" }
                    .heightIn(min = if (low) 48.dp else 60.dp).padding(start = 8.dp, end = 14.dp, top = if (low) 4.dp else 6.dp, bottom = if (low) 4.dp else 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TrackArt(one, if (low) 38.dp else 46.dp, corner = 9.dp)
                Column(Modifier.weight(1f).padding(start = 12.dp)) { Words(one.title, Tide.type.strong.copy(fontSize = Tide.type.row.fontSize, lineHeight = Tide.type.row.lineHeight)); Words(one.artist, Tide.type.meta, color = c.muted) }
                if (right || wrong) Icon(if (right) Icons.Check else Icons.Close, null, Modifier.size(22.dp), edge)
            }
        }
    }
}

/** The way on, in a place that is kept for it. */
@Composable
private fun Foot(model: GuessModel, low: Boolean = false) = Box(Modifier.fillMaxWidth().padding(top = if (low) 6.dp else 12.dp, bottom = if (low) 2.dp else 14.dp).heightIn(min = 52.dp), Alignment.Center) {
    if (model.revealed) MainButton(if (model.last) "See how you did" else "Next song", Modifier.fillMaxWidth()) { model.next() }
    else Words("The sooner you know it, the more it's worth", Tide.type.meta, color = Tide.colors.muted, align = TextAlign.Center, lines = 2)
}

@Composable
private fun ColumnScope.Result(ui: TideUi, model: GuessModel) {
    val c = Tide.colors
    val right = model.results.count { it.right }
    val fastest = model.results.filter { it.right }.minByOrNull { it.afterMs ?: Long.MAX_VALUE }
    Box(Modifier.weight(1f).fillMaxWidth(), Alignment.TopCenter) {
        Column(Modifier.widthIn(max = 560.dp).verticalScroll(rememberScrollState()).padding(horizontal = 20.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Words("${model.points}", Tide.type.hero.copy(fontSize = 104.sp, lineHeight = 108.sp), Modifier.padding(top = 18.dp), align = TextAlign.Center)
            Words(if (model.record) "points, your best yet" else if (model.best > 0) "points. Your best is ${model.best}." else "points", Tide.type.section, align = TextAlign.Center, color = if (model.record) Right else c.text, lines = 2)
            Words("You knew $right of ${model.results.size}" + (fastest?.let { ", and ${it.song.cleanName()} after only ${seconds(it.afterMs ?: 0)}" } ?: ""), Tide.type.body, Modifier.padding(top = 6.dp, bottom = 18.dp), c.muted, lines = 3, align = TextAlign.Center)
            Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(Color.Black.copy(alpha = .30f)).padding(vertical = 6.dp)) {
                model.results.forEach { went ->
                    Row(Modifier.fillMaxWidth().clickable(onClickLabel = "Play", role = Role.Button) { ui.playSong(went.song); ui.experiments.close() }.heightIn(min = 58.dp).padding(horizontal = 12.dp, vertical = 5.dp), verticalAlignment = Alignment.CenterVertically) {
                        TrackArt(went.song, 44.dp, corner = 8.dp)
                        Column(Modifier.weight(1f).padding(horizontal = 12.dp)) { Words(went.song.title, Tide.type.row); Words(went.song.artist, Tide.type.meta, color = c.muted) }
                        if (went.right) Words("${went.points}", Tide.type.strong, color = Right) else Icon(Icons.Close, "Not guessed", Modifier.size(18.dp), Wrong)
                    }
                }
            }
            Spacer(Modifier.height(14.dp))
        }
    }
    Row(Modifier.align(Alignment.CenterHorizontally).widthIn(max = 560.dp).fillMaxWidth().padding(horizontal = 20.dp, vertical = 14.dp), Arrangement.spacedBy(10.dp)) {
        MainButton("Play again", Modifier.weight(1f)) { model.begin() }
        QuietButton("Hear them all", Modifier.weight(1f)) { ui.play(model.results.map { it.song }, title = "Guess the song"); ui.experiments.close() }
    }
}

private fun Track.cleanName() = tide.data.cleanTitle(title, artists.map { it.name } + artist)
