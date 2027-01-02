package tide.data

import tide.model.Track
import tide.ui.theme.stableSeed
import kotlin.math.ln
import kotlin.random.Random

/** A song counts as one that was played a lot from this many plays on, spread over [LOVED_DAYS] days: one evening on repeat is no habit. */
internal const val LOVED_PLAYS = 5
internal const val LOVED_DAYS = 3
/** And as dropped after this many days without it. */
internal const val DROPPED_DAYS = 60L
/** A recap only says that a song was loved. That it isn't played now takes this many different songs that are known to be. */
internal const val KNOWN_NOW = 20
/** Fewer songs than this, or by fewer artists, are no shelf: then there is nothing at all. */
internal const val FEWEST = 6
internal const val FEWEST_ARTISTS = 3
/** As many as one day gets. */
internal const val A_DAYS_SONGS = 18
private const val BY_ONE_ARTIST = 2
/** Further down, a recap of a hundred songs is no longer about favourites. */
private const val RECAP_TOP = 60

/**
 * A song the listener used to play a lot and then dropped, with what the record knows about it and nothing more.
 * [plays] are Tide's own count, 0 when only a recap tells of it. [since] is the month it was last played here, counted as
 * [monthOf] does; null when that isn't known. [recap] are the months of the recap it was in. [back] is true once it was played again today.
 */
data class Again(val track: Track, val plays: Int, val since: Long?, val recap: LongRange?, val back: Boolean = false)

/**
 * The songs to hear again today, in the order to show them; empty when there is too little to say. The same all day,
 * whatever is played meanwhile, and others tomorrow. [off] are the days on which counting was off, at least for a while.
 */
internal fun rediscover(plays: List<Heard>, recaps: List<Recap>, now: Long, zone: (Long) -> Long, off: List<LongRange> = emptyList(), welcome: (Track) -> Boolean = { true }): List<Again> {
    val today = localDay(now, zone)
    val edge = today - DROPPED_DAYS
    // What was played while nobody counted may be the very songs this would call dropped.
    if (off.any { it.last > edge && it.first <= today }) return emptyList()
    val own = plays.filter { it.days == null }.map { it to localDay(it.at, zone) }
    val backToday = own.filter { it.second >= today }.mapTo(HashSet()) { it.first.track.same }
    // Playing one of them doesn't take it off the shelf before tomorrow.
    val before = own.filter { it.second < today }
    val older = plays.filter { it.days != null }
    val current = before.filter { it.second > edge }.mapTo(HashSet()) { it.first.track.same }
    older.filter { it.days!!.last > edge }.mapTo(current) { it.track.same }

    val mine = before.groupBy { it.first.track.same }.mapNotNull { (same, all) ->
        if (same in current || all.size < LOVED_PLAYS || all.distinctBy { it.second }.size < LOVED_DAYS) return@mapNotNull null
        val last = all.maxOf { it.second }
        // YouTube's own history may know of a later time, and a pause may hide one.
        val sure = older.none { it.track.same == same && it.days!!.last > last } && off.none { it.last >= last }
        same to Again(all.maxBy { it.first.at }.first.track, all.size, if (sure) monthOf(last) else null, null, same in backToday)
    }.toMap()

    val month = monthOf(today)
    val told = if (current.size < KNOWN_NOW) emptyMap() else recaps.mapNotNull { recap -> recapMonths(recap.title)?.let { it to recap } }
        // A season that has only just ended is not long ago.
        .filter { (months, _) -> months.first <= month && (months.count() == 12 || months.last <= month - 2) }
        // The last time a song was loved is the one worth naming, and a season says more than its year.
        .sortedWith(compareByDescending<Pair<LongRange, Recap>> { it.first.last }.thenBy { it.first.count() })
        .flatMap { (months, recap) -> recap.tracks.take(RECAP_TOP).map { it to months } }
        .distinctBy { it.first.same }.filter { it.first.same !in current && it.first.same !in mine }
        .associate { (track, months) -> track.same to Again(track, 0, null, months, track.same in backToday) }

    var first = emptyList<Again>()
    val byArtist = HashMap<String, Int>()
    for ((_, song) in (mine + told).filter { welcome(it.value.track) }.map { (same, song) -> lot(same, today, song) to song }.sortedBy { it.first }) {
        val artist = song.track.lead().key
        if (first.size == A_DAYS_SONGS) break
        if ((byArtist[artist] ?: 0) == BY_ONE_ARTIST) continue
        byArtist[artist] = (byArtist[artist] ?: 0) + 1
        first = first + song
    }
    return if (first.size < FEWEST || byArtist.size < FEWEST_ARTISTS) emptyList() else first
}

/** One song under two addresses, a video and an album's, is still one song. */
private val Track.same get() = cleanTitle.lowercase() + "\n" + lead().name.lowercase()

/**
 * A song's place in today's draw, the lowest first. Each draws for itself, so one song more or less doesn't mix up the
 * others, and one that was played more has better odds.
 */
private fun lot(same: String, today: Long, song: Again): Double {
    val odds = if (song.plays > 0) 1 + (song.plays / 6.0).coerceAtMost(4.0) else 1.0
    return -ln(Random(stableSeed("$today $same")).nextDouble().coerceAtLeast(1e-9)) / odds
}
