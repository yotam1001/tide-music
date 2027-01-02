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
    private fun radio(reach: Int, artist: (Int) -> Int = { it / 3 }): suspend (String) -> List<Track> = { id ->
        val at = id.drop(1).toInt()
        (at - reach..at + reach).filter { it != at && it >= 0 }.shuffled(Random(at)).sortedBy { abs(it - at) / 4 }.map { song(it, artist(it)) }.take(25)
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
            assertTrue(finder.asked in 3..8, "${finder.asked} radios")
        }
        assertTrue(found >= 15, "$found of 30")
    }

    @Test fun twoWorldsNeverMeetAndItSaysSo() = runTest {
        val finder = PathFinder(song(100), song(9_000), Random(1), radio(12))
        assertNull(finder.find()); assertEquals(8, finder.asked)
    }

    @Test fun anArtistInCommonIsABridge() = runTest {
        // Two clusters without a song in common, but one artist plays in both.
        val radio: suspend (String) -> List<Track> = { id -> val base = if (id.drop(1).toInt() < 500) 100 else 900; (base + 1..base + 20).map { song(it, if (it % 100 == 7) 77 else it) }.filter { it.videoId != id } }
        val way = assertNotNull(PathFinder(song(100, 100), song(900, 900), Random(2), radio).find())
        way.sane(song(100, 100), song(900, 900))
        val at = way.indexOfFirst { it.meets }
        assertEquals("Artist 77", way[at].through); assertEquals("Artist 77", way[at + 1].track.artist)
    }

    @Test fun anotherWayGoesPastOtherSongs() = runTest {
        val finder = PathFinder(song(100), song(112), Random(1), radio(12) { it })
        val first = assertNotNull(finder.find()); val second = finder.find(another = true)
        if (second != null) { second.sane(song(100), song(112)); assertEquals(emptySet(), first.drop(1).dropLast(1).map { it.track.videoId }.toSet() intersect second.map { it.track.videoId }.toSet()) }
        assertTrue(finder.asked <= 10)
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
}
