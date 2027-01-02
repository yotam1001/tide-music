@file:OptIn(ExperimentalCoroutinesApi::class)

package tide.ui.experiments

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.*
import tide.Settings
import tide.ui.*
import tide.ui.state.TideUi
import kotlin.test.*

class DipTest {
    private fun dip(fake: Fake, steps: TestScope.(TideUi, DipModel) -> Unit) = runTest {
        val ui = TideUi(fake.graph, FixedClock, StandardTestDispatcher(testScheduler))
        ui.experiments.start(DipFeature)
        val model = DipModel(ui, backgroundScope, kotlin.random.Random(3))
        runCurrent(); steps(ui, model)
    }

    @Test fun itOffersOnlyWhatIsNewAndNoArtistTwiceInARow() = dip(Fake(FakeMusic(near = (0..40).map { Songs.track(it) } + (0..40).map { Many.track(it) }), listening = listened(20))) { _, model ->
        assertTrue(model.pages.size >= 6)
        assertEquals(model.pages.size, model.pages.map { it.track.videoId }.toSet().size)
        assertTrue(model.pages.all { it.why.startsWith("Because you play ") })
        assertTrue(model.pages.none { (it.track.title to it.track.artist) in Tunes.names }, "Played before")
    }

    @Test fun aTasteStartsAtTheHookWithTheNextBehindIt() {
        val fake = Fake(FakeMusic(near = (0..40).map { Many.track(it) }), listening = listened(20))
        dip(fake) { _, model ->
            fake.player.calls.clear(); model.taste(1); runCurrent()
            val (now, next) = model.pages.slice(1..2).map { it.track }
            assertEquals("sample [${now.videoId}, ${next.videoId}] ${hookOf(Songs.lyrics, now.durationSeconds!! * 1000L)}", fake.player.calls.single())
        }
    }

    @Test fun whatIsQueuedBringsMoreOfTheSame() = dip(Fake(FakeMusic(near = (0..120).map { Many.track(it) }), listening = listened(20))) { _, model ->
        val liked = model.pages[0].track; model.more(liked, "Because you queued it"); runCurrent()
        assertEquals("Because you queued it", model.pages[2].why); assertTrue(model.pages[1].why.startsWith("Because you play "))
    }

    @Test fun withoutAnythingNewItSaysSo() = dip(Fake(FakeMusic(empty = true), listening = listened(0))) { _, model -> assertTrue(model.pages.isEmpty()); assertTrue(model.dry || model.error != null) }

    @Test fun closingGivesTheQueueBack() {
        val fake = Fake(FakeMusic(near = (0..40).map { Many.track(it) }), listening = listened(20), settings = Settings(animations = false, experiments = setOf("dip")))
        dip(fake) { ui, model ->
            val before = fake.player.state.value
            model.taste(0); runCurrent(); assertTrue(fake.player.state.value.sampling)
            ui.experiments.close(); assertEquals(before, fake.player.state.value); assertNull(ui.experiments.open)
        }
    }
}
