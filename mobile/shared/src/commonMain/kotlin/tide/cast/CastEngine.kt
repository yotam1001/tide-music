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
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okio.ByteString.Companion.encodeUtf8
import tide.data.MusicError
import tide.data.isArtwork
import tide.model.Track
import tide.player.AudioEngine
import tide.player.AudioSettings
import tide.player.EngineEvent
import tide.player.EngineState

/**
 * Plays on a Cast device instead of the phone. The device fetches, decodes and sounds; this tells it what, and keeps
 * track. It also holds the next song, so that one follows the other even while the phone sleeps.
 *
 * Crossfade, the equalizer, even volume and skipped silence are the phone's own doing and don't reach the device.
 * Single-threaded, like [scope].
 */
internal class CastEngine(
    private val songs: CastSongs,
    private val scope: CoroutineScope,
    private val clock: () -> Long,
    /** Which way a song took, never which song or from where. */
    private val log: (String) -> Unit = {},
) : AudioEngine {
    /** How a device gets a song, in the order they are tried. */
    private enum class Way { Direct, Phone, Fresh }

    private class Song(val track: Track) {
        /** The address the device knows it by. */
        var content: String? = null
        /** Recognises that address where only its [mark] was kept. */
        var mark: String? = null
        fun isAt(address: String) = content == address || content == null && mark != null && mark == markOf(address)
        val given get() = content != null || mark != null
        var item: Int? = null
        var way: Way? = null
        var type = "audio/mp4"
        var offer: CastServer.Offer? = null
        var server: CastServer? = null
        var lengthMs: Long? = null
        /** The device wouldn't take it straight from YouTube. */
        var turnedAway = false
        /** From here on it has proved that it plays, and may fail again from the beginning. */
        var trustedAt = 0L
    }

    private val _state = MutableStateFlow(EngineState())
    override val state: StateFlow<EngineState> = _state.asStateFlow()
    private val _events = MutableSharedFlow<EngineEvent>(extraBufferCapacity = 64)
    override val events: Flow<EngineEvent> = _events.asSharedFlow()

    /** Another app, or another phone, put its own music on. */
    var onTaken: () -> Unit = {}
    /** The device has the next song as well. */
    var onGiven: () -> Unit = {}

    private var session: CastSession? = null
    private var settings = AudioSettings()
    private var current: Song? = null
    private var next: Song? = null
    /** What the device may still hold after the queue changed its mind. */
    private val leftovers = mutableListOf<Song>()
    private var wanted = false
    private var buffering = false
    private var atMs = 0L
    private var atEpochMs = 0L
    private var rate = 1f
    private var canRate = false
    /** The device's name for what it plays. Null while nothing of ours is loaded there. */
    private var media: Int? = null
    private var loading: Job? = null
    private var following: Job? = null
    private var ticker: Job? = null
    private var watching: Job? = null
    /** Commands on their way. Until they are answered, what the device says may be older than them. */
    private var pending = 0
    /** The last thing the device said about its player. */
    private var heard: JsonObject? = null
    /** Something was asked for while the connection was gone. */
    private var unsaid = false
    private var askedRate = 1f
    /** The direct way was refused once, so it isn't tried again on this network. */
    private var refused = false

    // A device

    /** Goes on with the same song when one was playing on another device. */
    fun attach(session: CastSession) {
        connect(session)
        refused = false
        media = null
        val song = current ?: return
        val following = next
        next = null
        begin(Song(song.track), positionMs())
        if (following != null) setNext(following.track)
    }

    private fun connect(session: CastSession) {
        this.session = session
        pending = 0
        heard = null
        unsaid = false
        session.onMedia = { if (this.session === session) hear(it) }
        session.onBack = { if (this.session === session) onBack() }
        watching?.cancel()
        watching = scope.launch { session.connected.collect { publish() } }
    }

    fun detach() {
        clear()
        session = null
        watching?.cancel()
        publish()
    }

    /** What to remember, to find the music again after Tide was closed. */
    fun saved(): List<SavedCastSong> = listOfNotNull(current, next).mapNotNull { song -> (song.content?.let(::markOf) ?: song.mark)?.let { SavedCastSong(song.track, it) } }

    /** Takes over what still plays there from before. Null when that is none of [songs]. */
    suspend fun adopt(session: CastSession, songs: List<SavedCastSong>): Track? {
        val status = session.media("GET_STATUS")?.children("status")?.firstOrNull() ?: return null
        val content = status.child("media")?.text("contentId") ?: return null
        val known = songs.firstOrNull { it.mark == markOf(content) }
        if (known == null || status.text("playerState") == "IDLE") return null
        fun song(saved: SavedCastSong) = Song(saved.track).apply { mark = saved.mark; way = Way.Phone }
        connect(session)
        current = song(known).apply { this.content = content; item = status.int("currentItemId") }
        next = songs.getOrNull(songs.indexOf(known) + 1)?.let(::song)
        media = status.int("mediaSessionId")
        apply(status)
        return known.track
    }

    // Transport

    override fun load(track: Track, startAtMs: Long, play: Boolean) {
        next = null
        wanted = play
        begin(Song(track), startAtMs)
    }

    private fun begin(song: Song, startAtMs: Long) {
        following?.cancel()
        // A new song ends the device's own queue.
        leftovers.clear()
        current?.let(::withdraw)
        current = song
        settle(startAtMs)
        start(song)
    }

    override fun setNext(track: Track?) {
        if (track?.videoId == next?.track?.videoId) return
        next?.takeIf { it.given }?.let(leftovers::add)
        next = track?.let(::Song)
        follow()
    }

    override fun play() {
        val song = current ?: return
        settle(positionMs())
        wanted = true
        when {
            loading != null -> Unit
            // It had ended, failed or was stopped on the device.
            media == null -> { song.way = null; return start(song) }
            else -> command("PLAY")
        }
        publish()
    }

    override fun pause() {
        if (current == null) return
        settle(positionMs())
        wanted = false
        if (loading == null && media != null) command("PAUSE")
        publish()
    }

    override fun seekTo(ms: Long) {
        val song = current ?: return
        settle(ms.coerceIn(0, lengthMs().takeIf { it > 0 } ?: Long.MAX_VALUE))
        if (loading != null) { song.way = null; return start(song) }
        if (media != null) {
            buffering = wanted
            command("SEEK") { put("currentTime", atMs / 1000.0); put("resumeState", if (wanted) "PLAYBACK_START" else "PLAYBACK_PAUSE") }
        }
        publish()
    }

    override fun stop() {
        clear()
        publish()
    }

    private fun clear() {
        loading?.cancel(); loading = null
        following?.cancel()
        ticker?.cancel()
        val session = session
        val playing = media
        if (session != null && playing != null) scope.launch { session.media("STOP") { put("mediaSessionId", playing) } }
        listOfNotNull(current, next).forEach(::withdraw)
        leftovers.forEach(::withdraw)
        leftovers.clear()
        current = null
        next = null
        media = null
        wanted = false
        buffering = false
    }

    override fun apply(settings: AudioSettings) {
        this.settings = settings
        keepSpeed()
    }

    private fun keepSpeed() {
        if (media == null || loading != null || !canRate || askedRate == settings.speed) return
        askedRate = settings.speed
        command("SET_PLAYBACK_RATE") { put("playbackRate", askedRate) }
    }

    // Giving songs to the device

    /** Offers the song one way after the other until the device takes it. */
    private fun start(song: Song) {
        loading?.cancel()
        media = null
        buffering = true
        launchKept({ loading = it }) {
            val session = session ?: return@launchKept
            while (true) {
                val content = try { prepare(song) } catch (error: MusicError) { return@launchKept fail(song, error) }
                    ?: return@launchKept fail(song, song.offer?.trouble?.value ?: MusicError.Unavailable("${session.device.name} couldn't play it"))
                val playing = wanted
                val answer = session.media("LOAD", LOAD_MS) {
                    put("autoplay", playing)
                    put("currentTime", atMs / 1000.0)
                    describe(song, content)
                }
                // Lost on the way. It starts again when the connection is back.
                if (!session.connected.value) { loading = null; return@launchKept }
                val status = answer?.children("status")?.firstOrNull()
                if (answer?.text("type") != "MEDIA_STATUS" || status == null || status.text("idleReason") == "ERROR") {
                    if (song.way == Way.Direct) song.turnedAway = true
                    continue
                }
                if (song.turnedAway) refused = true
                loading = null
                media = status.int("mediaSessionId")
                song.item = status.int("currentItemId")
                song.trustedAt = atMs + 10_000
                askedRate = 1f
                if (status.text("playerState") != "IDLE") apply(status)
                // What it said since then is newer.
                heard?.takeIf { it !== status && it.int("mediaSessionId") == media }?.let(::apply)
                if (song !== current || media == null) return@launchKept
                if (wanted != playing) command(if (wanted) "PLAY" else "PAUSE")
                follow()
                return@launchKept
            }
        }
        publish()
    }

    /** The address for the next way that hasn't been tried, or null when there is none left. */
    private suspend fun prepare(song: Song): String? {
        val session = session ?: return null
        val way = when (song.way) { null -> if (refused) Way.Phone else Way.Direct; Way.Direct -> Way.Phone; Way.Phone -> Way.Fresh; Way.Fresh -> return null }
        val found = songs.find(song.track, fresh = way == Way.Fresh)
        withdraw(song)
        song.way = if (way == Way.Direct && found.direct == null) Way.Phone else way
        song.type = found.type
        song.lengthMs = found.durationMs
        song.server = session.server
        return if (song.way == Way.Direct) {
            log("the device fetches the song itself")
            found.direct
        } else {
            val server = session.server ?: return null
            log("the device fetches the song from this phone, port ${server.number}")
            val (url, offer) = server.offer(found)
            song.offer = offer
            url
        }.also { song.content = it }
    }

    private fun withdraw(song: Song) {
        if (song.offer != null) song.content?.let { song.server?.withdraw(it) }
        song.content = null
        song.mark = null
        song.item = null
    }

    private fun JsonObjectBuilder.describe(song: Song, content: String) = putJsonObject("media") {
        put("contentId", content)
        put("contentType", song.type)
        put("streamType", "BUFFERED")
        lengthMs(song).takeIf { it > 0 }?.let { put("duration", it / 1000.0) }
        putJsonObject("metadata") {
            put("metadataType", 3)
            put("title", song.track.title)
            put("artist", song.track.artist)
            if (song.track.album.isNotEmpty()) put("albumName", song.track.album)
            // Public addresses of covers only.
            song.track.artworkUrl?.takeIf(::isArtwork)?.let { url -> putJsonArray("images") { addJsonObject { put("url", url) } } }
        }
    }

    /** Puts the next song behind this one on the device, and takes away what no longer follows. */
    private fun follow() {
        following?.cancel()
        if (session == null || media == null || loading != null) return
        launchKept({ following = it }) {
            val session = session ?: return@launchKept
            val playing = media ?: return@launchKept
            if (leftovers.isNotEmpty()) {
                // The answer is heard by learn().
                if (leftovers.any { it.item == null }) session.media("GET_STATUS")
                val ids = leftovers.mapNotNull { it.item }
                if (ids.isNotEmpty()) session.media("QUEUE_REMOVE") { put("mediaSessionId", playing); putJsonArray("itemIds") { ids.forEach { add(it) } } }
                leftovers.removeAll { song -> (song.item in ids).also { if (it) withdraw(song) } }
            }
            val song = next ?: return@launchKept
            if (song.given) return@launchKept
            // Songs skipped past are not worth it.
            delay(SETTLED_MS)
            // A failure explains itself when its turn comes.
            val content = try { prepare(song) } catch (_: MusicError) { song.way = null; null } ?: return@launchKept
            val answer = session.media("QUEUE_INSERT") {
                put("mediaSessionId", playing)
                putJsonArray("items") { addJsonObject { put("autoplay", true); put("preloadTime", 20); describe(song, content) } }
            }
            // Without a queue on the device the song is loaded when this one is over.
            if (answer?.text("type") != "MEDIA_STATUS" && session.connected.value && song === next) { withdraw(song); song.way = null }
            onGiven()
        }
    }

    // Listening to the device

    private fun command(type: String, more: JsonObjectBuilder.() -> Unit = {}) {
        val session = session ?: return
        val playing = media ?: return
        if (!session.connected.value) { unsaid = true; return }
        pending++
        scope.launch {
            val answer = session.media(type) { put("mediaSessionId", playing); more() }
            if (session !== this@CastEngine.session) return@launch
            pending--
            if (pending > 0 || loading != null) return@launch
            if (answer?.text("type") == "MEDIA_STATUS") heard?.let(::apply) else refresh()
        }
    }

    /** Asks how things are. The answer comes in like everything else the device says. */
    private fun refresh() {
        val session = session ?: return
        scope.launch { session.media("GET_STATUS") }
    }

    private fun hear(message: JsonObject) {
        if (message.text("type") != "MEDIA_STATUS") return
        val status = message.children("status").firstOrNull()
        if (status == null) { if (loading == null && pending == 0 && media != null) emptied(); return }
        heard = status
        if (loading == null && pending == 0) apply(status)
    }

    private fun apply(status: JsonObject) {
        val content = status.child("media")?.text("contentId")
        val item = status.int("currentItemId")
        val player = status.text("playerState")
        learn(status)
        val song = current
        if (song == null || media == null) {
            if (content != null && player == "PLAYING" && (listOfNotNull(song, next) + leftovers).none { it.isAt(content) }) onTaken()
            return
        }
        val following = next
        var arrived: Song? = null
        when {
            item != null && item == song.item -> Unit
            content != null && song.isAt(content) && (item == null || song.item == null) -> Unit
            following != null && (content != null && following.isAt(content) || content == null && item != null && item == following.item) -> {
                arrived = following
                arrive(following, item)
            }
            // The queue changed just as the device was moving on.
            content != null && leftovers.any { it.isAt(content) } -> return finished()
            content == null -> Unit
            else -> return onTaken()
        }
        val now = current ?: return
        media = status.int("mediaSessionId") ?: media
        if (now.lengthMs == null) status.child("media")?.number("duration")?.takeIf { it > 0 }?.let { now.lengthMs = (it * 1000).toLong() }
        status.number("playbackRate")?.toFloat()?.takeIf { it > 0 }?.let { rate = it }
        status.int("supportedMediaCommands")?.let { canRate = it and RATE != 0 }
        if (player != "IDLE") status.number("currentTime")?.let { settle((it * 1000).toLong()) }
        when (player) {
            "PLAYING" -> { wanted = true; buffering = false }
            // Also when somebody paused it on the device.
            "PAUSED" -> { wanted = false; buffering = false }
            "BUFFERING", "LOADING" -> buffering = true
        }
        publish()
        if (arrived != null) _events.tryEmit(EngineEvent.AdvancedToNext(arrived.track.videoId))
        if (player == "IDLE" && now === current) when (status.text("idleReason")) {
            "FINISHED" -> if (status.int("loadingItemId") == null) finished()
            "ERROR" -> broken(now)
            "CANCELLED" -> cancelled()
        } else keepSpeed()
    }

    /** Finds out under which number the device keeps the songs in its queue. */
    private fun learn(status: JsonObject) {
        for (entry in status.children("items")) {
            val item = entry.int("itemId") ?: continue
            val content = entry.child("media")?.text("contentId") ?: continue
            if (item == current?.item) continue
            (listOfNotNull(next) + leftovers).firstOrNull { it.isAt(content) && (it.item == null || it.item == item) }?.item = item
        }
    }

    private fun arrive(song: Song, item: Int?) {
        current?.let(::withdraw)
        current = song
        next = null
        song.item = item
        song.trustedAt = 10_000
        askedRate = 1f
        rate = 1f
        settle(0)
        buffering = true
    }

    private fun finished() {
        val following = next
        if (following != null) {
            next = null
            wanted = true
            begin(Song(following.track), 0)
            _events.tryEmit(EngineEvent.AdvancedToNext(following.track.videoId))
            return
        }
        val song = current ?: return
        settle(lengthMs())
        wanted = false
        buffering = false
        media = null
        publish()
        _events.tryEmit(EngineEvent.Ended(song.track.videoId))
    }

    /** Somebody stopped it on the device. Play starts it again where it was. */
    private fun cancelled() {
        settle(positionMs())
        wanted = false
        buffering = false
        media = null
        publish()
    }

    /** The device has nothing loaded any more, and didn't say why: this phone may have been away. */
    private fun emptied() {
        val left = lengthMs() - positionMs()
        if (left > 3_000) return cancelled()
        // Its own queue went on without the phone hearing of it, and that song is over too.
        val following = next
        if (following != null && following.given && -overdueMs() > lengthMs(following)) {
            arrive(following, null)
            publish()
            _events.tryEmit(EngineEvent.AdvancedToNext(following.track.videoId))
            if (current !== following) return
        }
        finished()
    }

    private fun broken(song: Song) {
        // It had played for a while, so this is a new trouble, such as an address that became too old.
        if (positionMs() >= song.trustedAt) song.way = null
        settle(positionMs())
        start(song)
    }

    private fun fail(song: Song, error: MusicError) {
        val missed = wanted
        loading = null
        media = null
        wanted = false
        buffering = false
        publish()
        _events.tryEmit(EngineEvent.Failed(song.track.videoId, error, missed))
    }

    private fun onBack() {
        val session = session ?: return
        val song = current ?: return
        if (media == null) {
            if (buffering) { song.way = null; start(song) }
            return
        }
        // The phone has another address now, and the device would look for the next song at the old one.
        val lost = next?.takeIf { it.offer != null && it.server !== session.server }
        val asked = wanted
        val said = !unsaid
        unsaid = false
        pending = 0
        scope.launch {
            session.media("GET_STATUS")
            if (session !== this@CastEngine.session) return@launch
            if (!said && media != null && wanted != asked) command(if (asked) "PLAY" else "PAUSE")
            if (lost != null && lost === next) { leftovers += lost; next = Song(lost.track) }
            follow()
        }
    }

    // Reporting

    private fun settle(ms: Long) {
        atMs = ms.coerceAtLeast(0)
        atEpochMs = clock()
    }

    private fun movedMs() = if (wanted && !buffering) ((clock() - atEpochMs).coerceAtLeast(0) * rate).toLong() else 0
    private fun positionMs(): Long = (atMs + movedMs()).let { at -> lengthMs().let { if (it > 0) at.coerceAtMost(it) else at } }
    /** How long the song is still going to take, or how long ago it must have ended when negative. */
    private fun overdueMs() = lengthMs() - atMs - movedMs()
    private fun lengthMs(song: Song? = current): Long = song?.let { it.lengthMs ?: it.track.durationSeconds?.times(1000L) } ?: 0

    private fun publish() {
        val song = current
        val there = session?.connected?.value == true
        _state.value = if (song == null) EngineState()
        else EngineState(song.track.videoId, wanted, wanted && !there || buffering, positionMs(), clock(), lengthMs())
        if (song != null && wanted && ticker?.isActive != true) launchKept({ ticker = it }) {
            var rested = 0L
            while (wanted && current != null) {
                // Whoever shows the position counts on by itself, at the speed that was asked for.
                val rest = if (rate == settings.speed) 4_000L else 1_000L
                delay(rest)
                if (!wanted || current == null) break
                publish()
                rested += rest
                if (rested >= LOOK_MS && loading == null) { rested = 0; refresh() }
            }
        }
    }

    /** Stores the job before it runs: it may start at once and look for itself. */
    private fun launchKept(keep: (Job) -> Unit, work: suspend CoroutineScope.() -> Unit) {
        val job = scope.launch(start = CoroutineStart.LAZY, block = work)
        keep(job)
        job.start()
    }

    private companion object {
        /** Until the first sound is there. A sleepy device on a slow network needs long. */
        const val LOAD_MS = 30_000L
        const val SETTLED_MS = 2_000L
        /** How often the device is asked where it is, in case the two clocks drift apart. */
        const val LOOK_MS = 20_000L
        /** The bit that says the player can change its speed. */
        const val RATE = 8192
    }
}

/** A song a device was given, and how to recognise its address, which itself is never saved. */
@Serializable
internal class SavedCastSong(val track: Track, val mark: String)

private fun markOf(address: String) = address.encodeUtf8().sha256().hex()
