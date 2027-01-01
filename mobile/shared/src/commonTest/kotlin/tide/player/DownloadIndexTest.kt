package tide.player

import kotlin.test.*
import okio.Path.Companion.toPath
import okio.fakefilesystem.FakeFileSystem

class DownloadIndexTest {
    private val files = FakeFileSystem()
    private val directory = "/downloads".toPath()
    private val sizes = mutableMapOf<String, Long>()

    private fun index() = DownloadIndex(files, directory)
    /** What a new process would find. */
    private fun restarted() = index().read { sizes[it] ?: 0 }.associate { it.track.videoId to it.status }
    private fun song(id: String, status: DownloadStatus = DownloadStatus.Queued, length: Long = 0) =
        SavedDownload(track(id), status, AudioQuality.High, format = "f".takeIf { length != 0L }, length = length)

    @Test fun readsTheListOlderVersionsWrote() {
        files.createDirectories(directory)
        files.write(directory / "index.json") {
            writeUtf8("""{"songs":[{"track":{"videoId":"a","title":"A","artist":"X"},"status":"Done","quality":"High","format":"m|9|0","length":9,"gainDb":-2.5},""" +
                """{"track":{"videoId":"b","title":"B","artist":"X"},"status":"Downloading","quality":"Low","format":null,"length":0,"gainDb":null}]}""")
        }
        val old = index().read { 0 }
        assertEquals(listOf(DownloadStatus.Done, DownloadStatus.Downloading), old.map { it.status })
        assertEquals(-2.5f, old[0].gainDb)
        assertEquals(AudioQuality.Low, old[1].quality)
        assertNull(old[0].reason)
    }

    @Test fun everyStepSurvivesTheEndOfTheProcess() {
        val index = index()
        assertTrue(index.read { 0 }.isEmpty())
        index.write(listOf(song("a"), song("b")))
        val before = files.read(directory / "index.json") { readUtf8() }
        index.note(song("a", DownloadStatus.Downloading, 9))
        assertEquals("f", index().read { 0 }[0].format, "the part on disk can go on")
        sizes["a"] = 9
        assertEquals(DownloadStatus.Done, restarted()["a"], "renamed, but not noted yet")
        index.note(song("a", DownloadStatus.Done, 9))
        index.note(song("b", DownloadStatus.Downloading, 5))
        assertEquals(mapOf("a" to DownloadStatus.Done, "b" to DownloadStatus.Downloading), restarted())
        index.note(song("b", DownloadStatus.Failed, 5).copy(reason = "Why"))
        assertEquals("Why", index().read { 0 }[1].reason)
        assertEquals(before, files.read(directory / "index.json") { readUtf8() }, "the long list was left alone")
    }

    @Test fun notesCountOnlyForTheirOwnList() {
        val index = index()
        index.write(listOf(song("a"), song("b")))
        index.note(song("a", DownloadStatus.Failed))
        val notes = files.read(directory / "recent.json") { readUtf8() }
        // Asked for again and the other removed; then the process ends before the notes are cleared.
        index.write(listOf(song("a")))
        assertFalse(files.exists(directory / "recent.json"))
        files.write(directory / "recent.json") { writeUtf8(notes) }
        assertEquals(mapOf("a" to DownloadStatus.Queued), restarted())
        index.note(song("gone", DownloadStatus.Done))
        assertEquals(setOf("a"), restarted().keys)
        files.write(directory / "recent.json") { writeUtf8("{\"songs") }
        assertEquals(mapOf("a" to DownloadStatus.Queued), restarted())
    }
}
