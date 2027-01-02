package tide.player

import kotlin.test.*
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.*
import tide.Settings

/** A song that is only tasted, while the listener's own queue waits. */
@OptIn(ExperimentalCoroutinesApi::class)
class SampleTest {
    private class World(test: TestScope, autoplay: Boolean = false) {
        val clock = { test.testScheduler.currentTime + 1_000_000 }
        val engine = FakeEngine(clock)
        val music = FakeMusic()
        val storage = MemoryStorage()
        val player = TidePlayerController(engine, music, FakeSettings(Settings(autoplay = autoplay)), storage, TestScope(UnconfinedTestDispatcher(test.testScheduler)).backgroundScope, clock)
        val now get() = player.state.value
        val ids get() = now.queue.map { it.videoId }
    }

    private fun world(autoplay: Boolean = false, body: World.() -> Unit) = runTest { World(this, autoplay).body() }

    @Test fun theQueueComesBackWhereItWas() = world {
        player.play(tracks("a", "b", "c"), 1, "Mix", "PL1"); player.setRepeat(RepeatMode.All); engine.playedTo(42_000)
        player.sample(tracks("x", "y"), 60_000)
        assertTrue(now.sampling); assertEquals("x" to 60_000L, engine.loads.last()); assertEquals("y", engine.upNext?.videoId)
        player.sample(tracks("y", "z"), 30_000); assertEquals(listOf("y", "z"), ids)
        player.endSample()
        assertFalse(now.sampling); assertEquals(listOf("a", "b", "c"), ids); assertEquals(1, now.index)
        assertEquals("b" to 42_000L, engine.loads.last()); assertTrue(now.engine.playing); assertEquals("c", engine.upNext?.videoId)
        assertEquals("Mix", now.contextTitle); assertEquals("PL1", now.contextPlaylistId); assertEquals(RepeatMode.All, now.repeat)
    }

    @Test fun whatWasPausedStaysPaused() = world {
        player.play(tracks("a", "b"), 0); engine.playedTo(9_000); player.togglePlay()
        player.sample(tracks("x")); player.endSample()
        assertFalse(now.engine.playing); assertEquals(9_000, now.engine.positionMs)
        player.togglePlay(); assertEquals("a" to 9_000L, engine.loads.last())
    }

    @Test fun nothingBeforeIsNothingAfter() = world {
        player.sample(tracks("x")); player.endSample()
        assertEquals(-1, now.index); assertNull(engine.state.value.videoId); assertTrue(ids.isEmpty())
        player.endSample(); assertTrue(ids.isEmpty(), "Ending twice does nothing")
    }

    @Test fun queuedMeanwhileJoinsTheWaitingQueue() = world {
        player.play(tracks("a", "b"), 0)
        player.sample(tracks("x")); player.addToQueue(tracks("x")); player.playNext(tracks("n"))
        assertEquals(listOf("x"), ids); assertNull(engine.upNext)
        player.endSample(); assertEquals(listOf("a", "n", "b", "x"), ids); assertEquals("n", engine.upNext?.videoId)
    }

    @Test fun queuedOverNothingWaitsToBePlayed() = world {
        player.sample(tracks("x")); player.addToQueue(tracks("x")); player.addToQueue(tracks("y")); player.endSample()
        assertEquals(listOf("x", "y"), ids); assertEquals(0, now.index); assertFalse(now.engine.playing)
    }

    @Test fun otherMusicTakesOver() = world {
        player.play(tracks("a", "b"), 0); player.sample(tracks("x"), 50_000); val loads = engine.loads.size
        player.playRadio(track("x"))
        assertFalse(now.sampling); assertEquals(loads, engine.loads.size, "The tasted song simply plays on")
        player.endSample(); assertEquals(listOf("x"), ids)
    }

    @Test fun aTasteIsNeitherSavedNorFollowedByAutoplay() = world(autoplay = true) {
        player.play(tracks("a", "b", "c", "d", "e"), 0); val saved = storage.queue; val calls = music.autoplayCalls.size
        player.sample(tracks("x")); engine.playedTo(199_000); engine.finishSong()
        assertEquals(calls, music.autoplayCalls.size); assertEquals(saved, storage.queue); assertEquals("a", storage.position?.videoId)
        player.endSample(); assertEquals("a", now.current?.videoId)
    }

    @Test fun stoppingEndsTheTasteToo() = world {
        player.play(tracks("a", "b"), 0); player.sample(tracks("x")); player.stop()
        assertFalse(now.sampling); assertFalse(now.engine.playing); assertEquals(listOf("a", "b"), ids)
    }
}
