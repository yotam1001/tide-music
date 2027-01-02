package tide.player

import kotlin.math.abs
import kotlin.random.Random
import kotlin.test.*
import kotlin.time.measureTime
import tide.model.Track

class SpreadTest {
    private val now = 1_800_000_000_000L
    private val hour = 3_600_000L
    private fun song(artist: String, n: Int, album: String = "", title: String = "$artist $n") = Track("$artist-$n", title, artist, album = album)
    private fun order(songs: List<Track>, seed: Int, after: List<Track> = emptyList(), heard: Map<String, Long> = emptyMap()): List<Track> {
        val places = spreadOut(songs, after, heard, now, Random(seed))
        assertEquals(songs.indices.toList(), places.sorted(), "Every song once")
        return places.map(songs::get)
    }
    private fun List<Track>.neighbours() = zipWithNext().count { (a, b) -> a.artist == b.artist }

    @Test fun noArtistTwiceInARowWhileThatCanBeAvoided() {
        val dice = Random(1)
        repeat(300) { seed ->
            val sizes = List(dice.nextInt(1, 9)) { dice.nextInt(1, 14) }
            val songs = sizes.flatMapIndexed { a, n -> (1..n).map { song("A$a", it) } }.shuffled(dice)
            val heard = songs.filter { dice.nextInt(3) == 0 }.associate { it.videoId to now - dice.nextInt(200) * hour }
            val most = sizes.max(); val rest = songs.size - most
            val line = order(songs, seed, heard = heard)
            if (most <= rest + 1) assertEquals(0, line.neighbours(), "$sizes")
            // A song or two at the very ends part nobody.
            else assertTrue(line.neighbours() <= most - rest + 1, "$sizes: ${line.neighbours()}")
            // Nor behind what plays.
            val playing = song("A0", 99)
            if (sizes[0] * 2 <= songs.size && most * 2 <= songs.size) assertEquals(0, (listOf(playing) + order(songs, seed, listOf(playing), heard)).neighbours(), "$sizes after A0")
        }
    }

    @Test fun anArtistIsHeardAllTheWayThrough() {
        val songs = (1..12).map { song("Often", it) } + (1..108).map { song("B${it % 36}", it) }
        fun at(seed: Int) = order(songs, seed).withIndex().filter { it.value.artist == "Often" }.map { it.index }
        fun widest(at: List<Int>) = (listOf(-1) + at + songs.size).zipWithNext { a, b -> b - a }.max()
        val spread = (0 until 100).map { widest(at(it)) }
        val chance = (0 until 100).map { seed -> widest(songs.shuffled(Random(seed)).withIndex().filter { it.value.artist == "Often" }.map { it.index }) }
        // Even would be one in ten.
        assertTrue(spread.average() < 20 && spread.max() < 30, "${spread.average()}, at most ${spread.max()}")
        assertTrue(spread.average() * 1.4 < chance.average(), "${spread.average()} against ${chance.average()} by chance")
        // Never the same twice, and never a pattern.
        val gaps = (0 until 20).map { seed -> at(seed).zipWithNext { a, b -> b - a } }
        assertEquals(20, gaps.toSet().size); assertTrue(gaps.all { it.toSet().size > 3 })
    }

    @Test fun whatWasHeardLatelyComesLate() {
        val songs = (0 until 100).map { song("A${it % 20}", it) }
        fun fourth(n: Int) = songs.filterIndexed { i, _ -> i % 4 == n }
        val today = fourth(0); val days = fourth(1); val long = fourth(2)
        val heard = today.associate { it.videoId to now - 2 * hour } + days.associate { it.songKey to now - 4 * 24 * hour } + long.associate { it.videoId to now - 8 * 24 * hour }
        val lines = (0 until 40).map { order(songs, it, heard = heard) }
        fun mean(some: List<Track>) = lines.map { line -> some.map(line::indexOf).average() }.average()
        lines.forEach { line -> assertTrue(today.minOf(line::indexOf) >= 60) }
        assertTrue(mean(today) > 80, "today at ${mean(today)}")
        assertTrue(mean(days) in 45.0..70.0, "four days ago at ${mean(days)}")
        assertTrue(mean(long) < 42, "over a week ago at ${mean(long)}")
    }

    @Test fun versionsStayFarApart() {
        val songs = (1..58).map { song("B${it % 12}", it) } + song("B1", 100, title = "Tide Lines") + song("B1", 101, title = "Tide Lines (Official Video)")
        repeat(60) { seed ->
            val line = order(songs, seed)
            val (one, two) = line.indices.filter { "Tide Lines" in line[it].title }
            assertTrue(abs(one - two) >= 15, "$one and $two")
        }
    }

    @Test fun anAlbumIsSpreadToo() {
        val one = (1..40).map { song("Only", it, "Album ${(it - 1) / 10}") }
        var side = 0; var chance = 0
        repeat(50) { seed ->
            side += order(one, seed).zipWithNext().count { (a, b) -> a.album == b.album }
            chance += one.shuffled(Random(seed)).zipWithNext().count { (a, b) -> a.album == b.album }
        }
        assertTrue(side * 2 < chance, "$side against $chance by chance")
    }

    @Test fun anySizeWorks() {
        for (n in 0..3) for (seed in 0..20) order((1..n).map { song("A", it) }, seed)
        val two = listOf(song("A", 1), song("B", 1))
        assertEquals(2, (0..30).map { order(two, it).first().artist }.toSet().size, "Either can come first")
        repeat(20) { assertEquals("B", order(two, it, listOf(song("A", 9))).first().artist) }
        for (artists in listOf(1, 3, 90, 2_000)) {
            val many = (1..2_000).map { song("A${it * 7 % artists}", it, "Album ${it % 300}") }
            repeat(5) { order(many, it) }
            val took = measureTime { order(many, 9) }
            println("2000 songs by $artists artists in $took")
            assertTrue(took.inWholeMilliseconds < 400, "$took")
        }
    }
}
