package tide.player

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import tide.Settings
import tide.SettingsStore
import tide.data.MusicService
import tide.model.*

fun track(id: String, recommended: Boolean = false) =
    Track(videoId = id, title = "Song $id", artist = "Artist", durationSeconds = 200, recommended = recommended)

fun tracks(vararg ids: String) = ids.map { track(it) }

/** Plays nothing, but keeps an engine's promises: one current song, at most one next. */
class FakeEngine(private val clock: () -> Long) : AudioEngine {
    override val state = MutableStateFlow(EngineState())
    override val events = MutableSharedFlow<EngineEvent>(extraBufferCapacity = 64)
    val loads = mutableListOf<Pair<String, Long>>()
    var upNext: Track? = null
    val readied = mutableListOf<String>()
    var level = 1f
    var stops = 0
    var settings: AudioSettings? = null

    override fun load(track: Track, startAtMs: Long, play: Boolean) {
        loads += track.videoId to startAtMs
        upNext = null
        state.value = EngineState(track.videoId, play, false, startAtMs, clock(), 200_000)
    }

    override fun setNext(track: Track?) { upNext = track }
    override fun soon(track: Track, atMs: Long) { readied += track.videoId }
    override fun play() { state.value = state.value.copy(playing = true, positionAtEpochMs = clock()) }
    override fun pause() { state.value = state.value.copy(playing = false) }
    override fun seekTo(ms: Long) { state.value = state.value.copy(positionMs = ms, positionAtEpochMs = clock()) }
    override fun stop() { stops++; upNext = null; state.value = EngineState() }
    override fun apply(settings: AudioSettings) { this.settings = settings }
    override fun setVolume(volume: Float) { level = volume }

    fun playedTo(ms: Long) { state.value = state.value.copy(positionMs = ms, positionAtEpochMs = clock()) }

    /** The current song ends: the prepared one takes over, or playback ends. */
    fun finishSong() {
        val following = upNext
        val ended = state.value.videoId!!
        upNext = null
        if (following != null) {
            state.value = EngineState(following.videoId, true, false, 0, clock(), 200_000)
            events.tryEmit(EngineEvent.AdvancedToNext(following.videoId))
        } else {
            state.value = state.value.copy(playing = false)
            events.tryEmit(EngineEvent.Ended(ended))
        }
    }

    fun fail(error: Throwable, videoId: String = state.value.videoId!!) {
        events.tryEmit(EngineEvent.Failed(videoId, error))
    }
}

class FakeSettings(initial: Settings = Settings()) : SettingsStore {
    override val settings = MutableStateFlow(initial)
    override fun update(change: (Settings) -> Settings) { settings.value = change(settings.value) }
}

class MemoryStorage(var queue: SavedQueue? = null, var position: SavedPosition? = null) : QueueStorage {
    override fun load() = queue?.let { it to position }
    override fun save(queue: SavedQueue) { this.queue = queue }
    override fun save(position: SavedPosition) { this.position = position }
}

data class AutoplayCall(val videoId: String, val playlistId: String?, val exclude: Set<String>)

class FakeMusic : MusicService {
    val autoplayCalls = mutableListOf<AutoplayCall>()
    var onAutoplay: suspend (AutoplayCall) -> List<Track> = { emptyList() }
    var onRadio: suspend (String) -> List<Track> = { emptyList() }

    override suspend fun radio(videoId: String) = onRadio(videoId)
    override suspend fun autoplay(videoId: String, playlistId: String?, exclude: Set<String>): List<Track> {
        val call = AutoplayCall(videoId, playlistId, exclude)
        autoplayCalls += call
        return onAutoplay(call)
    }

    override suspend fun home(continuation: String?) = unused()
    override suspend fun explore() = unused()
    override suspend fun mood(params: String) = unused()
    override suspend fun suggestions(query: String) = unused()
    override suspend fun search(query: String, filter: SearchFilter) = unused()
    override suspend fun searchMore(continuation: String) = unused()
    override suspend fun album(id: String) = unused()
    override suspend fun playlist(id: String) = unused()
    override suspend fun playlistMore(continuation: String) = unused()
    override suspend fun artist(id: String) = unused()
    override suspend fun libraryPlaylists(continuation: String?) = unused()
    override suspend fun libraryAlbums(continuation: String?) = unused()
    override suspend fun libraryArtists(continuation: String?) = unused()
    override suspend fun librarySongs(continuation: String?) = unused()
    override suspend fun history() = unused()
    override suspend fun lyrics(track: Track) = unused()
    override suspend fun rating(videoId: String) = unused()
    override suspend fun rate(videoId: String, rating: Rating) = unused()
    override suspend fun setAlbumSaved(audioPlaylistId: String, saved: Boolean) = unused()
    override suspend fun setPlaylistSaved(id: String, saved: Boolean) = unused()
    override suspend fun setSubscribed(artistId: String, subscribed: Boolean) = unused()
    override suspend fun createPlaylist(title: String, videoIds: List<String>) = unused()
    override suspend fun renamePlaylist(id: String, title: String) = unused()
    override suspend fun deletePlaylist(id: String) = unused()
    override suspend fun addToPlaylist(id: String, videoIds: List<String>) = unused()
    override suspend fun removeFromPlaylist(id: String, tracks: List<Track>) = unused()
    override suspend fun moveInPlaylist(id: String, setVideoId: String, beforeSetVideoId: String?) = unused()
    private fun unused(): Nothing = error("Not used by the player")
}
