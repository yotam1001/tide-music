package tide.ui.screens

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.progressSemantics
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import tide.Settings
import tide.ThemeMode
import tide.player.AudioQuality
import tide.player.AudioSettings
import tide.resources.Res
import tide.ui.parts.*
import tide.ui.state.*
import tide.ui.theme.Icons
import tide.ui.theme.Palette
import tide.ui.theme.Tide
import tide.ui.theme.palette
import kotlin.math.abs
import kotlin.math.roundToInt

@Composable
private fun SettingsPage(title: String, content: @Composable ColumnScope.() -> Unit) {
    val edges = LocalEdges.current
    val scroll = rememberScrollState()
    val past by remember { derivedStateOf { scroll.value > 120 } }
    Box(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize().verticalScroll(scroll).padding(top = edges.top + 54.dp, bottom = edges.bottom + 32.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Column(Modifier.widthIn(max = 640.dp)) {
                Words(title, Tide.type.hero, Modifier.padding(start = 16.dp, end = 16.dp, bottom = 8.dp).semantics { heading() }, lines = 2)
                content()
            }
        }
        PageBar(title, past)
    }
}

@Composable
private fun Group(title: String?, content: @Composable ColumnScope.() -> Unit) {
    val c = Tide.colors
    if (title != null) Words(title, Tide.type.card, Modifier.padding(start = 16.dp, end = 16.dp, top = 22.dp, bottom = 8.dp).semantics { heading() })
    Column(Modifier.padding(horizontal = 12.dp).fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(c.surface), content = content)
}

@Composable
private fun LinkRow(title: String, detail: String? = null, icon: androidx.compose.ui.graphics.vector.ImageVector? = null, value: String? = null, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = onClick).heightIn(min = 60.dp).padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        if (icon != null) { Icon(icon, null, Modifier.size(22.dp), Tide.colors.muted); Spacer(Modifier.width(14.dp)) }
        Column(Modifier.weight(1f)) {
            Words(title, Tide.type.row, lines = 2)
            if (detail != null) Words(detail, Tide.type.meta, Modifier.padding(top = 2.dp), Tide.colors.muted, lines = 4)
        }
        if (value != null) Words(value, Tide.type.meta, Modifier.padding(horizontal = 8.dp), Tide.colors.accentInk)
        Icon(Icons.Chevron, null, Modifier.size(18.dp), Tide.colors.muted)
    }
}

@Composable
private fun <T> Choice(title: String, detail: String?, options: List<Pair<T, String>>, chosen: T, onChoose: (T) -> Unit) {
    val c = Tide.colors
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp)) {
        Words(title, Tide.type.row, lines = 2)
        if (detail != null) Words(detail, Tide.type.meta, Modifier.padding(top = 2.dp), c.muted, lines = 4)
        Row(Modifier.padding(top = 10.dp).fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(c.text.copy(alpha = .06f)).padding(3.dp).height(IntrinsicSize.Min)) {
            options.forEach { (value, label) ->
                val on = value == chosen
                Box(
                    Modifier.weight(1f).fillMaxHeight().heightIn(min = 44.dp).clip(RoundedCornerShape(9.dp)).background(if (on) c.accent else androidx.compose.ui.graphics.Color.Transparent)
                        .selectable(on, role = Role.RadioButton) { onChoose(value) }.semantics { contentDescription = "$title: $label" }.padding(horizontal = 4.dp, vertical = 6.dp),
                    Alignment.Center,
                ) { Words(label, Tide.type.label, color = if (on) c.onAccent else c.text, align = TextAlign.Center) }
            }
        }
    }
}

private val Qualities = listOf(AudioQuality.Low to "Low", AudioQuality.Normal to "Normal", AudioQuality.High to "High")

@Composable
fun SettingsScreen() {
    val ui = LocalUi.current
    val store = ui.graph.settings
    val s by store.settings.collectAsState()
    val account by ui.graph.session.account.collectAsState()
    val platform = ui.graph.platform
    fun audio(change: (AudioSettings) -> AudioSettings) = store.update { it.copy(audio = change(it.audio)) }

    SettingsPage("Settings") {
        val me = account
        Group("Account") {
            if (me != null) {
                Row(Modifier.fillMaxWidth().clickable(onClickLabel = "Switch account") { ui.sheet = Sheet.Accounts }.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Avatar(me, 48.dp)
                    Column(Modifier.weight(1f).padding(horizontal = 14.dp)) { Words(me.name, Tide.type.card); if (me.handle.isNotEmpty()) Words(me.handle, Tide.type.meta, color = Tide.colors.muted) }
                    Icon(Icons.Chevron, null, Modifier.size(18.dp), Tide.colors.muted)
                }
                LinkRow("Sign out", "Removes your session from this phone") { ui.sheet = Sheet.SignOut }
            } else Column(Modifier.padding(16.dp)) {
                Words("You're listening without an account", Tide.type.row, lines = 2)
                Words("Sign in to get your library, likes and mixes.", Tide.type.meta, Modifier.padding(top = 2.dp, bottom = 12.dp), Tide.colors.muted, lines = 3)
                MainButton(if (ui.signingIn) "Signing in" else "Sign in", enabled = !ui.signingIn) { ui.signIn() }
            }
        }
        Group("Look") {
            Row(Modifier.padding(12.dp), Arrangement.spacedBy(10.dp)) {
                ThemeCard("Dark", s.theme == ThemeMode.Dark, listOf(false), Modifier.weight(1f)) { store.update { it.copy(theme = ThemeMode.Dark) } }
                ThemeCard("Light", s.theme == ThemeMode.Light, listOf(true), Modifier.weight(1f)) { store.update { it.copy(theme = ThemeMode.Light) } }
                ThemeCard("Automatic", s.theme == ThemeMode.System, listOf(false, true), Modifier.weight(1f)) { store.update { it.copy(theme = ThemeMode.System) } }
            }
            SwitchRow("Floating tab bar", "The tabs hover over the page. Turn off for a bar along the bottom with every label.", s.floatingTabs) { on -> store.update { it.copy(floatingTabs = on) } }
            SwitchRow("Full-screen cover", "The player's cover runs from edge to edge. Turn off to see all of it, as a card.", s.fullScreenCover) { on -> store.update { it.copy(fullScreenCover = on) } }
            SwitchRow("Tint from artwork", "Every surface takes a little colour from the song that's playing", s.tintFromArtwork) { on -> store.update { it.copy(tintFromArtwork = on) } }
            SwitchRow("Animations", "Turn off for still screens. Your phone's own reduce motion setting is always followed.", s.animations) { on -> store.update { it.copy(animations = on) } }
        }
        Group("Sound") {
            Choice("Quality on Wi-Fi", null, Qualities, s.audio.quality) { q -> audio { it.copy(quality = q) } }
            Choice("Quality on mobile data", "Lower quality uses less data", Qualities, s.audio.cellularQuality) { q -> audio { it.copy(cellularQuality = q) } }
            Column(Modifier.padding(horizontal = 16.dp, vertical = 10.dp)) {
                var fade by remember(s.audio.crossfadeSeconds) { mutableStateOf(s.audio.crossfadeSeconds) }
                Row { Words("Crossfade", Tide.type.row, Modifier.weight(1f)); Words(if (fade == 0) "Off" else "$fade s", Tide.type.label, color = Tide.colors.accentInk) }
                Rail({ fade / 12f }, "Crossfade", { (it * 12).roundToInt().let { n -> if (n == 0) "Off" else count(n, "second") } }, steps = 12, onChange = { fade = (it * 12).roundToInt() }) { v -> audio { it.copy(crossfadeSeconds = (v * 12).roundToInt()) } }
            }
            SwitchRow("Even volume", "Quiet and loud songs play at the same level", s.audio.normalizeVolume) { on -> audio { it.copy(normalizeVolume = on) } }
            if (platform.supportsEqualizer) LinkRow("Equalizer", value = if (!s.audio.equalizerEnabled) "Off" else presetName(s.audio.equalizerBands)) { ui.open(Route.Equalizer) }
            if (platform.supportsSkipSilence) SwitchRow("Skip silence", "Jumps over silent gaps inside songs", s.audio.skipSilence) { on -> audio { it.copy(skipSilence = on) } }
            SwitchRow("Autoplay", "Similar songs keep playing when the queue ends", s.autoplay) { on -> store.update { it.copy(autoplay = on) }; ui.player.setAutoplay(on) }
        }
        Group("Lyrics") {
            SwitchRow("Find timed lyrics on LRCLIB", "When YouTube Music has no timed lyrics, Tide asks lrclib.net. It sends the song's title, artist and length, and never anything about your account.", s.externalLyrics) { on -> store.update { it.copy(externalLyrics = on) } }
        }
        Storage(s)
        Group("About") {
            Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                androidx.compose.foundation.Image(rememberVectorPainter(Icons.Logo), null, Modifier.size(44.dp))
                Column(Modifier.padding(start = 14.dp)) {
                    Words("Tide", Tide.type.card)
                    Words("Version ${platform.versionName}. Free and open source.", Tide.type.meta, color = Tide.colors.muted, lines = 2)
                }
            }
            LinkRow("Source code", "github.com/yotam1001/tide-music") { platform.openUrl("https://github.com/yotam1001/tide-music") }
            LinkRow("Report a problem") { platform.openUrl("https://github.com/yotam1001/tide-music/issues") }
            LinkRow("Licences") { ui.open(Route.Licences) }
            Words("Tide is an independent player. It isn't made by or connected with YouTube or Google.", Tide.type.meta, Modifier.padding(16.dp), Tide.colors.muted, lines = 4)
        }
    }
}

/** A small drawing of Tide in the theme it stands for, from that theme's own tokens. */
@Composable
private fun ThemeCard(name: String, on: Boolean, sides: List<Boolean>, modifier: Modifier, onClick: () -> Unit) {
    val c = Tide.colors
    val looks = remember(sides) { sides.map { palette(it) } }
    Column(modifier.clip(RoundedCornerShape(12.dp)).selectable(on, role = Role.RadioButton, onClick = onClick).semantics { contentDescription = "$name theme" }.padding(4.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Canvas(Modifier.fillMaxWidth().height(78.dp).clip(RoundedCornerShape(9.dp)).border(if (on) 2.dp else 1.dp, if (on) c.accent else c.outline, RoundedCornerShape(9.dp))) {
            looks.forEachIndexed { i, p ->
                val left = size.width * i / looks.size
                clipRect(left, 0f, size.width, size.height) { sketch(p) }
            }
        }
        Words(name, Tide.type.label, Modifier.padding(top = 8.dp, bottom = 4.dp), if (on) c.accentInk else c.text, align = TextAlign.Center)
    }
}

private fun androidx.compose.ui.graphics.drawscope.DrawScope.sketch(p: Palette) {
    val u = size.height / 78
    drawRect(Brush.verticalGradient(listOf(p.glow(null), p.window), endY = 50 * u))
    val r = CornerRadius(2.5f * u)
    drawRoundRect(p.text, Offset(10 * u, 10 * u), Size(34 * u, 6 * u), r)
    val w = (size.width - 20 * u - 12 * u) / 3
    for (i in 0..2) { drawRoundRect(if (i == 1) p.cover else p.pressed, Offset(10 * u + i * (w + 6 * u), 23 * u), Size(w, 24 * u), CornerRadius(3 * u)) }
    drawRect(p.chrome, Offset(0f, 58 * u), Size(size.width, 20 * u))
    drawRect(p.accent, Offset(0f, 57 * u), Size(size.width * .45f, 1.6f * u))
    drawRoundRect(p.muted, Offset(10 * u, 66 * u), Size(30 * u, 4 * u), r)
    drawCircle(p.accent, 5.5f * u, Offset(size.width - 15 * u, 68 * u))
}

@Composable
private fun Storage(s: Settings) {
    val ui = LocalUi.current
    val c = Tide.colors
    val items by ui.graph.downloads.items.collectAsState()
    var round by remember { mutableStateOf(0) }
    val usage by produceState<Pair<Long, Long>?>(null, items.size, round) { value = try { ui.graph.downloads.usage() } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Throwable) { null } }
    Group("Storage") {
        Column(Modifier.padding(16.dp)) {
            val (kept, cached) = usage ?: (0L to 0L)
            val total = maxOf(kept + cached, 1L).toFloat()
            Canvas(Modifier.fillMaxWidth().height(10.dp).clip(RoundedCornerShape(5.dp))) {
                drawRect(c.rail)
                if (kept + cached > 0) { drawRect(c.accentInk.copy(alpha = .55f)); drawRect(c.accent, size = Size(size.width * (kept / total), size.height)) }
            }
            FlowRow(Modifier.padding(top = 10.dp), Arrangement.spacedBy(18.dp)) {
                Legend(c.accent, "Downloads ${bytes(kept)}"); Legend(c.accentInk.copy(alpha = .55f), "Cache ${bytes(cached)}")
            }
        }
        LinkRow("Downloads", value = if (items.isEmpty()) "None" else count(items.size, "song")) { ui.library.section = LibrarySection.Downloads; ui.select(Tab.Library) }
        SwitchRow("Download on Wi-Fi only", null, s.downloadOnWifiOnly) { on -> ui.graph.settings.update { it.copy(downloadOnWifiOnly = on) } }
        Choice("Cache limit", "Songs you just heard start faster and use less data", listOf(256 to "256 MB", 512 to "512 MB", 1024 to "1 GB", 2048 to "2 GB"), s.cacheLimitMb) { mb -> ui.graph.settings.update { it.copy(cacheLimitMb = mb) } }
        LinkRow("Clear cache", "Your downloads stay") { ui.act("Couldn't clear the cache", "Cache cleared") { ui.graph.downloads.clearCache(); round++ } }
    }
}

@Composable
private fun Legend(color: androidx.compose.ui.graphics.Color, text: String) = Row(verticalAlignment = Alignment.CenterVertically) {
    Box(Modifier.size(9.dp).clip(RoundedCornerShape(3.dp)).background(color)); Words(text, Tide.type.meta, Modifier.padding(start = 7.dp), Tide.colors.muted)
}

// Equalizer

val Presets: List<Pair<String, List<Float>>> = listOf(
    "Flat" to List(10) { 0f },
    "Bass" to listOf(6f, 5f, 4f, 2f, 0f, 0f, 0f, 0f, 0f, 0f),
    "Treble" to listOf(0f, 0f, 0f, 0f, 0f, 1f, 2f, 4f, 5f, 5f),
    "Vocals" to listOf(-2f, -2f, -1f, 1f, 3f, 4f, 3f, 2f, 0f, -1f),
    "Warm" to listOf(3f, 3f, 2f, 2f, 1f, 0f, -1f, -1f, -2f, -2f),
    "Acoustic" to listOf(3f, 3f, 2f, 1f, 1f, 1f, 2f, 3f, 2f, 1f),
    "Electronic" to listOf(5f, 4f, 1f, 0f, -2f, 1f, 0f, 1f, 4f, 5f),
    "Late night" to listOf(-3f, -2f, 0f, 2f, 3f, 3f, 2f, 1f, 0f, -1f),
)
private val Bands = listOf("31", "62", "125", "250", "500", "1k", "2k", "4k", "8k", "16k")
private const val Range = 12f

fun presetName(bands: List<Float>) = Presets.firstOrNull { (_, v) -> v.zip(bands).all { (a, b) -> abs(a - b) < .05f } }?.first ?: "Custom"

@Composable
fun EqualizerScreen() {
    val ui = LocalUi.current
    val c = Tide.colors
    val store = ui.graph.settings
    val s by store.settings.collectAsState()
    val on = s.audio.equalizerEnabled
    var bands by remember(s.audio.equalizerBands) { mutableStateOf(s.audio.equalizerBands) }
    fun save(next: List<Float>, enabled: Boolean = true) = store.update { it.copy(audio = it.audio.copy(equalizerBands = next, equalizerEnabled = enabled)) }
    SettingsPage("Equalizer") {
        Group(null) {
            SwitchRow("Use the equalizer", null, on) { save(bands, it) }
        }
        val preset = if (on) Presets.indexOfFirst { it.first == presetName(bands) } else -1
        CompositionLocalProvider(LocalEdges provides LocalEdges.current.copy(side = 16.dp)) { ChipRow(Presets.map { it.first }, preset, Modifier.padding(top = 14.dp)) { save(Presets[it].second) } }
        androidx.compose.runtime.CompositionLocalProvider(androidx.compose.ui.platform.LocalLayoutDirection provides androidx.compose.ui.unit.LayoutDirection.Ltr) {
            Column(Modifier.padding(12.dp).clip(RoundedCornerShape(16.dp)).background(c.surface).padding(horizontal = 8.dp, vertical = 16.dp).alpha(if (on) 1f else .5f)) {
                Row(
                    Modifier.fillMaxWidth().height(230.dp).drawBehind {
                        val w = size.width / 10
                        fun y(v: Float) = 14.dp.toPx() + (size.height - 28.dp.toPx()) * (1 - (v + Range) / (2 * Range))
                        for (v in listOf(-12f, -6f, 0f, 6f, 12f)) drawLine(c.text.copy(alpha = if (v == 0f) .16f else .06f), Offset(0f, y(v)), Offset(size.width, y(v)), 1.dp.toPx())
                        val curve = Path().apply {
                            moveTo(w / 2, y(bands[0]))
                            for (i in 1..9) { val x0 = w * (i - .5f); val x1 = w * (i + .5f); val mid = (x0 + x1) / 2; cubicTo(mid, y(bands[i - 1]), mid, y(bands[i]), x1, y(bands[i])) }
                        }
                        val under = Path().apply { addPath(curve); lineTo(w * 9.5f, size.height); lineTo(w / 2, size.height); close() }
                        drawPath(under, Brush.verticalGradient(listOf(c.accent.copy(alpha = .35f), c.accent.copy(alpha = 0f))))
                        drawPath(curve, c.accent, style = Stroke(2.5.dp.toPx()))
                        bands.forEachIndexed { i, v -> drawCircle(c.surface, 8.dp.toPx(), Offset(w * (i + .5f), y(v))); drawCircle(c.accent, 6.dp.toPx(), Offset(w * (i + .5f), y(v))) }
                    },
                ) {
                    val latest by rememberUpdatedState(bands)
                    for (i in 0..9) Box(
                        Modifier.weight(1f).fillMaxHeight().semantics {
                            contentDescription = "${Bands[i]} hertz"; stateDescription = "${bands[i].roundToInt()} decibels"
                            setProgress { v -> save(bands.toMutableList().apply { this[i] = v.coerceIn(-Range, Range).roundToInt().toFloat() }); true }
                        }.progressSemantics(bands[i], -Range..Range, 23).pointerInput(i) {
                            fun set(y: Float) { val p = 14.dp.toPx(); val v = ((1 - (y - p) / (size.height - 2 * p)) * 2 * Range - Range).coerceIn(-Range, Range); bands = latest.toMutableList().apply { this[i] = v.roundToInt().toFloat() } }
                            detectVerticalDragGestures(onDragStart = { set(it.y) }, onDragEnd = { save(latest) }) { change, _ -> change.consume(); set(change.position.y) }
                        },
                    )
                }
                Row(Modifier.fillMaxWidth().padding(top = 6.dp)) { Bands.forEach { Words(it, Tide.type.tiny.copy(fontSize = Tide.type.tiny.fontSize * .92f), Modifier.weight(1f), c.muted, align = TextAlign.Center) } }
            }
        }
        Words("Drag a point up for more of that range, down for less. Low notes are on the left.", Tide.type.meta, Modifier.padding(horizontal = 16.dp, vertical = 4.dp), c.muted, lines = 3)
    }
}

private class Credit(val name: String, val licence: String, val url: String? = null, val file: String? = null)

@Composable
fun LicencesScreen() {
    val ui = LocalUi.current
    val credits = remember {
        listOf(
            Credit("Tide", "MIT licence", file = "tide-mit.txt"), Credit("Funnel Display and Funnel Sans", "SIL Open Font Licence 1.1", file = "funnel-ofl.txt"),
            Credit("Kotlin, coroutines and serialization", "Apache 2.0", "https://github.com/JetBrains/kotlin"), Credit("Compose Multiplatform", "Apache 2.0", "https://github.com/JetBrains/compose-multiplatform"),
            Credit("AndroidX and Media3", "Apache 2.0", "https://github.com/androidx/media"), Credit("Ktor", "Apache 2.0", "https://github.com/ktorio/ktor"),
            Credit("Coil", "Apache 2.0", "https://github.com/coil-kt/coil"), Credit("Okio and OkHttp", "Apache 2.0", "https://github.com/square/okio"),
        )
    }
    var open by remember { mutableStateOf<Credit?>(null) }
    SettingsPage("Licences") {
        Words("Tide is built on these projects. Thank you to everyone who made them.", Tide.type.body, Modifier.padding(horizontal = 16.dp, vertical = 6.dp), Tide.colors.muted, lines = 4)
        credits.forEach { credit ->
            LinkRow(credit.name, credit.licence) { if (credit.url != null) ui.graph.platform.openUrl(credit.url) else open = if (open == credit) null else credit }
            if (open == credit && credit.file != null) {
                val text by produceState("", credit) { value = Res.readBytes("files/licences/${credit.file}").decodeToString() }
                Words(text, Tide.type.meta, Modifier.padding(horizontal = 16.dp, vertical = 8.dp), Tide.colors.muted, lines = Int.MAX_VALUE, align = TextAlign.Left)
            }
        }
    }
}
