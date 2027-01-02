@file:OptIn(ExperimentalCoroutinesApi::class)

package tide.ui.experiments

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.test.*
import tide.ui.*
import tide.ui.state.TideUi
import kotlin.random.Random
import kotlin.test.*

class GuessTest {
    @Test fun everyRoundHasOneRightAnswerAndThreeOthers() {
        val made = deal((0..17).map { Songs.track(it) }, 10, Random(5))
        assertEquals(10, made.size); assertEquals(10, made.map { it.song.videoId }.toSet().size)
        made.forEach { round ->
            assertEquals(4, round.answers.map { it.title }.toSet().size); assertEquals(1, round.answers.count { it === round.song })
            assertTrue(round.answers.any { it !== round.song && it.artist == round.song.artist } || (0..17).count { Songs.track(it).artist == round.song.artist } == 1)
        }
        assertTrue(deal((0..5).map { Songs.track(it) }, 10, Random(5)).isEmpty(), "Too few to choose from")
    }

    @Test fun soonerIsWorthMore() { assertEquals(100, pointsAt(0)); assertEquals(55, pointsAt(7_500)); assertEquals(10, pointsAt(ROUND_MS)); assertEquals(10, pointsAt(90_000)) }

    private fun game(steps: TestScope.(Fake, TideUi, GuessModel) -> Unit) = runTest {
        val fake = Fake(listening = listened(30))
        val ui = TideUi(fake.graph, FixedClock, StandardTestDispatcher(testScheduler)); runCurrent()
        val model = GuessModel(ui, backgroundScope, Random(3)); runCurrent()
        steps(fake, ui, model)
    }
    private fun Fake.at(ms: Long) = player.state.update { it.copy(engine = it.engine.copy(positionMs = ms)) }

    @Test fun theLockScreenDoesNotGiveItAway() = game { fake, _, model ->
        val shown = fake.player.state.value
        assertTrue(shown.sampling); assertEquals(model.round!!.song.videoId, shown.current!!.videoId)
        shown.queue.forEach { assertEquals("Guess the song", it.title); assertNull(it.artworkUrl) }
    }

    @Test fun aWholeGame() = game { fake, _, model ->
        fake.at(1_500); model.guess(model.round!!.song); assertTrue(model.revealed); assertEquals(91, model.points)
        model.guess(model.round!!.song); assertEquals(1, model.results.size, "Only the first answer counts")
        model.next(); assertEquals(1, model.at); assertFalse(model.revealed)
        fake.at(3_000); model.guess(model.round!!.answers.first { it !== model.round!!.song }); assertEquals(91, model.points)
        model.next(); fake.at(ROUND_MS); advanceTimeBy(60); runCurrent()
        assertTrue(model.revealed, "Time is up"); assertNull(model.results.last().afterMs)
        repeat(7) { model.next(); fake.at(0); model.guess(model.round!!.song) }
        assertTrue(model.last); model.next()
        assertTrue(model.over); assertTrue(model.record); assertEquals(791, model.points); assertEquals(791, fake.settings.settings.value.guessBest)
        model.begin(); runCurrent(); assertFalse(model.over); assertEquals(0, model.points); assertEquals(791, model.best)
    }

    @Test fun aSongThatDoesNotPlayIsLeftOut() = game { fake, _, model ->
        val first = model.round!!.song
        fake.player.state.update { it.copy(error = "Skipped it") }; advanceTimeBy(60); runCurrent()
        assertNotSame(first, model.round!!.song); assertTrue(model.results.isEmpty()); assertFalse(model.revealed)
        model.guess(model.round!!.song); assertTrue(model.revealed)
    }
}
