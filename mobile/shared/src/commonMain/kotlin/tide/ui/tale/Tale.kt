package tide.ui.tale

import tide.data.Known
import tide.data.RankedArtist
import tide.data.Recap
import tide.data.Span
import tide.data.YourTide
import tide.data.cleanTitle
import tide.data.key
import tide.data.lead
import tide.data.recapMonths
import tide.model.ArtistRef
import tide.model.Track
import tide.ui.card.Poster
import tide.ui.parts.Cover
import tide.ui.state.*
import tide.ui.theme.stableSeed

// The listening as a story: one thing at a time, over the whole screen. What is uncertain is left out, not hedged.

/** One screen of it. [cover] is the picture whose colour it wears. */
internal sealed interface Scene { val cover: String? }

/** [lines] fill the screen, as in "Your" "2026". */
internal class Opening(val lines: List<String>, val dates: String, val covers: List<String>) : Scene { override val cover get() = covers.firstOrNull() }
/** [before] leads up to a number that counts itself up, and [after] says what it means. */
internal class Amount(val before: String, val number: Int, val unit: String, val after: String, override val cover: String?) : Scene
/** Someone or something worth a drum roll: [before] stands alone for a moment, and then the picture comes in with the [name]. */
internal class Star(val before: String, val name: String, val detail: String, override val cover: String?, val kind: Cover, val plays: List<Track>, val artist: ArtistRef? = null) : Scene
internal class Placed(val place: Int?, val name: String, val detail: String, val url: String?, val kind: Cover)
/** Up to five in their order, the first one last to arrive. */
internal class Five(val title: String, val rows: List<Placed>, val plays: List<Track>) : Scene {
    /** Not the first one's, which filled the screen just before. */
    override val cover get() = rows.getOrElse(1) { rows.first() }.url
}
/** A question before the answer: which of these was it? */
internal class Guess(val question: String, val options: List<Placed>, val answer: Int) : Scene { override val cover get() = null }
/** What kind of listener that makes, said of how many artists share the songs; [covers] circle around it. */
internal class Type(val name: String, val detail: String, val covers: List<String>) : Scene { override val cover get() = null }
/** The longest and the shortest of the songs. */
internal class Extremes(val long: Track, val short: Track) : Scene { override val cover get() = long.artworkUrl }
/** Every cover at once. */
internal class Wall(val title: String, val detail: String, val covers: List<String>) : Scene { override val cover get() = covers.firstOrNull() }
/** The hour with the most listening, in the water of a whole day. */
internal class HighWater(val hours: List<Int>, val peak: Int, val detail: String, override val cover: String?) : Scene
/** All of it in one picture, to share. */
internal class Ending(val title: String, val poster: Poster) : Scene { override val cover get() = poster.first.url }

/** A story that is being told. [offered] are the other times it can be about. */
internal class Tale(val period: Period, val offered: List<Period>, val scenes: List<Scene>, val start: Int = 0, /** What plays along, if the listener wants it to. */ val music: List<Track> = emptyList())

/** Fewer scenes than this are no story; the page says it better. */
private const val LEAST = 4
private const val COVERS = 15
private const val MOST_COVERS = 100

private fun covers(tracks: List<Track>) = tracks.mapNotNull { it.artworkUrl }.distinct().take(COVERS)
/** Four of them in an order that gives nothing away, and the same one every time. Only when the first is clearly first. */
private fun guess(artists: List<RankedArtist>, face: (RankedArtist) -> String?, clear: Boolean): Guess? {
    val four = artists.take(4)
    if (!clear || four.size < 4 || four.any { face(it) == null }) return null
    val mixed = four.sortedBy { stableSeed("guess " + it.artist.name) }
    return Guess("Who did you play the most?", mixed.map { Placed(null, it.artist.name, "", face(it), Cover.Artist) }, mixed.indexOf(four[0]))
}

/** Said only of enough songs to mean something. */
private fun type(songs: List<Track>, artists: Int): Type? {
    if (songs.size < 20) return null
    val spread = artists / songs.size.toFloat()
    val (name, why) = when {
        spread >= .65f -> "Explorer" to "You'd rather find something new than play it safe."
        spread >= .35f -> "Mixer" to "You keep your favourites close and leave room for more."
        else -> "Loyalist" to "When you find someone good, you stay."
    }
    return Type(name, "$artists artists in ${songs.size} songs. $why", covers(songs.distinctBy { it.lead().key }).take(9))
}

/** Not when they are all about as long, or when a length isn't known. */
private fun extremes(songs: List<Track>): Extremes? {
    val timed = songs.filter { (it.durationSeconds ?: 0) > 30 }
    val long = timed.maxByOrNull { it.durationSeconds!! } ?: return null
    val short = timed.minBy { it.durationSeconds!! }
    return if (timed.size < 10 || long.durationSeconds!! < short.durationSeconds!! * 1.5f) null else Extremes(long, short)
}

private fun wall(songs: List<Track>, title: String): Wall? {
    val all = songs.mapNotNull { it.artworkUrl }.distinct()
    val whole = songs.mapNotNull { it.durationSeconds }
    return if (all.size < 24) null else Wall(title, if (whole.size == songs.size) "${heardLength(whole.sum())} of music, back to back" else "Every cover you wore out", all.take(MOST_COVERS))
}

private fun ofDays(span: Span) = when (span) { Span.Week -> "week"; Span.Month -> "month"; Span.Year -> "year" }

/** What Tide's own record has to tell; empty when that is too little. */
internal fun scenes(tide: YourTide, faces: Map<String, String>, today: Long, poster: Poster): List<Scene> {
    if (tide.plays == 0 || tide.artists.isEmpty() || tide.lately.size < 5) return emptyList()
    fun face(artist: RankedArtist) = faces[artist.artist.id] ?: artist.track.artworkUrl
    fun theirs(artist: RankedArtist) = tide.lately.filter { it.lead().key == artist.artist.key }
    val name = ofDays(tide.span)
    val first = tide.artists.first(); val second = tide.artists.getOrNull(1)
    val long = heardLength(tide.seconds)
    return buildList {
        add(Opening(listOf("Your", name), spanDates(tide, today), covers(tide.songs.map { it.track } + tide.lately)))
        // Minutes are only a headline when they were counted; a list of songs is a number of songs.
        val minutes = tide.seconds / 60
        if (!tide.older && minutes >= 2) add(Amount("You listened for", minutes, "minutes", "to ${count(tide.lately.size, "song")} by ${count(tide.artists.size, "artist")}.", tide.lately.first().artworkUrl))
        else add(Amount("You played", tide.lately.size, "songs", "by ${count(tide.artists.size, "artist")}. That's about $long of music.", tide.lately.first().artworkUrl))
        // With two level at the top there is no first one to reveal.
        val ahead = if (tide.counted) second == null || first.seconds > second.seconds else first.songs > 1 && (second == null || first.songs > second.songs)
        guess(tide.artists, ::face, ahead)?.let(::add)
        if (ahead) add(Star(if (tide.counted) "Your top artist was" else "You kept coming back to", first.artist.name, if (tide.counted) "${heardLength(first.seconds)} together" else "${first.songs} different songs in a $name", face(first), Cover.Artist, theirs(first), first.artist))
        val artists = tide.artists.filter { tide.counted || it.songs > 1 }.take(5)
        if (artists.size >= 3) add(Five(if (tide.counted) "Your top artists" else "Who you played most", artists.mapIndexed { i, it -> Placed((i + 1).takeIf { tide.counted }, it.artist.name, if (tide.counted) heardLength(it.seconds) else count(it.songs, "song"), face(it), Cover.Artist) }, emptyList()))
        if (tide.counted) {
            val songs = tide.songs.map { it.track }
            val top = tide.songs.first()
            add(Star("Your top song was", top.track.cleanTitle, "${top.track.artist}, ${top.plays} plays", top.track.artworkUrl, Cover.Song, songs.take(25)))
            if (songs.size >= 3) add(Five("Your top songs", tide.songs.take(5).mapIndexed { i, it -> Placed(i + 1, it.track.cleanTitle, it.track.artist, it.track.artworkUrl, Cover.Song) }, songs.take(25)))
        }
        type(tide.lately, tide.artists.size)?.let(::add)
        tide.albums.firstOrNull()?.let { album -> add(Star("One album held you", album.title, "${album.track.artist}, ${album.songs} songs from it", album.track.artworkUrl, Cover.Album, tide.lately.filter { it.albumId == album.id })) }
        val fresh = tide.fresh.orEmpty()
        if (fresh.size >= 2 && fresh.size < tide.artists.size) add(Amount("You found", fresh.size, "new artists", "Say hello to ${fresh.take(3).map { it.artist.name }.let { it.dropLast(1).joinToString(", ") + " and " + it.last() }}.", face(fresh.first())))
        val best = tide.best
        if (best != null && !tide.older && tide.bars.count { it.seconds > 0 && it.known == Known.Yes } > 2) bestTime(tide)?.let {
            val day = it.substringAfter(" ")
            add(Star(if (tide.span == Span.Year) "Your fullest month was" else "You listened longest on", day.replaceFirstChar(Char::uppercase), heardLength(best.bar.seconds), tide.lately.getOrNull(1)?.artworkUrl, Cover.Song, emptyList()))
        }
        tide.peak?.let { add(HighWater(tide.hours, it, if (tide.older) "is when you listen most, by what Tide heard itself" else "is when you listen most", tide.lately.last().artworkUrl)) }
        extremes(tide.lately)?.let(::add)
        wall(tide.lately, "Your $name, all of it")?.let(::add)
        add(Ending("Your $name in one picture", poster))
    }.takeIf { it.size >= LEAST }.orEmpty()
}

/** The same of a year or a season as YouTube Music counted it: real places, but no plays, minutes or hours. */
internal fun scenes(recap: Recap, faces: Map<String, String>, poster: Poster): List<Scene> {
    val months = recapMonths(recap.title) ?: return emptyList()
    val songs = recap.tracks
    val artists = recap.artists
    if (songs.size < 5) return emptyList()
    val year = months.count() == 12
    val name = if (year) "${months.first / 12}" else seasonName(months, short = true)
    val lead = artists.first()
    fun face(artist: RankedArtist) = faces[artist.artist.id] ?: artist.track.artworkUrl
    return buildList {
        add(Opening(if (year) listOf("Your", name) else listOf("Your", "season"), if (year) "The songs you played most, from YouTube Music" else "$name, from YouTube Music", covers(songs)))
        add(Amount("Your ${songs.size} most played songs came from", artists.size, if (artists.size == 1) "artist" else "artists", "Let's see who came out on top.", songs.getOrNull(2)?.artworkUrl))
        val ahead = lead.songs > (artists.getOrNull(1)?.songs ?: 0) && lead.songs > 1
        guess(artists, ::face, ahead)?.let(::add)
        if (ahead) add(Star("Your top artist was", lead.artist.name, "${lead.songs} of your top ${songs.size} songs", face(lead), Cover.Artist, songs.filter { it.lead().key == lead.artist.key }, lead.artist))
        val several = artists.filter { it.songs > 1 }.take(5)
        if (several.size >= 3) add(Five("Your top artists", several.mapIndexed { i, it -> Placed(i + 1, it.artist.name, count(it.songs, "song"), face(it), Cover.Artist) }, emptyList()))
        type(songs, artists.size)?.let(::add)
        add(Star("And your top song was", songs[0].cleanTitle, songs[0].artist, songs[0].artworkUrl, Cover.Song, songs))
        add(Five("Your top songs", songs.take(5).mapIndexed { i, it -> Placed(i + 1, it.cleanTitle, it.artist, it.artworkUrl, Cover.Song) }, songs))
        extremes(songs)?.let(::add)
        wall(songs, if (year) "Your $name, all ${songs.size} of them" else "Your season, all ${songs.size} of them")?.let(::add)
        add(Ending(if (year) "Your $name in one picture" else "Your season in one picture", poster))
    }
}
