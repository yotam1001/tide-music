package tide.ui.state

import tide.data.Again
import tide.data.Bar
import tide.data.Known
import tide.data.Span
import tide.data.YourTide
import tide.data.dateOf
import tide.data.monthOf
import tide.data.weekdayOf
import kotlin.math.abs

// How "Your tide" puts numbers and dates into words.

/** Two days are a line, and not a shape. */
internal const val DAYS_FOR_A_CHART = 3

/** What the page can be about. A season is YouTube's own recap of one. */
enum class Period(val label: String, val span: Span) { Week("Week", Span.Week), Month("Month", Span.Month), Season("Season", Span.Month), Year("Year", Span.Year) }

/**
 * The periods worth offering, when Tide has known the listening for [days]: a month only once it says more than the
 * week does, and until then the last season or the year if YouTube has made a recap of it.
 */
internal fun periods(days: Int, season: Boolean, year: Boolean): List<Period> = listOfNotNull(
    Period.Week, if (days > 14) Period.Month else if (season) Period.Season else null, Period.Year.takeIf { year || days > 31 },
)

/** "Sep–Nov 2026", or "Jun 2026" for one month. */
internal fun seasonName(months: LongRange, short: Boolean): String {
    fun name(month: Long) = monthName(month).let { if (short) it.take(3) else it }
    val year = months.last / 12
    return if (months.first == months.last) "${name(months.first)} $year" else "${name(months.first)}${if (short) "–" else " to "}${name(months.last)} $year"
}

private val MONTHS = listOf("January", "February", "March", "April", "May", "June", "July", "August", "September", "October", "November", "December")
private val DAYS = listOf("Monday", "Tuesday", "Wednesday", "Thursday", "Friday", "Saturday", "Sunday")
private fun monthName(month: Long) = MONTHS[month.mod(12L).toInt()]

/** Under a minute still counts as one, and past a hundred hours the minutes no longer matter. */
fun heardLength(seconds: Int): String = when {
    seconds in 1..59 -> "1 min"
    seconds >= 360_000 -> "${seconds / 3600} hr"
    else -> length(seconds)
}

/** A length of [tide], with "about" before it when some of it is only worked out from YouTube's history. */
fun roughLength(tide: YourTide, seconds: Int): String = (if (tide.older) "about " else "") + heardLength(seconds)

fun spokenLength(seconds: Int): String = heardLength(seconds).split(" ").chunked(2).joinToString(" ") { (n, unit) -> count(n.toInt(), if (unit == "hr") "hour" else "minute") }

/** 1,727 */
fun grouped(n: Int): String = n.toString().reversed().chunked(3).joinToString(",").reversed()

/** "Thursday 14 January", or "October 2026" for a month of the year. */
fun barName(span: Span, bar: Bar): String =
    if (span == Span.Year) "${monthName(bar.at)} ${bar.at / 12}" else dateOf(bar.at).let { "${DAYS[weekdayOf(bar.at)]} ${it.day} ${MONTHS[it.month - 1]}" }

/** Its length, and whether that is exact. */
fun barLength(bar: Bar, spoken: Boolean = false): String {
    val long = if (spoken) spokenLength(bar.seconds) else heardLength(bar.seconds)
    return when {
        bar.known == Known.No -> "not known"
        bar.known == Known.Partly -> "$long that Tide knows of"
        bar.seconds == 0 -> if (spoken) "nothing" else "0 min"
        else -> if (bar.known == Known.About) "about $long" else long
    }
}

private fun dayMonth(day: Long) = dateOf(day).let { "${it.day} ${MONTHS[it.month - 1]}" }
private fun dates(from: Long, to: Long): String {
    val a = dateOf(from); val b = dateOf(to)
    return if (from == to) dayMonth(to) else if (a.month == b.month) "${a.day} to ${dayMonth(to)}" else "${dayMonth(from)} to ${dayMonth(to)}"
}

/** Days that are only known together, as one thing. */
fun stretchName(days: LongRange, today: Long): String = when {
    days.last >= today - 6 -> "Earlier this week"
    days.last >= today - 13 -> "The week before"
    else -> dates(days.first, days.last)
}

/** Why the page doesn't reach back as far as its name says. Null when it does. */
fun knownSince(tide: YourTide, today: Long): String? {
    if (!tide.partial || !tide.any) return null
    val about = tide.bars.any { it.group?.first == tide.from }
    return "Tide knows your listening since ${if (tide.from == today) "today" else if (tide.from == today - 1) "yesterday" else (if (about) "about " else "") + dayMonth(tide.from)}."
}

/** When the days begin to be drawn, while too few of them are known. Null once they are, and for a year, which that says nothing about. */
fun chartBegins(tide: YourTide, today: Long): String? {
    val missing = DAYS_FOR_A_CHART - tide.sure
    if (missing <= 0 || tide.span == Span.Year || tide.plays == 0) return null
    val day = today + missing
    return "Your days begin here ${if (missing == 1) "tomorrow" else "on ${DAYS[weekdayOf(day)]}"}, drawn as water."
}

/** What stands under a bar; null where there is no room. Few days go by their names, and many are counted back from today in weeks. */
fun barLabel(span: Span, bars: List<Bar>, i: Int, narrow: Boolean): String? {
    val at = bars[i].at
    return when {
        span == Span.Year -> monthName(at).take(if (narrow) 1 else 3)
        i == bars.lastIndex -> "Today"
        bars.size <= 9 -> DAYS[weekdayOf(at)].take(3)
        else -> if ((bars.lastIndex - i) % 7 != 0) null else dateOf(at).let { "${it.day} ${MONTHS[it.month - 1].take(3)}" }
    }
}

/** "9 to 15 January", or the whole months "February 2026 to January 2027". Only of what is known. */
fun spanDates(tide: YourTide, today: Long): String {
    if (tide.span != Span.Year || tide.partial) return dates(tide.from, today)
    val from = tide.bars.first().at; val to = tide.bars.last().at
    return "${monthName(from)} ${from / 12} to ${monthName(to)} ${to / 12}"
}

/** This span beside the one before it. Only says which is more: neither is better. */
fun comparison(tide: YourTide): String? {
    val before = tide.before ?: return null
    val than = if (tide.span == Span.Week) "the week before" else "the month before"
    val more = tide.seconds - before
    return if (abs(more) < maxOf(300, before / 20)) "About as much as $than" else "${heardLength(abs(more))} ${if (more > 0) "more" else "less"} than $than"
}

/** An hour as people say it, which needs no choice between 12 and 24. */
fun hourName(hour: Int): String = when (hour) {
    0 -> "Midnight"; 12 -> "Noon"
    in 1..4 -> "$hour at night"; in 5..11 -> "$hour in the morning"; in 13..17 -> "${hour - 12} in the afternoon"; else -> "${hour - 12} in the evening"
}

/** When most of the listening was: "on Monday evening", "on 19 December", "in March". Null when nobody can know. */
fun bestTime(tide: YourTide): String? {
    val best = tide.best ?: return null
    return when (tide.span) {
        Span.Week -> if (best.bar == tide.bars.last() && tide.bars.count { it.seconds > 0 } == 1) "today" else "on ${DAYS[weekdayOf(best.bar.at)]}" + best.part?.let { " ${it.label}" }.orEmpty()
        Span.Month -> "on ${dayMonth(best.bar.at)}"
        Span.Year -> "in ${monthName(best.bar.at)}"
    }
}

/** The picture of the day for someone who can't see it. */
fun spokenDay(tide: YourTide): String {
    val peak = tide.peak ?: return "Nothing heard yet"
    fun part(name: String, hours: IntRange) = "$name ${spokenLength(hours.sumOf { tide.hours[it] })}"
    return "Most listening around ${hourName(peak).lowercase()}. ${part("Night", 0..4)}, ${part("morning", 5..11)}, ${part("afternoon", 12..17)}, ${part("evening", 18..23)}."
}

/** Why a song is worth hearing again, as something small and something large: "Not played here since" and "October". */
internal fun againWords(song: Again, today: Long): Pair<String, String> {
    val since = song.since; val recap = song.recap
    return when {
        song.back -> "Played again" to "Today"
        // Within the last year a month needs no year to its name.
        since != null -> "Not played here since" to monthName(since) + if (monthOf(today) - since > 10) " ${since / 12}" else ""
        recap != null -> if (recap.count() == 12) "From your" to "${recap.first / 12}" else "From your recap of" to seasonName(recap, short = true)
        else -> "You played it here" to count(song.plays, "time")
    }
}

/** The same as one heading over several songs. Playing one of them today doesn't move it to another. */
internal fun againHeading(song: Again, today: Long): String {
    val recap = song.recap
    return when {
        recap != null && recap.count() < 12 -> "From your recap of ${seasonName(recap, short = false)}"
        song.since == null && recap == null -> "Played here a lot before"
        else -> againWords(song.copy(back = false), today).let { (small, large) -> "$small $large" }
    }
}
