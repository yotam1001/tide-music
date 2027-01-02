package tide.cast

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import tide.jam.SwitchedState
import tide.model.Track
import tide.player.AudioEngine
import tide.player.AudioSettings
import tide.player.EngineEvent
import tide.player.EngineState

/**
 * Stands between the queue and whatever makes the sound: the phone, or a device on the network. The music can move from
 * one to the other at any time and goes on at the same second; the queue doesn't notice. Main thread only.
 */
internal class HandoverEngine(private val phone: AudioEngine, private val cast: CastEngine, scope: CoroutineScope, private val clock: () -> Long) : AudioEngine {
    private val _away = MutableStateFlow(false)
    /** The music is on a device. */
    val away: StateFlow<Boolean> get() = _away
    private val relayed = MutableSharedFlow<EngineEvent>(extraBufferCapacity = 64)
    override val events: Flow<EngineEvent> = relayed.asSharedFlow()
    override val state: StateFlow<EngineState> = SwitchedState(_away, phone.state, cast.state)

    private val engine get() = if (_away.value) cast else phone
    private var track: Track? = null
    private var next: Track? = null
    private var speed = 1f

    init {
        for (source in listOf(phone, cast)) scope.launch(start = CoroutineStart.UNDISPATCHED) {
            source.events.collect { event ->
                // The lock screen and headset buttons belong to the phone wherever the music is.
                val button = event is EngineEvent.SkipNext || event is EngineEvent.SkipPrevious || event is EngineEvent.Play
                if (source !== engine && !button) return@collect
                if (event is EngineEvent.AdvancedToNext) { track = next?.takeIf { it.videoId == event.videoId } ?: track; next = null }
                relayed.tryEmit(event)
            }
        }
    }

    /** From the phone to the device that [cast] is attached to. */
    fun leave() {
        if (_away.value) return
        val now = phone.state.value
        val song = track?.takeIf { it.videoId == now.videoId }
        if (song != null) {
            cast.load(song, positionOf(now), now.playing)
            cast.setNext(next)
        }
        _away.value = true
        phone.stop()
    }

    /** From the device back to the phone, which goes on by itself only when it [mayPlay]. */
    fun comeBack(mayPlay: Boolean) {
        if (!_away.value) return
        val now = cast.state.value
        val song = track?.takeIf { it.videoId == now.videoId }
        if (song != null) {
            phone.load(song, positionOf(now), now.playing && mayPlay)
            phone.setNext(next)
        }
        _away.value = false
        cast.detach()
    }

    /** The music never left: [cast] found it still playing. */
    fun rejoin(song: Track) {
        track = song
        next = null
        _away.value = true
        relayed.tryEmit(EngineEvent.Found(song.videoId))
    }

    private fun positionOf(now: EngineState): Long {
        val moved = if (now.playing && !now.buffering) ((clock() - now.positionAtEpochMs).coerceAtLeast(0) * speed).toLong() else 0
        return (now.positionMs + moved).let { if (now.durationMs > 0) it.coerceAtMost(now.durationMs) else it }
    }

    override fun load(track: Track, startAtMs: Long, play: Boolean) {
        this.track = track
        next = null
        engine.load(track, startAtMs, play)
    }

    override fun setNext(track: Track?) { next = track; engine.setNext(track) }
    override fun soon(track: Track, atMs: Long) { if (!_away.value) phone.soon(track, atMs) }
    override fun play() = engine.play()
    override fun pause() = engine.pause()
    override fun seekTo(ms: Long) = engine.seekTo(ms)
    override fun stop() { track = null; next = null; engine.stop() }

    override fun apply(settings: AudioSettings) {
        speed = settings.speed
        phone.apply(settings)
        cast.apply(settings)
    }

    /** The sleep timer's fade. A device is not turned down for it: its volume belongs to everyone in the room. */
    override fun setVolume(volume: Float) = phone.setVolume(volume)
}
