package tide.ui.moments

import tide.data.Moment
import tide.model.Track
import kotlin.test.Test
import kotlin.test.assertEquals

class TrimTest {
    private val within = 30_000L..94_000L
    private fun moment(from: Long, to: Long) = Moment(1, Track("a", "A", "B"), from, to)

    @Test fun theLineShowsThePartFromClose() {
        assertEquals(38_000L..102_000L, window(moment(60_000, 80_000), 200_000)); assertEquals(0L..64_000L, window(moment(5_000, 25_000), 200_000))
        assertEquals(136_000L..200_000L, window(moment(185_000, 200_000), 200_000)); assertEquals(0L..40_000L, window(moment(10_000, 30_000), 40_000))
    }

    @Test fun anEndStaysInsideTheSongAndItsPartWithinReason() {
        val part = 60_000L..80_000L
        assertEquals(50_000L..80_000L, moved(part, true, 50_000, within)); assertEquals(75_000L..80_000L, moved(part, true, 79_000, within)); assertEquals(30_000L..80_000L, moved(part, true, 0, within))
        assertEquals(60_000L..94_000L, moved(part, false, 300_000, within)); assertEquals(60_000L..65_000L, moved(part, false, 10_000, within))
    }

    @Test fun itLandsOnALineThatIsNear() { assertEquals(61_000, settled(60_200, listOf(50_000, 61_000))); assertEquals(58_000, settled(58_000, listOf(50_000, 61_000))) }
}
