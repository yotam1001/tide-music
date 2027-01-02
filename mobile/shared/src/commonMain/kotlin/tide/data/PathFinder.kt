package tide.data

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import tide.model.Track
import kotlin.math.abs
import kotlin.random.Random

/** One song on the way. [meets] where the music from the two ends comes together; [through] is the artist when it is not one song that both share. */
data class Stop(val track: Track, val meets: Boolean = false, val through: String? = null)

/**
 * Finds songs that lead from one to another, out of YouTube Music's own radios. A radio is what belongs near a song, so
 * radios are asked for from both ends, each time a little further out, until two of them hold the same song or the same
 * artist. Only then is there a path, and every stop on it comes from the radio of something before or after it.
 *
 * Nothing is asked for twice: [find] can be called again for [another] way, and then goes round what it used before.
 */
internal class PathFinder(private val from: Track, private val to: Track, private val random: Random = Random.Default, private val radio: suspend (videoId: String) -> List<Track>) {
    /** Songs whose radio is known, from each end outwards. */
    private val near = mutableListOf(from)
    private val far = mutableListOf(to)
    private val radios = HashMap<String, List<Track>>()
    private val used = HashSet<String>()
    /** How many radios were asked for so far. */
    var asked = 0; private set

    /** [onReach] hears how far it has come from either end. Null when the two never meet. */
    suspend fun find(another: Boolean = false, onReach: (near: List<Track>, far: List<Track>) -> Unit = { _, _ -> }): List<Stop>? {
        var left = MOST
        suspend fun ask(tracks: List<Track>) = coroutineScope {
            val news = tracks.filter { name(it) !in radios }.take(left)
            left -= news.size; asked += news.size
            news.map { song -> async { name(song) to (try { radio(song.videoId) } catch (e: CancellationException) { throw e } catch (e: MusicError) { if (e is MusicError.Unavailable && song !== from && song !== to) emptyList() else throw e }) } }.awaitAll()
                .forEach { (song, found) -> radios[song] = found.filter { fits(it) && name(it) != song }.distinctBy(::name) }
        }
        if (another) {
            // Setting out again from the ends, past other songs than the last time.
            while (near.size > 1) near.removeAt(near.lastIndex)
            while (far.size > 1) far.removeAt(far.lastIndex)
            val nearer = onward(near); val further = onward(far)?.takeIf { it != nearer }
            ask(listOfNotNull(nearer, further))
            nearer?.let(near::add); further?.let(far::add)
        }
        ask(listOf(from, to)); onReach(near.toList(), far.toList())
        while (true) {
            chain()?.let { hubs -> filled(hubs)?.let { way -> used += way.drop(1).dropLast(1).map { name(it.track) }; return way } }
            if (left <= 0) return null
            val nearer = onward(near); val further = onward(far)?.takeIf { it != nearer }
            val news = listOfNotNull(nearer, further).take(left)
            if (news.isEmpty()) return null
            ask(news)
            if (nearer != null && nearer in news) near += nearer
            if (further != null && further in news) far += further
            onReach(near.toList(), far.toList())
        }
    }

    /** The same song is often there twice, as a recording and as a video. */
    private fun name(track: Track) = names.getOrPut(track.videoId) { (track.cleanTitle + who(track)).lowercase().filter { it.isLetterOrDigit() } }
    private val names = HashMap<String, String>()
    private fun who(track: Track) = track.artists.firstOrNull()?.let { it.id.ifEmpty { it.name } } ?: track.artist
    private fun people(track: Track) = track.artists.map { it.id.ifEmpty { it.name } }.ifEmpty { listOf(track.artist) }
    /** An hour-long mix is no step between two songs. */
    private fun fits(track: Track) = track.durationSeconds.let { it == null || it in 45..720 }
    private fun around(song: Track) = radios[name(song)].orEmpty()

    /** The next song to ask about on this [side]: from the later half of the last radio, where it has drifted furthest, and by someone new. */
    private fun onward(side: List<Track>): Track? {
        val been = (near + far).flatMapTo(HashSet(), ::people)
        for (song in side.asReversed()) {
            val open = around(song).filter { name(it) !in radios && name(it) !in used }
            val news = open.filter { one -> people(one).none { it in been } }.ifEmpty { open }
            if (news.isNotEmpty()) return news.drop(news.size / 2).random(random)
        }
        return null
    }

    private class Link(val songs: List<Track>, val artists: List<Pair<Track, Track>>, val direct: Boolean) { val cost get() = if (songs.isNotEmpty()) 1f + .5f / songs.size else if (direct) 1.3f else 1.7f }

    private fun link(a: Track, b: Track): Link? {
        val ends = setOf(name(from), name(to))
        val there = around(b).associateBy(::name)
        val songs = around(a).filter { val n = name(it); n in there && n !in used && n !in ends }
        val theirs = around(b).filter { name(it) !in used && name(it) !in ends }.flatMap { song -> people(song).map { it to song } }.groupBy({ it.first }, { it.second })
        val artists = if (songs.isNotEmpty()) emptyList() else around(a).filter { name(it) !in used && name(it) !in ends }
            .mapNotNull { song -> people(song).firstNotNullOfOrNull { theirs[it]?.firstOrNull { other -> name(other) != name(song) } }?.let { song to it } }
        val direct = around(a).any { name(it) == name(b) } || name(a) in there
        return if (songs.isEmpty() && artists.isEmpty() && !direct) null else Link(songs, artists, direct)
    }

    /** The shortest row of known songs from one end to the other in which each has something in common with the next. */
    private fun chain(): List<Track>? {
        val all = near + far
        val cost = FloatArray(all.size) { if (it == 0) 0f else Float.MAX_VALUE }
        val before = IntArray(all.size) { -1 }
        val links = all.indices.flatMap { i -> all.indices.mapNotNull { j -> if (i == j) null else link(all[i], all[j])?.let { Triple(i, j, it.cost) } } }
        repeat(all.size) { links.forEach { (i, j, c) -> if (cost[i] < Float.MAX_VALUE && cost[i] + c < cost[j]) { cost[j] = cost[i] + c; before[j] = i } } }
        var at = near.size
        if (before[at] < 0) return null
        return buildList { while (at >= 0) { add(all[at]); at = before[at] } }.asReversed()
    }

    /** A song that could stand at [place] on the way, counted in hubs: 0 is the beginning. */
    private class Spot(val track: Track, val place: Float, val meets: Boolean = false, val through: String? = null)

    private fun filled(hubs: List<Track>): List<Stop>? {
        val way = hubs.mapIndexedTo(mutableListOf()) { i, song -> Spot(song, i.toFloat()) }
        val spare = mutableListOf<Spot>()
        // One place where the ends meet: the middle one, however many links the way has.
        val middle = (hubs.size - 2) / 2
        hubs.zipWithNext().forEachIndexed { i, (a, b) ->
            val link = link(a, b) ?: return null
            val there = around(b).withIndex().associate { (rank, song) -> name(song) to rank }
            fun rank(song: Track) = around(a).indexOfFirst { name(it) == name(song) }.coerceAtLeast(0) / around(a).size.coerceAtLeast(1).toFloat()
            fun back(song: Track) = (there[name(song)] ?: 0) / around(b).size.coerceAtLeast(1).toFloat()
            link.songs.forEach { spare += Spot(it, i + .5f + (rank(it) - back(it)) * .14f) }
            val best = link.songs.sortedBy { rank(it) + back(it) }.take(3).randomOrNull(random)
            if (best != null) way += Spot(best, i + .5f, i == middle)
            else link.artists.take(3).randomOrNull(random)?.let { (x, y) ->
                val artist = x.artists.firstOrNull { one -> people(y).any { it == one.id.ifEmpty { one.name } } }?.name ?: x.artist
                way += Spot(x, i + .47f, i == middle, artist); way += Spot(y, i + .53f)
            }
            // Songs by someone who is in the other radio too have come further than the rest.
            val shared = around(a).flatMapTo(HashSet(), ::people).apply { retainAll(around(b).flatMapTo(HashSet(), ::people)) }
            val common = link.songs.mapTo(HashSet(), ::name)
            around(a).filter { name(it) !in common }.forEach { spare += Spot(it, i + if (people(it).any(shared::contains)) .36f + .08f * rank(it) else .07f + .28f * rank(it)) }
            around(b).filter { name(it) !in common }.forEach { spare += Spot(it, i + 1 - if (people(it).any(shared::contains)) .36f + .08f * back(it) else .07f + .28f * back(it)) }
        }
        val wanted = (7 + hubs.size * 2).coerceIn(FEWEST, LONGEST)
        val there = way.mapTo(HashSet()) { name(it.track) }
        spare.removeAll { name(it.track) in used || name(it.track) in there }
        while (way.size < wanted) {
            way.sortBy { it.place }
            // Always into the widest gap that something fits, so that the steps stay even.
            val fit = way.indices.drop(1).sortedByDescending { way[it].place - way[it - 1].place }.firstNotNullOfOrNull { i ->
                val a = way[i - 1]; val b = way[i]; val centre = (a.place + b.place) / 2
                spare.filter { it.place > a.place && it.place < b.place && welcome(way, a, it, b) }.minByOrNull { abs(it.place - centre) }
            } ?: break
            way += fit
            spare.removeAll { name(it.track) == name(fit.track) }
        }
        way.sortBy { it.place }
        // The ends are the listener's own choice; whoever else makes three in a row gives way.
        var i = 2
        while (i < way.size) {
            if (same(way[i - 2].track, way[i - 1].track) && same(way[i - 1].track, way[i].track)) way.removeAt(i - 1) else i++
        }
        return way.takeIf { it.size >= LEAST }?.map { Stop(it.track, it.meets, it.through) }
    }

    private fun same(a: Track, b: Track) = people(a).any(people(b)::contains)
    private fun welcome(way: List<Spot>, a: Spot, new: Spot, b: Spot) = !same(a.track, new.track) && !same(new.track, b.track) && way.count { same(it.track, new.track) } < 2

    companion object {
        /** Radios asked for in one go. */
        const val MOST = 8
        private const val FEWEST = 11
        private const val LONGEST = 14
        private const val LEAST = 6
    }
}
