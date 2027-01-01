package tide.jam

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import tide.model.Track
import tide.player.*

internal fun song(id: String) = Track(id.padEnd(11, '0'), "Song $id", "Artist", durationSeconds = 200)
internal fun songs(vararg ids: String) = ids.map(::song)

@OptIn(ExperimentalCoroutinesApi::class)
internal class TestClock(private val test: TestScope) : JamClock {
    /** Time this phone spent asleep, which its monotonic clock does not count. */
    var slept = 0L
    override fun now() = test.testScheduler.currentTime
    /** How often anyone looked at it, which shows whether something still runs. */
    var looks = 0
    override fun wall() = 1_800_000_000_000.also { looks++ } + test.testScheduler.currentTime + slept
}

/** Plays silence in real or virtual time: songs take [loadMs] to load and [lengthMs] to finish. */
internal class SilentEngine(private val scope: CoroutineScope, private val wall: () -> Long, private val loadMs: Long = 300, private val lengthMs: Long = 200_000) : AudioEngine {
    override val state = MutableStateFlow(EngineState())
    override val events = MutableSharedFlow<EngineEvent>(extraBufferCapacity = 64)
    val loads = mutableListOf<String>()
    val seeks = mutableListOf<Long>()
    var settings: AudioSettings? = null
    val unplayable = mutableSetOf<String>()
    private var turn = 0
    private var next: Track? = null

    val positionMs get() = state.value.positionAt(wall())

    override fun load(track: Track, startAtMs: Long, play: Boolean) {
        loads += track.videoId
        next = null
        val mine = ++turn
        state.value = EngineState(track.videoId, play, true, startAtMs, wall(), 0)
        scope.launch {
            delay(loadMs)
            if (mine != turn) return@launch
            if (track.videoId in unplayable) {
                state.value = state.value.copy(playing = false, buffering = false)
                events.tryEmit(EngineEvent.Failed(track.videoId, Exception("unplayable")))
            } else {
                state.value = state.value.copy(buffering = false, durationMs = lengthMs, positionAtEpochMs = wall())
                watchEnd()
            }
        }
    }

    private fun watchEnd() {
        val mine = ++turn
        val now = state.value
        if (!now.playing || now.buffering) return
        scope.launch {
            delay(lengthMs - positionMs)
            if (mine == turn) finishSong()
        }
    }

    fun finishSong() {
        val ended = state.value.videoId!!
        val following = next
        next = null
        if (following != null) {
            state.value = EngineState(following.videoId, true, false, 0, wall(), lengthMs)
            events.tryEmit(EngineEvent.AdvancedToNext(following.videoId))
            watchEnd()
        } else {
            state.value = state.value.copy(playing = false, positionMs = lengthMs)
            events.tryEmit(EngineEvent.Ended(ended))
        }
    }

    private fun change(edit: EngineState.() -> EngineState) {
        val now = state.value
        if (now.videoId == null) return
        state.value = now.copy(positionMs = now.positionAt(wall()), positionAtEpochMs = wall()).edit()
        if (!now.buffering) watchEnd()
    }

    override fun setNext(track: Track?) { next = track }
    override fun play() = change { copy(playing = true) }
    override fun pause() = change { copy(playing = false) }
    override fun seekTo(ms: Long) { seeks += ms; change { copy(positionMs = ms) } }
    override fun stop() { turn++; state.value = EngineState() }
    override fun apply(settings: AudioSettings) { this.settings = settings }
}

/** A small queue controller with the promises Jams rely on. */
internal class SmallPlayer(private val engine: AudioEngine, scope: CoroutineScope, private val wall: () -> Long) : PlayerController {
    override val state = MutableStateFlow(PlayerState(autoplay = false))
    private var parked: Long? = null

    init {
        scope.launch {
            engine.events.collect {
                when (it) {
                    is EngineEvent.AdvancedToNext, is EngineEvent.Ended -> if (state.value.repeat == RepeatMode.One) {
                        if (it is EngineEvent.Ended) load(state.value.index) else engine.setNext(state.value.current)
                    } else if (state.value.index < state.value.queue.lastIndex) {
                        if (it is EngineEvent.Ended) load(state.value.index + 1) else state.value = state.value.copy(index = state.value.index + 1)
                    }
                    EngineEvent.SkipNext -> next()
                    else -> Unit
                }
            }
        }
        scope.launch { engine.state.collect { state.value = state.value.copy(engine = it) } }
    }

    private fun load(index: Int, from: Long = 0) {
        parked = null
        state.value = state.value.copy(index = index)
        engine.load(state.value.current!!, from, true)
        if (state.value.repeat == RepeatMode.One) engine.setNext(state.value.current)
    }

    override fun play(tracks: List<Track>, startIndex: Int, contextTitle: String, playlistId: String?, shuffle: Boolean) {
        state.value = state.value.copy(queue = tracks)
        load(startIndex)
    }
    /** As after launch: shown, not loaded. */
    fun restore(tracks: List<Track>, at: Long = 0) { state.value = state.value.copy(queue = tracks, index = 0); parked = at }
    override fun playRadio(seed: Track) = play(listOf(seed))
    override fun playNext(tracks: List<Track>) { state.value = state.value.run { copy(queue = queue.take(index + 1) + tracks + queue.drop(index + 1)) } }
    override fun addToQueue(tracks: List<Track>) { state.value = state.value.run { copy(queue = queue + tracks) } }
    override fun extend(tracks: List<Track>) = addToQueue(tracks)
    override fun jumpTo(index: Int) = load(index)
    override fun move(from: Int, to: Int) = Unit
    override fun removeAt(index: Int) = Unit
    override fun clearUpcoming() { state.value = state.value.run { copy(queue = queue.take(index + 1)) } }
    override fun togglePlay() { parked?.let { load(state.value.index, it) } ?: if (engine.state.value.playing) engine.pause() else engine.play() }
    override fun next() { if (state.value.index < state.value.queue.lastIndex) load(state.value.index + 1) }
    override fun previous() = Unit
    override fun seekTo(ms: Long) = engine.seekTo(ms)
    override fun setShuffle(on: Boolean) = Unit
    override fun setRepeat(mode: RepeatMode) { state.value = state.value.copy(repeat = mode); engine.setNext(if (mode == RepeatMode.One) state.value.current else null) }
    override fun setAutoplay(on: Boolean) = Unit
    override fun sleepIn(minutes: Int?) { state.value = state.value.copy(sleepAtEpochMs = minutes?.let { wall() + it * 60_000L }) }
    fun sleepNow() { state.value = state.value.copy(sleepAtEpochMs = null) }
    override fun sleepAfterTrack(on: Boolean) = Unit
    override fun stop() { parked = engine.state.value.positionAt(wall()); engine.stop(); sleepIn(null) }
}

/** The relay's rules from experiments/jam/src/relay.rs, in memory and on virtual time. */
internal class FakeRelay(private val now: () -> Long) {
    class Member(val id: Int, val token: Secret, var seen: Long)
    class Room(val id: String, val host: Secret, var invite: Secret, var updated: Long) {
        var open = true
        var timeline: Timeline? = null
        val members = mutableListOf<Member>()
        val pending = mutableListOf<Pair<Int, SongRequest>>()
        var skip: Skip? = null
        var nextMember = 1
        var nextRequest = 1L
        var code = "ABCD"
    }

    val rooms = mutableMapOf<String, Room>()
    val publishes = mutableListOf<Pair<Long, Timeline>>()
    val calls = mutableListOf<String>()
    var readyAt = 0L
    var latency = 20L
    /** Phones whose connection is down. */
    val offline = mutableSetOf<String>()
    private var secrets = 1

    private fun secret() = Secret.parse((secrets++).toString(16).padStart(64, '0'))

    private fun clean() {
        rooms.values.removeAll { now() - it.updated >= 120_000 }
        rooms.values.forEach { room ->
            room.members.removeAll { now() - it.seen >= 30_000 }
            room.pending.removeAll { (who, _) -> room.members.none { it.id == who } }
        }
    }

    fun client(who: String, address: Endpoint = Endpoint.parse(SHARED_RELAY)): Relay = object : Relay {
        override val endpoint = address

        private suspend fun <T> call(name: String, act: () -> T): T {
            calls += "$who $name"
            delay(latency)
            if (who in offline) throw RelayError(Failure.Transport)
            clean()
            return act()
        }
        private fun room(id: String) = rooms[id] ?: throw RelayError(Failure.Unavailable)
        private fun hosted(id: String, host: Secret) = room(id).also { if (!it.host.matches(host)) throw RelayError(Failure.Unavailable) }
        private fun member(room: Room, token: Secret) = room.members.find { it.token.matches(token) } ?: throw RelayError(Failure.Unavailable)
        private fun admit(room: Room): Joined {
            if (!room.open || room.members.size >= 8) throw RelayError(Failure.Limited)
            val member = Member(room.nextMember++, secret(), now())
            room.members += member
            return Joined(room.id, member.token)
        }

        override suspend fun ready() = call("ready") { if (now() < readyAt) throw RelayError(Failure.Transport) }
        override suspend fun create(operator: Secret?) = call("create") {
            val room = Room((secrets++).toString(16).padStart(32, '0'), secret(), secret(), now())
            rooms[room.id] = room
            Created(room.id, room.host, room.invite)
        }
        override suspend fun roomCode(room: String, host: Secret) = call("code") { hosted(room, host).code }
        override suspend fun join(invite: Invite) = call("join") { room(invite.room).let { if (!it.invite.matches(invite.invite)) throw RelayError(Failure.Unavailable) else admit(it) } }
        override suspend fun joinCode(code: String) = call("joinCode") { admit(rooms.values.find { it.code == code } ?: throw RelayError(Failure.Unavailable)) }
        override suspend fun publish(room: String, host: Secret, timeline: Timeline) = call("publish") {
            val it = hosted(room, host)
            it.timeline?.let { last ->
                if (timeline.revision <= last.revision || timeline.playId < last.playId || now() - it.updated < 100) throw RelayError(Failure.Limited)
            }
            if (it.skip?.matches(timeline) == false) it.skip = null
            it.timeline = timeline.validate()
            it.updated = now()
            publishes += now() to timeline
        }
        override suspend fun poll(room: String, token: Secret) = call("poll") { room(room).let { member(it, token).seen = now(); View(it.timeline, now() - it.updated, it.members.size) } }
        override suspend fun hostView(room: String, host: Secret) = call("members") { hosted(room, host).let { HostView(it.members.map(Member::id), it.open) } }
        override suspend fun enqueue(room: String, member: Secret, video: String) = call("enqueue") { room(room).let { it.pending += member(it, member).id to SongRequest(it.nextRequest++, video); Unit } }
        override suspend fun requestSkip(room: String, member: Secret, skip: Skip) = call("skip") {
            val it = room(room)
            member(it, member)
            if (it.timeline?.let(skip::matches) != true) throw RelayError(Failure.Limited)
            it.skip = skip
        }
        override suspend fun skipRequest(room: String, host: Secret) = call("skips") { hosted(room, host).skip }
        override suspend fun requests(room: String, host: Secret) = call("requests") { hosted(room, host).pending.map { it.second } }
        override suspend fun acknowledge(room: String, host: Secret, id: Long) = call("ack") { hosted(room, host).pending.removeAll { it.second.id == id }; Unit }
        override suspend fun listenerId(room: String, member: Secret) = call("self") { member(room(room), member).id }
        override suspend fun setOpen(room: String, host: Secret, open: Boolean) = call("open") { hosted(room, host).open = open }
        override suspend fun rotateInvite(room: String, host: Secret) = call("rotate") { hosted(room, host).let { it.code = "WXYZ"; it.invite = secret(); it.invite } }
        override suspend fun remove(room: String, host: Secret, member: Int) = call("remove") { hosted(room, host).let { it.members.removeAll { m -> m.id == member }; it.code = "WXYZ"; it.invite = secret(); it.invite } }
        override suspend fun close(room: String, host: Secret) = call("close") { hosted(room, host); rooms.remove(room); Unit }
        override suspend fun leave(room: String, member: Secret) = call("leave") { room(room).let { it.members.remove(member(it, member)); Unit } }
    }
}
