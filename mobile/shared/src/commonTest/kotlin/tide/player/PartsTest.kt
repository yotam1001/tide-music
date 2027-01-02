package tide.player

import kotlin.test.*
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.*
import tide.Settings

/** Stretches of songs, one after another. */
@OptIn(ExperimentalCoroutinesApi::class)
class PartsTest {
    private class World(val test: TestScope, val storage: MemoryStorage = MemoryStorage()) {
        val clock = { test.testScheduler.currentTime + 1_000_000 }
        val engine = FakeEngine(clock)
        val music = FakeMusic()
        val player = TidePlayerController(engine, music, FakeSettings(Settings(autoplay = true)), storage, TestScope(UnconfinedTestDispatcher(test.testScheduler)).backgroundScope, clock)
        val now get() = player.state.value
        fun pass(ms: Long) { test.testScheduler.advanceTimeBy(ms); test.testScheduler.runCurrent() }
        fun three() = player.playParts(listOf(Part(track("a"), 60_000, 80_000), Part(track("b"), 30_000, 45_000), Part(track("b"), 100_000, 110_000)), 0, "Mine")
    }
    private fun world(storage: MemoryStorage = MemoryStorage(), body: World.() -> Unit) = runTest { World(this, storage).body() }

    @Test fun eachFadesInPlaysItsPartAndMakesWay() = world {
        three(); assertEquals("a" to 60_000L, engine.loads.single()); assertTrue(engine.level < .2f); assertEquals(60_000L..80_000L, now.part)
        pass(1_000); assertEquals(1f, engine.level)
        pass(18_300); assertTrue(engine.level < .9f, "fading at ${engine.level}"); assertEquals("a", now.current?.videoId)
        pass(900); assertEquals("b" to 30_000L, engine.loads.last()); assertEquals(1, now.index)
        pass(15_300); assertEquals("b" to 100_000L, engine.loads.last()); assertEquals(2, now.index)
        pass(5_000); assertEquals(1f, engine.level); assertEquals(2, now.index, "Another part of the same song has a time of its own")
    }

    @Test fun afterTheLastItIsQuietAndPlayBeginsAgain() = world {
        three(); player.jumpTo(2); pass(11_000)
        assertFalse(now.engine.playing); assertEquals(0, now.index); assertEquals(0, music.autoplayCalls.size, "Nothing is added after the last"); assertEquals(1f, engine.level)
        player.togglePlay(); assertEquals("a" to 60_000L, engine.loads.last())
    }

    @Test fun seekingOutOfAPartLetsTheSongPlayOn() = world {
        three(); pass(2_000); player.seekTo(70_000); assertNotNull(now.part)
        player.seekTo(120_000); assertNull(now.part); assertEquals(1f, engine.level)
        pass(30_000); assertEquals("a", now.current?.videoId); assertEquals(1, engine.loads.size)
        player.next(); assertEquals("b" to 30_000L, engine.loads.last())
    }

    @Test fun pausedItWaits() = world {
        three(); pass(5_000); engine.playedTo(65_000); player.togglePlay(); pass(60_000)
        assertEquals("a", now.current?.videoId); player.togglePlay(); pass(14_000); assertEquals("a", now.current?.videoId); pass(1_500); assertEquals("b", now.current?.videoId)
    }

    @Test fun previousGoesToWhereThePartBegins() = world {
        three(); pass(5_000); engine.playedTo(65_000); player.previous(); assertEquals(60_000, engine.state.value.positionMs); assertNotNull(now.part)
        player.next(); pass(1_000); player.previous(); assertEquals("a" to 60_000L, engine.loads.last())
    }

    @Test fun theSleepTimerStopsAfterThePart() = world {
        three(); player.sleepAfterTrack(true); pass(21_000)
        assertFalse(now.engine.playing); assertEquals(1, now.index); assertFalse(now.sleepAfterTrack)
    }

    @Test fun aRestartBringsThePartsBack() {
        // As it was at that moment: the test's clock runs on to the last part afterwards.
        lateinit var left: MemoryStorage
        world { three(); player.next(); left = MemoryStorage(storage.queue, storage.position) }
        world(left) { assertEquals(30_000L..45_000L, now.part); player.togglePlay(); assertEquals("b", engine.loads.last().first); pass(16_000); assertEquals("b" to 100_000L, engine.loads.last()) }
    }

    @Test fun whatIsPlayedNextIsWholeAgain() = world {
        three(); player.play(tracks("x", "y")); assertNull(now.part); assertEquals(1f, engine.level); pass(60_000); assertEquals("x", now.current?.videoId)
    }
}
