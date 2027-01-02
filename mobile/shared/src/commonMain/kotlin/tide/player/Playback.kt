package tide.player

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.Serializable
import tide.model.Track

enum class AudioQuality { Low, Normal, High }

/** A playable address. Never logged or saved: the URL is tied to the listener. */
data class StreamInfo(
    val url: String,
    val headers: Map<String, String>,
    val mimeType: String,
    val bitrate: Int,
    val contentLength: Long?,
    /** Gain in dB that brings the song to the shared loudness, or null. */
    val loudnessGainDb: Float?,
    val expiresAtEpochMs: Long,
    /** How long the song is, as the service says. */
    val durationMs: Long? = null,
)

/**
 * The length to believe when a player measured [told]. Apple's reads twice the length from some of YouTube's files:
 * the song then ends halfway and silence follows. Half of it is exact; [known], often in whole seconds, only tells
 * the two cases apart.
 */
internal fun trueLength(told: Long, known: Long?): Long =
    if (known != null && known > 0 && told.toDouble() / known in 1.9..2.1) told / 2 else told

interface StreamResolver {
    /** [containers] limits formats to what this platform decodes, e.g. "audio/mp4" on iOS. */
    suspend fun resolve(videoId: String, quality: AudioQuality, containers: Set<String>, fresh: Boolean = false): StreamInfo
}

/** Runs the player-script solver. WebView on Android, JavaScriptCore on iOS. */
interface JsEngine {
    /**
     * Evaluate [scripts] in order and return the last one's string result. All but the last are the same from song to
     * song: a context that has run them may be kept and used again, but nothing else may run in it.
     */
    suspend fun evaluate(scripts: List<String>): String
}

/**
 * One platform audio output. It plays what it is told and knows nothing about the queue:
 * [PlayerController] decides what comes next.
 */
interface AudioEngine {
    val state: StateFlow<EngineState>
    val events: Flow<EngineEvent>
    fun load(track: Track, startAtMs: Long = 0, play: Boolean = true)
    /** Prepare the following song, for gapless or crossfaded playback. Null clears it. */
    fun setNext(track: Track?)
    /** [track] is likely to be played soon from [atMs], so whatever takes time may be done now. Only a hint. */
    fun soon(track: Track, atMs: Long = 0) {}
    fun play()
    fun pause()
    fun seekTo(ms: Long)
    fun stop()
    fun apply(settings: AudioSettings)
    /** 0..1 on top of everything else, for the sleep timer's fade. An engine may ignore it. */
    fun setVolume(volume: Float) {}
}

data class EngineState(
    val videoId: String? = null,
    val playing: Boolean = false,
    val buffering: Boolean = false,
    /** Position when [positionAtEpochMs] was read; the UI extrapolates while playing. */
    val positionMs: Long = 0,
    val positionAtEpochMs: Long = 0,
    val durationMs: Long = 0,
)

sealed interface EngineEvent {
    /** The prepared next song became current by itself. */
    data class AdvancedToNext(val videoId: String) : EngineEvent
    data class Ended(val videoId: String) : EngineEvent
    /** [wanted] is false when the sound was already paused, so nobody waits for it to come back. */
    data class Failed(val videoId: String, val error: Throwable, val wanted: Boolean = true) : EngineEvent
    /** Headset, lock screen, car or notification asked for these. */
    data object SkipNext : EngineEvent
    data object SkipPrevious : EngineEvent
    /** The same, for play while the engine holds no song: after [AudioEngine.stop], or before the first load. */
    data object Play : EngineEvent
}

@Serializable
data class AudioSettings(
    val quality: AudioQuality = AudioQuality.High,
    val cellularQuality: AudioQuality = AudioQuality.High,
    val crossfadeSeconds: Int = 0,
    val normalizeVolume: Boolean = true,
    val equalizerEnabled: Boolean = false,
    /** dB at 31, 62, 125, 250, 500, 1k, 2k, 4k, 8k and 16k Hz. */
    val equalizerBands: List<Float> = List(10) { 0f },
    val speed: Float = 1f,
    val skipSilence: Boolean = false,
)

enum class RepeatMode { Off, All, One }

/** How Smart shuffle is getting on: there are new songs or none are due, the first are being looked for, or they can't be had now. */
enum class NewSongs { Ready, Looking, Offline }

data class PlayerState(
    val queue: List<Track> = emptyList(),
    val index: Int = -1,
    val engine: EngineState = EngineState(),
    val shuffle: Boolean = false,
    /** Smart shuffle: [shuffle] is on as well, and now and then a song comes along that isn't the listener's. */
    val smart: Boolean = false,
    val newSongs: NewSongs = NewSongs.Ready,
    val repeat: RepeatMode = RepeatMode.Off,
    val autoplay: Boolean = true,
    /** Where the queue came from, for "Playing from". */
    val contextTitle: String = "",
    val contextPlaylistId: String? = null,
    val sleepAtEpochMs: Long? = null,
    val sleepAfterTrack: Boolean = false,
    val error: String? = null,
) {
    val current: Track? get() = queue.getOrNull(index)
}

/** The queue and transport, shared by both phones. */
interface PlayerController {
    val state: StateFlow<PlayerState>
    fun play(tracks: List<Track>, startIndex: Int = 0, contextTitle: String = "", playlistId: String? = null, shuffle: Boolean = false)
    fun playRadio(seed: Track)
    fun playNext(tracks: List<Track>)
    fun addToQueue(tracks: List<Track>)
    /** The rest of the playlist or album that is playing, once it has loaded. Joins the shuffle when that is on. */
    fun extend(tracks: List<Track>)
    fun jumpTo(index: Int)
    fun move(from: Int, to: Int)
    fun removeAt(index: Int)
    fun clearUpcoming()
    fun togglePlay()
    fun next()
    fun previous()
    fun seekTo(ms: Long)
    /** For places that know two states. On shuffles the way it was chosen last, with new songs or without; off ends both. */
    fun setShuffle(on: Boolean)
    /** Shuffles, with new songs that fit mixed in or without them. The next shuffle starts the same way. */
    fun setSmartShuffle(on: Boolean) {}
    /** Makes a song that Smart shuffle mixed in one of the listener's own, or without [keep] a new one again. */
    fun keepSuggestion(index: Int, keep: Boolean = true) {}
    fun setRepeat(mode: RepeatMode)
    fun setAutoplay(on: Boolean)
    fun sleepIn(minutes: Int?)
    fun sleepAfterTrack(on: Boolean)
    fun stop()
}

enum class DownloadStatus { Queued, Downloading, Done, Failed }
data class Download(
    val track: Track, val status: DownloadStatus, val progress: Float,
    /** Why it failed, in words for the listener. Null while it hasn't, or when nobody knows. */
    val reason: String? = null,
)

interface Downloads {
    val items: StateFlow<List<Download>>
    fun add(tracks: List<Track>)
    fun remove(videoIds: Set<String>)
    /** Bytes used by downloads and by the streaming cache. */
    suspend fun usage(): Pair<Long, Long>
    suspend fun clearCache()
}
