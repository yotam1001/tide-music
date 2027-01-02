package tide.data

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import okio.FileSystem
import okio.Path
import tide.model.Account
import tide.model.ArtistRef
import tide.model.Track
import tide.player.JsonFile
import tide.player.LATELY_MS
import tide.player.songKey
import tide.ui.theme.stableSeed

/**
 * One song that was really listened to: when it began, and for how many [seconds] it was heard.
 * One from YouTube Music's history has [days] instead of a moment: it was heard on one of them, counted as [localDay]
 * does. Its [at] then only says where it is filed, and its [seconds] are the song's whole length.
 */
data class Heard(val at: Long, val track: Track, val seconds: Int, val days: LongRange? = null)

/** Whether older plays may be fetched: they come once, and after a deletion only when asked for. */
@Serializable
enum class Filling { Open, Filled, Deleted }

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
    private data class Month(val songs: List<Song> = emptyList(), val plays: List<Play> = emptyList(), val older: List<Older> = emptyList())
    @Serializable
    private data class Song(val id: String, val title: String, val artist: String, val artists: List<ArtistRef> = emptyList(), val cover: String? = null, val album: String = "", val albumId: String? = null, /** In seconds; only kept with a recap. */ val long: Int? = null)
    @Serializable
    private data class Play(val at: Long, val song: Int, val seconds: Int)
    /** From YouTube Music's history: heard on a day [from]..[to]. */
    @Serializable
    private data class Older(val at: Long, val song: Int, val seconds: Int, val from: Long, val to: Long)

    @Serializable
    private data class KeptRecap(val id: String, val title: String, val songs: List<Song>)

    /** A time without counting; still going on while there is no [to]. */
    @Serializable
    private data class Pause(val from: Long, val to: Long? = null)

    /** What [lately] has read, for one listener. Kept up to date by every play, so the files are read once. */
    private var late: Pair<String, HashMap<String, Long>>? = null

    private val wiped = MutableStateFlow(0)
    /** Goes up at every deletion, so that whoever was still adding something knows that it belongs to what was deleted. */
    val cleared: StateFlow<Int> = wiped.asStateFlow()

    private val changed = MutableStateFlow(0)
    /** Goes up whenever something was added or removed. */
    val changes: StateFlow<Int> = changed.asStateFlow()

    /** Adds a play, or brings up to date the one that began at the same moment. Not if something was deleted after [since], a value of [cleared]. */
    suspend fun keep(who: String, play: Heard, since: Int = cleared.value) = withContext(disk) { if (since == wiped.value) add(who, listOf(play)) }

    /** Remembers from when to when nothing was counted. */
    suspend fun counts(on: Boolean, now: Long): Unit = withContext(disk) {
        val all = pauseFile().read().orEmpty()
        val open = all.lastOrNull()?.takeIf { it.to == null }
        if (on == (open == null)) return@withContext
        // A switch that was only tried out left nothing out worth speaking of.
        val next = if (open == null) all + Pause(now) else if (now - open.from < SHORT_MS) all - open else all - open + open.copy(to = now)
        pauseFile().write(next.filter { it.to == null || it.to > now - 400 * DAY_MS }.takeLast(PAUSES))
        changed.update { it + 1 }
    }

    private fun add(who: String, plays: List<Heard>) {
        plays.groupBy { path(who, it.at) }.forEach { (path, news) ->
            val same = news.mapTo(HashSet()) { it.at to it.track.videoId }
            file(path).write(packed((read(path).filter { (it.at to it.track.videoId) !in same } + news).takeLast(MONTH_LIMIT)))
        }
        paths(who).dropLast(MONTHS).forEach(::delete)
        late?.takeIf { it.first == who }?.second?.let { known -> plays.forEach { known.note(it) } }
        changed.update { it + 1 }
    }

    /** When the songs of the last week were last heard, by video id and by [songKey]. */
    suspend fun lately(who: String, now: Long): Map<String, Long> = withContext(disk) {
        val known = late?.takeIf { it.first == who }?.second ?: HashMap<String, Long>().also { all ->
            // A week reaches into the month before at most.
            paths(who).takeLast(2).flatMap(::read).forEach { if (now - it.at < LATELY_MS) all.note(it) }
            late = who to all
        }
        known.filterValues { now - it < LATELY_MS }
    }

    private fun HashMap<String, Long>.note(play: Heard) {
        // "Sometime last week" is no moment to count from.
        if (play.days != null && play.days.first != play.days.last) return
        for (key in listOf(play.track.videoId, play.track.songKey)) this[key] = maxOf(this[key] ?: 0, play.at)
    }

    suspend fun filling(who: String): Filling = withContext(disk) { fillFile(who).read() ?: Filling.Open }

    /** Adds the plays of YouTube Music's [history] that Tide didn't hear itself. */
    suspend fun fill(who: String, history: List<Pair<String, List<Track>>>, now: Long, zone: (Long) -> Long, since: Int = cleared.value): Unit = withContext(disk) {
        if (since != wiped.value) return@withContext
        val own = paths(who).flatMap(::read).filter { it.days == null }
        late = null
        // An earlier filling goes: this one holds the same plays.
        paths(who).forEach { path -> read(path).let { all -> if (all.any { it.days != null }) file(path).write(packed(all.filter { it.days == null })) } }
        add(who, olderPlays(history, own, now, zone))
        fillFile(who).write(Filling.Filled)
    }

    /** Oldest first. A damaged month is left out. */
    suspend fun plays(who: String): List<Heard> = withContext(disk) { paths(who).flatMap(::read).sortedBy { it.at } }

    /** What the page says about [span], worked out away from the screen: a year can be thousands of plays. */
    suspend fun tide(who: String, span: Span, now: Long, zone: (Long) -> Long): YourTide = plays(who).let { withContext(disk) { yourTide(it, span, now, zone, pauses(now, zone)) } }

    /** Songs to hear again today; see [tide.data.rediscover]. [welcome] says which the listener doesn't mind. */
    internal suspend fun rediscovered(who: String, now: Long, zone: (Long) -> Long, welcome: (Track) -> Boolean): List<Again> {
        val plays = plays(who); val recaps = recaps(who)
        return withContext(disk) { rediscover(plays, recaps, now, zone, pauses(now, zone), welcome) }
    }

    /** The days on which counting was off, at least for a while. */
    private fun pauses(now: Long, zone: (Long) -> Long): List<LongRange> = pauseFile().read().orEmpty().filter { pause -> pause.to != null || now - pause.from >= SHORT_MS }.map { pause -> localDay(pause.from, zone)..localDay(pause.to ?: now, zone) }

    /** Where the photos of the listener's top artists are, by artist, so that each is asked for once. */
    suspend fun faces(who: String): Map<String, String> = withContext(disk) { faceFile(who).read().orEmpty().filterValues { !it.startsWith(NO_FACE) } }
    /** The artists that had no photo when they were asked for less than a month before [now]. */
    suspend fun faceless(who: String, now: Long): Set<String> = withContext(disk) { faceFile(who).read().orEmpty().filterValues { it.startsWith(NO_FACE) && (it.removePrefix(NO_FACE).toLongOrNull() ?: 0) > now - 30 * DAY_MS }.keys }
    /** Without a [url] the artist has no photo [now]. */
    suspend fun keepFace(who: String, artist: String, url: String?, now: Long) = withContext(disk) {
        faceFile(who).write((faceFile(who).read().orEmpty() - artist + (artist to (url ?: "$NO_FACE$now"))).entries.toList().takeLast(FACES).associate { it.toPair() })
    }

    /** The recaps YouTube made for this listener, as far as the page has needed them. */
    suspend fun recaps(who: String): List<Recap> = withContext(disk) { recapFile(who).read().orEmpty().map { kept -> Recap(kept.id, kept.title, kept.songs.map { it.track() }) } }
    suspend fun keepRecap(who: String, recap: Recap) = withContext(disk) {
        val rest = recapFile(who).read().orEmpty().filter { it.id != recap.id }
        recapFile(who).write((rest + KeptRecap(recap.id, recap.title, recap.tracks.take(100).map { it.song().copy(long = it.durationSeconds) })).takeLast(RECAPS))
        changed.update { it + 1 }
    }

    /** Forgets one listener, or everyone. */
    suspend fun clear(who: String? = null) = withContext(disk) {
        wiped.update { it + 1 }
        late = null
        if (who != null) { paths(who).forEach(::delete); delete(directory / "$who$FACE_FILE"); delete(directory / "$who$RECAP_FILE"); fillFile(who).write(Filling.Deleted) }
        else try { files.deleteRecursively(directory, mustExist = false) } catch (_: okio.IOException) { }
        changed.update { it + 1 }
    }

    // Months of UTC, so that a file keeps its name wherever the phone travels.
    private fun path(who: String, at: Long): Path {
        val month = monthOf(localDay(at) { 0 })
        return directory / "$who-${month.floorDiv(12L).toString().padStart(4, '0')}-${(month.mod(12L) + 1).toString().padStart(2, '0')}.json"
    }
    private fun paths(who: String) = files.listOrNull(directory).orEmpty().filter { it.name.startsWith("$who-") && it.name.endsWith(".json") && !it.name.endsWith(FACE_FILE) && !it.name.endsWith(FILL_FILE) && !it.name.endsWith(RECAP_FILE) }.sortedBy { it.name }
    private fun delete(path: Path) { try { files.delete(path, mustExist = false) } catch (_: okio.IOException) { } }
    private fun faceFile(who: String) = JsonFile(files, directory / "$who$FACE_FILE", MapSerializer(String.serializer(), String.serializer()))
    private fun recapFile(who: String) = JsonFile(files, directory / "$who$RECAP_FILE", ListSerializer(KeptRecap.serializer()))
    private fun fillFile(who: String) = JsonFile(files, directory / "$who$FILL_FILE", Filling.serializer())
    /** For everyone on this phone, as the setting is. */
    private fun pauseFile() = JsonFile(files, directory / "pauses.json", ListSerializer(Pause.serializer()))
    private fun file(path: Path) = JsonFile(files, path, Month.serializer())

    private fun read(path: Path): List<Heard> {
        val month = file(path).read() ?: return emptyList()
        val tracks = month.songs.map { it.track() }
        return month.plays.mapNotNull { play -> tracks.getOrNull(play.song)?.let { Heard(play.at, it, play.seconds) } } +
            month.older.mapNotNull { play -> tracks.getOrNull(play.song)?.let { Heard(play.at, it, play.seconds, play.from..play.to) } }
    }

    private fun Song.track() = Track(id, title, artist, artists, album, albumId, artworkUrl = cover, durationSeconds = long)
    private fun Track.song() = Song(videoId, title.take(200), artist.take(200), artists.take(6), artworkUrl, album.take(200), albumId)

    private fun packed(plays: List<Heard>): Month {
        // The newest name and cover win.
        val songs = LinkedHashMap<String, Song>()
        plays.forEach { (_, t) -> songs[t.videoId] = t.song() }
        val places = songs.keys.withIndex().associate { (i, id) -> id to i }
        val (own, older) = plays.partition { it.days == null }
        return Month(
            songs.values.toList(), own.map { Play(it.at, places.getValue(it.track.videoId), it.seconds) },
            older.map { Older(it.at, places.getValue(it.track.videoId), it.seconds, it.days!!.first, it.days.last) },
        )
    }

    internal companion object {
        /** This month and the twelve before it: a whole year, whatever the day. */
        const val MONTHS = 13
        const val FACES = 60
        private const val FACE_FILE = "-faces.json"
        private const val NO_FACE = "none "
        private const val DAY_MS = 86_400_000L
        private const val SHORT_MS = 10 * 60_000L
        private const val PAUSES = 100
        const val RECAPS = 12
        private const val RECAP_FILE = "-recaps.json"
        private const val FILL_FILE = "-filling.json"
        /** More than a hundred songs a day, every day. */
        const val MONTH_LIMIT = 4_000
    }
}
