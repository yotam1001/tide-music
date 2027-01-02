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
 * When the two don't meet it sets out again by itself, up to twice, from other songs close to both ends, and what it learned
 * before still counts. Nothing is asked for twice: [find] can be called again for [another] way, and then goes
 * round what it used before.
 */
internal class PathFinder(private val from: Track, private val to: Track, private val random: Random = Random.Default, private val radio: suspend (videoId: String) -> List<Nearby>) {
    /** Songs whose radio is known, from each end outwards. */
    private val near = mutableListOf(from)
    private val far = mutableListOf(to)
    private val radios = HashMap<String, List<Track>>()
    private val used = HashSet<String>()
    /** Of each song the version that comes nearest to the artist's own. */
    private val best = HashMap<String, Nearby>()
    /** How many radios were asked for so far. */
    var asked = 0; private set

    /**
     * [onReach] hears how far it has come from either end. Null when the two never meet. With [seconds] the whole way takes
     * about that long, within half a song, as far as there are songs for it.
     */
    suspend fun find(another: Boolean = false, seconds: Int? = null, onReach: (near: List<Track>, far: List<Track>) -> Unit = { _, _ -> }): List<Stop>? {
        var left = MOST
        suspend fun ask(tracks: List<Track>) = coroutineScope {
            val news = tracks.filter { name(it) !in radios }.distinctBy(::name)
            left -= news.size; asked += news.size
            news.map { song -> async { name(song) to (try { radio(song.videoId) } catch (e: CancellationException) { throw e } catch (e: MusicError) { if (e is MusicError.Unavailable && song !== from && song !== to) emptyList() else throw e }) } }.awaitAll().forEach { (song, found) ->
                found.forEach { one -> val before = best[name(one.track)]; if (before == null || one.recording < before.recording) best[name(one.track)] = one }
                radios[song] = found.map { it.track }.filter { fits(it) && name(it) != song }.distinctBy(::name)
            }
        }
        fun way(uploads: Boolean) = chain(uploads)?.let { filled(it, uploads, seconds) }?.also { way -> used += way.drop(1).dropLast(1).map { name(it.track) } }
        ask(listOf(from, to)); onReach(listOf(from), listOf(to))
        for (attempt in 0..2) {
            // Each time from the ends again: first ever further out, then around what lies closest to them.
            val wide = attempt > 0
            if (wide) left = if (attempt == 1) MORE else LAST
            val out = mutableListOf(from); val back = mutableListOf(to)
            // Another way begins with news, or it would only be the same songs in a different order.
            var fresh = another && !wide
            while (true) {
                if (!fresh) way(uploads = false)?.let { return it }
                fresh = false
                if (left <= 0) break
                val nearer = onward(out, wide); val further = if (left < 2 && nearer != null) null else onward(back, wide, nearer)
                if (nearer == null && further == null) break
                ask(listOfNotNull(nearer, further))
                nearer?.let { out += it; near += it }; further?.let { back += it; far += it }
                onReach(near.toList(), far.toList())
            }
        }
        // Rather a way over someone's upload than none.
        return way(uploads = true)
    }

    /** The same song is often there twice, as a recording and as a video. */
    private fun name(track: Track) = names.getOrPut(track.videoId) { (track.cleanTitle + who(track)).lowercase().filter { it.isLetterOrDigit() } }
    private val names = HashMap<String, String>()
    private fun who(track: Track) = track.artists.firstOrNull()?.let { it.id.ifEmpty { it.name } } ?: track.artist
    private fun people(track: Track) = track.artists.map { it.id.ifEmpty { it.name } }.ifEmpty { listOf(track.artist) }
    /** An hour-long mix is no step between two songs. */
    private fun fits(track: Track) = track.durationSeconds.let { it == null || it in 45..720 }
    private fun around(song: Track) = radios[name(song)].orEmpty()

    private fun recording(track: Track) = best[name(track)]?.recording ?: Recording.Song
    private fun uploaded(track: Track) = recording(track) == Recording.Upload

    /**
     * The next song to ask about on this [side]: by someone new, from the later half of the last radio, where it has
     * drifted furthest. When that led nowhere, [close] takes the nearer half of the end's own radio instead.
     */
    private fun onward(side: List<Track>, close: Boolean, but: Track? = null): Track? {
        val been = (near + far).flatMapTo(HashSet(), ::people)
        for (song in if (close) side else side.asReversed()) {
            val open = around(song).filter { name(it) !in radios && name(it) !in used && (but == null || name(it) != name(but)) }.let { all -> all.filterNot(::uploaded).ifEmpty { all } }
            val news = open.filter { one -> people(one).none { it in been } }.ifEmpty { open }
            if (news.isNotEmpty()) return (if (close) news.take((news.size + 1) / 2) else news.drop(news.size / 2)).random(random)
        }
        return null
    }

    private class Link(val songs: List<Track>, val artists: List<Pair<Track, Track>>, val direct: Boolean) { val cost get() = if (songs.isNotEmpty()) 1f + .5f / songs.size else if (direct) 1.3f else 1.7f }

    /** What the radios of [a] and [b] have in common. Only with [uploads] may that be something a fan put up. */
    private fun link(a: Track, b: Track, uploads: Boolean): Link? {
        val ends = setOf(name(from), name(to))
        val there = around(b).associateBy(::name)
        fun free(song: Track) = name(song) !in used && name(song) !in ends && (uploads || !uploaded(song))
        val songs = around(a).filter { name(it) in there && free(it) }
        val theirs = around(b).filter(::free).flatMap { song -> people(song).map { it to song } }.groupBy({ it.first }, { it.second })
        val artists = if (songs.isNotEmpty()) emptyList() else around(a).filter(::free)
            .mapNotNull { song -> people(song).firstNotNullOfOrNull { theirs[it]?.firstOrNull { other -> name(other) != name(song) } }?.let { song to it } }
        val direct = around(a).any { name(it) == name(b) } || name(a) in there
        return if (songs.isEmpty() && artists.isEmpty() && !direct) null else Link(songs, artists, direct)
    }

    /** The shortest row of known songs from one end to the other in which each has something in common with the next. */
    private fun chain(uploads: Boolean): List<Track>? {
        val all = near + far
        val cost = FloatArray(all.size) { if (it == 0) 0f else Float.MAX_VALUE }
        val before = IntArray(all.size) { -1 }
        val links = all.indices.flatMap { i -> all.indices.mapNotNull { j -> if (i == j) null else link(all[i], all[j], uploads)?.let { Triple(i, j, it.cost) } } }
        repeat(all.size) { links.forEach { (i, j, c) -> if (cost[i] < Float.MAX_VALUE && cost[i] + c < cost[j]) { cost[j] = cost[i] + c; before[j] = i } } }
        var at = near.size
        if (before[at] < 0) return null
        return buildList { while (at >= 0) { add(all[at]); at = before[at] } }.asReversed()
    }

    /** A song that could stand at [place] on the way, counted in hubs: 0 is the beginning. */
    private class Spot(val track: Track, val place: Float, val meets: Boolean = false, val through: String? = null)

    private fun filled(hubs: List<Track>, uploads: Boolean, seconds: Int?): List<Stop>? {
        val way = hubs.mapIndexedTo(mutableListOf()) { i, song -> Spot(song, i.toFloat()) }
        val spare = mutableListOf<Spot>()
        // One place where the ends meet: the middle one, however many links the way has.
        val middle = (hubs.size - 2) / 2
        hubs.zipWithNext().forEachIndexed { i, (a, b) ->
            val link = link(a, b, uploads) ?: return null
            val there = around(b).withIndex().associate { (rank, song) -> name(song) to rank }
            fun rank(song: Track) = around(a).indexOfFirst { name(it) == name(song) }.coerceAtLeast(0) / around(a).size.coerceAtLeast(1).toFloat()
            fun back(song: Track) = (there[name(song)] ?: 0) / around(b).size.coerceAtLeast(1).toFloat()
            // In the order in which they leave the one and near the other, each at a place of its own: two close songs can have the same radio.
            link.songs.sortedBy { rank(it) - back(it) }.forEachIndexed { n, it -> spare += Spot(it, i + .30f + .40f * (n + .5f) / link.songs.size) }
            val best = link.songs.sortedWith(compareBy({ recording(it) }, { rank(it) + back(it) })).let { all -> all.filter { recording(it) == recording(all[0]) } }.take(3).randomOrNull(random)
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
        val wanted = if (seconds != null) MAX_STOPS else (7 + hubs.size * 2).coerceIn(FEWEST, LONGEST)
        val there = way.mapTo(HashSet()) { name(it.track) }
        spare.removeAll { name(it.track) in used || name(it.track) in there }
        // The artists' own recordings fill the way. Clips help when those are few, and uploads only where there would be no way.
        for ((kind, enough) in listOf(Recording.Song to wanted, Recording.Clip to FAIR, Recording.Upload to LEAST)) while (way.size < enough && (seconds == null || way.sumOf { long(it.track) } + long(null) / 2 < seconds)) {
            way.sortBy { it.place }
            // Always into the widest gap that something fits, so that the steps stay even.
            val fit = way.indices.drop(1).sortedByDescending { way[it].place - way[it - 1].place }.firstNotNullOfOrNull { i ->
                val a = way[i - 1]; val b = way[i]; val centre = (a.place + b.place) / 2
                spare.filter { recording(it.track) == kind && it.place > a.place && it.place < b.place && welcome(way, a, it, b) }.minByOrNull { abs(it.place - centre) }
            } ?: break
            way += fit
            spare.removeAll { name(it.track) == name(fit.track) }
        }
        if (seconds != null) fit(way, spare, seconds)
        way.sortBy { it.place }
        // The ends are the listener's own choice; whoever else makes three in a row gives way.
        var i = 2
        while (i < way.size) {
            if (same(way[i - 2].track, way[i - 1].track) && same(way[i - 1].track, way[i].track)) way.removeAt(i - 1) else i++
        }
        return way.takeIf { it.size >= LEAST }?.mapIndexed { n, it -> Stop(if (n == 0 || n == way.lastIndex) it.track else best[name(it.track)]?.track ?: it.track, it.meets, it.through) }
    }

    private fun long(track: Track?) = track?.durationSeconds ?: 210

    /** Exchanges songs for longer or shorter ones in the same place, until the whole is as close to [seconds] as it gets. */
    private fun fit(way: MutableList<Spot>, spare: MutableList<Spot>, seconds: Int) {
        repeat(12) {
            way.sortBy { it.place }
            val off = seconds - way.sumOf { long(it.track) }
            if (abs(off) < 20) return
            val change = way.indices.drop(1).dropLast(1).filter { !way[it].meets && way[it].through == null && way[it].place % 1f != 0f }.flatMap { i ->
                val rest = way.filterIndexed { k, _ -> k != i }
                spare.filter { recording(it.track) != Recording.Upload && it.place > way[i - 1].place && it.place < way[i + 1].place && welcome(rest, way[i - 1], it, way[i + 1]) }.map { i to it }
            }.minByOrNull { (i, one) -> abs(off - (long(one.track) - long(way[i].track))) } ?: return
            val (i, one) = change
            if (abs(off - (long(one.track) - long(way[i].track))) >= abs(off)) return
            spare.remove(one); way[i] = one
        }
    }

    private fun same(a: Track, b: Track) = people(a).any(people(b)::contains)
    private fun welcome(way: List<Spot>, a: Spot, new: Spot, b: Spot) = !same(a.track, new.track) && !same(new.track, b.track) && way.count { same(it.track, new.track) } < 2

    companion object {
        /** Radios asked for at first, and when that led nowhere. */
        const val MOST = 8
        const val MORE = 6
        const val LAST = 4
        /** A day's drive is a playlist and no path. */
        private const val MAX_STOPS = 60
        private const val FEWEST = 11
        private const val LONGEST = 14
        private const val FAIR = 9
        private const val LEAST = 6
    }
}
