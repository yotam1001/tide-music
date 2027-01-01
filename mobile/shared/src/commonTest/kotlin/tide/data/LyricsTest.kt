package tide.data

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import okio.Path.Companion.toPath
import okio.fakefilesystem.FakeFileSystem
import tide.model.*
import kotlin.test.*

private const val WORDS = """version: '1.0'
metadata:
  title: Example
lines:
- text: I didn't go
  start_ms: 1000
  end_ms: 3000
  words:
  - text: 'I '
    start_ms: 1000
  - text: 'didn''t '
    start_ms: 1500
  - text: go
    start_ms: 2000
- text: ''
  start_ms: 3000
- text: "Last \"one\""
  start_ms: 4000
plain: |
  lines:
  - ignored
"""

@OptIn(ExperimentalCoroutinesApi::class)
class LyricsTest {
    private val track = Track("aaaaaaaaaaa", "Example (Live)", "Some One", durationSeconds = 200)

    @Test fun readsWordTimes() {
        val lines = assertNotNull(wordTimedLines(WORDS, 200))
        assertEquals(listOf("I didn't go", "", "Last \"one\""), lines.map { it.text })
        assertEquals(listOf(LyricWord("I ", 1000, 1500), LyricWord("didn't ", 1500, 2000), LyricWord("go", 2000, 3000)), lines[0].words)
        assertTrue(lines[2].words.isEmpty())
    }

    @Test fun refusesAnythingUnusual() {
        for (bad in listOf(
            WORDS.replace("text: go", "text: &a go"), WORDS.replace("text: go", "text: !!str go"), WORDS.replace("text: go", "text: |"),
            WORDS.replace("start_ms: 4000", "start_ms: 10"), WORDS.replace("start_ms: 4000", "start_ms: 999999"),
            WORDS.replace("start_ms: 2000", "start_ms: x"), WORDS.replace("lines:\n- text", "lines: [\n- text"), "lines:\n", "",
        )) assertNull(wordTimedLines(bad, 200), bad)
        val mismatch = assertNotNull(wordTimedLines(WORDS.replace("text: go", "text: went"), 200))
        assertTrue(mismatch[0].words.isEmpty())
        val hebrew = assertNotNull(wordTimedLines("lines:\n  - text: שלום\n    start_ms: 5\n    words:\n      - text: שלום\n        start_ms: 5\n", 200))
        assertEquals("שלום", hebrew.single().text)
        assertTrue(hebrew.single().words.isEmpty())
    }

    @Test fun readsLrc() {
        val lines = assertNotNull(lrcLines("[ar:x]\n[00:10.5][01:00.25] Twice\n[00:05] First\n[00:20.000]", 200))
        assertEquals(listOf(5000L, 10_500L, 20_000L, 60_250L), lines.map { it.startMs })
        assertEquals("", lines[2].text)
        assertNull(lrcLines("[offset:+500]\n[00:01] a", 200))
        assertNull(lrcLines("[10:00] past the end", 200))
        assertNull(lrcLines("no times", 200))
    }

    private fun record(title: String = "example live", artist: String = "SOME ONE", duration: String = "201.4", synced: String = "[00:01.00] Hello") =
        """{"trackName":"$title","artistName":"$artist","duration":$duration,"hasWordSync":false,"syncedLyrics":"$synced"}"""

    @Test fun lrclibMatchesCarefullyAndCarriesNoAccount() = runTest {
        val server = FakeServer {
            when {
                it.host != "lrclib.net" -> json("""{}""")
                it.url.contains("/get") -> json("{}", 404)
                else -> json("[${record(title = "Other")},${record(duration = "230")},${record()}]")
            }
        }
        val service = YouTubeMusicService(server.client, FakeSession(true)) { true }
        val lyrics = assertNotNull(service.lyrics(track))
        assertEquals("Source: LRCLIB" to "Hello", lyrics.source to lyrics.lines.single().text)
        val outside = server.seen.filter { it.host == "lrclib.net" }
        assertEquals(2, outside.size)
        for (request in outside) {
            val names = request.request.headers.names().map { it.lowercase() }
            assertTrue(names.none { it in setOf("cookie", "authorization", "origin") || it.startsWith("x-goog") || it.startsWith("x-origin") }, names.toString())
            assertTrue(request.header("User-Agent")!!.startsWith("Tide"))
        }
        assertEquals("200", outside[0].request.url.parameters["duration"])
    }

    @Test fun aRemixFindsTheWordsFiledUnderThePlainTitle() = runTest {
        fun plain(title: String, artist: String = "A") = unversioned(track.copy(title = title, artist = artist, artists = emptyList()))?.title
        assertEquals("(I Just) Died In Your Arms", plain("(I Just) Died In Your Arms (Extended Remix)"))
        assertEquals("Song", plain("Song (feat. B) [2011 Remaster]"))
        assertEquals("Song", plain("Song - Remastered 2011"))
        assertNull(plain("(I Just) Died In Your Arms"))
        assertNull(plain("Hallelujah (Amen)"))
        val server = FakeServer {
            when {
                it.host != "lrclib.net" -> json("""{}""")
                it.url.contains("/get") -> json("{}", 404)
                else -> json("[${record(title = "Tune", duration = "204")},${record(title = "Tune", duration = "200.6")}]")
            }
        }
        val service = YouTubeMusicService(server.client, FakeSession(false)) { true }
        assertNotNull(service.lyrics(track.copy(title = "Tune (Extended Remix)")))
    }

    @Test fun lrclibIsOptionalAndRespectsItsLimit() = runTest {
        val server = FakeServer { if (it.host == "lrclib.net") json("", 429, "Retry-After" to "100") else json("{}") }
        val service = YouTubeMusicService(server.client, FakeSession(false)) { true }
        assertNull(service.lyrics(track))
        assertNull(service.lyrics(track))
        assertEquals(1, server.seen.count { it.host == "lrclib.net" })
        val off = YouTubeMusicService(server.client, FakeSession(false)) { false }
        server.seen.clear()
        off.lyrics(track)
        assertTrue(server.seen.none { it.host == "lrclib.net" })
    }

    @Test fun savedLyricsNeedNoRequest() = runTest {
        val files = FakeFileSystem()
        val store = LyricsStore(files, "/downloads".toPath(), UnconfinedTestDispatcher(testScheduler))
        val server = FakeServer { json("{}", 500) }
        val service = YouTubeMusicService(server.client, FakeSession(false), saved = store) { true }
        val words = Lyrics(listOf(LyricLine("Hello", 1_000, 2_000, listOf(LyricWord("Hello", 1_000, 2_000)))), true, "Source: LRCLIB")
        store.write(track.videoId, words)
        assertEquals(words, service.lyrics(track))
        assertTrue(server.seen.isEmpty())
        files.write("/downloads/${track.videoId}.lyrics".toPath()) { writeUtf8("{\"lines\":") }
        assertNull(store.read(track.videoId))
        store.write(track.videoId, words)
        store.delete(track.videoId)
        store.delete(track.videoId)
        assertNull(store.read(track.videoId))
        store.write("../../secret", words)
        assertNull(store.read("../../secret"))
        assertTrue(files.list("/downloads".toPath()).isEmpty())
    }

    @Test fun artworkSizes() {
        assertEquals("https://lh3.googleusercontent.com/a=w544-h544-l90-rj", resizedArtwork("https://lh3.googleusercontent.com/a=w60-h60-l90-rj"))
        assertEquals("https://lh3.googleusercontent.com/a=w1305-h544-p-l90-rj", resizedArtwork("https://lh3.googleusercontent.com/a=w1080-h450-p-l90-rj"))
        assertEquals("https://yt3.ggpht.com/a=s544", resizedArtwork("https://yt3.ggpht.com/a=s192"))
        assertEquals("https://i.ytimg.com/vi/x/hq.jpg?sqp=1", resizedArtwork("https://i.ytimg.com/vi/x/hq.jpg?sqp=1"))
        fun best(url: String) = bestArtwork(LenientJson.parseToJsonElement("""[{"url":"$url","width":60,"height":60}]"""))
        for (bad in listOf("http://i.ytimg.com/a", "https://evil.com/a", "https://i.ytimg.com.evil.com/a", "https://u@i.ytimg.com/a", "https://i.ytimg.com:8/a")) assertNull(best(bad), bad)
        assertEquals("https://i.ytimg.com/a", best("//i.ytimg.com/a"))
    }
}
