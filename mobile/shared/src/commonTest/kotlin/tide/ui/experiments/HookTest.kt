package tide.ui.experiments

import tide.model.LyricLine
import tide.model.Lyrics
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class HookTest {
    /** One line every five seconds from ten seconds in. */
    private fun sung(vararg lines: String, synced: Boolean = true) = Lyrics(lines.mapIndexed { i, text -> LyricLine(text, if (synced) 10_000L + i * 5_000 else null) }, synced, "")

    private val song = arrayOf("Morning on the quay", "Nobody awake but me", "Slow harbour, hold me", "While the evening falls", "", "Second verse is new", "Nothing like the first", "Slow Harbour hold me!", "While the evening falls")

    @Test fun theLinesThatComeBackAreTheChorus() {
        assertEquals(20_000, chorusOf(sung(*song)))
        assertEquals(19_100, hookOf(sung(*song), 200_000), "A breath before it")
    }

    @Test fun anEchoIsNotAChorus() {
        assertNull(chorusOf(sung("Hey now", "Hey now", "Hey now", "Something else")))
        assertNull(chorusOf(sung("One", "Two", "Three")))
        assertNull(chorusOf(sung(*song, synced = false)))
    }

    @Test fun anOhThatReturnsOftenLosesToARealLine() {
        assertEquals(25_000, chorusOf(sung("Oh", "This is a verse", "Here it goes on", "We were only ever passing through", "Every light we left is calling you", "Oh", "Another verse", "Then again", "We were only ever passing through", "Every light we left is calling you", "Oh")))
    }

    @Test fun withoutWordsItStartsAThirdIn() {
        assertEquals(64_000, hookOf(null, 200_000)); assertEquals(75_000, hookOf(null, 900_000))
        assertEquals(0, hookOf(null, 20_000), "A very short one from the start"); assertEquals(0, hookOf(null, 0))
    }

    @Test fun aLateChorusStillLeavesSomethingToHear() = assertEquals(25_000 - 0L, hookOf(sung(*Array(6) { "Line number $it" }, "The chorus comes at last", "Another one", "Then some more", "The chorus comes at last"), 50_000))
}
