package tide

import androidx.compose.ui.graphics.ImageBitmap
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.Serializable
import tide.data.MusicService
import tide.data.ListeningStore
import tide.data.PageStore
import tide.data.Ratings
import tide.data.SessionStore
import tide.data.Updates
import tide.jam.JamController
import tide.model.ArtistRef
import tide.model.Card
import tide.player.AudioSettings
import tide.player.Downloads
import tide.player.PlayerController

enum class ThemeMode { System, Dark, Light }

@Serializable
data class Settings(
    val theme: ThemeMode = ThemeMode.Dark,
    /** Wash the interface with the playing song's colour, as on desktop. */
    val tintFromArtwork: Boolean = false,
    /** The player's cover from edge to edge, or the whole of it as a card. */
    val fullScreenCover: Boolean = true,
    /** That cover as a record, which turns and can be turned. */
    val record: Boolean = false,
    /** The tabs as a card that hovers over the page, or a bar along the bottom. */
    val floatingTabs: Boolean = true,
    /** Playlists and artists in the library as covers rather than rows. */
    val libraryCovers: Boolean = true,
    val audio: AudioSettings = AudioSettings(),
    val autoplay: Boolean = true,
    /** LRCLIB gets the song's title, artist and length, never account data. */
    val externalLyrics: Boolean = true,
    /** Lyrics this much ahead of the music, or behind it when negative: wireless headphones are heard late. */
    val lyricsShiftMs: Int = 0,
    /** Adds what is played to the account's YouTube Music history, as YouTube's own apps do. On by the owner's choice; desktop asks first. */
    val reportHistory: Boolean = true,
    /** Counts what is played for the page "Your tide". It never leaves the phone. */
    val keepListening: Boolean = true,
    val animations: Boolean = true,
    val cacheLimitMb: Int = 512,
    val downloadOnWifiOnly: Boolean = true,
    val searchHistory: List<String> = emptyList(),
    /** What the listener pinned to Home, by account: another account can't open this one's playlists. */
    val pins: Map<String, List<Card>> = emptyMap(),
    /** What Shuffle was the last time: with new songs or without. The next one starts the same way. */
    val smartShuffle: Boolean = false,
    /** Songs that Smart shuffle has offered, newest last. None of them is offered again while it stands here. */
    val suggestedSongs: List<String> = emptyList(),
    /** Artists that radio and Autoplay leave out. What the listener chooses still plays. */
    val blockedArtists: List<ArtistRef> = emptyList(),
    /** Asks GitHub once a day whether there is a newer Tide. */
    val checkForUpdates: Boolean = true,
    val updateCheckedMs: Long = 0,
    /** The newer version found last. */
    val updateFound: String = "",
    /** How often Tide has been started, counted until it has asked for a star. */
    val launches: Int = 0,
    /** When Tide was first opened, for the same question. */
    val firstOpenedMs: Long = 0,
    /** Tide asks for a star on GitHub once. Any answer, closing it too, is the last. */
    val starAnswered: Boolean = false,
    /** The songs of the path that was played last, so that the player still knows it after a restart. */
    val path: List<String> = emptyList(),
)

interface SettingsStore {
    val settings: StateFlow<Settings>
    fun update(change: (Settings) -> Settings)
}

/** What each platform opens outside the shared screens. */
interface PlatformActions {
    /** The system and its version, for a problem report. */
    val system: String get() = ""
    /** Opens Google's own sign-in page; returns true once the session was adopted. */
    suspend fun signIn(): Boolean
    fun share(text: String)
    /** Offers a picture to other apps. It waits in a folder of its own, see [CardShelf], and is sent nowhere by Tide. */
    suspend fun sharePicture(picture: ImageBitmap)
    fun openUrl(url: String)
    val versionName: String
    /** False hides a control this phone cannot honour. */
    val supportsEqualizer: Boolean
    val supportsSkipSilence: Boolean
    /** Streamed songs are kept for the next time, within a limit the listener sets. */
    val supportsSongCache: Boolean get() = true
}

/** Everything the interface needs. Each platform builds one; previews and tests use fakes. */
class AppGraph(
    val music: MusicService,
    val session: SessionStore,
    val player: PlayerController,
    val downloads: Downloads,
    val settings: SettingsStore,
    val platform: PlatformActions,
    /** Null hides Jams, for previews. Otherwise [player] must be [JamController.player]. */
    val jams: JamController? = null,
    /** What the account thinks of the songs seen so far, shared with the notification and the car. */
    val ratings: Ratings = Ratings(),
    /** Null where the app is kept up to date some other way. */
    val updates: Updates? = null,
    /** Null forgets every page when the app closes. */
    val pages: PageStore? = null,
    /** What was listened to, kept on this phone. Null hides "Your tide". */
    val listening: ListeningStore? = null,
)
