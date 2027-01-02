package tide.model

import kotlinx.serialization.Serializable

@Serializable
data class ArtistRef(val id: String, val name: String)

@Serializable
data class Track(
    val videoId: String,
    val title: String,
    /** Display text, for example "Daft Punk, Pharrell Williams". */
    val artist: String,
    val artists: List<ArtistRef> = emptyList(),
    val album: String = "",
    val albumId: String? = null,
    val durationSeconds: Int? = null,
    val artworkUrl: String? = null,
    val explicit: Boolean = false,
    /** The row's id inside a playlist the account can edit. */
    val setVideoId: String? = null,
    /** Added by Autoplay rather than by the listener. */
    val recommended: Boolean = false,
    /** Mixed in by Smart shuffle. Not one of the listener's songs until they keep it. */
    val suggested: Boolean = false,
)

enum class CardKind { Song, Album, Playlist, Artist }

/** One tile or row on Home, Search, Explore or Library. */
@Serializable
data class Card(
    val kind: CardKind,
    /** Video id, album browse id (MPRE…), playlist id without "VL", or channel id (UC…). */
    val id: String,
    val title: String,
    val subtitle: String = "",
    val artworkUrl: String? = null,
    val artists: List<ArtistRef> = emptyList(),
    val durationSeconds: Int? = null,
    val explicit: Boolean = false,
)

@Serializable
data class Shelf(val title: String, val cards: List<Card>)

data class Page<T>(val items: List<T>, val continuation: String? = null)

data class AlbumPage(val card: Card, val year: String, val tracks: List<Track>, val saved: Boolean?, val audioPlaylistId: String?)

data class PlaylistPage(
    val card: Card,
    val description: String,
    val owned: Boolean,
    val saved: Boolean?,
    val tracks: Page<Track>,
)

data class ArtistPage(
    val card: Card,
    val description: String,
    val subscribed: Boolean?,
    val topSongs: List<Track>,
    val songsPlaylistId: String?,
    /** Albums, singles, related artists and so on, in YouTube Music's order. */
    val shelves: List<Shelf>,
)

@Serializable
data class MoodCategory(val title: String, val group: String, val params: String)
@Serializable
data class ExplorePage(val shelves: List<Shelf>, val categories: List<MoodCategory>)

/** What may be meant by the letters typed so far: words to search for, and songs, artists and albums to open at once. */
data class Suggestions(val words: List<String> = emptyList(), val found: List<Card> = emptyList())

enum class SearchFilter { All, Songs, Videos, Albums, Artists, Playlists }
enum class Rating { None, Liked, Disliked }

@Serializable
data class LyricWord(val text: String, val startMs: Long, val endMs: Long)

@Serializable
data class LyricLine(val text: String, val startMs: Long? = null, val endMs: Long? = null, val words: List<LyricWord> = emptyList())

@Serializable
data class Lyrics(val lines: List<LyricLine>, val synced: Boolean, val source: String)

/** Account details safe to show. Never holds cookies. */
@Serializable
data class Account(val name: String, val handle: String = "", val avatarUrl: String? = null, val index: Int = 0, val pageId: String? = null)
