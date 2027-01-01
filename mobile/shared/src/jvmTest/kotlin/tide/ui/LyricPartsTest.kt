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
        assertEquals(listOf("", "one", "two", "", "three"), lines.map { it.text })
        assertEquals(listOf(0L to 9000L, 14_000L to 20_000L), lines.filter { it.text.isEmpty() }.map { it.startMs to it.endMs })
        assertEquals(1, listOf(LyricLine("one", 900, null)).withPauses().size)
    }

    @Test fun lightRunsThroughAWholeLineEarlyAndInOrder() {
        val words = sweep(LyricLine("hold me while the evening falls", 10_000, 14_000), 15_000)
        assertEquals(6, words.size)
        assertEquals(10_000L, words.first().startMs)
        assertTrue(words.zipWithNext().all { (a, b) -> a.startMs < b.startMs } && words.last().endMs < 12_000)
    }

    @Test fun everyWordSurvivesInAnyLanguage() {
        for (text in listOf("שמעתי אותך מזמזמת מעבר לקיר כל הלילה", "averyveryverylongsinglewordindeed and more", "a b c d e f g h i j k l m n o p q r s t"))
            assertEquals(text, splitLine(LyricLine(text, 0), null, short).joinToString(" ") { it.text })
        assertTrue(listOf(LyricLine("", 5), LyricLine("fits", 9)).inParts(short).size == 2)
    }
}
