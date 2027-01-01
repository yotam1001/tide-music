package tide.jam

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.*
import tide.model.Account
import tide.player.AudioSettings
import tide.player.RepeatMode
import kotlin.math.abs
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class JamControllerTest {
    private class Phone(val test: TestScope, relay: FakeRelay, name: String) {
        private val scope: CoroutineScope = test.backgroundScope
        val clock = TestClock(test)
        val sound = SilentEngine(scope, clock::wall)
        val gate = JamEngine(sound, scope)
        val own = SmallPlayer(gate, scope, clock::wall)
        val account = MutableStateFlow<Account?>(Account("A"))
        val titles = mutableListOf<String>()
        val jams = JamController(own, gate, scope, account, { titles += it; "Title of $it" }, clock, true) { relay.client(name, it) }
        val player get() = jams.player
        val jam get() = jams.state.value
        /** Time passes for everyone else while this phone sleeps: its work only resumes afterwards. */
        fun wake(after: Long) { clock.slept += after }
    }

    private fun jam(test: suspend TestScope.(FakeRelay, Phone, Phone) -> Unit) = runTest {
        val relay = FakeRelay { testScheduler.currentTime }
        test(relay, Phone(this, relay, "host"), Phone(this, relay, "guest"))
    }

    private fun TestScope.pass(ms: Long) { advanceTimeBy(ms); runCurrent() }
    private fun drift(a: Phone, b: Phone) = abs(a.sound.positionMs - b.sound.positionMs)

    private fun TestScope.together(host: Phone, guest: Phone) {
        runCurrent()
        host.player.play(songs("one", "two", "three"))
        pass(20_000)
        host.jams.start()
        pass(1_000)
        assertEquals("ABCD", host.jam.invite?.text)
        guest.jams.join(" abcd ")
        pass(4_000)
        assertEquals(JamPhase.Live, guest.jam.phase)
    }

    private fun assertSynced(host: Phone, guest: Phone) {
        assertEquals(host.sound.state.value.videoId, guest.sound.state.value.videoId)
        assertEquals(host.sound.state.value.playing, guest.sound.state.value.playing)
        assertTrue(drift(host, guest) < 400, "drift ${drift(host, guest)}")
    }

    @Test fun lateJoinerFollowsEverythingTheHostDoes() = jam { relay, host, guest ->
        together(host, guest)
        assertSynced(host, guest)
        assertEquals(listOf(1), host.jam.listeners)
        assertEquals("Hosting · 1 listener", host.jam.status)
        assertEquals(1, guest.jam.number)
        assertEquals(songs("one", "two", "three").map { it.videoId }, guest.player.state.value.queue.map { it.videoId })
        host.player.togglePlay(); pass(2_000); assertSynced(host, guest); assertFalse(guest.player.state.value.engine.playing)
        host.player.seekTo(90_000); pass(4_000); assertSynced(host, guest)
        host.player.togglePlay(); pass(2_000); assertSynced(host, guest)
        host.player.next(); pass(4_000); assertSynced(host, guest)
        assertEquals(song("two").videoId, guest.sound.state.value.videoId)
        host.player.setRepeat(RepeatMode.One)
        val loads = guest.sound.loads.size
        host.player.seekTo(198_000); pass(6_000); assertSynced(host, guest)
        assertTrue(host.sound.positionMs < 10_000)
        assertEquals(loads + 1, guest.sound.loads.size, "a repeat is a new play")
        pass(60_000); assertSynced(host, guest)
        assertTrue(guest.sound.seeks.size < 12)
        assertTrue(relay.publishes.zipWithNext().all { (a, b) -> b.first - a.first >= 250 && b.second.revision > a.second.revision })
    }

    @Test fun guestKeepsItsOwnQueueAndOnlySuggests() = jam { relay, host, guest ->
        guest.own.play(songs("mine", "other"), 1)
        pass(7_000)
        together(host, guest)
        val before = guest.sound.loads.size
        guest.player.seekTo(0); guest.player.jumpTo(2); guest.player.previous(); guest.player.clearUpcoming(); guest.player.playRadio(song("x"))
        guest.player.addToQueue(songs("x", "y"))
        pass(1_000)
        assertEquals(before, guest.sound.loads.size)
        assertEquals(3, guest.player.state.value.queue.size)
        assertEquals("Add one song at a time to a shared queue", guest.jam.notice)
        guest.player.play(songs("p", "q"), 1)
        pass(4_000)
        assertEquals(song("q").videoId, host.own.state.value.queue.last().videoId)
        assertEquals("Title of ${song("q").videoId}", host.own.state.value.queue.last().title)
        assertEquals(4, host.own.state.value.queue.size, "added once")
        assertEquals("Song q", guest.player.state.value.queue.last().title)
        assertTrue(relay.rooms.values.single().pending.isEmpty())
        guest.player.next()
        pass(4_000)
        assertEquals(1, host.own.state.value.index)
        assertSynced(host, guest)
        guest.jams.leave()
        pass(1_000)
        assertEquals(songs("mine", "other"), guest.player.state.value.queue)
        assertEquals(1, guest.player.state.value.index)
        assertFalse(guest.sound.state.value.playing)
        assertTrue(relay.rooms.values.single().members.isEmpty())
        guest.player.togglePlay()
        pass(500)
        assertEquals(song("other").videoId, guest.sound.state.value.videoId)
        host.jams.leave()
        pass(1_000)
        assertTrue(relay.rooms.isEmpty())
        assertTrue(host.sound.state.value.playing, "ending a Jam does not stop the host's music")
    }

    @Test fun unknownSongsAreNamedHereNotByTheRelay() = jam { _, host, guest ->
        together(host, guest)
        pass(2_000)
        assertEquals(songs("one", "two", "three").map { it.videoId }, guest.titles)
        assertEquals("Title of ${song("two").videoId}", guest.player.state.value.queue[1].title)
        assertTrue(guest.player.state.value.current!!.artworkUrl!!.startsWith("https://i.ytimg.com/vi/"))
    }

    @Test fun lostConnectionsPauseAfterThreeSecondsAndRecover() = jam { relay, host, guest ->
        together(host, guest)
        relay.offline += "guest"
        pass(2_000); assertTrue(guest.sound.state.value.playing)
        pass(2_500); assertFalse(guest.sound.state.value.playing)
        assertEquals(JamPhase.Reconnecting, guest.jam.phase)
        pass(15_000)
        relay.offline.clear()
        pass(5_000); assertSynced(host, guest); assertEquals(1, guest.jam.number)
        relay.offline += "host"
        pass(12_000)
        assertFalse(guest.sound.state.value.playing, "a stale host pauses its guests")
        assertEquals("Jam connection interrupted; retrying", host.jam.status)
        assertTrue(host.sound.state.value.playing)
        relay.offline.clear()
        pass(5_000); assertSynced(host, guest)
        relay.offline += "guest"
        pass(33_000)
        assertEquals(JamPhase.Ended, guest.jam.phase)
        assertEquals("Jam disconnected after bounded retries", guest.jam.status)
        pass(10_000)
        val looks = guest.clock.looks
        pass(60_000)
        assertEquals(looks, guest.clock.looks, "a finished Jam rests")
        guest.player.next()
        assertNotEquals("", guest.jam.notice)
        pass(7_000)
        assertEquals("", guest.jam.notice)
        relay.offline += "host"
        pass(112_000)
        assertEquals(JamPhase.Ended, host.jam.phase)
    }

    @Test fun closedRoomsAndRemovedGuestsEnd() = jam { relay, host, guest ->
        together(host, guest)
        host.jams.removeListener(1)
        assertNull(host.jam.invite)
        pass(3_000)
        assertEquals(JamPhase.Ended, guest.jam.phase)
        assertFalse(guest.sound.state.value.playing)
        assertEquals("WXYZ", host.jam.invite?.text)
        assertTrue(host.jam.listeners.isEmpty())
        guest.jams.leave()
        guest.jams.join("ABCD")
        pass(3_000)
        assertEquals(JamRole.None, guest.jam.role)
        assertEquals("Cannot join Jam. Check the code and ask the host if the room is open.", guest.jam.status)
        host.jams.setOpen(false)
        pass(1_500)
        assertEquals("Hosting · 0 listeners · room locked", host.jam.status)
        assertFalse(relay.rooms.values.single().open)
    }

    @Test fun aSleepingPhoneRejoinsButARemovedOneCannot() = jam { relay, host, guest ->
        together(host, guest)
        relay.rooms.values.single().members.clear() // What thirty silent seconds do.
        guest.wake(300_000)
        guest.jams.onForeground()
        pass(4_000)
        assertEquals(JamPhase.Live, guest.jam.phase)
        assertEquals(2, guest.jam.number)
        assertSynced(host, guest)
        host.jams.removeListener(2)
        guest.wake(300_000)
        pass(3_000)
        assertEquals(JamPhase.Ended, guest.jam.phase)
        assertEquals("Jam closed while this phone was asleep", guest.jam.status)
    }

    @Test fun aCallOrHeadphonesPauseOnlyThisPhone() = jam { _, host, guest ->
        together(host, guest)
        guest.sound.pause() // The phone did this, not the Jam.
        pass(8_000)
        assertFalse(guest.sound.state.value.playing, "the Jam must not play over a call")
        assertTrue(guest.jam.held)
        assertTrue(host.sound.state.value.playing)
        guest.sound.play() // The call ended.
        pass(1_000)
        assertFalse(guest.jam.held)
        assertSynced(host, guest)
        guest.player.togglePlay()
        pass(5_000)
        assertTrue(guest.jam.held)
        assertFalse(guest.player.state.value.engine.playing)
        host.player.next()
        pass(5_000)
        assertFalse(guest.sound.state.value.playing)
        guest.player.togglePlay()
        pass(1_000)
        assertSynced(host, guest)
    }

    @Test fun playOnTheLockScreenReturnsToTheJam() = jam { _, host, guest ->
        together(host, guest)
        guest.player.togglePlay()
        pass(5_000)
        assertTrue(guest.jam.held)
        guest.sound.play() // Straight to the phone's player, past the Jam.
        pass(1_000)
        assertFalse(guest.jam.held, "the sound escaped the Jam")
        assertSynced(host, guest)
        host.player.togglePlay()
        pass(2_000)
        assertFalse(guest.sound.state.value.playing, "the host's pause did not reach this phone")
    }

    @Test fun aSongThisPhoneCannotPlayIsWaitedOut() = jam { _, host, guest ->
        guest.sound.unplayable += song("two").videoId
        together(host, guest)
        host.player.next()
        pass(10_000)
        assertEquals("This song is unavailable here. Waiting for the host's next song…", guest.jam.status)
        assertEquals(1, guest.sound.loads.count { it == song("two").videoId })
        host.player.next()
        pass(4_000)
        assertSynced(host, guest)
    }

    @Test fun wakingTheFreeRelayIsShownAndCreatesOnce() = jam { relay, host, _ ->
        relay.readyAt = 50_000
        runCurrent()
        host.own.restore(songs("one"), at = 5_000)
        host.jams.start()
        pass(2_000)
        assertEquals(JamPhase.Waking, host.jam.phase)
        assertEquals(0, relay.calls.count { it == "host create" })
        pass(52_000)
        assertEquals(JamPhase.Live, host.jam.phase)
        assertEquals(1, relay.calls.count { it == "host create" })
        host.jams.leave()
        pass(1_000)
        relay.readyAt = Long.MAX_VALUE
        host.jams.start()
        pass(93_000)
        assertEquals(JamRole.None, host.jam.role)
        assertEquals("Jam server did not start in time; retry shortly", host.jam.status)
    }

    @Test fun leavingWhileARoomIsBeingMadeStillClosesIt() = jam { relay, host, _ ->
        relay.latency = 1_000
        runCurrent()
        host.player.play(songs("one"))
        host.jams.start()
        pass(1_500)
        host.jams.leave()
        pass(5_000)
        assertTrue(relay.rooms.isEmpty())
        assertTrue("host close" in relay.calls)
        assertEquals("Jam ended · local playback continues", host.jam.status)
    }

    @Test fun aJamRunsAtNormalSpeedAndEndsWithTheAccountOrTheSleepTimer() = jam { _, host, guest ->
        val fast = AudioSettings(speed = 1.5f, skipSilence = true)
        guest.gate.apply(fast)
        guest.own.play(songs("mine"))
        guest.own.sleepIn(10)
        together(host, guest)
        assertEquals(AudioSettings(), guest.sound.settings)
        val timer = assertNotNull(guest.player.state.value.sleepAtEpochMs)
        assertTrue(timer - guest.clock.wall() in 530_000..600_000)
        pass(timer - guest.clock.wall())
        guest.own.sleepNow()
        pass(500)
        assertEquals("Sleep timer ended · left the Jam", guest.jam.status)
        assertEquals(fast, guest.sound.settings)
        host.account.value = Account("A", avatarUrl = "https://new.test/")
        pass(500)
        assertEquals(JamRole.Host, host.jam.role)
        host.account.value = Account("B", index = 1)
        pass(500)
        assertEquals("Jam ended because the local account changed", host.jam.status)
    }

    @Test fun refusesWhatItCannotDo() = jam { relay, host, _ ->
        runCurrent()
        host.jams.start(); assertEquals("Play a song before hosting", host.jam.status)
        host.player.play(songs("one"))
        host.jams.start("http://example.com"); assertEquals("Enter a trusted HTTPS Jam server", host.jam.status)
        host.jams.join("hello"); assertEquals("Paste a Tide Jam invite code", host.jam.status)
        pass(1_000)
        assertTrue(relay.calls.isEmpty())
        assertFalse(host.jam.active)
    }
}
