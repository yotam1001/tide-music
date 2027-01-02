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

/** One day, or one month of a year: [at] counts as [localDay] or [monthOf] does. */
data class Bar(
    val at: Long, val seconds: Int,
    /** True where part of it is only known to lie somewhere around this day; it is then spread out evenly. */
    val vague: Boolean = false,
)
/** [was] is the place in the time before, counted from 0; null when it wasn't played then. */
data class RankedSong(val track: Track, val plays: Int, val seconds: Int, val was: Int? = null)
/** [track] is the artist's most played song, whose cover stands for them while there is no photo. Not the top song, which is shown already. */
data class RankedArtist(val artist: ArtistRef, val track: Track, val plays: Int, val seconds: Int, val was: Int? = null)

enum class PartOfDay(val label: String, val hours: IntRange) { Night("night", 0..4), Morning("morning", 5..11), Afternoon("afternoon", 12..17), Evening("evening", 18..23) }
/** The day or month with the most listening, and the part of the day it gathered in, if that is known. */
data class Best(val bar: Bar, val part: PartOfDay?)

/** What the page "Your tide" says about one span. */
data class YourTide(
    val span: Span,
    val seconds: Int,
    val plays: Int,
    val bars: List<Bar>,
    /** Every song and artist of the span, the most played first. */
    val songs: List<RankedSong>,
    val artists: List<RankedArtist>,
    /** Seconds heard by hour of the day. Each hour leans on its neighbours, so one long song doesn't make a peak. */
    val hours: List<Int>,
    /** Seconds heard in the same length of time just before; null when the record doesn't go back that far. */
    val before: Int?,
    val best: Best?,
    /** Days in a row with music, up to today. */
    val streak: Int,
    /** False when nothing was ever kept. */
    val any: Boolean,
    /** Whether some of it comes from YouTube Music's history. */
    val older: Boolean,
) {
    /** Whether the places can be compared with the time before. */
    val compared: Boolean get() = before != null && before > 0
    /** The hour with the most listening, or null without any. */
    val peak: Int? get() = hours.indices.maxByOrNull { hours[it] }?.takeIf { hours[it] > 0 }
}

internal fun yourTide(plays: List<Heard>, span: Span, now: Long, zone: (Long) -> Long): YourTide {
    fun key(at: Long) = localDay(at, zone).let { if (span == Span.Year) monthOf(it) else it }
    val last = key(now)
    val first = last - span.bars + 1
    val shown = plays.filter { key(it.at) in first..last }
    val spread = Spread(shown, first..last, zone) { if (span == Span.Year) monthOf(it) else it }
    val older = shown.any { it.days != null }
    val then = plays.filter { key(it.at) in first - span.bars until first }
    // YouTube Music lists a song once where it may have played often, so its lists are no measure for a comparison.
    val earlier = if (plays.isEmpty() || older || then.any { it.days != null } || key(plays.minOf { it.at }) > first - span.bars) null else then
    val songsThen = earlier?.let(::rankedSongs).orEmpty().withIndex().associate { (i, it) -> it.track.videoId to i }
    val artistsThen = earlier?.let(::rankedArtists).orEmpty().withIndex().associate { (i, it) -> it.artist.key to i }
    return YourTide(
        span, shown.total(), shown.size,
        spread.bars, rankedSongs(shown).map { it.copy(was = songsThen[it.track.videoId]) }, rankedArtists(shown).map { it.copy(was = artistsThen[it.artist.key]) }, hoursOf(shown, zone),
        before = earlier?.total(),
        best = spread.best()?.let { bar -> Best(bar, partOf(shown.filter { it.days == null && key(it.at) == bar.at }, bar.seconds, zone)) },
        streak = streak(plays.filter { it.days.let { days -> days == null || days.first == days.last } }.mapTo(HashSet()) { it.days?.first ?: localDay(it.at, zone) }, localDay(now, zone)),
        any = plays.isNotEmpty(), older = older,
    )
}

/** The plays over the bars. One that is only known to lie within some days gives each of them an equal part. */
private class Spread(plays: List<Heard>, range: LongRange, zone: (Long) -> Long, key: (Long) -> Long) {
    private val sure = LongArray(range.count())
    private val about = DoubleArray(sure.size)
    /** What a bar could be at most, if everything vague around it fell there. */
    private val most = LongArray(sure.size)
    val bars: List<Bar>

    init {
        for (play in plays) {
            val days = play.days ?: localDay(play.at, zone).let { it..it }
            val places = days.map { key(it) }.filter { it in range }.map { (it - range.first).toInt() }
            if (places.isEmpty()) continue
            if (places.first() == places.last()) sure[places[0]] += play.seconds.toLong()
            else { places.forEach { about[it] += play.seconds / places.size.toDouble() }; places.distinct().forEach { most[it] += play.seconds.toLong() } }
        }
        for (i in sure.indices) most[i] += sure[i]
        // Rounded along the way, so that the bars still add up to the whole.
        var exact = 0.0; var given = 0
        bars = sure.indices.map { i -> exact += sure[i] + about[i]; val now = (exact - given).roundToInt(); given += now; Bar(range.first + i, now, about[i] > 0) }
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
private fun rankedArtists(plays: List<Heard>): List<RankedArtist> {
    val top = rankedSongs(plays).firstOrNull()?.track?.videoId
    return plays.groupBy { it.track.lead().key }.values.map { all ->
        val songs = rankedSongs(all).map { it.track }
        RankedArtist(all.last().track.lead(), songs.firstOrNull { it.videoId != top } ?: songs.first(), all.size, all.total())
    }.sortedWith(compareByDescending<RankedArtist> { it.seconds }.thenByDescending { it.plays })
}

private val ArtistRef.key get() = id.ifEmpty { name.lowercase() }
/** Null when most of the day's music has no hour. */
private fun partOf(plays: List<Heard>, whole: Int, zone: (Long) -> Long): PartOfDay? = if (plays.total() * 2 < whole || plays.isEmpty()) null else PartOfDay.entries.maxBy { part -> plays.filter { localHourOf(it.at, zone) in part.hours }.total() }

private fun Track.lead() = artists.firstOrNull { it.name.isNotBlank() } ?: ArtistRef("", artist)

private fun hoursOf(plays: List<Heard>, zone: (Long) -> Long): List<Int> {
    val raw = IntArray(24)
    val own = plays.filter { it.days == null }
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
