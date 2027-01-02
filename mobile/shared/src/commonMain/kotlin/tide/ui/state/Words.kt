package tide.ui.state

import tide.data.MusicError
import tide.model.Card
import tide.model.CardKind
import tide.model.Track

const val LIKED_ID = "LM"
val LikedSongs = Card(CardKind.Playlist, LIKED_ID, "Liked Songs", "Every song you liked")

enum class Fix { Retry, SignIn, Downloads }
class Problem(val title: String, val body: String, val fix: Fix)

/** A failure in words a listener can act on. Never shows raw error text. */
fun problem(error: Throwable?): Problem = when (error) {
    is MusicError.Offline -> Problem("You're offline", "Check your connection and try again. Your downloads still play.", Fix.Downloads)
    is MusicError.SignedOut -> Problem("Sign in again", "YouTube Music ended your session. Sign in to get your music back.", Fix.SignIn)
    is MusicError.NeedsSignIn -> Problem("Sign in to see this", "This page belongs to your YouTube Music account.", Fix.SignIn)
    is MusicError.RateLimited -> Problem("YouTube Music is busy", error.retryAfterSeconds?.let { "Try again in ${waitText(it)}." } ?: "Wait a moment, then try again.", Fix.Retry)
    is MusicError.Unavailable -> Problem("This isn't available", "It may have been removed, or it isn't offered in your country.", Fix.Retry)
    else -> Problem("This didn't load", "Something went wrong between Tide and YouTube Music. Try again.", Fix.Retry)
}

private fun waitText(seconds: Int) = if (seconds < 90) "$seconds seconds" else "${(seconds + 59) / 60} minutes"

/** The same failure as one short line, after [what] was attempted: "Couldn't rename the playlist". */
fun shortProblem(what: String, error: Throwable): String = when (error) {
    is MusicError.Offline -> "$what. You're offline."
    is MusicError.SignedOut, is MusicError.NeedsSignIn -> "$what. Sign in first."
    is MusicError.RateLimited -> "$what. YouTube Music is busy, try again soon."
    else -> "$what. Try again."
}

fun time(ms: Long): String {
    val s = (ms / 1000).coerceAtLeast(0)
    val rest = (s % 60).toString().padStart(2, '0')
    return if (s >= 3600) "${s / 3600}:${(s / 60 % 60).toString().padStart(2, '0')}:$rest" else "${s / 60}:$rest"
}

fun spokenTime(ms: Long): String {
    val s = (ms / 1000).coerceAtLeast(0)
    return listOfNotNull((s / 60).takeIf { it > 0 }?.let { count(it.toInt(), "minute") }, count((s % 60).toInt(), "second")).joinToString(" ")
}

fun count(n: Int, thing: String) = if (n == 1) "1 $thing" else "$n ${thing}s"

fun length(seconds: Int): String {
    val minutes = (seconds + 30) / 60
    return if (minutes < 60) "$minutes min" else "${minutes / 60} hr" + (minutes % 60).let { if (it == 0) "" else " $it min" }
}

fun bytes(n: Long): String = when {
    n >= 1_000_000_000 -> "${n / 1_000_000_000}.${n / 100_000_000 % 10} GB"
    n >= 1_000_000 -> "${n / 1_000_000} MB"
    n > 0 -> "${maxOf(1, n / 1000)} KB"
    else -> "0 MB"
}

fun greeting(hour: Int) = when (hour) { in 5..11 -> "Good morning"; in 12..17 -> "Good afternoon"; else -> "Good evening" }

fun Card.toTrack() = Track(
    videoId = id, title = title,
    artist = artists.joinToString(", ") { it.name }.ifEmpty { subtitle },
    artists = artists, durationSeconds = durationSeconds, artworkUrl = artworkUrl, explicit = explicit,
)

fun Track.songUrl() = "https://music.youtube.com/watch?v=$videoId"
fun Card.url() = "https://music.youtube.com/" + when (kind) {
    CardKind.Song -> "watch?v=$id"
    CardKind.Album -> "browse/$id"
    CardKind.Playlist -> "playlist?list=$id"
    CardKind.Artist -> "channel/$id"
}

/** Stable list keys even when a song appears twice. */
fun <T> uniqueKeys(items: List<T>, id: (T) -> String): List<String> {
    val seen = HashMap<String, Int>()
    return items.map { val base = id(it); val n = seen[base] ?: 0; seen[base] = n + 1; if (n == 0) base else "$base#$n" }
}

/** What a song that Smart shuffle mixed in is called wherever it is shown. */
internal val tide.model.Track.newWords: String? get() = if (suggested) "New for you" else null
/** The artist, with a word before it for a song that is not the listener's own. */
internal val tide.model.Track.byline: String get() = newWords?.let { "$it  ·  $artist" } ?: artist
