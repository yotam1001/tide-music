package tide.data

import tide.model.ArtistRef
import tide.model.Track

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
data class Bar(val at: Long, val seconds: Int)
data class RankedSong(val track: Track, val plays: Int, val seconds: Int)
/** [track] is the artist's most played song, whose cover stands for them. */
data class RankedArtist(val artist: ArtistRef, val track: Track, val plays: Int, val seconds: Int)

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
    /** Days in a row with music, up to today. */
    val streak: Int,
    /** False when nothing was ever kept. */
    val any: Boolean,
) {
    /** The hour with the most listening, or null without any. */
    val peak: Int? get() = hours.indices.maxByOrNull { hours[it] }?.takeIf { hours[it] > 0 }
}

internal fun yourTide(plays: List<Heard>, span: Span, now: Long, zone: (Long) -> Long): YourTide {
    fun key(at: Long) = localDay(at, zone).let { if (span == Span.Year) monthOf(it) else it }
    val last = key(now)
    val first = last - span.bars + 1
    val shown = plays.filter { key(it.at) in first..last }
    val byBar = shown.groupBy { key(it.at) }
    return YourTide(
        span, shown.total(), shown.size,
        (first..last).map { Bar(it, byBar[it].orEmpty().total()) },
        rankedSongs(shown), rankedArtists(shown), hoursOf(shown, zone),
        before = if (plays.isEmpty() || key(plays.minOf { it.at }) > first - span.bars) null else plays.filter { key(it.at) in first - span.bars until first }.total(),
        streak = streak(plays.mapTo(HashSet()) { localDay(it.at, zone) }, localDay(now, zone)),
        any = plays.isNotEmpty(),
    )
}

private fun List<Heard>.total() = sumOf { it.seconds }

private fun rankedSongs(plays: List<Heard>) = plays.groupBy { it.track.videoId }.values
    .map { RankedSong(it.last().track, it.size, it.total()) }
    .sortedWith(compareByDescending<RankedSong> { it.plays }.thenByDescending { it.seconds })

/** A duet counts for whoever is named first, so the artists' times add up to the whole. */
private fun rankedArtists(plays: List<Heard>) = plays.groupBy { it.track.lead().run { id.ifEmpty { name.lowercase() } } }.values
    .map { all -> RankedArtist(all.last().track.lead(), rankedSongs(all).first().track, all.size, all.total()) }
    .sortedWith(compareByDescending<RankedArtist> { it.seconds }.thenByDescending { it.plays })

private fun Track.lead() = artists.firstOrNull { it.name.isNotBlank() } ?: ArtistRef("", artist)

private fun hoursOf(plays: List<Heard>, zone: (Long) -> Long): List<Int> {
    val raw = IntArray(24)
    plays.forEach { raw[localHourOf(it.at, zone)] += it.seconds }
    return List(24) { (raw[(it + 23) % 24] + 2 * raw[it] + raw[(it + 1) % 24]) / 4 }
}

/** A day without music yet isn't the end of a streak until it is over. */
private fun streak(days: Set<Long>, today: Long): Int {
    var day = if (today in days) today else today - 1
    val end = day
    while (day in days) day--
    return (end - day).toInt()
}
