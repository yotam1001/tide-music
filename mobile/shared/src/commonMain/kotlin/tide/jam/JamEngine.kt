package tide.jam

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.launch
import tide.model.Track
import tide.player.AudioEngine
import tide.player.AudioSettings
import tide.player.EngineEvent
import tide.player.EngineState

/** Shows [there] while [away] is true and [here] otherwise, without a moment of the wrong one. */
@OptIn(ExperimentalForInheritanceCoroutinesApi::class, ExperimentalCoroutinesApi::class)
internal class SwitchedState<T>(private val away: StateFlow<Boolean>, private val here: StateFlow<T>, private val there: StateFlow<T>) : StateFlow<T> {
    override val value get() = if (away.value) there.value else here.value
    override val replayCache get() = listOf(value)
    override suspend fun collect(collector: FlowCollector<T>): Nothing {
        away.flatMapLatest { if (it) there else here }.distinctUntilChanged().collect(collector)
        error("State flows do not end")
    }
}

/**
 * Stands between the queue and the phone's audio. Outside a Jam it passes everything through and
 * counts plays. While this phone follows a host, the Jam drives the audio and the queue's
 * controller sees a stopped player, so its own queue rests untouched.
 *
 * Give this, not the platform engine, to the [tide.player.PlayerController]. Main thread only.
 */
class JamEngine(private val real: AudioEngine, scope: CoroutineScope) : AudioEngine by real {
    private val follows = MutableStateFlow(false)
    private val relayed = MutableSharedFlow<EngineEvent>(extraBufferCapacity = 64)
    private var wished = AudioSettings()
    private var applied = false

    override val state: StateFlow<EngineState> = SwitchedState(follows, real.state, MutableStateFlow(EngineState()))
    override val events: Flow<EngineEvent> = relayed.asSharedFlow()

    internal val following: StateFlow<Boolean> get() = follows
    internal val heard: StateFlow<EngineState> get() = real.state
    /** Grows with every song started, repeats included. Never reused, so it can name a play. */
    internal var plays = 0L
        private set
    /** The song last asked for, which may still be loading. */
    internal var target: String? = null
        private set
    internal var failed = false
        private set
    internal var onSkipNext: () -> Unit = {}

    /** Both sides of a Jam must run at normal speed, or they drift apart for ever. */
    internal var inJam = false
        set(value) {
            if (field == value) return
            field = value
            if (applied) real.apply(heardSettings())
        }

    init {
        scope.launch(start = CoroutineStart.UNDISPATCHED) { real.events.collect(::onEvent) }
    }

    private fun onEvent(event: EngineEvent) {
        if (!follows.value) {
            when (event) {
                is EngineEvent.AdvancedToNext -> begin(event.videoId)
                is EngineEvent.Failed -> if (event.videoId == target) failed = true
                else -> Unit
            }
            relayed.tryEmit(event)
            return
        }
        when (event) {
            EngineEvent.SkipNext -> onSkipNext()
            is EngineEvent.Ended -> if (event.videoId == target) { ended = true; release() }
            is EngineEvent.Failed -> if (event.videoId == target) { failed = true; release() }
            else -> Unit
        }
    }

    private fun begin(videoId: String) {
        plays++
        target = videoId
        failed = false
        ended = false
    }

    // For the queue's controller

    override fun load(track: Track, startAtMs: Long, play: Boolean) {
        if (follows.value) return
        begin(track.videoId)
        real.load(track, startAtMs, play)
    }

    override fun setNext(track: Track?) { if (!follows.value) real.setNext(track) }
    override fun play() { if (!follows.value) real.play() }
    override fun pause() { if (!follows.value) real.pause() }
    override fun setVolume(volume: Float) { if (!follows.value) real.setVolume(volume) }
    override fun seekTo(ms: Long) { if (!follows.value) real.seekTo(ms) }
    override fun stop() {
        if (follows.value) return
        target = null
        real.stop()
    }

    override fun apply(settings: AudioSettings) {
        wished = settings
        applied = true
        real.apply(heardSettings())
    }

    private fun heardSettings() = if (inJam) wished.copy(speed = 1f, skipSilence = false) else wished

    // For the Jam, while following

    /** What the host's room asked of this phone. Differs from the sound when a call interrupts. */
    private var playing = false
    private var askedAt = 0L
    private var sounded = false
    private var ended = false

    /** This phone alone is paused: by its listener, a call, or headphones pulled out. */
    internal var held = false
        private set
    private var heldByListener = false

    internal fun follow() {
        real.stop()
        target = null
        playing = false
        failed = false
        ended = false
        held = false
        follows.value = true
    }

    internal fun unfollow() {
        if (!follows.value) return
        real.stop()
        target = null
        held = false
        follows.value = false
    }

    internal fun loadShared(track: Track, generation: Long) {
        begin(track.videoId)
        plays = generation
        playing = false
        real.load(track, 0, false)
    }

    internal fun playShared(now: Long) {
        playing = true
        askedAt = now
        sounded = false
        real.play()
    }

    internal fun pauseShared() {
        playing = false
        real.pause()
    }

    internal fun seekShared(ms: Long) = real.seekTo(ms)

    internal fun hold() {
        held = true
        heldByListener = true
        pauseShared()
    }

    internal fun release() {
        held = false
        heldByListener = false
    }

    /** Notices when the phone, not the Jam, stopped or resumed the sound. */
    internal fun observe(now: Long) {
        val sound = real.state.value
        if (sound.videoId != target || ended || failed) return
        if (held) {
            if (!sound.playing || heldByListener) return
            // The call ended, or play was pressed on the lock screen.
            release()
            playing = true
            sounded = true
        } else if (playing && !sound.buffering) {
            if (sound.playing) sounded = true
            else if (sounded || now - askedAt > START_LIMIT_MS) {
                held = true
                playing = false
            }
        }
    }

    internal fun local(wall: Long): Local {
        val sound = real.state.value
        val here = sound.videoId != null && sound.videoId == target
        return Local(
            generation = plays,
            positionMs = if (here) sound.positionAt(wall) else 0,
            durationMs = if (here) sound.durationMs else 0,
            paused = !playing,
            ready = here && !sound.buffering && !ended && !failed && !held && sound.durationMs > 0,
        )
    }

    private companion object {
        /** The platform may take a moment to get the sound; beyond this it was refused. */
        const val START_LIMIT_MS = 5_000L
    }
}

internal fun EngineState.positionAt(wall: Long): Long {
    val moved = if (playing && !buffering) (wall - positionAtEpochMs).coerceAtLeast(0) else 0
    return (positionMs + moved).let { if (durationMs > 0) it.coerceAtMost(durationMs) else it }.coerceIn(0, MAX_POSITION_MS)
}
