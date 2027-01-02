package tide.player

import kotlin.random.Random
import kotlin.test.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.*
import tide.Settings
import tide.data.MusicError
import tide.model.Track

@OptIn(ExperimentalCoroutinesApi::class)
class TidePlayerControllerTest {
    private class World(val test: TestScope, autoplay: Boolean = false, val storage: MemoryStorage = MemoryStorage()) {
        val clock = { test.testScheduler.currentTime + 1_000_000 }
        val engine = FakeEngine(clock)
        val music = FakeMusic()
        val settings = FakeSettings(Settings(autoplay = autoplay))
        val scope = TestScope(UnconfinedTestDispatcher(test.testScheduler)).backgroundScope
        val online = MutableStateFlow(true)
        var othersPlay = false
        var lately = emptyMap<String, Long>()
        val player = TidePlayerController(engine, music, settings, storage, scope, clock, Random(7), online, { !othersPlay }, { lately }, UnconfinedTestDispatcher(test.testScheduler))
        /** The buffer runs out [afterMs] into an outage. */
        fun cutOff(atMs: Long = 42_000, wanted: Boolean = true) {
            online.value = false
            engine.playedTo(atMs)
            engine.state.value = engine.state.value.copy(playing = false)
            engine.events.tryEmit(EngineEvent.Failed(engine.state.value.videoId!!, RuntimeException(MusicError.Offline()), wanted))
        }
        fun pass(ms: Long) { test.testScheduler.advanceTimeBy(ms) }
        val now get() = player.state.value
        val ids get() = now.queue.map { it.videoId }
        val next get() = engine.upNext?.videoId
        /** The engine's next song must always be the one the queue shows. */
        fun checkNext() {
            val expected = when {
                now.repeat == RepeatMode.One -> now.current
                now.index < now.queue.lastIndex -> now.queue[now.index + 1]
                now.repeat == RepeatMode.All -> now.queue.first()
                else -> null
            }
            assertEquals(expected?.videoId, next)
        }
    }

    private fun world(autoplay: Boolean = false, storage: MemoryStorage = MemoryStorage(), body: suspend World.() -> Unit) =
        runTest { World(this, autoplay, storage).body() }

    @Test fun playsInOrderAndJoinsSongs() = world {
        player.play(tracks("a", "b", "c"), 0, "Mix", "PL1")
        assertEquals(listOf("a" to 0L), engine.loads)
        assertEquals("b", next)
        engine.finishSong()
        assertEquals("b", now.current?.videoId)
        assertEquals("c", next)
        engine.finishSong()
        assertNull(next)
        engine.finishSong()
        assertEquals(2, now.index)
        assertFalse(now.engine.playing)
        assertEquals(1, engine.loads.size, "joined songs are never loaded again")
        player.togglePlay()
        assertEquals("c" to 0L, engine.loads.last())
        assertEquals("Mix", now.contextTitle)
    }

    @Test fun aLengthReadTwiceIsHalved() {
        assertEquals(241_500, trueLength(483_000, 242_000))
        assertEquals(242_300, trueLength(242_300, 242_000))
        assertEquals(483_000, trueLength(483_000, null))
        assertEquals(300_000, trueLength(300_000, 242_000), "a longer version is not a mistake")
    }

    @Test fun onlyAWaitingSongIsMadeReady() = world {
        player.getReady(); assertEquals(emptyList(), engine.readied)
        player.play(tracks("a", "b"), 0)
        player.getReady(); assertEquals(emptyList(), engine.readied)
        player.stop()
        player.getReady(); assertEquals(listOf("a"), engine.readied)
    }

    @Test fun editsKeepTheNextSongRight() = world {
        player.play(tracks("a", "b", "c", "d"), 1)
        player.playNext(tracks("x", "y")); checkNext(); assertEquals("x", next)
        player.addToQueue(tracks("z")); checkNext()
        assertEquals(listOf("a", "b", "x", "y", "c", "d", "z"), ids)
        player.removeAt(2); checkNext(); assertEquals("y", next)
        player.move(5, 2); checkNext(); assertEquals("z", next)
        player.move(1, 5); checkNext(); assertNull(next)
        assertEquals("b", now.current?.videoId)
        player.move(5, 0); checkNext(); assertEquals("a", next)
        player.removeAt(1); checkNext(); assertEquals("z", next)
        player.setRepeat(RepeatMode.One); checkNext()
        player.setRepeat(RepeatMode.All); checkNext()
        player.clearUpcoming(); checkNext(); assertEquals("b", next)
        player.setRepeat(RepeatMode.Off); checkNext()
        assertEquals(1, engine.loads.size)
    }

    @Test fun removingThePlayingSongContinuesWithTheNext() = world {
        player.play(tracks("a", "b", "c"), 1)
        player.removeAt(1)
        assertEquals("c", engine.loads.last().first)
        assertEquals(listOf("a", "c"), ids)
        player.removeAt(1)
        assertFalse(now.engine.playing)
        assertEquals("a", now.current?.videoId)
        player.removeAt(0)
        assertEquals(-1, now.index)
        assertNull(now.engine.videoId)
        player.togglePlay(); player.next(); player.previous(); player.removeAt(0)
    }

    @Test fun removingThePlayingSongWhilePausedStaysPaused() = world {
        player.play(tracks("a", "b"))
        player.togglePlay()
        player.removeAt(0)
        assertEquals("b", now.current?.videoId)
        assertFalse(now.engine.playing)
        assertEquals(1, engine.loads.size)
        player.togglePlay()
        assertEquals("b" to 0L, engine.loads.last())
    }

    @Test fun anAdvanceIntoARemovedSongIsCorrected() = runTest {
        // Events wait their turn here, so the queue can change before the player hears of the advance.
        val clock = { testScheduler.currentTime }
        val engine = FakeEngine(clock)
        val player = TidePlayerController(engine, FakeMusic(), FakeSettings(Settings(autoplay = false)), MemoryStorage(), backgroundScope, clock)
        runCurrent()
        player.play(tracks("a", "b", "c"))
        engine.finishSong()
        player.removeAt(1)
        runCurrent()
        assertEquals("c", player.state.value.current?.videoId)
        assertEquals("c", engine.state.value.videoId)
        // And one that lost its successor altogether.
        player.play(tracks("a", "b"))
        runCurrent()
        engine.finishSong()
        player.clearUpcoming()
        runCurrent()
        assertEquals("a", player.state.value.current?.videoId)
        assertFalse(player.state.value.engine.playing)
    }

    @Test fun aLateAdvanceDoesNotMoveANewChoice() = runTest {
        val clock = { testScheduler.currentTime }
        val engine = FakeEngine(clock)
        val player = TidePlayerController(engine, FakeMusic(), FakeSettings(Settings(autoplay = false)), MemoryStorage(), backgroundScope, clock)
        runCurrent()
        player.play(tracks("a", "b", "c", "d"))
        engine.finishSong()
        player.jumpTo(3)
        engine.fail(IllegalStateException(), "a")
        runCurrent()
        assertEquals(3, player.state.value.index)
        assertEquals(listOf("a", "d"), engine.loads.map { it.first })
        assertNull(player.state.value.error)
    }

    @Test fun shuffleCanBeUndone() = world {
        val all = ('a'..'j').map { it.toString() }
        player.play(all.map(::track), 3)
        player.setShuffle(true)
        assertEquals("d", now.current?.videoId)
        assertEquals(0, now.index)
        assertEquals(all.toSet(), ids.toSet())
        assertNotEquals(all, ids)
        checkNext()
        player.playNext(tracks("x"))
        player.addToQueue(tracks("y"))
        player.removeAt(ids.indexOf("f"))
        player.setShuffle(false)
        assertEquals(listOf("a", "b", "c", "d", "x", "e", "g", "h", "i", "j", "y"), ids)
        assertEquals(3, now.index)
        checkNext()
        assertEquals(1, engine.loads.size)
    }

    private fun by(artist: String, id: String) = track(id).copy(artist = artist, title = id)
    private val World.own get() = now.queue.filter { !it.suggested }.map { it.videoId }
    private val World.fresh get() = now.queue.filter { it.suggested }
    private fun twenty() = (1..20).map { by("Artist ${it % 7}", "s$it") }

    @Test fun smartShuffleMixesInNewSongsAndTakesThemOut() = world {
        val radios = mutableListOf<String>()
        music.onRadio = { seed -> radios += seed; (1..25).map { by("New ${it % 9}", "$seed-$it") } + by("Artist 1", "s1") + by("New 3", "recent") }
        lately = mapOf("recent" to clock())
        player.play(twenty(), 4, "Mix", "PL1")
        player.setSmartShuffle(true)
        assertTrue(now.smart && now.shuffle)
        assertEquals("s5", now.current?.videoId)
        assertEquals(2, radios.size)
        assertTrue(fresh.size in 2..4, "${fresh.size} new ones")
        assertEquals(twenty().map { it.videoId }.toSet(), own.toSet()); assertEquals(20, own.size)
        fun spaced() = now.queue.indices.filter { now.queue[it].suggested }.zipWithNext { a, b -> assertTrue(b - a in 5..6, "$a then $b") }
        spaced()
        repeat(15) { engine.finishSong(); checkNext(); spaced() }
        assertEquals(20, own.size)
        assertTrue("recent" !in ids); assertEquals(ids.size, ids.toSet().size)
        now.queue.zipWithNext { a, b -> if (a.suggested || b.suggested) assertNotEquals(a.artist, b.artist) }
        assertTrue(radios.size <= 4, "${radios.size} requests")
        assertEquals(settings.settings.value.suggestedSongs.toSet(), fresh.map { it.videoId }.toSet())
        player.setSmartShuffle(false)
        assertTrue(now.shuffle && !now.smart)
        assertTrue(fresh.all { it === now.current })
        player.setShuffle(false)
        assertEquals(twenty().map { it.videoId }, own)
        checkNext()
    }

    @Test fun aNewSongThatWasOfferedIsNotOfferedAgain() = world {
        music.onRadio = { (1..25).map { by("New $it", "new$it") } }
        val seen = mutableSetOf<String>()
        repeat(4) {
            player.play(twenty()); player.setSmartShuffle(true)
            fresh.forEach { assertTrue(seen.add(it.videoId), "${it.videoId} came back") }
        }
        // Three times two requests is all there is in an hour.
        assertTrue(seen.size >= 6, "${seen.size}")
    }

    @Test fun shuffleStartsTheWayItWasChosenLast() = world {
        music.onRadio = { seed -> (1..25).map { by("New $it", "$seed-$it") } }
        player.play(twenty(), shuffle = true); assertFalse(now.smart)
        player.setSmartShuffle(true); player.play(twenty(), shuffle = true)
        assertTrue(now.smart && fresh.isNotEmpty()); assertEquals(NewSongs.Ready, now.newSongs)
        player.play(twenty()); assertFalse(now.smart || now.shuffle, "In order stays in order")
        player.setShuffle(true); assertTrue(now.smart, "As the lock screen does it")
        player.setShuffle(false); player.setSmartShuffle(false); assertTrue(now.shuffle && !now.smart)
        player.play(twenty(), shuffle = true); assertFalse(now.smart)
    }

    @Test fun itTellsHowTheSearchIsGoing() = world {
        val answer = CompletableDeferred<List<Track>>()
        music.onRadio = { answer.await() }
        player.play(twenty()); player.setSmartShuffle(true)
        assertEquals(NewSongs.Looking, now.newSongs)
        answer.complete((1..25).map { by("New $it", "new$it") }); assertEquals(NewSongs.Ready, now.newSongs); assertTrue(fresh.isNotEmpty())
        music.onRadio = { throw MusicError.Offline() }
        player.play(twenty()); player.setSmartShuffle(true)
        assertEquals(NewSongs.Offline, now.newSongs)
        music.onRadio = { seed -> (1..25).map { by("Late $it", "$seed-late$it") } }
        online.value = false; online.value = true
        assertEquals(NewSongs.Ready, now.newSongs); assertTrue(fresh.isNotEmpty(), "The connection brings them")
    }

    @Test fun aKeptSongCanBecomeNewAgain() = world {
        music.onRadio = { seed -> (1..25).map { by("New $it", "$seed-$it") } }
        player.play(twenty()); player.setSmartShuffle(true)
        val at = now.queue.indexOfFirst { it.suggested }; val order = ids
        player.keepSuggestion(at); player.keepSuggestion(at, keep = false)
        assertTrue(now.queue[at].suggested); assertEquals(order[at], ids[at]); checkNext()
        player.setShuffle(false); assertEquals(twenty().map { it.videoId }, ids)
    }

    @Test fun aNewSongCanBeLeftOutOrKept() = world {
        music.onRadio = { seed -> (1..25).map { by("New $it", "$seed-$it") } }
        player.play(twenty()); player.setSmartShuffle(true)
        val (first, second) = now.queue.indices.filter { now.queue[it].suggested }
        val kept = now.queue[second].videoId
        player.keepSuggestion(second)
        val gone = now.queue[first].videoId
        val at = now.queue[first + 1].videoId
        player.removeAt(first)
        assertEquals(at, now.queue[first].videoId, "No other takes its place")
        assertTrue(gone !in ids)
        player.setShuffle(false)
        assertEquals(twenty().map { it.videoId } + kept, ids)
        assertTrue(now.queue.none { it.suggested })
    }

    @Test fun withoutAnAnswerItIsSimplyAShuffle() = world {
        var asked = 0
        music.onRadio = { asked++; throw MusicError.Offline() }
        player.play(twenty()); player.setSmartShuffle(true)
        assertTrue(now.shuffle); assertEquals(20, ids.size)
        repeat(10) { engine.finishSong(); checkNext() }
        assertEquals(2, asked, "It waits before it asks again")
        pass(6 * 60_000L); engine.finishSong()
        assertEquals(4, asked)
        repeat(8) { pass(5 * 60_000L + 1); player.previous(); player.next() }
        assertEquals(6, asked, "No more than that in one hour")
    }

    @Test fun aNewSongThatPlaysMayFinishAndTheLockScreenKnowsTwoStates() = world {
        music.onRadio = { seed -> (1..25).map { by("New $it", "$seed-$it") } }
        player.play(twenty()); player.setSmartShuffle(true)
        player.setShuffle(true)
        assertTrue(now.smart, "On leaves it smart")
        val at = now.queue.indexOfFirst { it.suggested }
        val before = ids[at - 1]
        player.jumpTo(at)
        val new = now.current!!.videoId
        player.playNext(tracks("x"))
        player.setShuffle(false)
        assertFalse(now.smart || now.shuffle)
        assertEquals(new, now.current?.videoId)
        assertEquals(listOf(before, new, "x"), ids.subList(now.index - 1, now.index + 2))
        assertEquals(22, ids.size); checkNext()
        player.setShuffle(true); player.setShuffle(false)
        assertEquals(22, ids.toSet().size)
    }

    @Test fun smartShuffleComesBackAfterARestart() {
        val storage = MemoryStorage()
        var order = emptyList<String>()
        world(storage = storage) {
            music.onRadio = { seed -> (1..25).map { by("New $it", "$seed-$it") } }
            player.play(twenty()); player.setSmartShuffle(true); order = ids
        }
        world(storage = storage) {
            assertEquals(order, ids); assertTrue(now.smart && now.shuffle); assertTrue(fresh.isNotEmpty())
            player.setShuffle(false)
            assertEquals(twenty().map { it.videoId }, ids)
        }
    }

    @Test fun aLongListIsPutInOrderBehindTheScenes() = world {
        val all = (1..2_000).map { by("Artist ${it % 60}", "s$it") }
        repeat(8) {
            player.play(all)
            val took = listOf({ player.setSmartShuffle(false) }, { player.setSmartShuffle(true) }, { player.setShuffle(false) }).map { kotlin.time.measureTime { it() }.inWholeMicroseconds / 1000f }
            if (it == 7) { println("PROBE 2000 songs: shuffle, smart and in order took $took ms, sorting included"); assertTrue(took.max() < 150, "$took") }
        }
        player.setSmartShuffle(false)
        player.play(all.take(1_000), shuffle = true)
        player.extend(all.drop(1_000))
        assertEquals(all.map { it.videoId }.toSet(), ids.toSet()); assertEquals(2_000, ids.size)
        now.queue.drop(1).zipWithNext { a, b -> assertNotEquals(a.artist, b.artist) }
        checkNext()
        player.setShuffle(false)
        assertEquals(all.map { it.videoId }, ids)
    }

    @Test fun lateSongsJoinTheShuffle() = world {
        val first = ('a'..'j').map { it.toString() }
        val rest = (1..40).map { "r$it" }
        player.play(first.map(::track), 3, shuffle = true)
        val coming = next
        player.extend(rest.map(::track))
        assertEquals("d", now.current?.videoId)
        assertEquals(coming, next)
        assertEquals((first + rest).toSet(), ids.toSet())
        assertEquals(50, ids.size)
        assertTrue(ids.take(12).any { it in rest })
        checkNext()
        player.setShuffle(false)
        assertEquals(first + rest, ids)
    }

    @Test fun shufflePlayStartsAnywhere() = world {
        player.play(('a'..'z').map { track(it.toString()) }, shuffle = true)
        assertTrue(now.shuffle)
        assertEquals(0, now.index)
        player.play(tracks("a", "b", "c"), 2, shuffle = true)
        assertEquals("c", now.current?.videoId)
        player.play(tracks("a", "b"))
        assertFalse(now.shuffle)
    }

    @Test fun repeatWraps() = world {
        player.play(tracks("a", "b"), 1)
        player.setRepeat(RepeatMode.All)
        engine.finishSong()
        assertEquals(0, now.index)
        player.previous()
        assertEquals(1, now.index)
        player.next()
        assertEquals(0, now.index)
        player.setRepeat(RepeatMode.One)
        repeat(3) { engine.finishSong(); assertEquals(0, now.index); assertEquals("a", next) }
        player.next()
        assertEquals("b", now.current?.videoId)
        assertEquals("b", next)
    }

    @Test fun previousRestartsPastThreeSeconds() = world {
        player.play(tracks("a", "b"), 1)
        test.testScheduler.advanceTimeBy(3_500)
        player.previous()
        assertEquals(1, now.index)
        assertEquals(0, engine.state.value.positionMs)
        player.previous()
        assertEquals(0, now.index)
        player.previous()
        assertEquals(0, now.index)
    }

    @Test fun autoplayRefillsBeforeTheEnd() = world(autoplay = true) {
        var round = 0
        music.onAutoplay = { round++; (1..5).map { track("r$round-$it") } + track("a") }
        player.play(tracks("a", "b", "c", "d"), 0, "Mix", "PL1")
        assertEquals(0, music.autoplayCalls.size)
        engine.finishSong()
        assertEquals(AutoplayCall("d", "PL1", setOf("a", "b", "c", "d")), music.autoplayCalls.single())
        assertEquals(listOf("a", "b", "c", "d", "r1-1", "r1-2", "r1-3", "r1-4", "r1-5"), ids)
        assertTrue(now.queue.last().recommended)
        player.addToQueue(tracks("mine"))
        assertEquals(4, ids.indexOf("mine"))
        repeat(30) { engine.finishSong(); checkNext() }
        assertEquals(1, engine.loads.size)
        assertEquals("mine", music.autoplayCalls.last().videoId)
        assertEquals(ids.size, ids.toSet().size)
    }

    @Test fun autoplayThatArrivesLateStillContinues() = world(autoplay = true) {
        val answer = CompletableDeferred<List<Track>>()
        music.onAutoplay = { answer.await() }
        player.play(tracks("a"))
        engine.finishSong()
        assertTrue(now.engine.buffering)
        answer.complete(tracks("r1", "r2", "r3", "r4"))
        assertEquals("r1", now.current?.videoId)
        assertEquals("r1", engine.loads.last().first)
        assertEquals("r2", next)
    }

    @Test fun anOldAnswerNeverReachesANewQueue() = world(autoplay = true) {
        val old = CompletableDeferred<List<Track>>()
        music.onAutoplay = { if (it.videoId == "a") kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { old.await() } else emptyList() }
        player.play(tracks("a"))
        player.play(tracks("b"))
        old.complete(tracks("stale"))
        assertEquals(listOf("b"), ids)
    }

    @Test fun autoplayGivesUpAfterThreeTries() = world(autoplay = true) {
        music.onAutoplay = { throw MusicError.Unexpected("x") }
        player.play(tracks("a"))
        engine.finishSong()
        test.testScheduler.advanceTimeBy(600_000)
        assertEquals(3, music.autoplayCalls.size)
        assertFalse(now.engine.playing)
        assertNotNull(now.error)
        player.next()
        assertEquals(4, music.autoplayCalls.size)
    }

    @Test fun turningAutoplayOffDropsItsSongs() = world(autoplay = true) {
        music.onAutoplay = { (1..5).map { n -> track("r$n") } }
        player.play(tracks("a", "b"))
        player.setAutoplay(false)
        assertEquals(listOf("a", "b"), ids)
        assertFalse(settings.settings.value.autoplay)
        checkNext()
        player.setAutoplay(true)
        assertEquals(7, ids.size)
    }

    @Test fun clearingWithAutoplayOffersOtherSongs() = world(autoplay = true) {
        music.onAutoplay = { call -> (1..40).map { "r$it" }.filter { it !in call.exclude }.take(5).map(::track) }
        player.play(tracks("a"))
        assertEquals(listOf("a", "r1", "r2", "r3", "r4", "r5"), ids)
        player.clearUpcoming()
        assertEquals(listOf("a", "r6", "r7", "r8", "r9", "r10"), ids)
        checkNext()
    }

    @Test fun radioStartsAtOnceAndKeepsAPlayingSeed() = world {
        val answer = CompletableDeferred<List<Track>>()
        music.onRadio = { answer.await() }
        player.playRadio(track("s"))
        assertEquals("s", now.current?.videoId)
        answer.complete(tracks("s", "r1", "r2"))
        assertEquals(listOf("s", "r1", "r2"), ids)
        assertFalse(now.queue.last().recommended)
        assertEquals("r1", next)
        music.onRadio = { tracks("q") }
        player.playRadio(track("s"))
        assertEquals(1, engine.loads.size, "the seed was already playing")
        assertEquals(listOf("s", "q"), ids)
    }

    @Test fun aBrokenSongIsSkippedWithAReason() = world {
        player.play(tracks("a", "b", "c"))
        engine.fail(RuntimeException(MusicError.Unavailable("Not available here")))
        assertEquals("b", now.current?.videoId)
        assertEquals("Skipped Song a: Not available here", now.error)
        engine.playedTo(6_000)
        assertNull(now.error)
    }

    @Test fun threeBrokenSongsStop() = world {
        player.play(('a'..'j').map { track(it.toString()) })
        player.setRepeat(RepeatMode.All)
        repeat(3) { engine.fail(IllegalStateException()) }
        assertEquals(3, engine.loads.size)
        assertFalse(now.engine.playing)
        assertNotNull(now.error)
        player.togglePlay()
        assertEquals(4, engine.loads.size)
        engine.fail(IllegalStateException())
        engine.playedTo(2_000) // Real playback in between starts the count over.
        engine.fail(IllegalStateException())
        engine.fail(IllegalStateException())
        assertTrue(now.engine.playing)
    }

    @Test fun aLoneBrokenSongOnRepeatStops() = world {
        player.play(tracks("a"))
        player.setRepeat(RepeatMode.All)
        engine.fail(IllegalStateException())
        assertEquals(1, engine.loads.size)
        assertFalse(now.engine.playing)
    }

    @Test fun signInAndOfflineStopInsteadOfSkipping() = world {
        for (error in listOf(MusicError.NeedsSignIn(), MusicError.Offline(), MusicError.SignedOut(), MusicError.RateLimited(5), MusicError.ServerTrouble())) {
            online.value = false
            player.play(tracks("a", "b"))
            engine.playedTo(42_000)
            val loads = engine.loads.size
            engine.fail(RuntimeException(error))
            assertEquals(0, now.index)
            assertEquals(error.message, now.error)
            assertFalse(now.engine.playing)
            assertEquals(loads, engine.loads.size)
            player.togglePlay()
            assertEquals("a", engine.loads.last().first)
            assertTrue(engine.loads.last().second >= 42_000)
            assertNull(now.error)
        }
    }

    @Test fun musicAnOutageStoppedGoesOnOnce() = world {
        player.play(tracks("a", "b"))
        cutOff()
        assertFalse(now.engine.playing)
        assertEquals("No connection", now.error)
        pass(60_000)
        online.value = true
        assertEquals("a" to 42_000L, engine.loads.last())
        assertTrue(now.engine.playing)
        assertNull(now.error)
        checkNext()
        // It fails again before it really played: enough.
        val loads = engine.loads.size
        cutOff(atMs = 42_100)
        online.value = true
        assertEquals(loads, engine.loads.size)
        // After music that did play, or a tap, another outage counts anew.
        player.togglePlay()
        cutOff(atMs = 50_000)
        online.value = true
        assertEquals("a" to 50_000L, engine.loads.last())
    }

    @Test fun aConnectionThatIsBackBeforeTheBufferEndsIsUsedAtOnce() = world {
        player.play(tracks("a", "b"))
        engine.playedTo(42_000)
        engine.fail(MusicError.Offline())
        assertEquals("a" to 42_000L, engine.loads.last())
        assertTrue(now.engine.playing)
        engine.fail(MusicError.Offline())
        assertFalse(now.engine.playing, "only once")
        assertEquals("No connection", now.error)
    }

    @Test fun musicStaysStoppedWhenNobodyExpectsIt() {
        fun silent(after: World.() -> Unit) = world {
            player.play(tracks("a", "b"), 1)
            cutOff()
            after()
            val loads = engine.loads.size
            online.value = true
            assertEquals(loads, engine.loads.size)
        }
        silent { pass(6 * 60_000) }
        silent { player.stayStopped() }
        silent { player.stop() }
        silent { player.seekTo(1_000) }
        silent { player.previous() }
        silent { player.removeAt(1) }
        silent { othersPlay = true }
        silent { player.togglePlay(); player.togglePlay() }
        world {
            player.play(tracks("a"))
            cutOff(wanted = false)
            online.value = true
            assertEquals(1, engine.loads.size, "it was paused already")
        }
        world {
            player.play(tracks("a"))
            player.sleepIn(1)
            cutOff()
            pass(61_000)
            online.value = true
            assertEquals(1, engine.loads.size, "the sleep timer ended")
        }
    }

    @Test fun sleepFadesThenPauses() = world {
        player.play(tracks("a", "b"))
        player.sleepIn(1)
        assertEquals(clock() + 60_000, now.sleepAtEpochMs)
        test.testScheduler.advanceTimeBy(49_000)
        assertEquals(1f, engine.level)
        test.testScheduler.advanceTimeBy(6_000)
        assertTrue(engine.level in 0.4f..0.6f)
        test.testScheduler.advanceTimeBy(6_000)
        assertFalse(now.engine.playing)
        assertEquals(1f, engine.level)
        assertNull(now.sleepAtEpochMs)
        player.togglePlay()
        player.sleepIn(1)
        test.testScheduler.advanceTimeBy(55_000)
        player.sleepIn(null)
        assertEquals(1f, engine.level)
        test.testScheduler.advanceTimeBy(60_000)
        assertTrue(now.engine.playing)
    }

    @Test fun sleepAtTheEndOfTheSong() = world {
        player.play(tracks("a", "b"))
        player.sleepAfterTrack(true)
        assertNull(next)
        engine.finishSong()
        assertFalse(now.engine.playing)
        assertFalse(now.sleepAfterTrack)
        assertEquals("b", now.current?.videoId)
        player.togglePlay()
        assertEquals("b" to 0L, engine.loads.last())
        player.sleepAfterTrack(true)
        player.sleepAfterTrack(false)
        checkNext()
    }

    @Test fun comesBackPausedWhereItWas() {
        val storage = MemoryStorage()
        world(storage = storage) {
            player.play(('a'..'f').map { track(it.toString()) }, 2, "Mix", "PL1")
            player.setShuffle(true)
            player.setRepeat(RepeatMode.All)
            engine.finishSong()
            engine.playedTo(61_000)
            player.togglePlay()
        }
        val order = storage.queue!!.tracks.map { it.videoId }
        world(storage = storage) {
            assertEquals(order, ids)
            assertEquals(1, now.index)
            assertEquals(61_000, now.engine.positionMs)
            assertFalse(now.engine.playing)
            assertTrue(engine.loads.isEmpty(), "nothing is fetched until play")
            assertTrue(now.shuffle)
            assertEquals(RepeatMode.All, now.repeat)
            player.seekTo(70_000)
            player.togglePlay()
            assertEquals(order[1] to 70_000L, engine.loads.single())
            checkNext()
            player.setShuffle(false)
            assertEquals(listOf("a", "b", "c", "d", "e", "f"), ids)
        }
    }

    @Test fun aMismatchedPositionStartsTheSongOver() {
        world(storage = MemoryStorage(SavedQueue(tracks("a", "b"), listOf(0, 5)), SavedPosition(0, "b", 9_000))) {
            assertEquals("b", now.current?.videoId)
            assertEquals(0, now.engine.positionMs)
            assertFalse(now.shuffle)
        }
    }

    @Test fun positionIsSavedWhilePlaying() = world {
        player.play(tracks("a"))
        test.testScheduler.advanceTimeBy(12_000)
        engine.playedTo(12_000)
        assertEquals(12_000, storage.position?.positionMs)
    }

    @Test fun settingsReachTheEngine() = world {
        settings.update { it.copy(audio = it.audio.copy(crossfadeSeconds = 6)) }
        assertEquals(6, engine.settings?.crossfadeSeconds)
    }

    @Test fun headsetButtonsMove() = world {
        player.play(tracks("a", "b"))
        engine.events.tryEmit(EngineEvent.SkipNext)
        assertEquals(1, now.index)
        engine.events.tryEmit(EngineEvent.SkipPrevious)
        assertEquals(0, now.index)
    }

    @Test fun headsetPlayContinuesOnlyAParkedSong() = world {
        engine.events.tryEmit(EngineEvent.Play)
        assertEquals(0, engine.loads.size)
        player.play(tracks("a", "b"))
        engine.playedTo(42_000)
        engine.events.tryEmit(EngineEvent.Play)
        assertEquals(1, engine.loads.size)
        assertTrue(now.engine.playing)
        player.stop()
        engine.events.tryEmit(EngineEvent.Play)
        assertEquals("a", engine.loads.last().first)
        assertTrue(engine.loads.last().second >= 42_000)
        assertTrue(now.engine.playing)
    }

    @Test fun randomEditsNeverLoseTheNextSong() = world {
        val dice = Random(11)
        player.play(('a'..'p').map { track(it.toString()) })
        repeat(3_000) { step ->
            val size = now.queue.size
            when (dice.nextInt(12)) {
                0 -> player.playNext(tracks("n$step"))
                1 -> player.addToQueue(tracks("q$step"))
                2, 3 -> if (size > 3) player.removeAt(dice.nextInt(size))
                4 -> player.move(dice.nextInt(size), dice.nextInt(size))
                5 -> if (dice.nextBoolean()) player.setShuffle(dice.nextBoolean()) else player.setSmartShuffle(dice.nextBoolean())
                6 -> player.setRepeat(RepeatMode.entries[dice.nextInt(3)])
                7 -> player.jumpTo(dice.nextInt(size))
                8 -> player.next()
                9 -> player.previous()
                10 -> if (now.engine.playing) engine.finishSong()
                11 -> if (dice.nextInt(20) == 0) player.clearUpcoming()
            }
            if (!now.engine.playing) player.togglePlay()
            assertTrue(now.index in now.queue.indices)
            assertEquals(now.current?.videoId, engine.state.value.videoId)
            checkNext()
        }
    }
}
