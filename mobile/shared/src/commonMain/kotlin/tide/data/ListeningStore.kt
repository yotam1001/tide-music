package tide.data

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import okio.FileSystem
import okio.Path
import tide.model.Account
import tide.model.ArtistRef
import tide.model.Track
import tide.player.JsonFile
import tide.ui.theme.stableSeed

/** One song that was really listened to: when it began, and for how many [seconds] it was heard. */
data class Heard(val at: Long, val track: Track, val seconds: Int)

/** A number made from the account, never its name. Someone without an account has a record too. */
internal fun listenerKey(account: Account?): String = account?.let(::accountNumber) ?: "guest"
internal fun accountNumber(account: Account) = stableSeed("${account.index} ${account.pageId ?: account.handle.ifEmpty { account.name }}").toString()

/**
 * What was listened to, for the page "Your tide". It stays in [directory] on this phone and is never sent anywhere.
 * One small file for each listener and month: only the newest is written again, and a whole month goes when it is old.
 */
class ListeningStore(
    private val files: FileSystem,
    private val directory: Path,
    private val disk: CoroutineDispatcher = Dispatchers.Default.limitedParallelism(1),
) {
    /** A song played forty times is written down once; its plays point at it. */
    @Serializable
    private data class Month(val songs: List<Song> = emptyList(), val plays: List<Play> = emptyList())
    @Serializable
    private data class Song(val id: String, val title: String, val artist: String, val artists: List<ArtistRef> = emptyList(), val cover: String? = null)
    @Serializable
    private data class Play(val at: Long, val song: Int, val seconds: Int)

    private val changed = MutableStateFlow(0)
    /** Goes up whenever something was added or removed. */
    val changes: StateFlow<Int> = changed.asStateFlow()

    /** Adds a play, or brings up to date the one that began at the same moment. */
    suspend fun keep(who: String, play: Heard) = withContext(disk) {
        val path = path(who, play.at)
        val fresh = !files.exists(path)
        val before = read(path).filter { it.at != play.at || it.track.videoId != play.track.videoId }
        file(path).write(packed((before + play).takeLast(MONTH_LIMIT)))
        if (fresh) paths(who).dropLast(MONTHS).forEach(::delete)
        changed.update { it + 1 }
    }

    /** Oldest first. A damaged month is left out. */
    suspend fun plays(who: String): List<Heard> = withContext(disk) { paths(who).flatMap(::read).sortedBy { it.at } }

    /** What the page says about [span], worked out away from the screen: a year can be thousands of plays. */
    suspend fun tide(who: String, span: Span, now: Long, zone: (Long) -> Long): YourTide = plays(who).let { withContext(disk) { yourTide(it, span, now, zone) } }

    /** Where the photos of the listener's top artists are, by artist, so that each is asked for once. */
    suspend fun faces(who: String): Map<String, String> = withContext(disk) { faceFile(who).read().orEmpty() }
    suspend fun keepFace(who: String, artist: String, url: String) = withContext(disk) {
        faceFile(who).write((faceFile(who).read().orEmpty() - artist + (artist to url)).entries.toList().takeLast(FACES).associate { it.toPair() })
    }

    /** Forgets one listener, or everyone. */
    suspend fun clear(who: String? = null) = withContext(disk) {
        if (who != null) { paths(who).forEach(::delete); delete(directory / "$who$FACE_FILE") }
        else try { files.deleteRecursively(directory, mustExist = false) } catch (_: okio.IOException) { }
        changed.update { it + 1 }
    }

    // Months of UTC, so that a file keeps its name wherever the phone travels.
    private fun path(who: String, at: Long): Path {
        val month = monthOf(localDay(at) { 0 })
        return directory / "$who-${month.floorDiv(12L).toString().padStart(4, '0')}-${(month.mod(12L) + 1).toString().padStart(2, '0')}.json"
    }
    private fun paths(who: String) = files.listOrNull(directory).orEmpty().filter { it.name.startsWith("$who-") && it.name.endsWith(".json") && !it.name.endsWith(FACE_FILE) }.sortedBy { it.name }
    private fun delete(path: Path) { try { files.delete(path, mustExist = false) } catch (_: okio.IOException) { } }
    private fun faceFile(who: String) = JsonFile(files, directory / "$who$FACE_FILE", MapSerializer(String.serializer(), String.serializer()))
    private fun file(path: Path) = JsonFile(files, path, Month.serializer())

    private fun read(path: Path): List<Heard> {
        val month = file(path).read() ?: return emptyList()
        val tracks = month.songs.map { Track(it.id, it.title, it.artist, it.artists, artworkUrl = it.cover) }
        return month.plays.mapNotNull { play -> tracks.getOrNull(play.song)?.let { Heard(play.at, it, play.seconds) } }
    }

    private fun packed(plays: List<Heard>): Month {
        // The newest name and cover win.
        val songs = LinkedHashMap<String, Song>()
        plays.forEach { (_, t) -> songs[t.videoId] = Song(t.videoId, t.title.take(200), t.artist.take(200), t.artists.take(6), t.artworkUrl) }
        val places = songs.keys.withIndex().associate { (i, id) -> id to i }
        return Month(songs.values.toList(), plays.map { Play(it.at, places.getValue(it.track.videoId), it.seconds) })
    }

    internal companion object {
        /** This month and the twelve before it: a whole year, whatever the day. */
        const val MONTHS = 13
        const val FACES = 60
        private const val FACE_FILE = "-faces.json"
        /** More than a hundred songs a day, every day. */
        const val MONTH_LIMIT = 4_000
    }
}
