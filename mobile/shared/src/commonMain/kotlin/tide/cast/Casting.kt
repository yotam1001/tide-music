package tide.cast

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import tide.jam.JamEngine
import tide.player.AudioEngine
import tide.player.JsonFile

enum class CastPhase {
    /** The music plays on this phone. */
    Here,
    Connecting,
    There,
    /** The connection was lost and is being made again. The device plays on meanwhile. */
    Returning,
}

data class CastState(
    val phase: CastPhase = CastPhase.Here,
    /** Where the music plays, or is about to. */
    val device: CastDevice? = null,
    val devices: List<CastDevice> = emptyList(),
    /** Whether devices are being looked for, and whether that has taken long enough to say that there are none. */
    val looking: Boolean = false,
    val late: Boolean = false,
    /** Why the last device that was picked doesn't play. */
    val problem: String? = null,
    /** The phone doesn't let Tide look for devices. */
    val denied: Boolean = false,
    /** 0 to 1, or null when this device doesn't let anyone change it. */
    val volume: Float? = null,
) {
    /** The music is on a device, even if that can't be reached right now. */
    val away get() = phase == CastPhase.There || phase == CastPhase.Returning
}

/** Playing on speakers and TVs with Google Cast. */
interface Casting {
    val state: StateFlow<CastState>
    /** What happened that the listener didn't ask for, in a sentence. */
    val notices: Flow<String>
    /** Devices are only looked for while somebody is looking at the list. */
    fun look(on: Boolean)
    fun playOn(device: CastDevice)
    fun playHere()
    fun setVolume(level: Float)
}

/** Where the music was when Tide was last heard of. */
@Serializable
internal data class SavedCast(val device: CastDevice, val session: String, val songs: List<SavedCastSong>, val at: Long)

/**
 * Moves the music between the phone and devices. Give [engine] to the queue in place of the phone's own.
 * Main thread only, like [scope].
 */
class CastController internal constructor(
    phone: AudioEngine,
    private val network: CastNetwork,
    private val finder: CastFinder,
    songs: CastSongs,
    private val awake: CastAwake,
    private val scope: CoroutineScope,
    private val clock: () -> Long,
    /** Null forgets where the music was when Tide is closed. */
    private val file: JsonFile<SavedCast>? = null,
    private val timing: CastSession.Timing = CastSession.Timing(),
    log: (String) -> Unit = {},
) : Casting {
    private val _state = MutableStateFlow(CastState())
    override val state: StateFlow<CastState> = _state.asStateFlow()
    private val _notices = MutableSharedFlow<String>(extraBufferCapacity = 8)
    override val notices: Flow<String> = _notices.asSharedFlow()

    private val cast = CastEngine(songs, scope, clock, log)
    private val handover = HandoverEngine(phone, cast, scope, clock)
    val engine: AudioEngine get() = handover

    private var session: CastSession? = null
    private var looking: Job? = null
    private var connecting: Job? = null
    private var watching: Job? = null
    private var following: StateFlow<Boolean> = MutableStateFlow(false)

    init {
        cast.onTaken = { session?.let { it.end(); onEnd(it, CastEnd.Taken) } }
        cast.onGiven = ::remember
        scope.launch {
            // A device that waits is soon left alone, or the phone would never rest.
            combine(_state.map { it.away }, handover.state.map { it.playing }, ::Pair).distinctUntilChanged().collectLatest { (away, playing) ->
                awake.hold(away)
                if (away && !playing) { delay(REST_MS); awake.hold(false) }
            }
        }
    }

    /** In a Jam that somebody else leads the phone keeps time with the others to a fraction of a second, which no device can. */
    internal fun stayHereDuring(jam: JamEngine) {
        following = jam.following
        scope.launch(start = CoroutineStart.UNDISPATCHED) { following.collect { if (it && _state.value.phase != CastPhase.Here) playHere() } }
    }

    override fun look(on: Boolean) {
        looking?.cancel()
        looking = null
        _state.update { it.copy(looking = on, late = false, problem = null) }
        if (!on) return
        // What was there a moment ago is shown at once and checked again.
        looking = scope.launch {
            // A forgotten list must not keep the radio busy.
            withTimeoutOrNull(LOOK_MS) {
                launch { delay(LATE_MS); _state.update { it.copy(late = true) } }
                finder.search().collect { found -> _state.update { it.copy(devices = found.devices.sortedBy { device -> device.name.lowercase() }, denied = found.denied) } }
            }
            _state.update { it.copy(looking = false, late = true) }
        }
    }

    override fun playOn(device: CastDevice) {
        if (following.value) return complain("While you follow a Jam, the music plays on this phone")
        val before = _state.value
        if (before.device?.id == device.id && before.phase != CastPhase.Here) return
        connecting?.cancel()
        val old = session
        connecting = scope.launch {
            _state.update { it.copy(phase = CastPhase.Connecting, device = device, volume = null, problem = null) }
            val new = CastSession(network, device, scope, finder, timing)
            var done = false
            try {
                new.start()
                done = true
            } catch (error: CastTrouble) {
                // The music never stopped where it was.
                if (old != null && old === session) show(old) else here()
                complain(error.message ?: "Couldn't connect to ${device.name}")
                return@launch
            } catch (error: CastSession.Missing) {
                if (old != null && old === session) show(old) else here()
                complain("${device.name} couldn't start the player")
                return@launch
            } finally {
                if (!done) new.end()
            }
            adopt(new)
            cast.attach(new)
            handover.leave()
            old?.let { scope.launch { it.leave() } }
        }
    }

    private fun complain(problem: String) {
        _state.update { it.copy(problem = problem) }
        _notices.tryEmit(problem)
    }

    private fun here() { _state.update { it.copy(phase = CastPhase.Here, device = null, volume = null) } }

    private fun show(session: CastSession) {
        _state.update { it.copy(phase = if (session.connected.value) CastPhase.There else CastPhase.Returning, device = session.device, volume = session.volume.value.level) }
    }

    private fun adopt(new: CastSession) {
        session?.onEnd = {}
        session = new
        new.onEnd = { onEnd(new, it) }
        show(new)
        watching?.cancel()
        watching = scope.launch {
            launch { combine(new.connected, new.volume, ::Pair).collect { if (session === new && connecting?.isActive != true) show(new) } }
            // Where the music is, for when the phone closes Tide.
            launch { cast.state.map { it.videoId to it.buffering }.distinctUntilChanged().collect { remember() } }
        }
    }

    private fun remember() {
        val session = session ?: return
        val name = session.sessionId ?: return
        file?.write(SavedCast(session.device, name, cast.saved(), clock()))
    }

    private fun forget() { file?.delete() }

    override fun playHere() {
        connecting?.cancel()
        connecting = null
        val old = session
        session = null
        watching?.cancel()
        handover.comeBack(mayPlay = true)
        here()
        forget()
        if (old != null) { old.onEnd = {}; scope.launch { old.leave() } }
    }

    private fun onEnd(ended: CastSession, end: CastEnd) {
        if (session !== ended) return
        session = null
        watching?.cancel()
        val playing = handover.state.value.videoId != null
        // Nobody expects the phone to start sounding by itself.
        handover.comeBack(mayPlay = false)
        if (connecting?.isActive != true) here()
        forget()
        val name = ended.device.name
        if (playing) _notices.tryEmit(if (end == CastEnd.Taken) "Tide was closed on $name. Press play to go on here" else "Lost the connection to $name. Press play to go on here")
    }

    override fun setVolume(level: Float) { session?.setVolume(level) }

    /** After Tide was closed while a device played: finds the music again if it is still there. Says nothing when it isn't. */
    fun lookBack() {
        val saved = file?.read() ?: return
        if (session != null || saved.songs.isEmpty() || clock() - saved.at !in 0..STALE_MS) return forget()
        connecting = scope.launch {
            val old = CastSession(network, saved.device, scope, finder, timing)
            val song = try {
                old.start(join = saved.session)
                cast.adopt(old, saved.songs)
            } catch (_: CastTrouble) { null } catch (_: CastSession.Missing) { null }
            // The listener may have started something here in the meantime.
            if (song == null || session != null || handover.state.value.videoId != null) { cast.detach(); old.end(); return@launch forget() }
            handover.rejoin(song)
            adopt(old)
        }
    }

    private companion object {
        const val LATE_MS = 7_000L
        const val LOOK_MS = 60_000L
        /** So long a paused device is kept within reach. */
        const val REST_MS = 10 * 60_000L
        /** A device forgets sooner than this. */
        const val STALE_MS = 6 * 60 * 60_000L
    }
}
