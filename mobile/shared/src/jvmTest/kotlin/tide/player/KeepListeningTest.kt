package tide.player

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.test.*
import okio.Path.Companion.toPath
import okio.fakefilesystem.FakeFileSystem
import tide.Settings
import tide.data.ListeningStore
import tide.data.listenerKey
import tide.ui.FakePlayer
import tide.ui.FakeSession
import tide.ui.NOW
import tide.ui.Songs
import kotlin.test.*

/** What ends up on "Your tide" while music plays. */
@OptIn(ExperimentalCoroutinesApi::class)
class KeepListeningTest {
    private val store = ListeningStore(FakeFileSystem(), "/listening".toPath(), Dispatchers.Unconfined)
    private val settings = tide.ui.FakeSettings(Settings())
    private val player = FakePlayer((0..3).map { Songs.track(it) })

    private fun listen(session: FakeSession = FakeSession(), steps: suspend TestScope.(FakeSession) -> Unit) = runTest {
        player.state.update { it.copy(engine = it.engine.copy(positionMs = 0)) }
        keepListening(player, store, settings, session, backgroundScope) { NOW + testScheduler.currentTime }
        runCurrent()
        steps(session)
    }
    private fun TestScope.pass(seconds: Int) { advanceTimeBy(seconds * 1000L); runCurrent() }
    private suspend fun kept(session: FakeSession) = store.plays(listenerKey(session.account.value)).map { it.track.videoId to it.seconds }

    @Test fun aListenIsKeptOnceAndGrowsWhileItPlays() = listen { session ->
        pass(29); assertEquals(emptyList(), kept(session))
        pass(2); assertEquals(listOf("v0" to 30), kept(session))
        pass(70); assertEquals(1, kept(session).size); assertTrue(kept(session)[0].second >= 90)
        player.togglePlay(); pass(300)
        val whole = kept(session).single().second
        assertTrue(whole in 96..101, "paused after 101 seconds, kept $whole")
        assertEquals(NOW, store.plays(listenerKey(session.account.value)).single().at)
    }

    @Test fun aSkippedSongDoesNotCountAndTheNextOneDoes() = listen { session ->
        pass(12); player.jumpTo(1); pass(50); player.jumpTo(2); pass(5)
        assertEquals(listOf("v1"), kept(session).map { it.first }); assertTrue(kept(session)[0].second >= 45)
    }

    @Test fun aTasteIsNotAListen() = listen { session ->
        pass(20); player.sample(listOf(Songs.track(3))); pass(200)
        assertEquals(emptyList(), kept(session))
        player.endSample(); pass(1); assertEquals(emptyList(), kept(session))
    }

    @Test fun turnedOffNothingIsKept() = listen { session ->
        settings.update { it.copy(keepListening = false) }
        pass(120); assertEquals(emptyList(), kept(session))
    }

    @Test fun itWorksWithoutAnAccount() = listen(FakeSession(false)) { session ->
        pass(40); assertEquals(listOf("v0"), kept(session).map { it.first }); assertEquals(1, store.plays("guest").size)
    }

    @Test fun signingOutRemovesItAll() = listen { session ->
        val who = listenerKey(session.account.value)
        pass(50); assertEquals(1, store.plays(who).size)
        session.signOut(); pass(1)
        assertTrue(store.plays(who).isEmpty()); assertTrue(store.plays("guest").isEmpty())
    }

    @Test fun aDeletedSongDoesNotComeBackWhileItPlaysOn() = listen { session ->
        pass(50); store.clear(listenerKey(session.account.value)); pass(20)
        assertEquals(emptyList(), kept(session))
        // What is heard from then on is new.
        pass(20); assertTrue(kept(session).single().second < 45)
    }

    @Test fun anotherAccountHasItsOwn() = listen { session ->
        val first = listenerKey(session.account.value)
        pass(40); session.switchTo(session.accounts()[1]); player.jumpTo(1); pass(40)
        assertEquals(listOf("v0"), store.plays(first).map { it.track.videoId }); assertEquals(listOf("v1"), kept(session).map { it.first })
    }
}
