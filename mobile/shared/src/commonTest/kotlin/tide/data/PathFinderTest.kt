package tide.data

import kotlinx.coroutines.test.runTest
import tide.model.ArtistRef
import tide.model.Track
import kotlin.math.abs
import kotlin.random.Random
import kotlin.test.*

/** A world in which songs lie on a line, and a song's radio is whatever lies near it. */
class PathFinderTest {
    private fun song(at: Int, artist: Int = at / 3) = Track("s$at", "Song number $at", "Artist $artist", listOf(ArtistRef("UC$artist", "Artist $artist")), durationSeconds = 200)
    private val Track.at get() = videoId.drop(1).toInt()
    private fun radio(reach: Int, artist: (Int) -> Int = { it / 3 }): suspend (String) -> List<Nearby> = { id ->
        val at = id.drop(1).toInt()
        (at - reach..at + reach).filter { it != at && it >= 0 }.shuffled(Random(at)).sortedBy { abs(it - at) / 4 }.map { Nearby(song(it, artist(it))) }.take(25)
    }

    private fun List<Stop>.sane(from: Track, to: Track) {
        assertEquals(from.videoId, first().track.videoId); assertEquals(to.videoId, last().track.videoId)
        assertTrue(size in 6..14, "$size songs"); assertEquals(size, map { it.track.videoId }.toSet().size, "No song twice")
        windowed(3).forEach { three -> assertTrue(three.map { it.track.artist }.toSet().size > 1, "Three in a row by ${three[0].track.artist}") }
        assertTrue(count { it.meets } <= 1)
    }

    @Test fun neighboursHaveAShortWay() = runTest {
        val finder = PathFinder(song(100), song(112), Random(1), radio(12))
        val way = assertNotNull(finder.find()); way.sane(song(100), song(112))
        assertEquals(2, finder.asked, "One radio for each end is enough"); assertEquals(1, way.count { it.meets }); assertTrue(way.size >= 8)
    }

    @Test fun itComesCloserStepByStep() = runTest {
        repeat(20) { seed ->
            val way = assertNotNull(PathFinder(song(100), song(118), Random(seed), radio(12)).find())
            val half = way.size / 2
            assertTrue(way.take(half).map { it.track.at }.average() < way.takeLast(half).map { it.track.at }.average() - 4, "${way.map { it.track.at }}")
        }
    }

    @Test fun whatLiesFurtherApartTakesMoreRadios() = runTest {
        var found = 0
        repeat(30) { seed ->
            val finder = PathFinder(song(100), song(136), Random(seed), radio(12))
            finder.find()?.let { found++; it.sane(song(100), song(136)) }
            assertTrue(finder.asked in 3..18, "${finder.asked} radios")
        }
        assertTrue(found >= 24, "$found of 30")
    }

    @Test fun twoWorldsNeverMeetAndItSaysSo() = runTest {
        val finder = PathFinder(song(100), song(9_000), Random(1), radio(12))
        assertNull(finder.find()); assertEquals(18, finder.asked, "Three times, and then it stops")
    }

    @Test fun anArtistInCommonIsABridge() = runTest {
        // Two clusters without a song in common, but one artist plays in both.
        val radio: suspend (String) -> List<Nearby> = { id -> val base = if (id.drop(1).toInt() < 500) 100 else 900; (base + 1..base + 20).map { Nearby(song(it, if (it % 100 == 7) 77 else it)) }.filter { it.track.videoId != id } }
        val way = assertNotNull(PathFinder(song(100, 100), song(900, 900), Random(2), radio).find())
        way.sane(song(100, 100), song(900, 900))
        val at = way.indexOfFirst { it.meets }
        assertEquals("Artist 77", way[at].through); assertEquals("Artist 77", way[at + 1].track.artist)
    }

    @Test fun anotherWayGoesPastOtherSongs() = runTest {
        val finder = PathFinder(song(100), song(112), Random(1), radio(12) { it })
        val first = assertNotNull(finder.find()); val second = finder.find(another = true)
        if (second != null) { second.sane(song(100), song(112)); assertEquals(emptySet(), first.drop(1).dropLast(1).map { it.track.videoId }.toSet() intersect second.map { it.track.videoId }.toSet()) }
        assertTrue(finder.asked <= 20)
    }

    @Test fun oneArtistAloneIsNoPath() = runTest {
        assertNull(PathFinder(song(100, 1), song(110, 1), Random(1), radio(12) { 1 }).find())
    }

    @Test fun aLostConnectionIsNotAMissingPath() = runTest {
        assertFailsWith<MusicError.Offline> { PathFinder(song(1), song(2)) { throw MusicError.Offline() }.find() }
        // One song on the way that can't be asked about is passed by.
        val near = radio(12); var asked = 0
        PathFinder(song(100), song(140), Random(3)) { id -> if (++asked == 3) throw MusicError.Unavailable("gone") else near(id) }.find()
        assertTrue(asked > 3)
    }

    /** Around each end eight songs that lead on to the other, and behind them eight that lead nowhere. */
    private fun traps(): suspend (String) -> List<Nearby> = { id ->
        val at = id.drop(1).toInt()
        fun some(from: Int, n: Int) = (from until from + n).map { Nearby(song(it, it)) }
        when {
            at == 100 -> some(110, 8) + some(1_000, 8); at == 900 -> some(910, 8) + some(2_000, 8)
            at in 110..117 || at in 910..917 -> some(500, 12)
            else -> some(10_000 + at * 20, 12)
        }
    }

    @Test fun whenTheFirstTryLeadsNowhereItSetsOutAgainByItself() = runTest {
        repeat(20) { seed ->
            val finder = PathFinder(song(100, 100), song(900, 900), Random(seed), traps())
            val way = assertNotNull(finder.find(), "Seed $seed"); way.sane(song(100, 100), song(900, 900))
            assertTrue(finder.asked in 9..14, "${finder.asked} radios")
            assertTrue(way.any { it.track.at in 500..511 })
        }
    }

    @Test fun uploadsStayOutWhileThereAreSongs() = runTest {
        val near = radio(12) { it }
        repeat(20) { seed ->
            // Every third song here is someone's upload, and every fourth a clip.
            val way = assertNotNull(PathFinder(song(100), song(112), Random(seed)) { id -> near(id).map { it.copy(recording = if (it.track.at % 3 == 0) Recording.Upload else if (it.track.at % 4 == 0) Recording.Clip else Recording.Song) } }.find())
            val between = way.drop(1).dropLast(1).map { it.track.at }
            assertTrue(between.none { it % 3 == 0 }, "$between"); assertTrue(between.count { it % 4 == 0 } <= 1, "$between")
        }
    }

    @Test fun anUploadIsStillBetterThanNoWay() = runTest {
        // The two sides share nothing but one upload.
        val radio: suspend (String) -> List<Nearby> = { id -> val base = if (id.drop(1).toInt() < 500) 100 else 900; (base + 1..base + 20).map { Nearby(song(it, it)) }.filter { it.track.videoId != id } + Nearby(song(5_000, 5_000), Recording.Upload) }
        val way = assertNotNull(PathFinder(song(100, 100), song(900, 900), Random(2), radio).find())
        assertEquals(5_000, way.single { it.meets }.track.at)
    }

    @Test fun ofTwoVersionsTheArtistsOwnIsTaken() = runTest {
        // The same songs, as clips around one end and as recordings around the other.
        fun version(at: Int, clip: Boolean) = song(at, at).let { if (clip) it.copy(videoId = "c$at", title = it.title + " (Official Video)") else it }.let { Nearby(it, if (clip) Recording.Clip else Recording.Song) }
        val way = assertNotNull(PathFinder(song(100, 100), song(112, 112), Random(4)) { id -> val clip = id == "s100"; (100..112).map { version(it, clip) }.filter { it.track.videoId.drop(1) != id.drop(1) } }.find())
        assertTrue(way.none { it.track.videoId.startsWith("c") }, "${way.map { it.track.videoId }}")
    }

    @Test fun itCanBeAsLongAsADrive() = runTest {
        val near = radio(24) { it }
        repeat(20) { seed ->
            fun lasting(one: Nearby) = one.copy(track = one.track.copy(durationSeconds = 150 + one.track.at * 37 % 130))
            for (minutes in listOf(28, 42, 55)) {
                val way = assertNotNull(PathFinder(song(100), song(118), Random(seed)) { id -> near(id).map(::lasting) }.find(seconds = minutes * 60))
                val took = way.sumOf { it.track.durationSeconds ?: 210 }
                assertTrue(abs(took - minutes * 60) <= 110, "$took seconds for $minutes minutes")
                assertEquals("s100", way.first().track.videoId); assertEquals("s118", way.last().track.videoId); assertEquals(way.size, way.map { it.track.videoId }.toSet().size)
            }
        }
    }
}
