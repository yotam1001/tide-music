package tide.ui.stats

import kotlin.test.*

class TideWaterTest {
    /** The same curve the page draws, [part] of the way from day [i] to the next. */
    private fun at(levels: List<Float>, i: Int, part: Float): Float {
        val s = slopes(levels); val u = 1 - part
        val a = levels[i]; val d = levels[i + 1]
        return u * u * u * a + 3 * u * u * part * (a + s[i] / 3) + 3 * u * part * part * (d - s[i + 1] / 3) + part * part * part * d
    }

    @Test fun theWaterNeverPassesWhatWasHeard() {
        for (levels in listOf(listOf(.2f, 1f, .3f, .3f, 0f, .9f, .85f), listOf(0f, 0f, 1f, 0f, 0f), List(7) { 0f }, listOf(.1f, .2f, .9f, 1f, .05f), listOf(1f, .5f))) for (i in 0 until levels.lastIndex) {
            val between = minOf(levels[i], levels[i + 1]) - 1e-4f..maxOf(levels[i], levels[i + 1]) + 1e-4f
            assertEquals(levels[i], at(levels, i, 0f)); assertEquals(levels[i + 1], at(levels, i, 1f), 1e-5f)
            for (step in 1..9) assertTrue(at(levels, i, step / 10f) in between, "$levels between day $i and ${i + 1}")
        }
    }

    @Test fun crestsAndQuietDaysLieFlat() {
        val s = slopes(listOf(.2f, 1f, .3f, 0f, 0f, .5f))
        assertEquals(listOf(0f, 0f), listOf(s[0], s[1])); assertEquals(listOf(0f, 0f, 0f), s.takeLast(3)); assertTrue(s[2] < 0)
    }
}
