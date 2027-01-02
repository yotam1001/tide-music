package tide.ui.screens

import io.ktor.http.encodeURLParameter
import tide.model.Account
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.Color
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
import tide.ui.experiments.Features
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

/** One subject in Settings, with what is chosen there now, so that most visits end on this page. */
@Composable
private fun Subject(icon: ImageVector, tint: Color, title: String, now: String, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = onClick).heightIn(min = 72.dp).padding(horizontal = 14.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(42.dp).clip(RoundedCornerShape(13.dp)).background(tint), Alignment.Center) { Icon(icon, null, Modifier.size(22.dp), Color(0xFFFFF8F6)) }
        Column(Modifier.weight(1f).padding(horizontal = 14.dp)) {
            Words(title, Tide.type.row.copy(fontWeight = Tide.type.strong.fontWeight))
            Words(now, Tide.type.meta, Modifier.padding(top = 1.dp), Tide.colors.muted)
        }
        Icon(Icons.Chevron, null, Modifier.size(18.dp), Tide.colors.muted)
    }
}

@Composable
private fun Line() = Box(Modifier.fillMaxWidth().padding(start = 70.dp).height(1.dp).background(Tide.colors.text.copy(alpha = .06f)))

@Composable
private fun Profile(me: Account?) {
    val ui = LocalUi.current
    val c = Tide.colors
    val shape = RoundedCornerShape(22.dp)
    if (me != null) Row(
        Modifier.padding(horizontal = 12.dp, vertical = 6.dp).fillMaxWidth().clip(shape).background(Brush.linearGradient(listOf(c.selected, c.surface))).clickable(onClickLabel = "Switch account") { ui.sheet = Sheet.Accounts }.padding(18.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Avatar(me, 60.dp)
        Column(Modifier.weight(1f).padding(horizontal = 16.dp)) {
            Words(me.name, Tide.type.section)
            if (me.handle.isNotEmpty()) Words(me.handle, Tide.type.meta, color = c.muted)
            Words("Switch account", Tide.type.label, Modifier.padding(top = 6.dp), c.accentInk)
        }
    } else Column(Modifier.padding(horizontal = 12.dp, vertical = 6.dp).fillMaxWidth().clip(shape).background(c.surface).padding(18.dp)) {
        Words("Listening without an account", Tide.type.section, lines = 2)
        Words("Sign in for your library, likes and mixes.", Tide.type.meta, Modifier.padding(top = 3.dp, bottom = 14.dp), c.muted, lines = 3)
        MainButton(if (ui.signingIn) "Signing in" else "Sign in", enabled = !ui.signingIn) { ui.signIn() }
    }
}

@Composable
fun SettingsScreen() {
    val ui = LocalUi.current
    val s by ui.graph.settings.settings.collectAsState()
    val account by ui.graph.session.account.collectAsState()
    val items by ui.graph.downloads.items.collectAsState()
    SettingsPage("Settings") {
        Profile(account)
        Spacer(Modifier.height(14.dp))
        Group(null) {
            val theme = when (s.theme) { ThemeMode.Dark -> "Dark"; ThemeMode.Light -> "Light"; ThemeMode.System -> "Automatic" }
            Subject(Icons.Palette, Color(0xFFB8456A), "Look", "$theme, ${if (s.fullScreenCover) "full-screen covers" else "covers as cards"}") { ui.open(Route.LookSettings) }
            Line()
            Subject(Icons.Equalizer, Color(0xFF6A58B8), "Sound and lyrics", listOfNotNull("${Qualities.first { it.first == s.audio.quality }.second} quality", if (s.audio.crossfadeSeconds > 0) "${s.audio.crossfadeSeconds} s crossfade" else null, if (s.audio.equalizerEnabled) presetName(s.audio.equalizerBands) else null).joinToString(", ")) { ui.open(Route.SoundSettings) }
            Line()
            Subject(Icons.Download, Color(0xFF2F7F8D), "Downloads and storage", if (items.isEmpty()) "Nothing downloaded" else "${count(items.size, "song")} on this phone") { ui.open(Route.StorageSettings) }
            Line()
            Subject(Icons.Info, Color(0xFF8A6A3C), "About Tide", "Version ${ui.graph.platform.versionName}") { ui.open(Route.About) }
        }
        if (Features.isNotEmpty()) Group("Experiments") {
            Words("New ideas we're trying out. They may change or go away. What you switch on shows up in your Library.", Tide.type.meta, Modifier.padding(start = 16.dp, end = 16.dp, top = 14.dp, bottom = 4.dp), Tide.colors.muted, lines = 4)
            Features.forEach { one -> SwitchRow(one.title, one.about, one.name in s.experiments) { on -> ui.graph.settings.update { it.copy(experiments = if (on) it.experiments + one.name else it.experiments - one.name) } } }
        }
        if (account != null) TextAction("Sign out", Modifier.padding(start = 12.dp, top = 14.dp), Tide.colors.muted) { ui.sheet = Sheet.SignOut }
    }
}

@Composable
fun LookSettingsScreen() {
    val ui = LocalUi.current
    val store = ui.graph.settings
    val s by store.settings.collectAsState()
    SettingsPage("Look") {
        Group("Theme") {
            Row(Modifier.padding(12.dp), Arrangement.spacedBy(10.dp)) {
                ThemeCard("Dark", s.theme == ThemeMode.Dark, listOf(false), Modifier.weight(1f)) { store.update { it.copy(theme = ThemeMode.Dark) } }
                ThemeCard("Light", s.theme == ThemeMode.Light, listOf(true), Modifier.weight(1f)) { store.update { it.copy(theme = ThemeMode.Light) } }
                ThemeCard("Automatic", s.theme == ThemeMode.System, listOf(false, true), Modifier.weight(1f)) { store.update { it.copy(theme = ThemeMode.System) } }
            }
        }
        Group("Player") {
            Row(Modifier.padding(12.dp), Arrangement.spacedBy(10.dp)) {
                Picture("Full screen", s.fullScreenCover, Modifier.weight(1f), { store.update { it.copy(fullScreenCover = true) } }) { player(it, full = true) }
                Picture("Whole cover", !s.fullScreenCover, Modifier.weight(1f), { store.update { it.copy(fullScreenCover = false) } }) { player(it, full = false) }
            }
        }
        Group("Tabs") {
            Row(Modifier.padding(12.dp), Arrangement.spacedBy(10.dp)) {
                Picture("Floating", s.floatingTabs, Modifier.weight(1f), { store.update { it.copy(floatingTabs = true) } }) { tabs(it, floating = true) }
                Picture("Bar", !s.floatingTabs, Modifier.weight(1f), { store.update { it.copy(floatingTabs = false) } }) { tabs(it, floating = false) }
            }
        }
        Spacer(Modifier.height(20.dp))
        Group(null) {
            SwitchRow("Match the song's colours", "Home, Search, Library and the buttons take on the colours of the cover that's playing. Off, they keep Tide's own.", s.tintFromArtwork) { on -> store.update { it.copy(tintFromArtwork = on) } }
            SwitchRow("Animations", null, s.animations) { on -> store.update { it.copy(animations = on) } }
        }
    }
}

@Composable
fun SoundSettingsScreen() {
    val ui = LocalUi.current
    val store = ui.graph.settings
    val s by store.settings.collectAsState()
    val platform = ui.graph.platform
    fun audio(change: (AudioSettings) -> AudioSettings) = store.update { it.copy(audio = change(it.audio)) }
    SettingsPage("Sound and lyrics") {
        Group("Quality") {
            Choice("On Wi-Fi", null, Qualities, s.audio.quality) { q -> audio { it.copy(quality = q) } }
            Choice("On mobile data", null, Qualities, s.audio.cellularQuality) { q -> audio { it.copy(cellularQuality = q) } }
        }
        Group("Between songs") {
            Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
                var fade by remember(s.audio.crossfadeSeconds) { mutableStateOf(s.audio.crossfadeSeconds) }
                Row { Words("Crossfade", Tide.type.row, Modifier.weight(1f)); Words(if (fade == 0) "Off" else "$fade s", Tide.type.label, color = Tide.colors.accentInk) }
                Rail({ fade / 12f }, "Crossfade", { (it * 12).roundToInt().let { n -> if (n == 0) "Off" else count(n, "second") } }, steps = 12, onChange = { fade = (it * 12).roundToInt() }) { v -> audio { it.copy(crossfadeSeconds = (v * 12).roundToInt()) } }
            }
            SwitchRow("Autoplay", "Similar songs keep playing when the queue ends", s.autoplay) { on -> store.update { it.copy(autoplay = on) }; ui.player.setAutoplay(on) }
        }
        Group("Listening") {
            if (platform.supportsEqualizer) LinkRow("Equalizer", value = if (!s.audio.equalizerEnabled) "Off" else presetName(s.audio.equalizerBands)) { ui.open(Route.Equalizer) }
            SwitchRow("Even volume", "Quiet and loud songs play at the same level", s.audio.normalizeVolume) { on -> audio { it.copy(normalizeVolume = on) } }
            if (platform.supportsSkipSilence) SwitchRow("Skip silence", "Jumps over silent gaps inside songs", s.audio.skipSilence) { on -> audio { it.copy(skipSilence = on) } }
        }
        val account by ui.graph.session.account.collectAsState()
        if (account != null) Group("Recommendations") {
            SwitchRow("Listening history", "Adds what you play here to your YouTube Music history, so its recommendations learn from it", s.reportHistory) { on -> store.update { it.copy(reportHistory = on) } }
        }
        if (ui.graph.listening != null) Group("Your tide") {
            SwitchRow("Count what I play", "Adds up your songs and hours, only on this phone, and starts from your YouTube Music history. Never sent anywhere.", s.keepListening) { on -> store.update { it.copy(keepListening = on) } }
            LinkRow("Delete your listening", "Your tide starts again from nothing") { ui.sheet = Sheet.ForgetListening }
        }
        if (s.blockedArtists.isNotEmpty()) Group("Not recommended") {
            s.blockedArtists.forEach { artist ->
                Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(start = 16.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Words(artist.name, Tide.type.row, Modifier.weight(1f))
                    TextAction("Allow") { ui.block(artist, false) }
                }
            }
        }
        Group("Lyrics") {
            Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
                fun words(ms: Int) = if (ms == 0) "In time" else "${kotlin.math.abs(ms)} ms ${if (ms > 0) "earlier" else "later"}"
                fun at(part: Float) = ((part * 2000 - 1000) / 50).roundToInt() * 50
                var shift by remember(s.lyricsShiftMs) { mutableStateOf(s.lyricsShiftMs) }
                Row { Words("Timing", Tide.type.row, Modifier.weight(1f)); Words(words(shift), Tide.type.label, color = Tide.colors.accentInk) }
                Words("Move the lyrics later if they run ahead of what you hear, as wireless headphones can make them", Tide.type.meta, Modifier.padding(top = 2.dp), Tide.colors.muted, lines = 4)
                Rail({ (shift + 1000) / 2000f }, "Lyrics timing", { words(at(it)) }, steps = 40, onChange = { shift = at(it) }) { v -> store.update { it.copy(lyricsShiftMs = at(v)) } }
            }
            SwitchRow("Find more timed lyrics", "Asks lrclib.net when YouTube Music has none. It gets the song's title, artist and length, and nothing about you.", s.externalLyrics) { on -> store.update { it.copy(externalLyrics = on) } }
        }
    }
}

@Composable
fun StorageSettingsScreen() {
    val s by LocalUi.current.graph.settings.settings.collectAsState()
    SettingsPage("Downloads and storage") { Storage(s) }
}

@Composable
fun AboutScreen() {
    val ui = LocalUi.current
    val platform = ui.graph.platform
    SettingsPage("About Tide") {
        Column(Modifier.fillMaxWidth().padding(vertical = 18.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            androidx.compose.foundation.Image(rememberVectorPainter(Icons.Logo), null, Modifier.size(84.dp))
            Words("Tide", Tide.type.page, Modifier.padding(top = 12.dp))
            Words("Version ${platform.versionName}. Free and open source.", Tide.type.meta, color = Tide.colors.muted)
        }
        Group(null) {
            LinkRow("Source code", "github.com/yotam1001/tide-music") { platform.openUrl("https://github.com/yotam1001/tide-music") }
            if (ui.graph.updates != null) {
                val s by ui.graph.settings.settings.collectAsState()
                if (s.updateFound.isNotEmpty() && s.updateFound != platform.versionName) LinkRow("Get Tide ${s.updateFound}", "A newer version is ready on GitHub") { platform.openUrl("$SOURCE_URL/releases/tag/phone-v${s.updateFound}") }
                SwitchRow("Check for updates", "Asks GitHub once a day, and says nothing about you", s.checkForUpdates) { on -> ui.graph.settings.update { it.copy(checkForUpdates = on) } }
            }
            // Only what a report always needs. The listener sees it, and sends it or not.
            LinkRow("Report a problem", "Opens GitHub with your Tide and system version filled in") {
                platform.openUrl("$SOURCE_URL/issues/new?body=" + "Tide ${platform.versionName} for phones, ${platform.system}\n\nWhat happened, and what did you do just before?\n\n".encodeURLParameter())
            }
            LinkRow("Privacy", "What Tide keeps, and who it talks to") { ui.open(Route.Privacy) }
            LinkRow("Licences") { ui.open(Route.Licences) }
        }
        Words("Tide is an independent player. It isn't made by or connected with YouTube or Google.", Tide.type.meta, Modifier.padding(horizontal = 16.dp, vertical = 14.dp), Tide.colors.muted, lines = 4)
    }
}

/** A choice shown as what it looks like. */
@Composable
private fun Picture(name: String, on: Boolean, modifier: Modifier, onClick: () -> Unit, sketch: DrawScope.(Palette) -> Unit) {
    val c = Tide.colors
    val shape = RoundedCornerShape(12.dp)
    Column(modifier.clip(shape).selectable(on, role = Role.RadioButton, onClick = onClick).semantics { contentDescription = name }.padding(4.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Canvas(Modifier.fillMaxWidth().height(118.dp).clip(shape).background(c.window).border(if (on) 2.dp else 1.dp, if (on) c.accent else c.outline, shape)) { sketch(c) }
        Words(name, Tide.type.label, Modifier.padding(top = 8.dp, bottom = 4.dp), if (on) c.accentInk else c.text, align = TextAlign.Center)
    }
}

private fun DrawScope.player(c: Palette, full: Boolean) {
    val u = size.height / 118
    val cover = Brush.linearGradient(listOf(Color(0xFFD9647F), Color(0xFF6C4BB0)))
    drawRect(Color(0xFF241A2C))
    if (full) {
        drawRect(cover, size = Size(size.width, 76 * u))
        drawRect(Brush.verticalGradient(listOf(Color.Transparent, Color(0xFF241A2C)), startY = 40 * u, endY = 76 * u), size = Size(size.width, 77 * u))
    } else drawRoundRect(cover, Offset(size.width / 2 - 28 * u, 14 * u), Size(56 * u, 56 * u), CornerRadius(6 * u))
    val left = 14 * u
    drawRoundRect(Color.White, Offset(left, 80 * u), Size(44 * u, 5 * u), CornerRadius(2.5f * u))
    drawRoundRect(Color.White.copy(alpha = .3f), Offset(left, 92 * u), Size(size.width - 2 * left, 2.5f * u), CornerRadius(2 * u))
    drawRoundRect(Color(0xFFEFB4C4), Offset(size.width / 2 - 13 * u, 100 * u), Size(26 * u, 12 * u), CornerRadius(5 * u))
}

private fun DrawScope.tabs(c: Palette, floating: Boolean) {
    val u = size.height / 118
    val w = (size.width - 36 * u) / 2
    for (i in 0..3) drawRoundRect(if (i % 3 == 0) c.cover else c.pressed, Offset(12 * u + i % 2 * (w + 12 * u), 12 * u + i / 2 * 44 * u), Size(w, 36 * u), CornerRadius(5 * u))
    val top = (if (floating) 90 else 94) * u
    if (floating) drawRoundRect(c.raised, Offset(10 * u, top), Size(size.width - 20 * u, 20 * u), CornerRadius(10 * u)) else drawRect(c.chrome, Offset(0f, top), Size(size.width, 24 * u))
    if (floating) drawRoundRect(c.text.copy(alpha = .12f), Offset(10 * u, top), Size(size.width - 20 * u, 20 * u), CornerRadius(10 * u), Stroke(u))
    for (i in 0..3) { val x = size.width * (i + .5f) / 4.3f + 6 * u; if (i == 0 && floating) drawRoundRect(c.accentInk.copy(alpha = .28f), Offset(x - 13 * u, top + 4 * u), Size(26 * u, 12 * u), CornerRadius(6 * u)); drawCircle(if (i == 0) c.accentInk else c.muted, 3 * u, Offset(x, top + (if (floating) 10 else 12) * u)) }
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
    Group(null) {
        Column(Modifier.padding(16.dp)) {
            val (kept, cached) = usage ?: (0L to 0L)
            val total = maxOf(kept + cached, 1L).toFloat()
            Canvas(Modifier.fillMaxWidth().height(10.dp).clip(RoundedCornerShape(5.dp))) {
                drawRect(c.rail)
                if (kept + cached > 0) { drawRect(c.accentInk.copy(alpha = .55f)); drawRect(c.accent, size = Size(size.width * (kept / total), size.height)) }
            }
            FlowRow(Modifier.padding(top = 10.dp), Arrangement.spacedBy(18.dp)) {
                Legend(c.accent, "Downloads ${bytes(kept)}"); if (ui.graph.platform.supportsSongCache) Legend(c.accentInk.copy(alpha = .55f), "Cache ${bytes(cached)}")
            }
        }
        LinkRow("Downloaded songs", value = if (items.isEmpty()) "None" else count(items.size, "song")) { ui.library.section = LibrarySection.Downloads; ui.select(Tab.Library) }
    }
    Group("Downloads") {
        SwitchRow("Download on Wi-Fi only", null, s.downloadOnWifiOnly) { on -> ui.graph.settings.update { it.copy(downloadOnWifiOnly = on) } }
    }
    if (ui.graph.platform.supportsSongCache) Group("Cache") {
        Choice("Limit", "Songs you just heard start faster and use less data", listOf(256 to "256 MB", 512 to "512 MB", 1024 to "1 GB", 2048 to "2 GB"), s.cacheLimitMb) { mb -> ui.graph.settings.update { it.copy(cacheLimitMb = mb) } }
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

@Composable
fun PrivacyScreen() = SettingsPage("Privacy") {
    val text by produceState("") { value = Res.readBytes("files/privacy.txt").decodeToString() }
    // Blank lines divide it; a line of its own without a full stop is a heading.
    text.replace("\r", "").split("\n\n").filter(String::isNotBlank).forEach { part ->
        val heading = '\n' !in part.trim() && !part.trim().endsWith('.')
        Words(part.trim().replace('\n', ' '), if (heading) Tide.type.card else Tide.type.body, Modifier.padding(horizontal = 16.dp).padding(top = if (heading) 18.dp else 6.dp).then(if (heading) Modifier.semantics { heading() } else Modifier), if (heading) Tide.colors.text else Tide.colors.muted, lines = Int.MAX_VALUE)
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
            Credit("yt-dlp EJS, meriyah and astring", "Unlicense, ISC and MIT", file = "streams.txt"),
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
