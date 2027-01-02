package tide.data

import tide.model.ArtistRef
import tide.model.Track
import kotlin.math.roundToInt

private const val HOUR_MS = 3_600_000L
private const val DAY_MS = 24 * HOUR_MS

/**
 * The day a moment belongs to where the listener is, counted from 1 January 1970. [zone] is how far the phone's
 * clock is ahead of UTC at that moment, in milliseconds; it is asked each time because summer time changes it.
 */
internal fun localDay(at: Long, zone: (Long) -> Long): Long = (at + zone(at)).floorDiv(DAY_MS)
internal fun localHourOf(at: Long, zone: (Long) -> Long): Int = ((at + zone(at)).mod(DAY_MS) / HOUR_MS).toInt()

/** A day of the calendar. [month] and [day] count from 1. */
internal data class Date(val year: Int, val month: Int, val day: Int)

/** Howard Hinnant's civil_from_days: years that begin in March put the odd day of a leap year last. */
internal fun dateOf(day: Long): Date {
    val z = day + 719_468
    val era = z.floorDiv(146_097L)
    val doe = z.mod(146_097L)
    val yoe = (doe - doe / 1_460 + doe / 36_524 - doe / 146_096) / 365
    val doy = doe - (365 * yoe + yoe / 4 - yoe / 100)
    val mp = (5 * doy + 2) / 153
    val month = (if (mp < 10) mp + 3 else mp - 9).toInt()
    return Date((yoe + era * 400 + if (month <= 2) 1 else 0).toInt(), month, (doy - (153 * mp + 2) / 5 + 1).toInt())
}

/** Months since the year 0, so that they can be counted through like days. */
internal fun monthOf(day: Long): Long = dateOf(day).let { it.year * 12L + it.month - 1 }

/** 0 is Monday. */
internal fun weekdayOf(day: Long): Int = (day + 3).mod(7L).toInt()

/** Each span ends today and not with the calendar's week or year, so there is something to see on a Monday and in January. */
enum class Span(val label: String, val bars: Int) { Week("Week", 7), Month("Month", 30), Year("Year", 12) }

/** How well a day is known. Not knowing is something else than hearing nothing. */
enum class Known {
    /** Tide heard it, or YouTube Music names the day. */
    Yes,
    /** Its plays are only known to lie somewhere within some days, and are spread evenly over them. */
    About,
    /** A month that began before the record did, or a time in which counting was off for a while. */
    Partly,
    /** Before the record began, or while counting was off. */
    No,
}

/** One day, or one month of a year: [at] counts as [localDay] or [monthOf] does. [group] is the days an [Known.About] is part of. */
data class Bar(val at: Long, val seconds: Int, val known: Known = Known.Yes, val group: LongRange? = null)

/** [plays] are Tide's own count. [was] is the place in the time before, counted from 0; null when it wasn't played then. */
data class RankedSong(val track: Track, val plays: Int, val seconds: Int, val was: Int? = null)
/** [track] is one of the artist's songs, whose cover stands for them while there is no photo. Not the top song, which is shown already. */
data class RankedArtist(val artist: ArtistRef, val track: Track, val songs: Int, val seconds: Int, val was: Int? = null)
data class RankedAlbum(val title: String, val id: String, val track: Track, val songs: Int)

enum class PartOfDay(val label: String, val hours: IntRange) { Night("night", 0..4), Morning("morning", 5..11), Afternoon("afternoon", 12..17), Evening("evening", 18..23) }
/** The day or month with the most listening, and the part of the day it gathered in, if that is known. */
data class Best(val bar: Bar, val part: PartOfDay?)

/** What the page "Your tide" says about one span. It never holds a claim that the record can't carry. */
data class YourTide(
    val span: Span,
    val seconds: Int,
    val plays: Int,
    val bars: List<Bar>,
    /**
     * The songs played most, by Tide's own count. Empty unless that count covers most of the span and something was
     * played more than once: YouTube Music's history lists every song once, however often it played.
     */
    val songs: List<RankedSong>,
    /** Every song of the span once, the one heard last first. */
    val lately: List<Track>,
    /** By time when Tide counted, otherwise by how many different songs of theirs were played. */
    val artists: List<RankedArtist>,
    /** By different songs, and only with a few of them. */
    val albums: List<RankedAlbum>,
    /** Seconds heard by hour of the day. Each hour leans on its neighbours, so one long song doesn't make a peak. */
    val hours: List<Int>,
    /** Seconds heard in the same length of time just before; null when that isn't known. */
    val before: Int?,
    val best: Best?,
    /** Days in a row with music, up to today. */
    val streak: Int,
    /** False when nothing was ever kept. */
    val any: Boolean,
    /** Whether some of it comes from YouTube Music's history. */
    val older: Boolean,
    /** The first day of the span that the record reaches, and whether the span began before it. */
    val from: Long,
    val partial: Boolean,
    /** The first day of the whole record. */
    val begun: Long,
    /** Artists never heard before this span; null unless the record goes back a month before it. */
    val fresh: List<RankedArtist>?,
    /** Whether counting was off for some of it. */
    val gaps: Boolean = false,
) {
    /** How many of the days or months are really known, which is what a chart can be drawn of. */
    val sure: Int get() = bars.count { it.known == Known.Yes }
    /** Whether [songs] is a real ranking. */
    val counted: Boolean get() = songs.isNotEmpty()
    /** Whether the places can be compared with the time before. */
    val compared: Boolean get() = before != null && before > 0
    /** The hour with the most listening, or null without any. */
    val peak: Int? get() = hours.indices.maxByOrNull { hours[it] }?.takeIf { hours[it] > 0 }
}

/** [off] are the days on which counting was off, at least for a while. */
internal fun yourTide(plays: List<Heard>, span: Span, now: Long, zone: (Long) -> Long, off: List<LongRange> = emptyList()): YourTide {
    val year = span == Span.Year
    fun key(day: Long) = if (year) monthOf(day) else day
    fun keyAt(at: Long) = key(localDay(at, zone))
    val today = localDay(now, zone)
    val last = key(today)
    val first = last - span.bars + 1
    val shown = plays.filter { keyAt(it.at) in first..last }
    val own = shown.filter { it.days == null }
    val older = own.size < shown.size
    val begun = plays.minOfOrNull { it.days?.first ?: localDay(it.at, zone) } ?: today
    val opening = if (year) firstDayOf(first) else first
    val listening = plays.filter { it.days == null }.minOfOrNull { localDay(it.at, zone) }
    val spread = Spread(shown, first..last, begun, listening?.let(::key), off, zone, ::key)
    fun pausedFrom(day: Long) = off.any { it.last >= maxOf(day, begun) && it.first <= today }
    val gaps = pausedFrom(opening)
    val openingBefore = if (year) firstDayOf(first - span.bars) else first - span.bars

    val then = plays.filter { keyAt(it.at) in first - span.bars until first }
    // YouTube Music lists a song once where it may have played often, so its lists are no measure for a comparison.
    val earlier = if (older || then.any { it.days != null } || key(begun) > first - span.bars || pausedFrom(openingBefore)) null else then
    val songsThen = earlier?.let(::rankedSongs).orEmpty().withIndex().associate { (i, it) -> it.track.videoId to i }
    val artistsThen = earlier?.let { rankedArtists(it, true) }.orEmpty().withIndex().associate { (i, it) -> it.artist.key to i }

    val ranked = rankedSongs(own).filter { it.plays > 1 }.takeIf { own.total() * 2 >= shown.total() }.orEmpty()
    val artists = rankedArtists(shown, ranked.isNotEmpty()).map { it.copy(was = artistsThen[it.artist.key]) }
    val met = plays.filter { keyAt(it.at) < first }.mapTo(HashSet()) { it.track.lead().key }
    return YourTide(
        span, shown.total(), shown.size, spread.bars,
        songs = ranked.map { it.copy(was = songsThen[it.track.videoId]) },
        lately = shown.sortedByDescending { it.at }.map { it.track }.distinctBy { it.videoId },
        artists = artists, albums = rankedAlbums(shown), hours = hoursOf(own, zone),
        before = earlier?.total(),
        // The busiest day of a week of which only four days are known may have been one of the others.
        best = spread.best()?.takeIf { begun <= opening && !gaps }?.let { bar -> Best(bar, partOf(own.filter { keyAt(it.at) == bar.at }, bar.seconds, zone)) },
        streak = streak(plays.filter { it.days.let { days -> days == null || days.first == days.last } }.mapTo(HashSet()) { it.days?.first ?: localDay(it.at, zone) }, today),
        any = plays.isNotEmpty(), older = older, from = maxOf(begun, opening), partial = begun > opening, begun = begun,
        fresh = if (begun > opening - 28 || pausedFrom(opening - 28)) null else artists.filter { it.artist.key !in met },
        gaps = gaps,
    )
}

/** The plays over the bars. One that is only known to lie within some days gives each of them an equal part. */
private class Spread(plays: List<Heard>, range: LongRange, begun: Long, /** When Tide itself began to listen. */ listening: Long?, off: List<LongRange>, zone: (Long) -> Long, key: (Long) -> Long) {
    private val sure = LongArray(range.count())
    private val about = DoubleArray(sure.size)
    /** What a bar could be at most, if everything vague around it fell there. */
    private val most = LongArray(sure.size)
    val bars: List<Bar>

    init {
        val groups = arrayOfNulls<LongRange>(sure.size)
        for (play in plays) {
            val days = play.days ?: localDay(play.at, zone).let { it..it }
            val places = days.map { key(it) }.filter { it in range }.map { (it - range.first).toInt() }
            if (places.isEmpty()) continue
            if (places.first() == places.last()) { sure[places[0]] += play.seconds.toLong(); continue }
            places.forEach { about[it] += play.seconds / places.size.toDouble() }
            places.distinct().forEach { most[it] += play.seconds.toLong(); groups[it] = days }
        }
        for (i in sure.indices) most[i] += sure[i]
        // Rounded along the way, so that the bars still add up to the whole.
        var exact = 0.0; var given = 0
        bars = sure.indices.map { i ->
            exact += sure[i] + about[i]
            val now = (exact - given).roundToInt(); given += now
            val at = range.first + i
            val known = when { at < key(begun) -> Known.No; about[i] > 0 -> Known.About; off.any { at in key(it.first)..key(it.last) } -> if (sure[i] == 0L) Known.No else Known.Partly; at == key(begun) && key(begun - 1) == at -> Known.Partly
                // A day that no heading of an old history names is no day without music.
                sure[i] == 0L && (listening == null || at < listening) -> Known.About; else -> Known.Yes }
            Bar(at, now, known, groups[i])
        }
    }

    /** The bar that is the highest whatever the vague plays were; null when that isn't known. */
    fun best(): Bar? {
        val i = sure.indices.maxByOrNull { sure[it] }?.takeIf { sure[it] > 0 } ?: return null
        return bars[i].takeIf { sure.indices.all { other -> other == i || most[other] <= sure[i] } }
    }
}

private fun List<Heard>.total() = sumOf { it.seconds }

private fun rankedSongs(plays: List<Heard>) = plays.groupBy { it.track.videoId }.values
    .map { all -> RankedSong(all.last().track, all.size, all.total()) to all.maxOf { it.at } }
    // Of songs played as often as each other, the one heard last.
    .sortedWith(compareByDescending<Pair<RankedSong, Long>> { it.first.plays }.thenByDescending { it.second }).map { it.first }

/** A duet counts for whoever is named first, so the artists' times add up to the whole. */
private fun rankedArtists(plays: List<Heard>, byTime: Boolean): List<RankedArtist> {
    val top = rankedSongs(plays).firstOrNull()?.track?.videoId
    val all = plays.groupBy { it.track.lead().key }.values.map { theirs ->
        val songs = rankedSongs(theirs).map { it.track }
        RankedArtist(theirs.last().track.lead(), songs.firstOrNull { it.videoId != top } ?: songs.first(), songs.size, theirs.total())
    }
    return all.sortedWith(if (byTime) compareByDescending<RankedArtist> { it.seconds }.thenByDescending { it.songs } else compareByDescending<RankedArtist> { it.songs }.thenByDescending { it.seconds })
}

private fun rankedAlbums(plays: List<Heard>) = plays.map { it.track }.distinctBy { it.videoId }.filter { !it.albumId.isNullOrEmpty() && it.album.isNotBlank() }
    .groupBy { it.albumId!! }.map { (id, songs) -> RankedAlbum(songs.last().album, id, songs.last(), songs.size) }
    .filter { it.songs >= 3 }.sortedByDescending { it.songs }

internal val ArtistRef.key get() = id.ifEmpty { name.lowercase() }
internal fun Track.lead() = artists.firstOrNull { it.name.isNotBlank() } ?: ArtistRef("", artist)

/** Null when most of the day's music has no hour. */
private fun partOf(plays: List<Heard>, whole: Int, zone: (Long) -> Long): PartOfDay? = if (plays.total() * 2 < whole || plays.isEmpty()) null else PartOfDay.entries.maxBy { part -> plays.filter { localHourOf(it.at, zone) in part.hours }.total() }

/** Only from what Tide heard itself: nothing else has an hour. */
private fun hoursOf(own: List<Heard>, zone: (Long) -> Long): List<Int> {
    val raw = IntArray(24)
    // One or two songs are not a habit yet.
    if (own.size >= 4) own.forEach { raw[localHourOf(it.at, zone)] += it.seconds }
    return List(24) { (raw[(it + 23) % 24] + 2 * raw[it] + raw[(it + 1) % 24]) / 4 }
}

/** A day without music yet isn't the end of a streak until it is over. */
private fun streak(days: Set<Long>, today: Long): Int {
    var day = if (today in days) today else today - 1
    val end = day
    while (day in days) day--
    return (end - day).toInt()
}
