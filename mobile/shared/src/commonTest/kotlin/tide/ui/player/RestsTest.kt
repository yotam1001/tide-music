package tide.ui.player

import tide.model.LyricLine
import tide.model.LyricWord
import kotlin.test.*

class RestsTest {
    private val sung = LyricLine("one two", 10_000, words = listOf(LyricWord("one", 10_000, 10_400), LyricWord("two", 10_500, 11_000)))

    @Test fun theWordsRestOnlyWhileNothingMoves() {
        val rests = Rests(listOf(sung, LyricLine("", 15_000), LyricLine("three", 20_000), LyricLine("four", 30_000)))
        assertTrue(rests.at(2_000) > 0, "long before the first line")
        assertEquals(0, rests.at(9_600), "awake before it begins")
        for (at in listOf(10_000L, 10_450, 11_300)) assertEquals(0, rests.at(at), "while it is sung and settles, at $at")
        assertTrue(rests.at(12_500) > 0, "its last word has settled")
        assertEquals(0, rests.at(17_000), "the dots of a pause breathe")
        assertEquals(0, rests.at(20_300), "a whole line lights up"); assertTrue(rests.at(22_000) > 0)
        assertEquals(0, rests.at(29_700)); assertTrue(rests.at(90_000) > 0, "after the last")
    }

    @Test fun noRestIsLongerThanTheWayToTheNextLine() {
        val rests = Rests(listOf(sung, LyricLine("three", 20_000)))
        for (at in 0L..19_999L step 7) assertTrue(at + rests.at(at) + 300 < 20_000 || rests.at(at) == 0L)
    }
}
