package tide.ui.player

import tide.model.LyricLine
import tide.model.LyricWord
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class LyricPartsTest {
    private val short: (String) -> Boolean = { it.length <= 20 }

    @Test fun shortLinesStayWhole() {
        val line = LyricLine("Who are you", 1000, 2000)
        assertEquals(listOf(line), splitLine(line, 3000, short))
    }

    @Test fun longLinesBreakAtPausesAndShareTheTime() {
        val parts = splitLine(LyricLine("You must have been, out of your mind tonight", 10_000), 14_400, short)
        assertEquals(listOf("You must have been,", "out of your mind", "tonight"), parts.map { it.text })
        assertEquals(listOf(10_000L, 12_000L, 13_700L), parts.map { it.startMs })
        assertEquals(listOf(12_000L, 13_700L, 14_400L), parts.map { it.endMs })
    }

    @Test fun noWordIsLeftAlone() {
        val parts = splitLine(LyricLine("I could hear you humming through the wall", 0, 4000), null) { it.length <= 38 }
        assertEquals(listOf("I could hear you", "humming through the wall"), parts.map { it.text })
    }

    @Test fun timedWordsGiveEachPartItsOwnStart() {
        val words = "one two three four five six seven".split(" ").mapIndexed { i, w -> LyricWord(w, i * 500L, i * 500L + 400) }
        val parts = splitLine(LyricLine("one two three four five six seven", 0, 3400, words), 9000, short)
        assertEquals(listOf("one two three four", "five six seven"), parts.map { it.text })
        assertEquals(listOf(0L, 2000L), parts.map { it.startMs })
        assertEquals(listOf(4, 3), parts.map { it.words.size })
    }

    @Test fun longSilencesGetALineOfTheirOwn() {
        val lines = listOf(LyricLine("one", 9000, 11_000), LyricLine("two", 12_000, 14_000), LyricLine("three", 20_000, 22_000)).withPauses()
        assertEquals(listOf("", "one", "two", "", "three", ""), lines.map { it.text })
        assertEquals(listOf(0L to 9000L, 14_000L to 20_000L), lines.filter { it.text.isEmpty() }.dropLast(1).map { it.startMs to it.endMs })
        assertTrue(lines.last().startMs!! > 22_000, "The song ends after its last line, not with it")
    }

    @Test fun aSilenceThatIsOnlyLikelyHasToBeLong() {
        fun texts(next: Long) = listOf(LyricLine("one two three", 1000), LyricLine("four", next)).withPauses().map { it.text }
        assertEquals(listOf("one two three", "four", ""), texts(8_000))
        assertEquals(listOf("one two three", "", "four", ""), texts(20_000))
    }

    @Test fun aShortWordBeforeALongBreathIsNotSungForSeconds() {
        val line = LyricLine("yeah oh", 3800, 6676, listOf(LyricWord("yeah ", 3800, 4100), LyricWord("oh", 4100, 6676)))
        val (yeah, oh) = wordSpans(line)
        assertEquals(4100, yeah.endMs)
        assertTrue(oh.endMs < 4700, "${oh.endMs}")
    }

    @Test fun aLineWithoutWordTimesIsNeverTakenApart() =
        assertTrue(wordSpans(LyricLine("hold me while the evening falls", 10_000, 14_000)).isEmpty())

    @Test fun everyWordSurvivesInAnyLanguage() {
        for (text in listOf("שמעתי אותך מזמזמת מעבר לקיר כל הלילה", "averyveryverylongsinglewordindeed and more", "a b c d e f g h i j k l m n o p q r s t"))
            assertEquals(text, splitLine(LyricLine(text, 0), null, short).joinToString(" ") { it.text })
        assertTrue(listOf(LyricLine("", 5), LyricLine("fits", 9)).inParts(short).size == 2)
    }

    @Test fun aGrowingWordStaysClearOfItsNeighbours() {
        for (held in listOf(0f, .5f, 1f)) for (wide in listOf(20f, 80f, 300f, 900f))
            assertTrue(wide * growth(wide, 80f, held) / 2 <= 80f * .07f + .01f, "$wide wide, held $held")
        assertTrue(growth(80f, 80f, 1f) > growth(80f, 80f, 0f))
    }

    @Test fun aThinFrameIsToldFromAPlainGround() {
        val ink = androidx.compose.ui.graphics.Color.White; val art = androidx.compose.ui.graphics.Color(0xFF335577)
        fun framed(by: Int) = tide.ui.card.frameOf(200) { x, y -> if (x < by || y < by || x >= 200 - by || y >= 200 - by) ink else art }
        assertEquals(.025f, framed(4), .0001f)
        assertEquals(0f, framed(0)); assertEquals(0f, framed(40), "half a page of white belongs to the picture")
        assertEquals(0f, tide.ui.card.frameOf(200) { _, y -> if (y < 4) ink else art }, "a stripe is no frame")
    }
}
