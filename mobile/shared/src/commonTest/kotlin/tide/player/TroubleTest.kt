package tide.player

import kotlin.test.*
import tide.data.MusicError

class TroubleTest {
    @Test fun onlyOfflineWaitsAsLongAsItTakes() {
        assertEquals(listOf(0L, 1_000L, 5_000L, 5_000L), listOf(1, 2, 6, 60).map { retryDelayMs(MusicError.Offline(), it) })
        assertEquals(listOf(3_000L, null), listOf(1, 2).map { retryDelayMs(MusicError.ServerTrouble(), it) })
        for (error in listOf(MusicError.RateLimited(5), MusicError.Unexpected("x"), MusicError.Unavailable("x"), MusicError.SignedOut())) {
            assertNull(retryDelayMs(error, 1))
        }
    }

    @Test fun backoffGrowsAndHonoursWhatYouTubeAsked() {
        var now = 5_000L
        val backoff = Backoff { now }
        assertEquals(0, backoff.leftMs)
        backoff.refused(null)
        assertEquals(60_000, backoff.leftMs)
        now += 60_000
        assertEquals(0, backoff.leftMs)
        backoff.refused(1)
        assertEquals(120_000, backoff.leftMs)
        backoff.refused(7_200)
        assertEquals(7_200_000, backoff.leftMs)
        repeat(50) { backoff.refused(null) }
        assertEquals(3_600_000, backoff.leftMs)
        backoff.worked()
        assertEquals(0, backoff.leftMs)
        backoff.refused(null)
        assertEquals(60_000, backoff.leftMs)
    }

    @Test fun onlyAnExpectedPositionIsNoNews() {
        val queue = tracks("a", "b")
        fun at(position: Long, time: Long, playing: Boolean = true) =
            PlayerState(queue, 0, EngineState("a", playing, false, position, time, 200_000))
        val shown = at(10_000, 1_000)
        assertTrue(sameButForTime(shown, at(11_400, 2_000), 1f))
        assertFalse(sameButForTime(shown, at(11_600, 2_000), 1f))
        assertFalse(sameButForTime(shown, at(10_000, 2_000), 1f))
        assertTrue(sameButForTime(shown, at(12_000, 2_000), 2f))
        assertFalse(sameButForTime(shown, at(11_000, 2_000, playing = false), 1f))
        assertFalse(sameButForTime(shown, at(11_000, 2_000).copy(index = 1), 1f))
        val paused = at(10_000, 1_000, playing = false)
        assertTrue(sameButForTime(paused, at(10_000, 9_000, playing = false), 1f))
        assertFalse(sameButForTime(paused, at(10_200, 9_000, playing = false), 1f))
    }
}
