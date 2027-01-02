package tide.ui.state

import kotlinx.serialization.Serializable
import tide.model.Card
import tide.model.Track

enum class Tab(val label: String) {
    Home("Home"), Search("Search"), Library("Library"), Jams("Jams"),
}

@Serializable
sealed interface Route {
    @Serializable data object HomeRoot : Route
    @Serializable data object SearchRoot : Route
    @Serializable data object LibraryRoot : Route
    @Serializable data object JamsRoot : Route
    @Serializable data class Album(val card: Card) : Route
    @Serializable data class Playlist(val card: Card) : Route
    @Serializable data class Artist(val card: Card) : Route
    @Serializable data class Mood(val title: String, val params: String) : Route
    @Serializable data object YourTide : Route
    @Serializable data object Rediscover : Route
    @Serializable data object Settings : Route
    @Serializable data object LookSettings : Route
    @Serializable data object SoundSettings : Route
    @Serializable data object StorageSettings : Route
    @Serializable data object About : Route
    @Serializable data object Equalizer : Route
    @Serializable data object Licences : Route
    @Serializable data object Privacy : Route

    val key: String get() = when (this) {
        is Album -> "album ${card.id}"
        is Playlist -> "playlist ${card.id}"
        is Artist -> "artist ${card.id}"
        is Mood -> "mood $params"
        else -> toString()
    }
}

/** What covers the screen from the bottom, one at a time. */
sealed interface Sheet {
    data class Song(val track: Track, val from: SongOrigin = SongOrigin.Elsewhere) : Sheet
    /** [instead] is where a song was just kept, which another place then replaces. */
    data class AddToPlaylist(val tracks: List<Track>, val instead: Card? = null) : Sheet
    /** [start] begins the music, after the kind of shuffle has been chosen. */
    data class HowToShuffle(val start: () -> Unit) : Sheet
    data class NewPlaylist(val tracks: List<Track> = emptyList()) : Sheet
    data class PlaylistMenu(val card: Card) : Sheet
    data class Rename(val card: Card) : Sheet
    data class Delete(val card: Card) : Sheet
    data class Artists(val track: Track) : Sheet
    data class OfPath(val from: Track, val to: Track) : Sheet
    data object Sleep : Sheet
    data object Speed : Sheet
    data object Accounts : Sheet
    data object SignOut : Sheet
    data object ForgetListening : Sheet
}

/** Where a song menu was opened, when that place offers more than the usual actions. */
sealed interface SongOrigin {
    data object Elsewhere : SongOrigin
    data class Queue(val index: Int) : SongOrigin
    data class Playlist(val id: String) : SongOrigin
    data object Downloads : SongOrigin
    data object Player : SongOrigin
}

enum class PlayerPanel { Art, Lyrics, Queue }
enum class LibrarySection(val label: String) { Playlists("Playlists"), Songs("Songs"), Albums("Albums"), Artists("Artists"), History("History"), Downloads("Downloads") }
