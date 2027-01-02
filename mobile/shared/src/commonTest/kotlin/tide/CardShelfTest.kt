package tide

import okio.Path.Companion.toPath
import okio.fakefilesystem.FakeFileSystem
import kotlin.test.*

class CardShelfTest {
    private val files = FakeFileSystem()
    private val folder = "/cache/cards".toPath()
    private val day = 24 * 60 * 60_000L
    private var now = 1_800_000_000_000L
    private val shelf = CardShelf(files, folder) { now }

    @Test fun aPictureStaysADayAndNoLonger() {
        val first = shelf.keep { writeUtf8("one") }
        now += day - 1
        val second = shelf.keep { writeUtf8("two") }
        assertEquals("one", files.read(first) { readUtf8() }, "The other app may still be reading it")
        now += 1
        shelf.sweep()
        assertEquals(listOf(second), files.list(folder))
    }

    @Test fun nothingElseIsTouched() {
        shelf.sweep()
        files.createDirectories(folder)
        for (name in listOf("notes.png", "tide-lyrics-.png", "tide-lyrics-x.png")) files.write(folder / name) { writeUtf8("") }
        now += 9 * day
        shelf.sweep()
        assertEquals(3, files.list(folder).size)
    }
}
