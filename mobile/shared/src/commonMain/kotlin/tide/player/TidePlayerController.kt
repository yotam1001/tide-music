package tide.player

import kotlin.random.Random
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import tide.SettingsStore
import tide.data.MusicError
import tide.data.MusicService
import tide.model.Track

/**
 * The queue and everything that decides what plays next.
 *
 * Single-threaded: call it, and run [scope], on the main thread. The engine is told the following
 * song after every change, so it can join the two; [syncNext] is the only place that does so.
 *
 * `play(shuffle = true)` with `startIndex = 0` starts on a random song; with another index it starts
 * there and shuffles the rest.
 *
 * [online] says when the connection is lost and when it is back. Music that an outage stopped then
 * goes on by itself, once, unless the listener did something since, it took more than a few minutes,
 * or [mayResume] says no, as when another app plays by then.
 */
class TidePlayerController(
    private val engine: AudioEngine,
    private val music: MusicService,
    private val settings: SettingsStore,
    private val storage: QueueStorage,
    private val scope: CoroutineScope,
    private val clock: () -> Long,
    private val random: Random = Random.Default,
    online: Flow<Boolean> = emptyFlow(),
    private val mayResume: () -> Boolean = { true },
) : PlayerController {
    /** A place in the queue. The same song can hold several. */
    private class Entry(val id: Long, val track: Track, val part: LongRange? = null) { val begins get() = part?.first ?: 0L }

    private var nextId = 0L
    private var queue = emptyList<Entry>()
    /** The order before shuffling; null while not shuffled. */
    private var unshuffled: List<Entry>? = null
    private var index = -1
    private var repeat = RepeatMode.Off
    private var autoplay = settings.settings.value.autoplay
    private var contextTitle = ""
    private var contextPlaylistId: String? = null
    private var error: String? = null

    /** Where to start when play is pressed. Null once the engine has the current song. */
    private var parkedAt: Long? = null
    /** The queue ran out and more songs are on their way. */
    private var waiting = false
    /** What the engine was last told to play next. */
    private var prepared: Entry? = null
    private var startedAt = 0L
    private var failures = 0
    private var connected = false
    /** When an outage stopped music that was wanted. Null again once anything else happens. */
    private var cutOffAt: Long? = null
    /** It already went on by itself, and has not really played since. */
    private var resumedAlone = false

    /** Changes with every new queue; answers for an older one are dropped. */
    private var generation = 0
    private var moreJob: Job? = null
    private var attempts = 0
    private var radioSeed: Track? = null
    /** Songs played or offered since the app started, so Autoplay does not circle back. */
    private val heard = LinkedHashSet<String>()

    private var sleepJob: Job? = null
    private var sleepAt: Long? = null
    private var sleepAfterTrack = false
    /** Two reasons to be quieter than usual: falling asleep, and the edges of a part. */
    private var sleepLevel = 1f
    private var partLevel = 1f
    private var partJob: Job? = null

    private var savedQueue: List<Any?>? = null
    private var savedPosition: SavedPosition? = null
    private var savedAt = 0L
    private var wasPlaying = false

    private val current: Entry? get() = queue.getOrNull(index)
    private val _state = MutableStateFlow(PlayerState(autoplay = autoplay))
    override val state: StateFlow<PlayerState> = _state.asStateFlow()

    init {
        restore()
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            var audio: AudioSettings? = null
            settings.settings.collect {
                if (it.audio != audio) engine.apply(it.audio)
                audio = it.audio
                adoptAutoplay(it.autoplay)
            }
        }
        scope.launch(start = CoroutineStart.UNDISPATCHED) { engine.events.collect(::onEvent) }
        scope.launch(start = CoroutineStart.UNDISPATCHED) { engine.state.collect(::onEngine) }
        scope.launch(start = CoroutineStart.UNDISPATCHED) { online.collect { connected = it; if (it) onConnection() } }
    }

    // Queue

    override fun play(tracks: List<Track>, startIndex: Int, contextTitle: String, playlistId: String?, shuffle: Boolean) {
        if (tracks.isEmpty()) return
        newQueue(contextTitle, playlistId)
        queue = tracks.map(::entry)
        index = startIndex.coerceIn(queue.indices)
        if (shuffle) {
            if (startIndex <= 0) index = random.nextInt(queue.size)
            shuffleAroundCurrent()
        }
        load(index)
        commit()
    }

    override fun playParts(parts: List<Part>, startIndex: Int, contextTitle: String) {
        if (parts.isEmpty()) return
        newQueue(contextTitle, null)
        queue = parts.map { Entry(nextId++, it.track.copy(recommended = false), it.fromMs..it.toMs) }
        load(startIndex.coerceIn(queue.indices))
        commit()
    }

    override fun playRadio(seed: Track) {
        val playing = current?.takeIf { it.track.videoId == seed.videoId && parkedAt == null && !waiting }
        newQueue("${seed.title} radio", null)
        radioSeed = seed
        queue = listOf(playing ?: entry(seed.copy(recommended = false)))
        index = 0
        if (playing == null) load(0) else if (!engine.state.value.playing) engine.play()
        commit()
    }

    override fun playNext(tracks: List<Track>) = insert(tracks) { index + 1 }

    /** After everything the listener chose, before what Autoplay added. */
    override fun addToQueue(tracks: List<Track>) = insert(tracks) { list ->
        val at = list.indexOf(current)
        maxOf(list.indexOfLast { !it.track.recommended }, at) + 1
    }

    override fun extend(tracks: List<Track>) {
        val order = unshuffled ?: return addToQueue(tracks)
        if (tracks.isEmpty()) return
        val added = tracks.map { entry(it.copy(recommended = false)) }
        unshuffled = order.inserted(order.indexOfLast { !it.track.recommended } + 1, added)
        val end = maxOf(queue.indexOfLast { !it.track.recommended }, index) + 1
        // Songs already coming up keep their order, so what the engine has prepared stays next.
        val kept = minOf(index + 2, end)
        queue = queue.subList(0, kept) + (queue.subList(kept, end) + added).shuffled(random) + queue.subList(end, queue.size)
        if (waiting) advance(index + 1)
        commit()
    }

    private fun insert(tracks: List<Track>, at: (List<Entry>) -> Int) {
        if (tracks.isEmpty()) return
        if (queue.isEmpty()) return play(tracks)
        val added = tracks.map { entry(it.copy(recommended = false)) }
        val spot = at(queue)
        unshuffled = unshuffled?.let { list ->
            val home = if (spot == index + 1) list.indexOf(current) + 1 else at(list)
            list.inserted(home, added)
        }
        queue = queue.inserted(spot, added)
        if (waiting) advance(index + 1)
        commit()
    }

    override fun jumpTo(index: Int) {
        if (index !in queue.indices) return
        clearTrouble()
        advance(index)
        commit()
    }

    override fun move(from: Int, to: Int) {
        if (from !in queue.indices || to !in queue.indices || from == to) return
        val playing = current
        queue = queue.toMutableList().apply { add(to, removeAt(from)) }
        index = queue.indexOf(playing)
        commit()
    }

    override fun removeAt(index: Int) {
        val gone = queue.getOrNull(index) ?: return
        val wasCurrent = index == this.index
        val shouldPlay = view().playing
        drop(setOf(gone))
        when {
            !wasCurrent -> Unit
            queue.isEmpty() -> {
                newQueue("", null)
                this.index = -1
                parkedAt = null
                engine.stop()
            }
            index < queue.size || repeat == RepeatMode.All -> {
                this.index = index % queue.size
                if (shouldPlay) advance(this.index) else park(0)
            }
            else -> {
                this.index = queue.lastIndex
                if (shouldPlay) {
                    engine.pause()
                    ranOut()
                } else park(0)
            }
        }
        commit()
    }

    override fun clearUpcoming() {
        if (index < 0) return
        val gone = queue.drop(index + 1)
        gone.filter { it.track.recommended }.forEach { remember(it.track.videoId) }
        drop(gone.toSet())
        commit()
    }

    private fun drop(gone: Set<Entry>) {
        val playing = current
        queue = queue.filterNot { it in gone }
        unshuffled = unshuffled?.filterNot { it in gone }
        index = queue.indexOf(playing)
    }

    override fun setShuffle(on: Boolean) {
        if (on == (unshuffled != null)) return
        val playing = current
        if (on) shuffleAroundCurrent() else {
            queue = unshuffled.orEmpty()
            unshuffled = null
            index = queue.indexOf(playing)
        }
        commit()
    }

    /** The playing song first, then the listener's songs, then Autoplay's. */
    private fun shuffleAroundCurrent() {
        val playing = current
        unshuffled = queue
        val (offered, chosen) = queue.filter { it !== playing }.partition { it.track.recommended }
        queue = listOfNotNull(playing) + chosen.shuffled(random) + offered.shuffled(random)
        if (playing != null) index = 0
    }

    override fun setRepeat(mode: RepeatMode) {
        repeat = mode
        if (!mayRefill() && radioSeed == null) cancelMore()
        commit()
    }

    override fun setAutoplay(on: Boolean) {
        settings.update { it.copy(autoplay = on) }
        adoptAutoplay(on)
    }

    private fun adoptAutoplay(on: Boolean) {
        if (on == autoplay) return
        autoplay = on
        if (!on) {
            if (radioSeed == null) cancelMore()
            drop(queue.filterIndexed { i, it -> i > index && it.track.recommended }.toSet())
        }
        attempts = 0
        commit()
    }

    // Transport

    override fun togglePlay() {
        if (current == null) return
        clearTrouble()
        when {
            waiting -> finish()
            parkedAt != null -> load(index, parkedAt ?: 0)
            view().playing -> engine.pause()
            else -> engine.play()
        }
        commit()
    }

    override fun next() {
        if (current == null) return
        clearTrouble()
        when {
            index < queue.lastIndex -> advance(index + 1)
            repeat == RepeatMode.All -> advance(0)
            mayRefill() || radioSeed != null -> if (!waiting) {
                engine.pause()
                // The listener asked again, so a used-up allowance starts over.
                attempts = 0
                ranOut()
            }
        }
        commit()
    }

    override fun previous() {
        if (current == null) return
        clearTrouble()
        when {
            position() - (current?.begins ?: 0) > RESTART_AFTER_MS || (index == 0 && repeat != RepeatMode.All) -> seekTo(current?.begins ?: 0)
            index == 0 -> advance(queue.lastIndex)
            else -> advance(index - 1)
        }
        commit()
    }

    override fun seekTo(ms: Long) {
        val to = ms.coerceAtLeast(0)
        current?.part?.let { if (to !in it) letGo() }
        when {
            current == null -> return
            waiting -> load(index, to)
            parkedAt != null -> {
                stayStopped()
                parkedAt = to
            }
            else -> {
                startedAt = to
                engine.seekTo(to)
            }
        }
        commit()
    }

    /** Silence, keeping the queue for later. */
    override fun stop() {
        cancelMore()
        sleepIn(null)
        sleepAfterTrack = false
        if (current != null) park(position())
        commit()
    }

    // Sleep timer

    override fun sleepIn(minutes: Int?) {
        sleepJob?.cancel()
        sleepLevel = 1f; mix()
        sleepAt = minutes?.takeIf { it > 0 }?.let { clock() + it * 60_000L }
        val end = sleepAt
        if (end != null) sleepJob = scope.launch {
            delay(end - SLEEP_FADE_MS - clock())
            while (clock() < end) {
                if (view().playing) { sleepLevel = (end - clock()).toFloat() / SLEEP_FADE_MS; mix() }
                delay(SLEEP_STEP_MS)
            }
            sleepAt = null
            stayStopped()
            if (waiting) finish() else if (parkedAt == null) engine.pause()
            sleepLevel = 1f; mix()
            commit()
        }
        publish()
    }

    override fun sleepAfterTrack(on: Boolean) {
        sleepAfterTrack = on
        commit()
    }

    // Parts of songs

    private fun mix() = engine.setVolume(sleepLevel * partLevel)

    /** The listener went past the edges of a part: from now on it is the whole song. */
    private fun letGo() {
        val now = current ?: return
        val whole = Entry(now.id, now.track)
        queue = queue.map { if (it === now) whole else it }
        unshuffled = unshuffled?.map { if (it === now) whole else it }
        partEnds()
    }

    private fun partEnds() {
        partJob?.cancel(); partJob = null
        if (partLevel != 1f) { partLevel = 1f; mix() }
    }

    /** Fades the current part in and out at its edges, and goes on to the next one in time. */
    private fun followPart() {
        partEnds()
        val entry = current ?: return
        val part = entry.part ?: return
        partLevel = 0f; mix()
        partJob = scope.launch {
            while (current === entry) {
                // First the engine has to hear of it: until then it still tells where the last part ended.
                delay(PART_STEP_MS)
                // Nothing wakes the phone while the music is paused or loading.
                _state.first { it.engine.playing && !it.engine.buffering }
                val at = position()
                val left = ((part.last - at) / settings.settings.value.audio.speed).toLong()
                // Far past the end is where another part of the same song was; the jump back is on its way.
                if (at > part.last + STALE_MS) continue
                if (left <= 0) return@launch partOver()
                partLevel = minOf((at - part.first + PART_STEP_MS).toFloat() / PART_IN_MS, left.toFloat() / PART_OUT_MS).coerceIn(0f, 1f); mix()
                if (partLevel >= 1f) delay((left - PART_OUT_MS).coerceIn(0, 2_000))
            }
        }
    }

    private fun partOver() {
        val following = followingIndex()
        when {
            sleepAfterTrack -> {
                sleepAfterTrack = false
                following?.let { index = it }
                park(current?.begins ?: 0)
            }
            following != null -> advance(following)
            // After the last, play starts them all again.
            else -> { index = 0; park(current?.begins ?: 0) }
        }
        commit()
    }

    // Engine

    private fun onEvent(event: EngineEvent) {
        when (event) {
            EngineEvent.SkipNext -> next()
            EngineEvent.SkipPrevious -> previous()
            EngineEvent.Play -> if (parkedAt != null) togglePlay()
            is EngineEvent.AdvancedToNext -> onAdvanced(event.videoId)
            is EngineEvent.Ended -> if (isCurrent(event.videoId)) onEnded()
            is EngineEvent.Failed -> if (isCurrent(event.videoId)) onFailed(event.error, event.wanted)
        }
    }

    private fun isCurrent(videoId: String) = parkedAt == null && !waiting && current?.track?.videoId == videoId

    private fun onAdvanced(videoId: String) {
        val onNow = engine.state.value.videoId
        // Something else was loaded after the engine sent this.
        if (parkedAt != null || waiting || (onNow != null && onNow != videoId)) return
        val following = followingIndex()
        when {
            following != null && queue[following].track.videoId == videoId -> {
                index = following
                arrived(current?.begins ?: 0)
                // The engine joined the two at the song's beginning, which is not where a part begins.
                current?.part?.let { engine.seekTo(it.first) }
                engineNext(force = true)
                if (sleepAfterTrack) {
                    sleepAfterTrack = false
                    engine.pause()
                }
            }
            current?.track?.videoId == videoId -> return
            // The queue changed while the engine was already moving on.
            following != null -> advance(following)
            else -> ranOut()
        }
        commit()
    }

    private fun onEnded() {
        if (sleepAfterTrack) {
            sleepAfterTrack = false
            followingIndex()?.let { index = it }
            park(0)
        } else followingIndex()?.let(::advance) ?: ranOut()
        commit()
    }

    /** Keeps music that an outage stopped from coming back by itself, for instance once the headphones are gone. */
    fun stayStopped() { cutOffAt = null }

    private fun onConnection() {
        val at = cutOffAt ?: return
        val from = parkedAt ?: return
        stayStopped()
        if (clock() - at !in 0..RESUME_WITHIN_MS || !mayResume()) return
        error = null
        resume(from)
        commit()
    }

    private fun resume(fromMs: Long) {
        resumedAlone = true
        load(index, fromMs)
    }

    private fun onFailed(cause: Throwable, wanted: Boolean) {
        val reason = generateSequence(cause) { it.cause }.take(8).filterIsInstance<MusicError>().firstOrNull()
        failures++
        val title = current?.track?.title.orEmpty()
        val outage = reason is MusicError.Offline && wanted && !resumedAlone
        when {
            // The connection came back while the last of the buffer played, too late for the engine to notice.
            outage && connected -> resume(position())
            // Skipping cannot help with these, and would only repeat the request.
            reason is MusicError.NeedsSignIn || reason is MusicError.SignedOut || reason is MusicError.Offline ||
                reason is MusicError.RateLimited || reason is MusicError.ServerTrouble -> {
                error = reason.message
                failures = 0
                park(position())
                if (outage) cutOffAt = clock()
            }
            failures >= MAX_FAILURES -> {
                error = "Stopped: $MAX_FAILURES songs in a row couldn't be played"
                failures = 0
                park(0)
            }
            else -> {
                error = listOfNotNull("Skipped $title", (reason as? MusicError.Unavailable)?.message).joinToString(": ")
                val to = if (index < queue.lastIndex) index + 1 else if (repeat == RepeatMode.All && queue.size > 1) 0 else null
                if (sleepAfterTrack) {
                    sleepAfterTrack = false
                    to?.let { index = it }
                    park(0)
                } else if (to != null) advance(to) else ranOut()
            }
        }
        commit()
    }

    private fun onEngine(now: EngineState) {
        // The event that makes the next song current is on its way.
        if (now.videoId != null && now.videoId != current?.track?.videoId && now.videoId == prepared?.track?.videoId) return
        if (isCurrent(now.videoId.orEmpty()) && now.playing && !now.buffering) {
            val played = now.positionMs - startedAt
            if (played >= STEADY_MS) {
                failures = 0
                resumedAlone = false
            }
            if (played >= FORGET_ERROR_MS) error = null
        }
        publish()
        if (now.playing != wasPlaying || clock() - savedAt >= SAVE_EVERY_MS) save()
        wasPlaying = now.playing
    }

    /** The place that follows on its own, or null at the end. */
    private fun followingIndex(): Int? = when {
        index < 0 -> null
        repeat == RepeatMode.One -> index
        index < queue.lastIndex -> index + 1
        repeat == RepeatMode.All -> 0
        else -> null
    }

    /** Lets the engine prepare the song that play would continue with, so that play is heard at once. */
    fun getReady() { parkedAt?.let { at -> current?.let { engine.soon(it.track, at) } } }

    private fun load(at: Int, fromMs: Long = 0) {
        index = at
        val part = queue[at].part
        val from = if (part != null && fromMs !in part) part.first else fromMs
        arrived(from)
        engine.load(queue[at].track, from, true)
        engineNext(force = true)
    }

    private fun advance(to: Int) {
        if (attempts >= MAX_ATTEMPTS) attempts = 0
        load(to)
    }

    private fun arrived(fromMs: Long) {
        waiting = false
        parkedAt = null
        stayStopped()
        startedAt = fromMs
        current?.let { remember(it.track.videoId) }
        followPart()
    }

    private fun park(atMs: Long) {
        waiting = false
        stayStopped()
        parkedAt = atMs
        partEnds()
        prepared = null
        engine.stop()
    }

    private fun ranOut() {
        waiting = true
        parkedAt = null
        prepared = null
        if (!fetchMore()) finish()
    }

    /** The end: play starts the last song again. */
    private fun finish() = park(0)

    private fun engineNext(force: Boolean = false) {
        if (current == null || parkedAt != null || waiting) return
        val following = if (sleepAfterTrack) null else followingIndex()?.let(queue::get)
        if (!force && following === prepared) return
        prepared = following
        engine.setNext(following?.track)
    }

    // Radio and Autoplay

    private fun mayRefill() = current?.part == null && autoplay && repeat == RepeatMode.Off

    private fun moreNeeded() = radioSeed != null ||
        (mayRefill() && index >= 0 && parkedAt == null && queue.lastIndex - index <= REFILL_AT)

    /** True while more songs are, or are about to be, on their way. */
    private fun fetchMore(): Boolean {
        if (moreJob != null) return true
        if (!moreNeeded() || attempts >= MAX_ATTEMPTS) return false
        val asked = generation
        // Lazy, because an instant answer clears moreJob before launch would have returned.
        val job = scope.launch(start = CoroutineStart.LAZY) {
            while (true) {
                attempts++
                val seed = radioSeed
                val found = try {
                    if (seed != null) music.radio(seed.videoId) else {
                        val chosen = queue.lastOrNull { !it.track.recommended } ?: queue.last()
                        // A seed with nothing new left: continue from where the music went.
                        val from = if (attempts == 1) chosen else queue.last()
                        music.autoplay(from.track.videoId, contextPlaylistId, exclusions()).map { it.copy(recommended = true) }
                    }
                } catch (stop: CancellationException) {
                    throw stop
                } catch (_: Exception) {
                    emptyList()
                }
                if (asked != generation) return@launch
                radioSeed = null
                val queued = queue.mapTo(HashSet()) { it.track.videoId }
                val fresh = found.filter { queued.add(it.videoId) && (seed != null || it.videoId !in heard) }
                if (fresh.isNotEmpty()) {
                    append(fresh)
                    return@launch
                }
                if (attempts >= MAX_ATTEMPTS || !mayRefill()) break
                delay(RETRY_MS * attempts)
                if (asked != generation) return@launch
            }
            moreJob = null
            if (waiting) {
                error = "Couldn't find more songs to play"
                finish()
                commit()
            }
        }
        moreJob = job
        job.start()
        return true
    }

    private fun append(tracks: List<Track>) {
        val added = tracks.map(::entry)
        queue = queue + added
        unshuffled = unshuffled?.plus(added)
        moreJob = null
        attempts = 0
        if (waiting) advance(index + 1)
        commit()
    }

    private fun exclusions(): Set<String> {
        val all = LinkedHashSet(heard)
        queue.forEach { all.remove(it.track.videoId); all.add(it.track.videoId) }
        return all.toList().takeLast(MAX_EXCLUDED).toSet()
    }

    private fun cancelMore() {
        moreJob?.cancel()
        moreJob = null
        radioSeed = null
        attempts = 0
        if (waiting) finish()
    }

    // State

    private fun newQueue(title: String, playlistId: String?) {
        generation++
        waiting = false
        partEnds()
        cancelMore()
        clearTrouble()
        sleepAfterTrack = false
        unshuffled = null
        contextTitle = title
        contextPlaylistId = playlistId
    }

    private fun clearTrouble() {
        error = null
        failures = 0
        stayStopped()
        resumedAlone = false
    }

    private fun entry(track: Track) = Entry(nextId++, track)

    private fun remember(videoId: String) {
        heard.remove(videoId)
        heard.add(videoId)
        if (heard.size > MAX_EXCLUDED) heard.remove(heard.first())
    }

    private fun commit() {
        engineNext()
        fetchMore()
        publish()
        save()
    }

    /** What the listener should see; the engine may still be on the song before. */
    private fun view(): EngineState {
        val track = current?.track ?: return EngineState()
        val length = (track.durationSeconds ?: 0) * 1000L
        val now = engine.state.value
        return when {
            parkedAt != null -> EngineState(track.videoId, positionMs = parkedAt ?: 0, positionAtEpochMs = clock(), durationMs = length)
            waiting -> EngineState(track.videoId, playing = true, buffering = true, positionMs = now.positionMs, positionAtEpochMs = clock(), durationMs = length)
            now.videoId != track.videoId -> EngineState(track.videoId, playing = true, buffering = true, positionMs = startedAt, positionAtEpochMs = clock(), durationMs = length)
            now.durationMs <= 0 -> now.copy(durationMs = length)
            else -> now
        }
    }

    private fun position(): Long {
        val now = view()
        if (!now.playing || now.buffering) return now.positionMs
        val moved = ((clock() - now.positionAtEpochMs).coerceAtLeast(0) * settings.settings.value.audio.speed).toLong()
        return (now.positionMs + moved).let { if (now.durationMs > 0) it.coerceAtMost(now.durationMs) else it }
    }

    private fun publish() {
        val last = _state.value.queue
        val same = last.size == queue.size && queue.indices.all { queue[it].track === last[it] }
        _state.value = PlayerState(
            queue = if (same) last else queue.map { it.track },
            index = index,
            engine = view(),
            shuffle = unshuffled != null,
            repeat = repeat,
            autoplay = autoplay,
            contextTitle = contextTitle,
            contextPlaylistId = contextPlaylistId,
            sleepAtEpochMs = sleepAt,
            sleepAfterTrack = sleepAfterTrack,
            error = error,
            part = current?.part,
        )
    }

    private fun save() {
        savedAt = clock()
        val shape = listOf(queue, unshuffled, repeat, contextTitle, contextPlaylistId)
        if (shape != savedQueue) {
            savedQueue = shape
            val places = queue.withIndex().associate { (i, it) -> it.id to i }
            storage.save(SavedQueue(queue.map { it.track }, unshuffled?.mapNotNull { places[it.id] }, repeat, contextTitle, contextPlaylistId,
                queue.withIndex().mapNotNull { (i, it) -> it.part?.let { part -> i to listOf(part.first, part.last) } }.toMap()))
        }
        val at = SavedPosition(index, current?.track?.videoId.orEmpty(), position())
        if (at != savedPosition) storage.save(at)
        savedPosition = at
    }

    private fun restore() {
        val (saved, at) = storage.load() ?: return
        if (saved.tracks.isEmpty()) return
        queue = saved.tracks.mapIndexed { i, track -> Entry(nextId++, track, saved.parts[i]?.takeIf { it.size == 2 && it[0] < it[1] }?.let { it[0]..it[1] }) }
        unshuffled = saved.unshuffled?.takeIf { it.sorted() == queue.indices.toList() }?.map(queue::get)
        repeat = saved.repeat
        contextTitle = saved.contextTitle
        contextPlaylistId = saved.contextPlaylistId
        val known = at?.takeIf { saved.tracks.getOrNull(it.index)?.videoId == it.videoId }
        index = known?.index ?: saved.tracks.indexOfFirst { it.videoId == at?.videoId }.coerceAtLeast(0)
        parkedAt = known?.positionMs?.coerceAtLeast(0) ?: 0
        publish()
    }

    private fun List<Entry>.inserted(at: Int, added: List<Entry>) = take(at) + added + drop(at)

    private companion object {
        const val RESTART_AFTER_MS = 3_000L
        const val PART_IN_MS = 500L
        const val PART_OUT_MS = 1_200L
        const val PART_STEP_MS = 40L
        const val STALE_MS = 2_500L
        const val REFILL_AT = 2
        const val MAX_ATTEMPTS = 3
        const val RETRY_MS = 10_000L
        const val MAX_EXCLUDED = 400
        const val MAX_FAILURES = 3
        /** This much real playback clears earlier failures. */
        const val STEADY_MS = 1_000L
        const val FORGET_ERROR_MS = 5_000L
        /** After longer than this, music out of nowhere would be a surprise. */
        const val RESUME_WITHIN_MS = 5 * 60_000L
        const val SAVE_EVERY_MS = 10_000L
        const val SLEEP_FADE_MS = 10_000L
        const val SLEEP_STEP_MS = 250L
    }
}
