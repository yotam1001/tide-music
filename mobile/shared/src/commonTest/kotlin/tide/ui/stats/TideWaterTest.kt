package tide.ui.stats

import tide.data.Bar
import tide.data.Known
import kotlin.test.*

class TideWaterTest {
    private fun at(levels: List<Float>, i: Int, part: Float) = heightAt(levels, slopes(levels), i + part)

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

    @Test fun waterBeginsWhereTheRecordDoes() {
        val bars = listOf(0, 0, 400, 100, 200).mapIndexed { i, seconds -> Bar(i.toLong(), seconds, if (i < 2) Known.No else Known.Yes) }
        val swell = swellOf(bars)
        assertEquals(.5f, swell.from); assertEquals(1f, swell.at(.5f)); assertEquals(1f, swell.at(.25f), "level, and not a climb out of nothing"); assertEquals(.25f, swell.at(.75f), .01f); assertEquals(.5f, swell.at(1f))
        // Half of the way from one span's water to another's.
        val half = Swell.Flat.towards(swell, .5f); assertEquals(.25f, half.from); assertEquals(.5f, half.at(.5f)); assertSame(swell, Swell.Flat.towards(swell, 1f))
    }
}
