package tide.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.interaction.MutableInteractionSource
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import tide.data.LinkTarget
import tide.ui.theme.Grain
import tide.ui.theme.artWork
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.animation.core.spring
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.draw.shadow
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.backhandler.BackHandler
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import tide.AppGraph
import tide.ui.jam.JamBar
import tide.ui.parts.*
import tide.ui.card.LyricCardMaker
import tide.ui.card.TidePosterMaker
import tide.ui.tale.TaleStory
import tide.ui.path.PathStory
import tide.ui.player.LyricsPanel
import tide.ui.player.MiniHeight
import tide.ui.player.PlayerSheet
import tide.ui.player.QueuePanel
import tide.ui.screens.*
import tide.ui.state.*
import tide.ui.theme.Icons
import tide.ui.theme.Tide
import tide.ui.theme.TideTheme
import tide.ui.theme.isLight
import kotlin.math.roundToInt

private val BarHeight = 54.dp
private val FloatHeight = 60.dp
private val FloatGap = 8.dp
private val RailWidth = 84.dp
private val JamBarHeight = 54.dp

/** The whole app. Hold one [graph] for the life of the process and pass the same one every time. */
@Composable
fun TideApp(graph: AppGraph, incoming: LinkTarget? = null, onOpened: () -> Unit = {}) {
    val ui = remember(graph) { TideUi.of(graph) }
    LaunchedEffect(incoming) { if (incoming != null) { ui.follow(incoming); onOpened() } }
    TideApp(ui)
}

@Composable
internal fun TideApp(ui: TideUi) {
    val settings by ui.graph.settings.settings.collectAsState()
    val now by ui.now.collectAsState()
    CompositionLocalProvider(LocalUi provides ui) {
        val art = if (settings.tintFromArtwork) rememberArtColor(now.track?.artworkUrl) else null
        val motion = settings.animations && !systemReducesMotion()
        val wash = art?.let { animateColorAsState(it, if (motion) tween(600) else snap()).value }
        TideTheme(isLight(settings.theme), wash, motion) { Shell(ui, now.track != null) }
    }
}

@Serializable private data class Place(val tab: Tab, val stack: List<Route>)

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun Shell(ui: TideUi, playing: Boolean) {
    // Comes back to the same page after the system has closed Tide in the background.
    var saved by rememberSaveable { mutableStateOf("") }
    remember { if (saved.isNotEmpty()) runCatching { Json.decodeFromString<Place>(saved) }.getOrNull()?.let { ui.restore(it.tab to it.stack) } }
    LaunchedEffect(ui.place) { ui.savedPlace().let { (tab, stack) -> saved = Json.encodeToString(Place(tab, stack)) } }
    BackHandler(ui.canGoBack) { ui.back() }

    // What opens over a page takes the keyboard's place. A sheet with a field of its own asks for it again, after this.
    val focus = androidx.compose.ui.platform.LocalFocusManager.current
    LaunchedEffect(ui.sheet != null, ui.lyricDraft != null, ui.poster != null, ui.tale != null, ui.path != null, ui.playerOpen) { if (ui.sheet != null || ui.lyricDraft != null || ui.poster != null || ui.tale != null || ui.path != null || ui.playerOpen) focus.clearFocus() }

    // Made once here rather than inside the first frame that needs it, but only when Compose can draw.
    LaunchedEffect(Unit) { withContext(artWork) { Grain } }
    val expansion = remember { Slid(if (ui.playerOpen) 1f else 0f) }
    val insets = screenInsets()
    val direction = LocalLayoutDirection.current
    val c = Tide.colors
    BoxWithConstraints(Modifier.fillMaxSize().background(c.window).foldsKeyboard()) {
        val rail = maxWidth >= 600.dp
        val pane = maxWidth >= 1000.dp && maxHeight >= 560.dp && playing
        val under = insets.calculateBottomPadding()
        val mini = if (playing) MiniHeight else 0.dp
        val settings by ui.graph.settings.settings.collectAsState()
        val floats = settings.floatingTabs
        // Phones with buttons instead of a gesture line still need air under a floating card.
        val foot = if (floats) maxOf(under, FloatGap + 4.dp) else under
        val below = if (rail) under else if (floats) foot + FloatHeight + FloatGap else under + BarHeight
        val jam = jamShown(ui)
        val edges = Edges(insets.calculateTopPadding(), below + mini + if (jam) JamBarHeight else 0.dp, if (rail) 24.dp else 16.dp)
        // A screen reader should only meet what is in front.
        val making = ui.lyricDraft != null || ui.poster != null || ui.tale != null || ui.path != null
        val covered = ui.sheet != null || making
        // Under a path at rest nothing of all this shows: not the page, the player, nor the tabs.
        val seen = Modifier.drawWithContent { if (ui.path?.covers != true) drawContent() }
        // Nothing of the page shows under an open player or a story, so it is not drawn.
        Row(Modifier.fillMaxSize().then(seen).drawWithContent { if (expansion.value < 1f && ui.tale == null) drawContent() }.hushed(covered || ui.playerOpen)) {
            if (rail) SideRail(ui, Modifier.padding(bottom = below + mini), insets.calculateTopPadding(), insets.calculateStartPadding(direction))
            Column(Modifier.weight(1f).padding(end = if (rail && !pane) insets.calculateEndPadding(direction) else 0.dp)) {
                Rejected(ui, edges.top)
                val rejected = rejectedShown(ui)
                CompositionLocalProvider(LocalEdges provides if (rejected) edges.copy(top = 0.dp) else edges) { Pages(ui) }
            }
            if (pane) NowPane(ui, edges, Modifier.padding(end = insets.calculateEndPadding(direction)))
        }
        if (!rail) BottomFade(below + mini, mini, floats, Modifier.then(seen).align(Alignment.BottomCenter))
        if (jam) JamStrip(ui, seen.hushed(covered || ui.playerOpen).align(Alignment.BottomCenter).padding(bottom = below + mini, start = if (rail) RailWidth + insets.calculateStartPadding(direction) else 0.dp))
        if (playing) PlayerSheet(below, rail, expansion, seen.hushed(covered))
        val choosing = ui.chosen != null
        // The choosing bar takes the tabs' place: leaving the page would lose what was chosen.
        val tabsSeen by animateFloatAsState(if (choosing) 0f else 1f, if (Tide.motion) tween(160) else snap())
        val away = seen.hushed(covered || ui.playerOpen || choosing).align(Alignment.BottomCenter).graphicsLayer { translationY = (expansion.value + (1f - tabsSeen)) * size.height * 1.2f }
        ChoosingBar(ui, seen.hushed(covered || ui.playerOpen).align(Alignment.BottomCenter).graphicsLayer { translationY = expansion.value * size.height * 1.2f }.padding(bottom = foot))
        if (!rail) if (floats) FloatingBar(ui, foot, away) else BottomBar(ui, under, away)
        LyricCardMaker(ui, Modifier.hushed(ui.sheet != null))
        TaleStory(ui, Modifier.hushed(ui.sheet != null || ui.poster != null))
        PathStory(ui, Modifier.hushed(ui.sheet != null))
        TidePosterMaker(ui, Modifier.hushed(ui.sheet != null))
        StarCard(ui, Modifier.align(Alignment.BottomCenter).padding(bottom = edges.bottom + 10.dp))
        Toast(ui, Modifier.align(Alignment.BottomCenter).padding(bottom = edges.bottom + 10.dp))
        SheetHost(ui.sheet, ::sheetTitle, { ui.sheet = null }) { SheetContent(it) }
    }
}

@Composable
private fun jamShown(ui: TideUi): Boolean {
    val jams = ui.graph.jams ?: return false
    val state by jams.state.collectAsState()
    return state.active && ui.route != Route.JamsRoot
}

@Composable
private fun JamStrip(ui: TideUi, modifier: Modifier) {
    val jams = ui.graph.jams ?: return
    val state by jams.state.collectAsState()
    // The full player covers the strip, so its news has to reach the listener another way.
    LaunchedEffect(state.notice) { if (state.notice.isNotEmpty() && ui.playerOpen) ui.say(state.notice) }
    JamBar(state, { ui.select(Tab.Jams) }, { jams.leave() }, modifier.padding(start = 8.dp, end = 8.dp, bottom = 6.dp).height(JamBarHeight - 6.dp).clip(RoundedCornerShape(14.dp)))
}

private fun Modifier.hushed(on: Boolean) = if (on) clearAndSetSemantics { } else this

@Composable
private fun Pages(ui: TideUi) {
    val holder = rememberSaveableStateHolder()
    val places = ui.places
    var known by remember { mutableStateOf(places) }
    LaunchedEffect(places) { (known - places).forEach(holder::removeState); known = places }
    val motion = Tide.motion
    AnimatedContent(
        Triple(ui.place, ui.route, ui.depth), Modifier.fillMaxSize(),
        transitionSpec = {
            val deeper = targetState.third > initialState.third
            when {
                !motion -> EnterTransition.None togetherWith ExitTransition.None
                deeper -> (fadeIn(tween(200)) + slideInHorizontally(tween(220)) { it / 12 }) togetherWith fadeOut(tween(120))
                else -> fadeIn(tween(170)) togetherWith fadeOut(tween(120))
            }
        },
        contentKey = { it.first },
    ) { (place, route, _) ->
        holder.SaveableStateProvider(place) {
            when (route) {
                Route.HomeRoot -> HomeScreen()
                Route.SearchRoot -> SearchScreen()
                Route.LibraryRoot -> LibraryScreen()
                Route.JamsRoot -> JamsPage()
                is Route.Album -> AlbumScreen(route)
                is Route.Playlist -> PlaylistScreen(route)
                is Route.Artist -> ArtistScreen(route)
                is Route.Mood -> MoodScreen(route)
                Route.YourTide -> YourTideScreen()
                Route.Rediscover -> RediscoverScreen()
                Route.Settings -> SettingsScreen()
                Route.LookSettings -> LookSettingsScreen()
                Route.SoundSettings -> SoundSettingsScreen()
                Route.StorageSettings -> StorageSettingsScreen()
                Route.About -> AboutScreen()
                Route.Equalizer -> EqualizerScreen()
                Route.Licences -> LicencesScreen()
                Route.Privacy -> PrivacyScreen()
            }
        }
    }
}

private fun Tab.icon(on: Boolean): ImageVector = when (this) {
    Tab.Home -> if (on) Icons.HomeOn else Icons.Home
    Tab.Search -> if (on) Icons.SearchOn else Icons.Search
    Tab.Library -> if (on) Icons.LibraryOn else Icons.Library
    Tab.Jams -> if (on) Icons.PeopleOn else Icons.People
}

/** The page sinks away under the floating player and the tabs, so neither needs a slab of its own. */
@Composable
private fun BottomFade(height: Dp, mini: Dp, floats: Boolean, modifier: Modifier) {
    val ground = Tide.colors.window
    val reach = 36.dp
    Spacer(modifier.fillMaxWidth().height(height + reach).drawBehind {
        // Solid before the tabs begin, so nothing shows through their labels.
        val solid = (reach + mini * .8f).toPx() / size.height
        if (floats) drawRect(Brush.verticalGradient(0f to ground.copy(alpha = 0f), .55f to ground.copy(alpha = .62f), 1f to ground.copy(alpha = .96f)))
        else drawRect(Brush.verticalGradient(0f to ground.copy(alpha = 0f), solid to ground, 1f to ground))
    })
}

@Composable
private fun BottomBar(ui: TideUi, under: Dp, modifier: Modifier) {
    Row(modifier.fillMaxWidth().padding(bottom = under).height(BarHeight)) {
        ui.tabs.forEach { tab -> TabItem(tab, ui.tab == tab, Modifier.weight(1f).fillMaxHeight(), upright = false) { ui.select(tab) } }
    }
}

/**
 * Tabs on a card of their own. The open one spells out its name on a pill, which can be dragged along the bar
 * as well as tapped into place. [Slid] holds where the pill is, in tabs.
 */
@Composable
private fun FloatingBar(ui: TideUi, foot: Dp, modifier: Modifier) {
    val c = Tide.colors
    val motion = Tide.motion
    val shape = RoundedCornerShape(FloatHeight / 2)
    val haptics = LocalHapticFeedback.current
    val tabs = ui.tabs
    val open = tabs.indexOf(ui.tab).coerceAtLeast(0)
    val pill = remember { Slid(open.toFloat()) }
    var held by remember { mutableStateOf(false) }
    suspend fun settle(at: Int) { if (motion) pill.to(at.toFloat(), spring(.72f, 420f)) else pill.put(at.toFloat()) }
    LaunchedEffect(open, held) { if (!held) settle(open) }
    val rtl = LocalLayoutDirection.current == androidx.compose.ui.unit.LayoutDirection.Rtl
    BoxWithConstraints(
        modifier.padding(bottom = foot).padding(horizontal = 8.dp).widthIn(max = 460.dp).fillMaxWidth().height(FloatHeight)
            .shadow(18.dp, shape).clip(shape).background(c.raised).border(1.dp, c.text.copy(alpha = .07f), shape).padding(6.dp),
    ) {
        // Every tab has the same room; the pill adds its own to whichever it is over.
        val whole = constraints.maxWidth.toFloat()
        val extra = (whole * .20f).coerceAtMost(with(LocalDensity.current) { 76.dp.toPx() })
        val each = (whole - extra) / tabs.size
        fun over(i: Int) = (1f - kotlin.math.abs(i - pill.value)).coerceIn(0f, 1f)
        val drag = rememberDraggableState { by ->
            val before = pill.value.roundToInt()
            val to = (pill.value + (if (rtl) -by else by) / each).coerceIn(0f, tabs.lastIndex.toFloat())
            pill.put(to)
            if (to.roundToInt() != before) haptics.performHapticFeedback(HapticFeedbackType.SegmentTick)
        }
        Layout(
            modifier = Modifier.fillMaxSize().draggable(
                drag, Orientation.Horizontal, onDragStarted = { held = true },
                onDragStopped = { speed ->
                    val thrown = pill.value + (if (rtl) -speed else speed) / each * .12f
                    val to = thrown.roundToInt().coerceIn(tabs.indices)
                    if (tabs[to] != ui.tab) ui.select(tabs[to])
                    held = false
                },
            ),
            content = {
                Box(Modifier.clip(RoundedCornerShape(24.dp)).background(c.accentInk.copy(alpha = .17f)))
                tabs.forEachIndexed { i, tab ->
                    val on = ui.tab == tab
                    val near by remember(i) { derivedStateOf { pill.value.roundToInt() == i } }
                    Row(
                        // No ripple: it would spread from the finger inside a tab that is changing its width. The pill coming over is the answer to the tap.
                        Modifier.selectable(on, remember { MutableInteractionSource() }, null, role = Role.Tab) { ui.select(tab) }.semantics { contentDescription = tab.label },
                        Arrangement.Center, Alignment.CenterVertically,
                    ) {
                        Icon(tab.icon(near), null, Modifier.size(24.dp), if (near) c.accentInk else c.muted)
                        // The name opens out of its glyph as the pill arrives.
                        Box(Modifier.clipToBounds().layout { measurable, limits ->
                            val name = measurable.measure(limits.copy(minWidth = 0, maxWidth = androidx.compose.ui.unit.Constraints.Infinity))
                            layout((name.width * over(i)).roundToInt(), name.height) { name.placeRelative(0, 0) }
                        }.graphicsLayer { alpha = (over(i) * 2f - 1f).coerceIn(0f, 1f) }) {
                            Words(tab.label, Tide.type.strong, Modifier.padding(start = 8.dp).clearAndSetSemantics { }, c.accentInk)
                        }
                    }
                }
            },
        ) { parts, limits ->
            val high = limits.maxHeight
            val highlight = parts[0].measure(androidx.compose.ui.unit.Constraints.fixed((each + extra).roundToInt(), high))
            val placed = tabs.indices.map { i -> parts[i + 1].measure(androidx.compose.ui.unit.Constraints.fixed((each + extra * over(i)).roundToInt(), high)) }
            layout(limits.maxWidth, high) {
                highlight.placeRelative((pill.value * each).roundToInt(), 0)
                var x = 0
                placed.forEach { it.placeRelative(x, 0); x += it.width }
            }
        }
    }
}

@Composable
private fun SideRail(ui: TideUi, modifier: Modifier, top: Dp, start: Dp) {
    val c = Tide.colors
    Column(Modifier.fillMaxHeight().background(c.chrome).then(modifier).padding(top = top + 12.dp, start = start).width(RailWidth), horizontalAlignment = Alignment.CenterHorizontally) {
        ui.tabs.forEach { tab -> TabItem(tab, ui.tab == tab, Modifier.fillMaxWidth().height(66.dp), upright = true) { ui.select(tab) } }
    }
}

/** The open page has a solid glyph in Tide's ink. The rail keeps desktop's berry edge as well. */
@Composable
private fun TabItem(tab: Tab, on: Boolean, modifier: Modifier, upright: Boolean, onClick: () -> Unit) {
    val c = Tide.colors
    val ink = if (on) c.accentInk else c.muted
    Column(
        modifier.selectable(on, role = Role.Tab, onClick = onClick).drawBehind {
            if (on && upright) {
                val long = 22.dp.toPx(); val thick = 3.dp.toPx()
                drawRoundRect(c.accent, Offset(if (layoutDirection == androidx.compose.ui.unit.LayoutDirection.Ltr) 0f else size.width - thick, (size.height - long) / 2), Size(thick, long), androidx.compose.ui.geometry.CornerRadius(thick / 2))
            }
        },
        Arrangement.Center, Alignment.CenterHorizontally,
    ) {
        Icon(tab.icon(on), null, Modifier.size(24.dp), ink)
        Words(tab.label, Tide.type.tiny, Modifier.padding(top = 2.dp), ink, align = TextAlign.Center)
    }
}

/** The queue or the words beside the page, where a tablet has room for both. */
@Composable
private fun NowPane(ui: TideUi, edges: Edges, modifier: Modifier) {
    val now by ui.now.collectAsState()
    val track = now.track ?: return
    Column(modifier.width(360.dp).fillMaxHeight().background(Tide.colors.chrome).padding(top = edges.top + 8.dp, bottom = edges.bottom)) {
        val lyrics = ui.panel == PlayerPanel.Lyrics
        Row(Modifier.padding(horizontal = 16.dp), Arrangement.spacedBy(8.dp)) {
            Chip("Queue", !lyrics) { ui.panel = PlayerPanel.Queue }
            Chip("Lyrics", lyrics) { ui.panel = PlayerPanel.Lyrics }
        }
        if (lyrics) LyricsPanel(track, side = 20.dp) else QueuePanel(side = 16.dp, heading = false)
    }
}

/** Only the service itself saying no asks for a new sign-in; being offline never does. */
@Composable
private fun rejectedShown(ui: TideUi): Boolean {
    val rejected by ui.graph.session.rejected.collectAsState()
    return rejected
}

@Composable
private fun Rejected(ui: TideUi, top: Dp) {
    if (!rejectedShown(ui)) return
    val c = Tide.colors
    Row(Modifier.fillMaxWidth().background(c.selected).padding(top = top, start = 16.dp, end = 8.dp).heightIn(min = 60.dp).semantics { liveRegion = LiveRegionMode.Polite }, verticalAlignment = Alignment.CenterVertically) {
        Icon(Icons.Lock, null, Modifier.size(20.dp), c.selectedInk)
        Words("YouTube Music ended your session. Sign in again to see your library.", Tide.type.meta, Modifier.weight(1f).padding(horizontal = 12.dp, vertical = 8.dp), c.text, lines = 4)
        TextAction("Sign in", color = c.selectedInk) { ui.signIn() }
    }
}

/** What can be done with the songs chosen in a list. */
@Composable
private fun ChoosingBar(ui: TideUi, modifier: Modifier) {
    val motion = Tide.motion
    val c = Tide.colors
    val shape = RoundedCornerShape(FloatHeight / 2)
    var last by remember { mutableStateOf(emptyList<tide.model.Track>()) }
    ui.chosen?.let { last = it }
    val downloaded by ui.downloaded.collectAsState()
    AnimatedVisibility(ui.chosen != null, modifier, if (motion) fadeIn(tween(180)) + slideInVertically(tween(240)) { it } else EnterTransition.None, if (motion) fadeOut(tween(120)) + androidx.compose.animation.slideOutVertically(tween(200)) { it } else ExitTransition.None) {
        Row(
            Modifier.padding(horizontal = 8.dp).widthIn(max = 460.dp).fillMaxWidth().height(FloatHeight).shadow(18.dp, shape).clip(shape).background(c.raised).border(1.dp, c.text.copy(alpha = .09f), shape).padding(horizontal = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconAction(Icons.Close, "Stop selecting") { ui.stopChoosing() }
            Words(count(last.size, "song"), Tide.type.strong, Modifier.weight(1f).padding(start = 2.dp).semantics { liveRegion = LiveRegionMode.Polite })
            IconAction(Icons.PlayNext, "Play next") { ui.withChosen(ui::playNext) }
            IconAction(Icons.AddToQueue, "Add to queue") { ui.withChosen(ui::addToQueue) }
            IconAction(Icons.AddToPlaylist, "Add to playlist") { ui.withChosen { ui.sheet = Sheet.AddToPlaylist(it) } }
            if (last.isNotEmpty() && last.all { it.videoId in downloaded }) IconAction(Icons.Trash, "Remove downloads") {
                ui.withChosen { songs -> ui.graph.downloads.remove(songs.mapTo(HashSet()) { it.videoId }); ui.say("Removed ${count(songs.size, "song")}", "Undo") { ui.graph.downloads.add(songs) } }
            } else IconAction(Icons.Download, "Download") { ui.withChosen(ui::download) }
        }
    }
}

/** Asks once for a star on GitHub. Whatever the answer, it is never asked again, and the card says so. */
@Composable
private fun StarCard(ui: TideUi, modifier: Modifier) {
    val motion = Tide.motion
    val c = Tide.colors
    val shown = ui.askingStar && ui.chosen == null && !ui.playerOpen && ui.sheet == null && ui.lyricDraft == null && ui.poster == null && ui.tale == null && ui.path == null && ui.message == null
    AnimatedVisibility(shown, modifier, if (motion) fadeIn(tween(220)) + slideInVertically(tween(300)) { it / 3 } else EnterTransition.None, if (motion) fadeOut(tween(160)) else ExitTransition.None) {
        val shape = RoundedCornerShape(18.dp)
        Column(Modifier.padding(horizontal = 12.dp).widthIn(max = 460.dp).shadow(18.dp, shape).clip(shape).background(c.raised).border(1.dp, c.text.copy(alpha = .09f), shape).semantics { liveRegion = LiveRegionMode.Polite }.padding(start = 16.dp, end = 6.dp, top = 6.dp, bottom = 14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Star, null, Modifier.size(22.dp), c.accentInk)
                Words("Enjoying Tide?", Tide.type.card, Modifier.weight(1f).padding(start = 10.dp))
                IconAction(Icons.Close, "Close and never show this again", tint = c.muted) { ui.answerStar(open = false) }
            }
            Words("Tide is free and open source. A star on GitHub helps other people find it.", Tide.type.body, Modifier.padding(end = 10.dp), lines = 4)
            Row(Modifier.padding(top = 12.dp, end = 10.dp), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
                MainButton("Star on GitHub") { ui.answerStar(open = true) }
                Words("If you close this, it never comes back.", Tide.type.meta, Modifier.weight(1f), c.muted, lines = 3)
            }
        }
    }
}

@Composable
private fun Toast(ui: TideUi, modifier: Modifier) {
    val message = ui.message
    var last by remember { mutableStateOf<Message?>(null) }
    if (message != null) last = message
    LaunchedEffect(message) { if (message != null) { delay(if (message.action != null) 6000 else 2600); if (ui.message === message) ui.message = null } }
    val c = Tide.colors
    val motion = Tide.motion
    AnimatedVisibility(message != null, modifier, if (motion) fadeIn(tween(140)) + slideInVertically(tween(180)) { it / 3 } else EnterTransition.None, if (motion) fadeOut(tween(140)) else ExitTransition.None) {
        last?.let {
            val ground = if (c.light) c.text else Color(0xFFF2EBE6)
            val ink = if (c.light) c.surface else Color(0xFF241B20)
            Row(Modifier.padding(horizontal = 12.dp).widthIn(max = 460.dp).clip(RoundedCornerShape(14.dp)).background(ground).semantics { liveRegion = LiveRegionMode.Polite }.padding(start = 18.dp, end = if (it.action != null) 6.dp else 18.dp), verticalAlignment = Alignment.CenterVertically) {
                Words(it.text, Tide.type.label, Modifier.weight(1f, fill = false).padding(vertical = 14.dp), ink, lines = 3)
                if (it.action != null) TextAction(it.action, color = if (c.light) Color(0xFFF0B3A8) else Color(0xFFA32B52)) { ui.message = null; it.run() }
                if (it.other != null) TextAction(it.other, color = if (c.light) Color(0xFFF0B3A8) else Color(0xFFA32B52)) { ui.message = null; it.runOther() }
            }
        }
    }
}
