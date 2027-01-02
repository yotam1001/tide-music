package tide.ui.player

import kotlin.test.*

class BeatTest {
    @Test fun whateverMovesSlowlyMovesInTheSameFrame() {
        for (at in listOf(0L, 1, 41, 42, 1_000, 987_654)) for (wait in listOf(BEAT, 80, 200, 1_000)) {
            val next = at + toBeat(at, wait)
            assertEquals(0, next % BEAT); assertTrue(next > at); assertTrue(next - at <= wait + BEAT / 2 + 1, "$wait became ${next - at}")
        }
    }
}
