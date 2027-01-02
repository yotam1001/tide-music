package tide.ui.state

import tide.data.Bar
import tide.data.Span
import tide.data.YourTide
import tide.data.dateOf
import tide.data.weekdayOf
import kotlin.math.abs

// How "Your tide" puts numbers and dates into words.

private val MONTHS = listOf("January", "February", "March", "April", "May", "June", "July", "August", "September", "October", "November", "December")
private val DAYS = listOf("Monday", "Tuesday", "Wednesday", "Thursday", "Friday", "Saturday", "Sunday")
private fun monthName(month: Long) = MONTHS[month.mod(12L).toInt()]

/** Under a minute still counts as one, and past a hundred hours the minutes no longer matter. */
fun heardLength(seconds: Int): String = when {
    seconds in 1..59 -> "1 min"
    seconds >= 360_000 -> "${seconds / 3600} hr"
    else -> length(seconds)
}

fun spokenLength(seconds: Int): String = heardLength(seconds).split(" ").chunked(2).joinToString(" ") { (n, unit) -> count(n.toInt(), if (unit == "hr") "hour" else "minute") }

/** 1,727 */
fun grouped(n: Int): String = n.toString().reversed().chunked(3).joinToString(",").reversed()

/** "Thursday 14 January", or "October 2026" for a month of the year. */
fun barName(span: Span, bar: Bar): String =
    if (span == Span.Year) "${monthName(bar.at)} ${bar.at / 12}" else dateOf(bar.at).let { "${DAYS[weekdayOf(bar.at)]} ${it.day} ${MONTHS[it.month - 1]}" }

/** Its length, and whether that is exact. */
fun barLength(bar: Bar, spoken: Boolean = false): String = if (bar.seconds == 0) { if (spoken) "nothing" else "0 min" } else (if (bar.vague) "about " else "") + if (spoken) spokenLength(bar.seconds) else heardLength(bar.seconds)

/** "in the last 7 days", for when no day of them can be named. */
fun spanWords(span: Span) = when (span) { Span.Week -> "in the last 7 days"; Span.Month -> "in the last 30 days"; Span.Year -> "in the last 12 months" }

/** What stands under a bar; null where there is no room. A month is counted back from today in weeks. */
fun barLabel(tide: YourTide, i: Int, narrow: Boolean): String? {
    val at = tide.bars[i].at
    return when (tide.span) {
        Span.Week -> if (i == tide.bars.lastIndex) "Today" else DAYS[weekdayOf(at)].take(3)
        Span.Month -> if ((tide.bars.lastIndex - i) % 7 != 0) null else if (i == tide.bars.lastIndex) "Today" else dateOf(at).let { "${it.day} ${MONTHS[it.month - 1].take(3)}" }
        Span.Year -> monthName(at).take(if (narrow) 1 else 3)
    }
}

/** "9 to 15 January", "17 December to 15 January" or "February 2026 to January 2027". */
fun spanDates(tide: YourTide): String {
    val from = tide.bars.first().at; val to = tide.bars.last().at
    if (tide.span == Span.Year) return "${monthName(from)} ${from / 12} to ${monthName(to)} ${to / 12}"
    val a = dateOf(from); val b = dateOf(to)
    return "${a.day}${if (a.month == b.month) "" else " ${MONTHS[a.month - 1]}"} to ${b.day} ${MONTHS[b.month - 1]}"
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

/** When most of the listening was: "on Monday evening", "on 19 December", "in March". */
fun bestTime(tide: YourTide): String? {
    val best = tide.best ?: return null
    return when (tide.span) {
        Span.Week -> if (best.bar == tide.bars.last() && tide.bars.count { it.seconds > 0 } == 1) "today" else "on ${DAYS[weekdayOf(best.bar.at)]}" + best.part?.let { " ${it.label}" }.orEmpty()
        Span.Month -> dateOf(best.bar.at).let { "on ${it.day} ${MONTHS[it.month - 1]}" }
        Span.Year -> "in ${monthName(best.bar.at)}"
    }
}

/** The picture of the day for someone who can't see it. */
fun spokenDay(tide: YourTide): String {
    val peak = tide.peak ?: return "Nothing heard yet"
    fun part(name: String, hours: IntRange) = "$name ${spokenLength(hours.sumOf { tide.hours[it] })}"
    return "Most listening around ${hourName(peak).lowercase()}. ${part("Night", 0..4)}, ${part("morning", 5..11)}, ${part("afternoon", 12..17)}, ${part("evening", 18..23)}."
}
