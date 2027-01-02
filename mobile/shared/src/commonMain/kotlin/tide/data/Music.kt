package tide.data

import kotlinx.coroutines.flow.StateFlow
import tide.model.*

/** Failures the interface can explain. Messages never contain URLs, cookies or response bodies. */
sealed class MusicError(message: String) : Exception(message) {
    class Offline : MusicError("No connection")
    /** The account rejected the session; only this asks the listener to sign in again. */
    class SignedOut : MusicError("Sign in again")
    class NeedsSignIn : MusicError("Sign in to play this")
    class Unavailable(reason: String) : MusicError(reason)
    class RateLimited(val retryAfterSeconds: Int?) : MusicError("YouTube Music is busy. Try again in a few minutes")
    open class Unexpected(what: String) : MusicError(what)
    /** A failure on YouTube's side (5xx). Says nothing about the song, so asking again later may work. */
    class ServerTrouble : Unexpected("YouTube is having trouble. Try again in a few minutes")
}

/** Whose recording it is: the artist's own song, the artist's clip of it, or something someone else put up. */
enum class Recording { Song, Clip, Upload }

/** A song that belongs near another, and what kind of [recording] it is. */
data class Nearby(val track: Track, val recording: Recording = Recording.Song)

/** YouTube Music, read and written as the signed-in listener (or signed out where possible). */
interface MusicService {
    suspend fun home(continuation: String? = null): Page<Shelf>
    suspend fun explore(): ExplorePage
    suspend fun mood(params: String): List<Shelf>

    suspend fun suggestions(query: String): Suggestions
    suspend fun search(query: String, filter: SearchFilter): Page<Shelf>
    suspend fun searchMore(continuation: String): Page<Shelf>

    suspend fun album(id: String): AlbumPage
    suspend fun playlist(id: String): PlaylistPage
    suspend fun playlistMore(continuation: String): Page<Track>
    suspend fun artist(id: String): ArtistPage

    suspend fun libraryPlaylists(continuation: String? = null): Page<Card>
    suspend fun libraryAlbums(continuation: String? = null): Page<Card>
    suspend fun libraryArtists(continuation: String? = null): Page<Card>
    suspend fun librarySongs(continuation: String? = null): Page<Track>
    suspend fun history(): List<Pair<String, List<Track>>>

    /** One song by its id, for a link; null when it isn't there. */
    suspend fun trackOf(videoId: String): Track? = null
    /** Song radio. */
    suspend fun radio(videoId: String): List<Track>
    /** The same radio as far as one answer goes, which is further than a queue needs, and with what each song is. */
    suspend fun nearby(videoId: String): List<Nearby> = radio(videoId).map { Nearby(it) }
    /** What plays after the queue ends, skipping [exclude]. */
    suspend fun autoplay(videoId: String, playlistId: String?, exclude: Set<String>): List<Track>
    suspend fun lyrics(track: Track): Lyrics?

    /** Adds a song to the account's listening history. */
    suspend fun markHeard(videoId: String) {}
    suspend fun rating(videoId: String): Rating
    suspend fun rate(videoId: String, rating: Rating)
    suspend fun setAlbumSaved(audioPlaylistId: String, saved: Boolean)
    suspend fun setPlaylistSaved(id: String, saved: Boolean)
    suspend fun setSubscribed(artistId: String, subscribed: Boolean)
    suspend fun createPlaylist(title: String, videoIds: List<String> = emptyList()): String
    suspend fun renamePlaylist(id: String, title: String)
    suspend fun deletePlaylist(id: String)
    suspend fun addToPlaylist(id: String, videoIds: List<String>)
    suspend fun removeFromPlaylist(id: String, tracks: List<Track>)
    suspend fun moveInPlaylist(id: String, setVideoId: String, beforeSetVideoId: String?)
}

/** Who is signed in. Cookies stay behind this interface and in the platform's protected storage. */
interface SessionStore {
    val account: StateFlow<Account?>
    /** True only after the service itself rejected the saved session. */
    val rejected: StateFlow<Boolean>
    suspend fun adopt(cookieHeader: String, userAgent: String): Account
    suspend fun accounts(): List<Account>
    suspend fun switchTo(account: Account)
    suspend fun signOut()
}

/** Request headers for the current session. Internal to networking and stream resolving. */
interface SessionHeaders {
    /** Null when signed out. Includes Cookie, Authorization (SAPISIDHASH), X-Goog-AuthUser and the page id. */
    suspend fun authenticated(origin: String): Map<String, String>?
    suspend fun visitorData(): String?
    /**
     * Merge renewed cookies from a youtube.com response. [sentWith] is what [authenticated] gave for the
     * request; a late reply to a session that has since been replaced is ignored.
     */
    suspend fun renewed(setCookieHeaders: List<String>, sentWith: Map<String, String>)
    /** The service refused the session that [sentWith] came from. Ignored when another one replaced it. */
    suspend fun reportRejected(sentWith: Map<String, String>)
}

/** Platform-protected storage: Android Keystore, iOS Keychain. */
interface SecretStore {
    suspend fun read(key: String): ByteArray?
    suspend fun write(key: String, value: ByteArray?)
}
