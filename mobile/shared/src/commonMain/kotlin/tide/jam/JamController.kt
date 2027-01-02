package tide.jam

import io.ktor.client.HttpClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import tide.data.SessionStore
import tide.model.Account
import tide.model.Track
import tide.player.EngineState
import tide.player.PlayerController
import tide.player.PlayerState
import tide.player.RepeatMode

enum class JamRole { None, Host, Guest }

enum class JamPhase {
    Idle,
    /** The free relay is starting, which can take about a minute. */
    Waking,
    Connecting,
    Live,
    /** The connection was lost and is being retried. */
    Reconnecting,
    /** The Jam is over; leaving brings a guest's own queue back. */
    Ended,
}

data class JamState(
    val role: JamRole = JamRole.None,
    val phase: JamPhase = JamPhase.Idle,
    val status: String = IDLE,
    /** A short answer to the last thing the listener asked for. */
    val notice: String = "",
    /** Host only. Null until there is one, and while it is being replaced. */
    val invite: InviteCode? = null,
    /** Host only: listeners by their number. */
    val listeners: List<Int> = emptyList(),
    val open: Boolean = true,
    /** Guest only: this phone's own number. */
    val number: Int? = null,
    /** Guest only: paused on this phone while the Jam plays on. */
    val held: Boolean = false,
) {
    val active get() = role != JamRole.None

    companion object {
        const val IDLE = "Listen together with friends"
    }
}

/**
 * Jams for the interface: starts, joins and leaves them, and keeps the player in step.
 * Main thread only, and [scope] must run there too.
 *
 * Use [player] everywhere in place of the controller given here: screens, notification, car.
 * While following a host it shows the shared queue and turns "play this" into a song request.
 */
class JamController internal constructor(
    private val inner: PlayerController,
    private val engine: JamEngine,
    private val scope: CoroutineScope,
    account: StateFlow<Account?>?,
    private val titles: Titles,
    private val clock: JamClock,
    private val loopback: Boolean,
    private val connect: (Endpoint) -> Relay,
) {
    /**
     * [http] must be a bare client of its own, never the one holding YouTube's cookies.
     * [inner] must play through [engine].
     */
    constructor(http: HttpClient, inner: PlayerController, engine: JamEngine, scope: CoroutineScope, session: SessionStore?) :
        this(inner, engine, scope, session?.account, PublicTitles(http), SystemJamClock(), false, { HttpRelay(http, it) })

    private val _state = MutableStateFlow(JamState())
    val state: StateFlow<JamState> = _state.asStateFlow()

    private val shared = MutableStateFlow(PlayerState(autoplay = false))
    val player: PlayerController = JamPlayer(SwitchedState(engine.following, inner.state, shared))

    private var session: JamSession? = null
    private var worker: Job? = null
    private var ticker: Job? = null
    private var titling: Job? = null
    private var accepting: Job? = null
    private val nudge = Channel<Unit>(Channel.CONFLATED)

    private var connected = false
    private var over = false
    private var follower: Follower? = null
    private var seen: JamEvent.Seen? = null
    private var roomPlaying = false
    private var tickedAt = 0L
    private var noticedAt = 0L
    private var sleepAt: Long? = null

    private var acceptedRequest = 0L
    private var acceptedSkip = 0L
    private var hostQueue: List<Track>? = null
    private var hostFrom = -1
    private var hostIds = emptyList<String>()

    private val askedTitles = mutableSetOf<String>()
    /** Songs this phone already knows by name. */
    private val known = mutableMapOf<String, Track>()

    init {
        engine.onSkipNext = ::requestSkip
        if (account != null) scope.launch(start = CoroutineStart.UNDISPATCHED) {
            // A new picture is not a new person.
            account.map { it?.run { Triple(index, pageId, handle) } }.distinctUntilChanged().drop(1).collect {
                if (_state.value.active) leave("Jam ended because the local account changed")
            }
        }
    }

    // What the interface can ask for

    /** Shares this phone's queue. [operatorKey] is only for private relays that ask for one, and is not kept. */
    fun start(endpoint: String = SHARED_RELAY, operatorKey: String? = null) {
        if (_state.value.active) return say("Leave the current Jam first")
        val address = endpoint.trim()
        try { Endpoint.parse(address, loopback) } catch (_: BadJam) { return say("Enter a trusted HTTPS Jam server") }
        val first = try {
            hostVideos()
            // After launch the saved song is shown but not loaded, so there is no play to share yet.
            if (engine.target == null) inner.togglePlay()
            timeline() ?: throw BadJam("Press play on a song, then start the Jam")
        } catch (error: BadJam) {
            return say(error.message!!)
        }
        begin(JamRole.Host, "Starting Jam…") { host(address, operatorKey?.ifBlank { null }, first) }
    }

    /** [code] is four letters from the free relay, or a full `tide-jam:v1.` invite. */
    fun join(code: String) {
        if (_state.value.active) return say("Leave the current Jam first")
        if (!isShortCode(code.trim().uppercase())) try { Invite.fromCode(code, loopback) } catch (error: BadJam) { return say(error.message!!) }
        // Stopping the player also clears the sleep timer, which should survive.
        val sleep = inner.state.value.sleepAtEpochMs
        inner.stop()
        engine.follow()
        if (sleep != null) inner.sleepIn(((sleep - clock.wall() + 59_999) / 60_000).toInt().coerceAtLeast(1))
        follower = Follower(engine.plays)
        shared.value = PlayerState(autoplay = false, contextTitle = "Shared Jam")
        begin(JamRole.Guest, "Joining Jam…") { guest(code) }
    }

    fun leave() = leave(if (_state.value.role == JamRole.Guest) "Left Jam · your queue is restored and paused" else "Jam ended · local playback continues")

    fun setOpen(open: Boolean) = control(Admin.Open(open))
    fun replaceInvite() = control(Admin.ReplaceInvite)
    fun removeListener(number: Int) = control(Admin.Remove(number))

    /** Asks the host to add one song. */
    fun requestSong(track: Track) {
        known[track.videoId] = track
        val sent = isVideoId(track.videoId) && live() && session?.enqueue(track.videoId) == true
        notice(if (sent) "Sending song to the shared queue…" else "Wait for the Jam connection or the previous queue requests")
    }

    /** Asks the host to skip the song playing now, for everyone. */
    fun requestSkip() {
        val skip = seen?.takeIf { clock.now() - it.receivedAt < FRESH_MS && it.view.ageMs + clock.now() - it.receivedAt < STALE_MS }
            ?.view?.timeline?.takeIf { !it.loading }?.let { Skip(it.playId, it.queue[it.index]) }
        val sent = skip != null && live() && session?.requestSkip(skip) == true
        notice(if (sent) "Requesting skip for everyone…" else "Wait for a fresh Jam connection before skipping")
    }

    /** Tell Jams when the app comes back to the screen, so a sleeping phone catches up at once. */
    fun onForeground() {
        session?.hurry()
        nudge.trySend(Unit)
    }

    // Life of a Jam

    private fun live() = connected && !over

    private fun say(message: String) { _state.value = _state.value.copy(status = message) }

    private fun notice(message: String) {
        noticedAt = clock.now()
        _state.value = _state.value.copy(notice = message)
        if (over) fadeNotice()
    }

    /** Nothing ticks any more once a Jam is over, so its last notice needs an end of its own. */
    private fun fadeNotice() {
        ticker?.cancel()
        ticker = if (_state.value.notice == "") null else scope.launch {
            delay(NOTICE_MS)
            _state.value = _state.value.copy(notice = "")
        }
    }

    private fun begin(role: JamRole, status: String, work: suspend JamSession.() -> Unit) {
        val before = worker
        lateinit var session: JamSession
        // A cancelled session still finishes its last request; its words are for nobody.
        session = JamSession(connect, clock, loopback) { if (this.session === session) onEvent(it) }
        this.session = session
        engine.inJam = true
        connected = false
        over = false
        tickedAt = clock.wall()
        _state.value = JamState(role, JamPhase.Connecting, status)
        worker = scope.launch {
            before?.join() // The last Jam is still saying goodbye to its relay.
            session.work()
        }
        ticker = scope.launch {
            launch { (if (role == JamRole.Guest) engine.heard else inner.state).collect { nudge.trySend(Unit) } }
            while (true) {
                tick()
                withTimeoutOrNull(TICK_MS) { nudge.receive() }
            }
        }
    }

    private fun leave(message: String) {
        val role = _state.value.role
        if (role == JamRole.None) return
        worker?.cancel()
        ticker?.cancel()
        titling?.cancel()
        accepting?.cancel()
        titling = null
        accepting = null
        session = null
        follower = null
        seen = null
        sleepAt = null
        roomPlaying = false
        connected = false
        over = false
        acceptedRequest = 0
        acceptedSkip = 0
        hostQueue = null
        askedTitles.clear()
        known.clear()
        engine.unfollow()
        engine.inJam = false
        _state.value = JamState(status = message)
    }

    private fun control(command: Admin) {
        if (_state.value.role != JamRole.Host || !live()) return
        val sent = session?.admin(command) == true
        say(if (sent) "Updating room…" else "Wait for the previous room change, then try again")
        if (sent && command !is Admin.Open) _state.value = _state.value.copy(invite = null)
    }

    private fun onEvent(event: JamEvent) {
        when (event) {
            JamEvent.Waking -> _state.value = _state.value.copy(phase = JamPhase.Waking, status = "Starting the free Jam server; this can take about a minute")
            is JamEvent.Notice -> notice(event.message)
            is JamEvent.Hosting -> onHosting(event)
            is JamEvent.Seen -> {
                connected = true
                seen = event
                _state.value = _state.value.copy(number = event.listener)
                nudge.trySend(Unit)
            }
            is JamEvent.Problem -> when {
                event.terminal && !connected -> leave(event.message)
                event.terminal -> finish(event.message)
                else -> _state.value = _state.value.copy(status = event.message, phase = if (event.lostConnection) JamPhase.Reconnecting else _state.value.phase)
            }
        }
    }

    /** Over, but not yet left: a guest's screen keeps saying why the music stopped. */
    private fun finish(message: String) {
        over = true
        roomPlaying = false
        _state.value = _state.value.copy(phase = JamPhase.Ended, status = message, invite = null, listeners = emptyList(), held = false)
        if (_state.value.role == JamRole.Guest) {
            follower?.disconnect()
            engine.release()
            engine.pauseShared()
            show()
        }
        // This can end the very tick that got here, which has nothing left to do.
        fadeNotice()
    }

    private fun tick() {
        if (over) return
        val wall = clock.wall()
        // What was heard before the phone slept says nothing about now.
        if (wall - tickedAt > SLEPT_MS) seen = null
        tickedAt = wall
        if (_state.value.notice != "" && clock.now() - noticedAt > NOTICE_MS) _state.value = _state.value.copy(notice = "")
        if (_state.value.role == JamRole.Guest) {
            val sleep = inner.state.value.sleepAtEpochMs
            val due = sleepAt
            if (sleep == null && due != null && wall >= due - 1_000) return leave("Sleep timer ended · left the Jam")
            sleepAt = sleep
        }
        if (_state.value.role == JamRole.Host) lead() else follow()
    }

    // Host

    private fun lead() {
        try {
            timeline()?.let { session?.publish(it) }
        } catch (_: BadJam) {
            leave("Jam ended · the host queue must contain YouTube tracks")
        }
    }

    /** The current song onwards. Kept between ticks: a queue can hold 2,000 songs. */
    private fun hostVideos(): List<String> {
        val now = inner.state.value
        if (now.current == null) throw BadJam("Play a song before hosting")
        if (now.queue !== hostQueue || now.index != hostFrom) {
            val ids = now.queue.subList(now.index, minOf(now.queue.size, now.index + MAX_QUEUE)).map { it.videoId }
            if (!ids.all(::isVideoId)) throw BadJam("Jams share YouTube tracks only")
            if (ids != hostIds) hostIds = ids
            hostQueue = now.queue
            hostFrom = now.index
        }
        return hostIds
    }

    /** Null while the queue and the engine are on different songs, which lasts a moment at each change. */
    private fun timeline(): Timeline? {
        val ids = hostVideos()
        if (engine.target != ids.first()) return null
        val sound = engine.heard.value
        val here = sound.videoId == ids.first()
        val failed = engine.failed
        return Timeline(
            revision = 1,
            playId = engine.plays,
            queue = ids,
            index = 0,
            positionMs = if (here) sound.positionAt(clock.wall()) else 0,
            paused = (here && !sound.playing) || failed,
            loading = !here || sound.buffering || failed,
        ).validate()
    }

    private fun onHosting(event: JamEvent.Hosting) {
        connected = true
        accept(event.requests)
        event.skip?.let {
            val now = inner.state.value
            // With nothing to skip to, the request stays open: a guest may add a song and ask again.
            val next = now.index < now.queue.lastIndex || now.repeat == RepeatMode.All || now.autoplay
            if (it.playId != acceptedSkip && next && timelineOrNull()?.let(it::matches) == true) {
                acceptedSkip = it.playId
                inner.next()
            }
        }
        val count = event.members.size
        _state.value = _state.value.copy(
            phase = JamPhase.Live,
            status = "Hosting · $count ${if (count == 1) "listener" else "listeners"}${if (event.open) "" else " · room locked"}",
            invite = event.code,
            listeners = event.members,
            open = event.open,
        )
    }

    private fun timelineOrNull() = try { timeline() } catch (_: BadJam) { null }

    private fun accept(requests: List<SongRequest>) {
        if (requests.isEmpty() || accepting?.isActive == true) return
        accepting = scope.launch {
            for (request in requests) {
                if (request.id > acceptedRequest) {
                    val now = inner.state.value
                    // No room: leave it pending rather than drop it silently.
                    if (now.queue.size - now.index.coerceAtLeast(0) >= MAX_QUEUE) break
                    val track = now.queue.firstOrNull { it.videoId == request.video }?.copy(setVideoId = null)
                        ?: unnamed(request.video, "Jam request").let { it.copy(title = titles.title(request.video) ?: it.title) }
                    acceptedRequest = request.id
                    inner.addToQueue(listOf(track))
                }
                session?.admin(Admin.Acknowledge(request.id))
            }
        }
    }

    // Guest

    private fun follow() {
        val last = seen ?: return
        val follower = follower ?: return
        val now = clock.now()
        engine.observe(now)
        val waited = now - last.receivedAt
        if (waited >= FRESH_MS) {
            roomPlaying = false
            if (!engine.local(clock.wall()).paused) engine.pauseShared()
            _state.value = _state.value.copy(phase = JamPhase.Reconnecting, status = "Jam connection interrupted · paused while reconnecting", held = engine.held)
            return show()
        }
        val view = last.view.copy(ageMs = last.view.ageMs + waited)
        val local = engine.local(clock.wall())
        val fresh = follower.accepts(view, last.rttMs)
        val actions = try { follower.decide(view, last.rttMs, local, now) } catch (_: BadJam) {
            return finish("Invalid Jam state · playback paused")
        }
        val timeline = view.timeline?.takeIf { fresh }
        if (timeline != null) adopt(timeline)
        for (action in actions) when (action) {
            is Action.Load -> engine.loadShared(shared.value.current ?: unnamed(action.video, "Jam"), action.generation)
            is Action.Pause -> if (action.on) engine.pauseShared() else engine.playShared(now)
            is Action.Seek -> engine.seekShared(action.ms)
        }
        // One song this phone cannot play is not the end of the Jam. Wait for the host's next.
        if (engine.failed && !engine.local(clock.wall()).paused) engine.pauseShared()
        roomPlaying = timeline != null && !timeline.paused && !engine.failed
        _state.value = _state.value.copy(
            phase = JamPhase.Live,
            held = engine.held,
            status = when {
                timeline == null -> "Waiting for the host"
                engine.failed -> "This song is unavailable here. Waiting for the host's next song…"
                engine.held -> "Paused on this phone. Press play to catch up"
                timeline.loading -> "Host is buffering · waiting together"
                !local.ready || actions.any { it is Action.Load } -> "Loading the host's song…"
                timeline.paused -> "The host paused the music"
                else -> "Following the host"
            },
        )
        show()
        nameSongs()
    }

    private fun adopt(timeline: Timeline) {
        val now = shared.value
        if (now.index == timeline.index && now.queue.size == timeline.queue.size && now.queue.indices.all { now.queue[it].videoId == timeline.queue[it] }) return
        val here = HashMap<String, Track>()
        inner.state.value.queue.forEach { here[it.videoId] = it.copy(setVideoId = null, recommended = false, suggested = false) }
        here += known
        now.queue.forEach { here[it.videoId] = it }
        shared.value = now.copy(queue = timeline.queue.map { here[it] ?: unnamed(it, "Jam") }, index = timeline.index)
    }

    /** The room's state as a player: playing even while this phone is still loading the song. */
    private fun show() {
        val track = shared.value.current ?: return
        val sound = engine.heard.value.takeIf { it.videoId == track.videoId } ?: EngineState(track.videoId, positionAtEpochMs = clock.wall())
        val playing = roomPlaying && !engine.held
        shared.value = shared.value.copy(
            engine = sound.copy(
                playing = playing,
                buffering = sound.buffering || (playing && !sound.playing),
                durationMs = if (sound.durationMs > 0) sound.durationMs else (track.durationSeconds ?: 0) * 1000L,
            ),
            sleepAtEpochMs = inner.state.value.sleepAtEpochMs,
        )
    }

    /** One title at a time, for the song playing and the next five. */
    private fun nameSongs() {
        if (titling?.isActive == true) return
        val now = shared.value
        val near = now.queue.subList(now.index.coerceAtLeast(0), minOf(now.queue.size, now.index.coerceAtLeast(0) + 6))
        if (askedTitles.size >= 128) askedTitles.retainAll(near.mapTo(HashSet()) { it.videoId })
        val track = near.firstOrNull { it.title.startsWith(UNNAMED) && it.videoId !in askedTitles } ?: return
        askedTitles += track.videoId
        titling = scope.launch {
            val title = titles.title(track.videoId) ?: return@launch
            shared.value = shared.value.copy(queue = shared.value.queue.map {
                if (it.videoId == track.videoId && it.title.startsWith(UNNAMED)) it.copy(title = title) else it
            })
        }
    }

    /** Artwork comes from the checked id, never from an address a peer sent. */
    private fun unnamed(videoId: String, artist: String) =
        Track(videoId, "$UNNAMED$videoId", artist, artworkUrl = "https://i.ytimg.com/vi/$videoId/hqdefault.jpg")

    /** The app's player. Everything reaches the real one, except while this phone follows a host. */
    private inner class JamPlayer(override val state: StateFlow<PlayerState>) : PlayerController {
        private inline fun own(reason: String = "The host controls playback", act: PlayerController.() -> Unit) {
            if (engine.following.value) notice(reason) else inner.act()
        }

        private fun suggest(tracks: List<Track>) {
            if (tracks.size == 1) requestSong(tracks.single()) else notice("Add one song at a time to a shared queue")
        }

        override fun play(tracks: List<Track>, startIndex: Int, contextTitle: String, playlistId: String?, shuffle: Boolean) {
            if (!engine.following.value) inner.play(tracks, startIndex, contextTitle, playlistId, shuffle)
            else if (shuffle) suggest(tracks)
            else tracks.getOrNull(startIndex)?.let(::requestSong)
        }

        override fun playNext(tracks: List<Track>) = if (engine.following.value) suggest(tracks) else inner.playNext(tracks)
        override fun addToQueue(tracks: List<Track>) = if (engine.following.value) suggest(tracks) else inner.addToQueue(tracks)
        /** A guest's own playlist has nothing to add to the host's queue. */
        override fun extend(tracks: List<Track>) { if (!engine.following.value) inner.extend(tracks) }
        override fun playRadio(seed: Track) = own("Radio is off while you follow a Jam") { playRadio(seed) }
        override fun jumpTo(index: Int) = own { jumpTo(index) }
        override fun move(from: Int, to: Int) = own { move(from, to) }
        override fun removeAt(index: Int) = own { removeAt(index) }
        override fun clearUpcoming() = own { clearUpcoming() }
        override fun previous() = own { previous() }
        override fun seekTo(ms: Long) = own { seekTo(ms) }
        override fun setShuffle(on: Boolean) = own { setShuffle(on) }
        override fun setSmartShuffle(on: Boolean) = own { setSmartShuffle(on) }
        override fun keepSuggestion(index: Int, keep: Boolean) = own { keepSuggestion(index, keep) }
        override fun setRepeat(mode: RepeatMode) = own { setRepeat(mode) }
        override fun setAutoplay(on: Boolean) = own { setAutoplay(on) }
        override fun sleepAfterTrack(on: Boolean) = own { sleepAfterTrack(on) }
        override fun sleepIn(minutes: Int?) = inner.sleepIn(minutes)

        override fun next() = if (engine.following.value) requestSkip() else inner.next()

        /** A phone must be able to fall silent at once. It catches up when play is pressed again. */
        override fun togglePlay() {
            if (!engine.following.value) return inner.togglePlay()
            when {
                engine.held -> engine.release()
                roomPlaying -> engine.hold()
                else -> return notice("The host has paused, or is still loading")
            }
            tick()
        }

        override fun stop() = if (engine.following.value) leave() else inner.stop()
    }

    private companion object {
        const val TICK_MS = 200L
        /** Without word for this long, a guest pauses. */
        const val FRESH_MS = 3_000L
        const val NOTICE_MS = 6_000L
        const val UNNAMED = "YouTube track · "
    }
}
