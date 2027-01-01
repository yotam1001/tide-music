package tide.player

import kotlin.test.*
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.*
import okio.Path.Companion.toPath
import okio.fakefilesystem.FakeFileSystem
import tide.Settings
import tide.ThemeMode

@OptIn(ExperimentalCoroutinesApi::class)
class StorageTest {
    private val files = FakeFileSystem()
    private val path = "/data/settings.json".toPath()

    private fun TestScope.store() = SettingsStoreImpl(files, path, backgroundScope, UnconfinedTestDispatcher(testScheduler))
    private fun put(text: String) {
        files.createDirectories(path.parent!!)
        files.write(path) { writeUtf8(text) }
    }

    @Test fun changesSurviveARestart() = runTest {
        store().update { it.copy(theme = ThemeMode.Light, audio = it.audio.copy(crossfadeSeconds = 6), searchHistory = listOf("x")) }
        val back = store().settings.value
        assertEquals(ThemeMode.Light, back.theme)
        assertEquals(6, back.audio.crossfadeSeconds)
        assertEquals(listOf("x"), back.searchHistory)
        assertEquals(listOf(path), files.list(path.parent!!), "no leftovers")
    }

    @Test fun damagedFilesFallBack() = runTest {
        for (text in listOf("", "{", "null", "[]", "\u0000\u0000", "{\"theme\":")) {
            put(text)
            assertEquals(Settings(), store().settings.value)
        }
        store().update { it.copy(theme = ThemeMode.Light) }
        assertEquals(ThemeMode.Light, store().settings.value.theme)
    }

    @Test fun oneBadFieldCostsOnlyItself() = runTest {
        put("""{"theme":"Light","cacheLimitMb":"lots","somethingNew":{"a":1},"autoplay":false,"audio":{"quality":"Ultra","speed":9000,"equalizerBands":[99,1]}}""")
        val got = store().settings.value
        assertEquals(ThemeMode.Light, got.theme)
        assertFalse(got.autoplay)
        assertEquals(512, got.cacheLimitMb)
        assertEquals(AudioQuality.High, got.audio.quality)
        assertEquals(3f, got.audio.speed)
        assertEquals(listOf(12f, 1f) + List(8) { 0f }, got.audio.equalizerBands)
    }

    @Test fun anInterruptedWriteKeepsTheOldFile() = runTest {
        store().update { it.copy(theme = ThemeMode.Light) }
        files.write(path.parent!! / "settings.json.new") { writeUtf8("{\"the") }
        assertEquals(ThemeMode.Light, store().settings.value.theme)
    }

    @Test fun queueRoundTripsAndToleratesDamage() = runTest {
        val dir = "/data".toPath()
        fun storage() = FileQueueStorage(files, dir, backgroundScope, UnconfinedTestDispatcher(testScheduler))
        assertNull(storage().load())
        val queue = SavedQueue(tracks("a", "b"), listOf(1, 0), RepeatMode.All, "Mix", "PL1")
        storage().apply { save(queue); save(SavedPosition(1, "b", 5)) }
        assertEquals(queue to SavedPosition(1, "b", 5), storage().load())
        files.write(dir / "position.json") { writeUtf8("oops") }
        assertEquals(queue to null, storage().load())
        files.write(dir / "queue.json") { writeUtf8("oops") }
        assertNull(storage().load())
    }
}
