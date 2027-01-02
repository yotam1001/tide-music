package tide.player

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class ListeningTest {
    private val listening = Listening()
    private var now = 1_000_000L

    /** Plays for [seconds] in steps of five; how often it counted. */
    private fun play(seconds: Int, from: Int = 0, song: String = "a", index: Int = 0, duration: Long = 200_000, playing: Boolean = true) =
        (0..seconds step 5).count { s -> if (s > 0) now += 5_000; listening.observe(song, index, playing, (from + s) * 1000L, duration, now) }

    @Test fun aPlayCountsOnceAfterHalfAMinute() {
        assertEquals(0, play(25))
        assertEquals(1, play(100, from = 25))
    }

    @Test fun shortSongsCountAtHalf() {
        assertEquals(0, play(5, duration = 20_000))
        assertEquals(1, play(10, from = 5, duration = 20_000))
    }

    @Test fun pausesJumpsAndSleepAddNothing() {
        assertEquals(0, play(300, playing = false))
        now += 5_000
        assertFalse(listening.observe("a", 0, true, 190_000, 200_000, now))
        now += 3_600_000
        assertFalse(listening.observe("a", 0, true, 195_000, 200_000, now))
    }

    @Test fun theNextSongAndARepeatAreNewPlays() {
        assertEquals(1, play(40))
        assertEquals(1, play(40, song = "b", index = 1))
        assertEquals(0, play(150, from = 40, song = "b", index = 1))
        assertEquals(1, play(40, song = "b", index = 1))
    }

    @Test fun aRepeatSeenSomeSecondsLateIsStillANewPlay() {
        assertEquals(1, play(195)); now += 5_000
        assertEquals(1, play(40, from = 4)); assertEquals(0, play(100, from = 45))
        // And a very short song doesn't start again at every look.
        assertEquals(1, (0..12).count { now += 1_000; listening.observe("short", 1, true, it * 1000L, 12_000, now) })
    }
}
