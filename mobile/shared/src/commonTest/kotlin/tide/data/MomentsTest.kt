package tide.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.*
import okio.Path.Companion.toPath
import okio.fakefilesystem.FakeFileSystem
import tide.model.Account
import tide.model.LyricLine
import tide.model.Lyrics
import tide.model.Track
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class MomentsTest {
    private val song = Lyrics((0..9).map { LyricLine("Line $it", 20_000L + it * 6_000, 25_000L + it * 6_000) }, true, "")

    @Test fun withTimedLinesAPartIsWholeLines() {
        val part = partAround(song, 45_000, 200_000)
        assertEquals(32_000L..55_000L, part); assertTrue(part.first in edges(song) && part.last in edges(song))
        assertEquals("Line 4", lineIn(song, part, 45_000))
    }

    @Test fun withoutThemItIsAboutTwentySeconds() {
        assertEquals(48_000L..68_000L, partAround(null, 60_000, 200_000)); assertEquals("", lineIn(null, 0L..1L, 0))
        assertEquals(0L..10_000L, partAround(null, 2_000, 200_000)); assertEquals(185_000L..200_000L, partAround(null, 197_000, 200_000))
        partAround(null, 0, 6_000).let { assertTrue(it.last - it.first >= SHORTEST_MS && it.last <= 6_000) }
    }

    private fun track(id: String) = Track(id, "Song $id", "Artist")

    @Test fun eachListenerHasTheirOwnAndSigningOutTakesThemAll() = runTest {
        val files = FakeFileSystem(); val store = MomentStore(files, "/moments".toPath(), Dispatchers.Unconfined)
        store.keep("1", Moment(1, track("a"), 0, 20_000, "one")); store.keep("1", Moment(2, track("b"), 0, 20_000)); store.keep("2", Moment(1, track("c"), 0, 20_000))
        assertEquals(listOf(2L, 1L), store.all("1").map { it.id }, "The newest first")
        store.keep("1", Moment(1, track("a"), 5_000, 20_000, "one")); assertEquals(5_000, store.all("1").last().fromMs); assertEquals(2, store.all("1").size)
        store.remove("1", 2); assertEquals(1, store.all("1").size); assertEquals(1, store.all("2").size)
        val session = object : SessionStore {
            override val account = MutableStateFlow<Account?>(Account("Someone")); override val rejected = MutableStateFlow(false)
            override suspend fun adopt(cookieHeader: String, userAgent: String) = account.value!!
            override suspend fun accounts() = listOfNotNull(account.value)
            override suspend fun switchTo(account: Account) { this.account.value = account }
            override suspend fun signOut() { account.value = null }
        }
        forgetMoments(store, session, TestScope(UnconfinedTestDispatcher(testScheduler)).backgroundScope)
        session.switchTo(Account("Someone else", index = 1)); assertEquals(1, store.all("1").size, "Changing accounts keeps them")
        session.signOut(); assertTrue(store.all("1").isEmpty() && store.all("2").isEmpty()); assertTrue(files.list("/moments".toPath()).isEmpty())
    }
}
