package tide.data

import tide.model.ArtistRef
import tide.model.Card
import tide.model.CardKind
import tide.model.Track

/** A playlist YouTube Music made of the songs a listener played most in a year or a season, in that order. */
data class Recap(val id: String, val title: String, val tracks: List<Track>) {
    /** The artists with the most songs in it, each with one of their songs, and not the first song's cover again. */
    val artists: List<RankedArtist> get() = tracks.groupBy { it.lead().key }.values
        .map { songs -> RankedArtist(songs.first().lead(), songs.firstOrNull { it.videoId != tracks.first().videoId } ?: songs.first(), songs.size, 0) }
        .sortedByDescending { it.songs }
}

private val MONTH_WORDS = listOf("january", "february", "march", "april", "may", "june", "july", "august", "september", "october", "november", "december")
/** Winter isn't here: "Winter Recap '26" may be the one that began or the one that ended in 2026. */
private val SEASONS = mapOf("spring" to (2..4), "summer" to (5..7), "autumn" to (8..10), "fall" to (8..10))
private val PLAIN = setOf("recap", "your", "my", "music", "youtube", "in", "of", "the", "to", "season", "songs", "top", "listening")

/**
 * The months, counted as [monthOf] does, that a title such as "2026 Recap" or "September-November Recap '26" stands for.
 * Null for any title with something in it that Tide doesn't understand: a wrong season is worse than none.
 */
internal fun recapMonths(title: String): LongRange? {
    val words = title.lowercase().replace(Regex("[‘’ʼ`]"), "'").replace(Regex("[-‐‑–—&+/,:()|·]"), " ").trim().split(Regex("\\s+"))
    if ("recap" !in words) return null
    val years = words.mapNotNull { Regex("(?:20|')(\\d\\d)").matchEntire(it)?.groupValues?.get(1)?.toLong()?.plus(2000) }
    val months = words.mapNotNull { word -> MONTH_WORDS.indexOfFirst { it == word || word.length >= 3 && it.take(word.length) == word }.takeIf { it >= 0 } }
    val seasons = words.mapNotNull(SEASONS::get)
    val year = years.singleOrNull() ?: return null
    val plain = words.count { it in PLAIN }
    if (plain + years.size + months.size + seasons.size != words.size || seasons.size > 1 || months.size > 2 || seasons.isNotEmpty() && months.isNotEmpty()) return null
    val january = year * 12
    return when {
        seasons.size == 1 -> january + seasons[0].first..january + seasons[0].last
        months.size == 1 -> january + months[0]..january + months[0]
        // A season over New Year is named after the year it ends in.
        months.size == 2 -> (if (months[0] > months[1]) january - 12 + months[0] else january + months[0])..january + months[1]
        else -> january..january + 11
    }
}

/**
 * The one recap worth opening for a [span]: for a year the newest whole year, and for a month the last season. None
 * for a week, which no recap is about, and none that is long past.
 */
internal fun <T> recapFor(span: Span, all: List<T>, today: Long, title: (T) -> String): T? {
    val now = monthOf(today)
    val fit = all.mapNotNull { one -> recapMonths(title(one))?.takeIf { it.first <= now }?.let { one to it } }
    return when (span) {
        Span.Week -> null
        Span.Month -> fit.filter { (_, months) -> months.count() in 1..4 && months.last >= now - 4 }.maxByOrNull { it.second.last }?.first
        Span.Year -> fit.filter { (_, months) -> months.count() == 12 && months.last >= now - 12 }.maxByOrNull { it.second.last }?.first
    }
}

/** YouTube's recaps among cards that are there already. Anyone can call a playlist "2026 Recap"; only YouTube's own say who they were made by or for. */
internal fun recapCards(cards: List<Card>) = cards.filter { card -> card.kind == CardKind.Playlist && recapMonths(card.title) != null && card.subtitle.split(" • ").any { it == "YouTube Music" || it.startsWith("Made for ") } }.distinctBy { it.id }
