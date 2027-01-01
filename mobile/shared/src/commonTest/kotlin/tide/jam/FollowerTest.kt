package tide.jam

import kotlin.test.*

/** The cases of experiments/jam/tests/protocol_sync.rs. */
class FollowerTest {
    private val timeline = Timeline(1, 1, listOf("abcdefghijk"), 0, 1_000, false, false)
    private val view = View(timeline, 100, 1)
    private val ready = Local(generation = 1, durationMs = 30_000, ready = true, paused = true)

    @Test fun neverReusesAGeneration() {
        assertEquals(Action.Load("abcdefghijk", 42), Follower(41).decide(view, 0, ready, 0).first())
        assertFailsWith<BadJam> { Follower(Long.MAX_VALUE).decide(view, 0, ready, 0) }
    }

    @Test fun rejectedViewsChangeNothing() {
        val follower = Follower()
        follower.decide(view, 0, ready, 0)
        val next = view.copy(timeline = timeline.copy(revision = 2, queue = listOf("second00001")))
        assertFalse(follower.accepts(next, 2_500))
        assertTrue(follower.decide(next, 2_500, ready, 100).isEmpty())
        assertFalse(follower.accepts(next.copy(ageMs = STALE_MS), 0))
        assertTrue(follower.accepts(next, 0))
        follower.decide(next, 0, ready, 200)
        assertFalse(follower.accepts(view, 0))
        follower.disconnect()
        assertFalse(follower.accepts(next, 0))
    }

    @Test fun waitsForTheSongThenCatchesUpAndKeepsPause() {
        val follower = Follower()
        assertEquals(listOf(Action.Load("abcdefghijk", 1), Action.Pause(true)), follower.decide(view, 100, Local(), 0))
        assertTrue(follower.decide(view, 100, Local(), 200).isEmpty())
        assertEquals(listOf(Action.Seek(1_150), Action.Pause(false)), follower.decide(view, 100, ready, 500))
        val paused = view.copy(timeline = timeline.copy(revision = 2, paused = true, positionMs = 12_000))
        assertEquals(listOf(Action.Seek(12_000), Action.Pause(true)), follower.decide(paused, 100, ready.copy(paused = false), 4_000))
    }

    @Test fun correctionsAreLimitedAndBufferingKeepsPause() {
        val follower = Follower()
        follower.decide(view, 0, Local(), 0)
        follower.decide(view, 0, ready, 100)
        val away = ready.copy(paused = false, positionMs = 8_000)
        assertTrue(follower.decide(view, 0, away, 3_099).isEmpty())
        assertEquals(listOf(Action.Seek(1_100)), follower.decide(view, 0, away, 3_100))
        assertTrue(follower.decide(view, 0, away.copy(positionMs = 1_450), 9_000).isEmpty())
        assertEquals(listOf(Action.Pause(true)), follower.decide(view.copy(timeline = timeline.copy(paused = true)), 0, away.copy(ready = false), 9_100))
    }

    @Test fun aNewPlayOfTheSameSongReloads() {
        val follower = Follower()
        follower.decide(view, 0, Local(), 0)
        val again = view.copy(timeline = timeline.copy(revision = 2, playId = 2))
        assertEquals(Action.Load("abcdefghijk", 2), follower.decide(again, 0, ready, 1_000).first())
        assertEquals(listOf(Action.Pause(true)), follower.disconnect())
        assertTrue(follower.decide(again, 0, ready, 2_000).isEmpty())
    }

    @Test fun staleHostsSlowRepliesAndLostConnectionsPause() {
        val follower = Follower()
        follower.decide(view, 0, Local(), 0)
        val playing = ready.copy(paused = false)
        assertTrue(follower.networkFailure(playing, 2_999).isEmpty())
        assertEquals(listOf(Action.Pause(true)), follower.networkFailure(playing, 3_000))
        assertEquals(listOf(Action.Pause(true)), follower.decide(view.copy(ageMs = STALE_MS), 0, playing, 6_000))
        assertEquals(listOf(Action.Pause(true)), follower.decide(view, 2_001, playing, 7_000))
        assertEquals(listOf(Action.Pause(true)), follower.decide(view, 0, playing.copy(durationMs = 1_150), 8_000))
    }
}
