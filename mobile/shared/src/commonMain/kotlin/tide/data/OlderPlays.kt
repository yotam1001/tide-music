package tide.data

import tide.model.Track
import kotlin.math.ceil

private val MONTH_NAMES = listOf("january", "february", "march", "april", "may", "june", "july", "august", "september", "october", "november", "december")
private val DAY_NAMES = listOf("monday", "tuesday", "wednesday", "thursday", "friday", "saturday", "sunday")
/** What a song counts for when YouTube Music doesn't say how long it is. */
private const val USUAL_SECONDS = 200
private const val HOUR = 3_600_000L

/** The first day of a month, which is counted as [monthOf] does. */
internal fun firstDayOf(month: Long): Long {
    // Near enough to start from, and then walked to the day itself.
    var day = (month - 1970 * 12L) * 30_437 / 1_000
    while (monthOf(day) >= month) day--
    while (monthOf(day) < month) day++
    return day
}

/**
 * The days that a heading in YouTube Music's history stands for, or null for one Tide doesn't know: such plays are left
 * out rather than put on a wrong day. Tide always asks in English.
 */
internal fun historyDays(title: String, today: Long): LongRange? {
    val words = title.trim().lowercase().replace(",", " ").split(Regex("\\s+"))
    val name = words.joinToString(" ")
    fun one(day: Long) = day..day
    when (name) {
        "today" -> return one(today)
        "yesterday" -> return one(today - 1)
        // Whichever day its week begins with, it is none of the two that have names of their own.
        "this week" -> return today - 6..today - 2
        "last week" -> return today - 13..today - 7
        "this month" -> return firstDayOf(monthOf(today)).coerceAtMost(today - 2)..today - 2
        "last month" -> return firstDayOf(monthOf(today) - 1) until firstDayOf(monthOf(today))
    }
    if (words.size == 3 && words[1].startsWith("day") && words[2] == "ago") return words[0].toLongOrNull()?.takeIf { it in 0..400 }?.let { one(today - it) }
    DAY_NAMES.indexOf(name).takeIf { it >= 0 }?.let { day -> return one(today - 1 - (weekdayOf(today - 1) - day).mod(7)) }

    val at = words.indexOfFirst { word -> word.length >= 3 && MONTH_NAMES.any { it.startsWith(word) } }.takeIf { it >= 0 } ?: return null
    val month = MONTH_NAMES.indexOfFirst { it.startsWith(words[at]) }
    val numbers = (words - words[at]).map { it.toIntOrNull() ?: return null }
    val year = numbers.firstOrNull { it in 1990..2200 }
    val date = numbers.firstOrNull { it in 1..31 }
    if (numbers.size > listOfNotNull(year, date).size) return null
    // Without a year it is the last one that has begun.
    val whole = if (year != null) year * 12L + month else monthOf(today).let { now -> now - (now - month).mod(12L) }
    val days = firstDayOf(whole) until firstDayOf(whole + 1)
    val found = if (date == null) days else (days.first + date - 1).takeIf { it in days }?.let(::one) ?: return null
    return if (found.first > today) null else found.first..minOf(found.last, today)
}

/**
 * YouTube Music's [history], newest first, as plays. It tells the song and roughly the day, never the hour nor how
 * long was heard. Plays that Tide heard itself are in [own] already, since it adds them to that history.
 */
internal fun olderPlays(history: List<Pair<String, List<Track>>>, own: List<Heard>, now: Long, zone: (Long) -> Long): List<Heard> {
    val today = localDay(now, zone)
    val mine = own.groupingBy { it.track.videoId to localDay(it.at, zone) }.eachCount().toMutableMap()
    var end = today
    var serial = 0
    var songs = 0
    val read = history.mapNotNull { (title, tracks) -> historyDays(title, today)?.takeIf { tracks.isNotEmpty() }?.let { it to tracks } }
    return read.flatMapIndexed { nth, (named, tracks) ->
        // A month or a week only has the days that the headings above it have left over.
        val whole = minOf(named.first, end)..minOf(named.last, end).coerceAtLeast(minOf(named.first, end))
        // The list just stops somewhere, most often inside its last week or month. What came before isn't known, so that
        // group only reaches back as far as its songs would, going by the days after it.
        val days = if (nth < read.lastIndex || nth == 0) whole else {
            val perDay = (songs / (today - whole.last).coerceAtLeast(1).toDouble()).coerceAtLeast(1.0)
            maxOf(whole.first, whole.last - ceil(tracks.size / perDay).toLong() + 1)..whole.last
        }
        songs += tracks.size
        end = minOf(end, if (named.first == named.last) days.first else days.first - 1)
        val left = tracks.filter { track ->
            // A day to either side as well: YouTube's day may end at another hour than the listener's.
            val heard = (days.first - 1..days.last + 1).firstOrNull { (mine[track.videoId to it] ?: 0) > 0 }
            if (heard != null) mine[track.videoId to heard] = mine.getValue(track.videoId to heard) - 1
            heard == null
        }
        val count = days.last - days.first + 1
        left.mapIndexed { i, track ->
            // Filed evenly over its days, newest first, each at a second of its own around noon.
            val noon = (days.last - i * count / left.size) * 24 * HOUR + 12 * HOUR
            Heard(noon - zone(noon) + serial++ % 1_800 * 1_000L, track, (track.durationSeconds ?: USUAL_SECONDS).coerceIn(1, 3 * 3_600), days)
        }
    }.sortedBy { it.at }
}
