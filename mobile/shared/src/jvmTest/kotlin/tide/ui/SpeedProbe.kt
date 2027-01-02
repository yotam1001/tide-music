package tide.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.Density
import kotlinx.coroutines.Dispatchers
import tide.player.*
import tide.ui.state.*
import kotlin.test.Test

@OptIn(ExperimentalTestApi::class)
class SpeedProbe {
    @Test fun progress() {
        for (round in 0..2) for (section in listOf(LibrarySection.Playlists, LibrarySection.Downloads)) {
            FakeArt.install()
            val all = (0..299).map { Download(Songs.track(it), if (it == 299) DownloadStatus.Downloading else DownloadStatus.Done, 0f) }
            val fake = Fake(player = FakePlayer((0..8).map { Songs.track(it) }, playing = false), downloads = FakeDownloads(all))
            val ui = TideUi(fake.graph, FixedClock, Dispatchers.Unconfined).apply { select(Tab.Library); library.section = section }
            runDesktopComposeUiTest(width = 900, height = 1800) {
                setContent { CompositionLocalProvider(androidx.compose.ui.platform.LocalDensity provides Density(2f)) { TideApp(ui) } }
                waitForIdle()
                val from = System.nanoTime()
                repeat(200) { i -> fake.downloads.items.value = all.dropLast(1) + all.last().copy(progress = (i + 1) / 250f); waitForIdle() }
                println("PROBE $round $section ${(System.nanoTime() - from) / 200_000} us a step")
            }
        }
    }
    @Test fun tone() {
        val sound = FloatArray(96_000) { (it % 200 - 100) / 200f }
        val tone = Equalizer(48_000, 2).apply { setBands(emptyList()); setSongGain(-6f); settle() }
        repeat(4) { val from = System.nanoTime(); repeat(60) { tone.process(sound, sound.size) }; println("PROBE tone ${(System.nanoTime() - from) / 1_000_000} ms a minute of music") }
    }
}
