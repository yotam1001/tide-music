package tide.player

import kotlin.random.Random
import tide.data.cleanTitle
import tide.data.key
import tide.data.lead
import tide.model.Track

private const val DAY_MS = 86_400_000L
/** From here on a song counts as fresh again. */
internal const val LATELY_MS = 7 * DAY_MS
private const val MARKS = "([【-–—|｜•·"

/** One name for every version of a song: the album's, the video's and the one with lyrics. */
internal val Track.songKey: String get() {
    // Cleaning is slow next to everything else here, and most titles have nothing to clean.
    val plain = title.none { it in MARKS } && !title.contains("official", true)
    return "${lead().key}\n${(if (plain) title else cleanTitle).trim().lowercase()}"
}

/** How far a song heard at [at] sinks: past everything else within a day, a little less each day, and not at all after a week. */
private fun sink(at: Long?, now: Long): Double {
    val days = (now - (at ?: return 0.0)).coerceAtLeast(0) / DAY_MS.toDouble()
    return if (days < 1) 1.5 - days / 2 else ((7 - days) / 6).coerceAtLeast(0.0)
}

/** Says where each of [count] goes between 0 and 1: as far from each other as they can be, beginning anywhere. */
private inline fun evenly(count: Int, random: Random, wobble: Double, place: (at: Int, where: Double) -> Unit) {
    val start = random.nextDouble()
    for (i in 0 until count) place(i, (i + start + (random.nextDouble() - .5) * wobble) / count)
}

/**
 * An order for [songs], as places in the list, that sounds more random than chance does. Pure chance puts an artist's
 * songs side by side, and the ones heard an hour ago first.
 *
 * Each artist's songs are spread over the whole list, and within them each album's and the versions of one song. What
 * was [heard] lately, by video id or [songKey], sinks towards the end. A last walk parts neighbours: never the same
 * artist twice in a row while that can be avoided, not after the end of [after] either, and the same album only if
 * nothing else is near.
 */
internal fun spreadOut(songs: List<Track>, after: List<Track>, heard: Map<String, Long>, now: Long, random: Random): List<Int> {
    val count = songs.size
    if (count == 0) return emptyList()
    val artists = HashMap<String, Int>()
    val artist = IntArray(count) { artists.getOrPut(songs[it].lead().key) { artists.size } }
    val keys = Array(count) { songs[it].songKey }
    val versions = HashMap<String, Int>()
    val version = IntArray(count) { versions.getOrPut(keys[it]) { versions.size } }
    val albums = HashMap<String, Int>()
    fun albumOf(song: Track) = (song.albumId ?: song.album.lowercase()).ifEmpty { null }?.let { albums.getOrPut(it) { albums.size } } ?: -1
    val album = IntArray(count) { albumOf(songs[it]) }

    val place = DoubleArray(count)
    (0 until count).shuffled(random).groupBy { artist[it] }.values.forEach { theirs ->
        val rank = HashMap<Int, Double>()
        theirs.groupBy { album[it] }.values.forEach { those -> evenly(those.size, random, .5) { i, where -> rank[those[i]] = where } }
        theirs.groupBy { version[it] }.values.forEach { same -> if (same.size > 1) evenly(same.size, random, 0.0) { i, where -> rank[same[i]] = where } }
        val inOrder = theirs.sortedBy { rank.getValue(it) }
        evenly(inOrder.size, random, .5) { i, where -> place[inOrder[i]] = where }
    }
    for (i in 0 until count) place[i] += sink(heard[songs[i].videoId] ?: heard[keys[i]], now)
    val line = (0 until count).sortedBy { place[it] }

    // The walk. [next] skips what has been taken; place [count] stands for the one before the first.
    val next = IntArray(count + 1) { if (it == count) 0 else it + 1 }
    val left = IntArray(artists.size).also { all -> artist.forEach { all[it]++ } }
    var most = left.indices.maxBy { left[it] }
    var bound = left[most]
    val placed = IntArray(versions.size) { Int.MIN_VALUE / 2 }
    val apart = (count / 4).coerceAtMost(20)
    var last = after.lastOrNull()?.let { artists[it.lead().key] } ?: -1
    var before = after.getOrNull(after.size - 2)?.let { artists[it.lead().key] } ?: -1
    var lastAlbum = after.lastOrNull()?.let(::albumOf) ?: -1
    after.forEachIndexed { i, song -> versions[song.songKey]?.let { placed[it] = i - after.size } }

    return List(count) { done ->
        val rest = count - done
        // Counts only fall, so an old highest one is still high enough to rule this out.
        if (bound * 2 > rest) { most = left.indices.maxBy { left[it] }; bound = left[most] }
        // With more than half of what is left, an artist has to come now or will have to follow themselves later.
        val due = bound * 2 > rest && most != last
        // Nothing can part this many any more: they stay spread as they are.
        val crowd = last >= 0 && left[last] * 2 > rest
        var behind = count
        var best = -1; var cost = Int.MAX_VALUE
        var spare = -1
        var looked = 0
        var from = count
        while (next[from] < count && looked < 12 && cost > 0) {
            val here = next[from]
            val song = line[here]
            val theirs = artist[song]
            if (due && theirs != most) { from = here; continue }
            if (!crowd && theirs == last) { if (spare < 0) spare = from; from = here; continue }
            val price = if (crowd) 0 else (if (done - placed[version[song]] < apart) 4 else 0) + (if (album[song] >= 0 && album[song] == lastAlbum) 2 else 0) + (if (theirs == before) 1 else 0)
            if (price < cost) { cost = price; best = here; behind = from }
            looked++
            from = here
        }
        if (best < 0) { behind = spare; best = next[spare] }
        next[behind] = next[best]
        val song = line[best]
        before = last; last = artist[song]; lastAlbum = album[song]
        left[last]--; placed[version[song]] = done
        song
    }
}
