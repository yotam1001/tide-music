package tide.player

import kotlin.random.Random
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import tide.SettingsStore
import tide.data.MusicError
import tide.data.MusicService
import tide.data.key
import tide.data.lead
import tide.data.without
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
    /** When songs of the last week were heard, by video id and by [songKey]; see [heardLately]. */
    private val lately: () -> Map<String, Long> = { emptyMap() },
    /** Where long lists are put in order. */
    private val worker: CoroutineDispatcher = Dispatchers.Default,
) : PlayerController {
    /** A place in the queue. The same song can hold several. */
    private class Entry(val id: Long, val track: Track)

    private var nextId = 0L
    private var queue = emptyList<Entry>()
    /** The order before shuffling; null while not shuffled. Never holds what Smart shuffle mixed in, unless it was playing when that ended. */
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

    /** A long list was only shuffled roughly, and its real order is still to come. */
    private var rough = false
    private var orderJob: Job? = null

    private var smart = false
    /** New songs waiting for a place in the queue. */
    private val ideas = ArrayList<Track>()
    private var ideasJob: Job? = null
    /** When radios were asked for them, within the last hour. */
    private val askedAt = ArrayDeque<Long>()
    private var askAgainAt = 0L
    /** The last radios couldn't be reached. */
    private var cutOffFromIdeas = false
    private val askedAbout = HashSet<String>()
    /** Places after which a new song was taken out by hand. Another doesn't take its place. */
    private val declinedAfter = HashSet<Long>()
    /** New songs that have played, so that a repeated queue brings others. */
    private val sounded = HashSet<Long>()
    /** The listener's list when [ideas] were last compared with it. */
    private var compared: List<Entry>? = null

    private var sleepJob: Job? = null
    private var sleepAt: Long? = null
    private var sleepAfterTrack = false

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
        scope.launch(start = CoroutineStart.UNDISPATCHED) { online.collect { connected = it; if (it) { onConnection(); ideasAgain() } } }
    }

    // Queue

    override fun play(tracks: List<Track>, startIndex: Int, contextTitle: String, playlistId: String?, shuffle: Boolean) {
        if (tracks.isEmpty()) return
        newQueue(contextTitle, playlistId)
        queue = tracks.map { entry(it.mine()) }
        index = startIndex.coerceIn(queue.indices)
        if (shuffle) {
            if (startIndex <= 0) index = random.nextInt(queue.size)
            shuffleAroundCurrent()
            smart = settings.settings.value.smartShuffle
        }
        load(index)
        commit()
    }

    override fun playRadio(seed: Track) {
        val playing = current?.takeIf { it.track.videoId == seed.videoId && parkedAt == null && !waiting }
        newQueue("${seed.title} radio", null)
        radioSeed = seed
        queue = listOf(playing?.let { Entry(it.id, it.track.mine()) } ?: entry(seed.mine()))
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
        val added = tracks.map { entry(it.mine()) }
        shelveIdeas()
        unshuffled = order.inserted(order.indexOfLast { !it.track.recommended } + 1, added)
        val end = maxOf(queue.indexOfLast { !it.track.recommended }, index) + 1
        // Songs already coming up keep their order, so what the engine has prepared stays next.
        val kept = minOf(index + 2, end)
        queue = queue.subList(0, kept) + mixed(queue.subList(kept, end) + added, queue.subList(0, kept)) + queue.subList(end, queue.size)
        if (waiting) advance(index + 1)
        commit()
    }

    private fun insert(tracks: List<Track>, at: (List<Entry>) -> Int) {
        if (tracks.isEmpty()) return
        if (queue.isEmpty()) return play(tracks)
        val added = tracks.map { entry(it.mine()) }
        val spot = at(queue)
        unshuffled = unshuffled?.let { list ->
            val home = if (spot == index + 1) homeOfCurrent(list) else at(list)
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
        if (gone.track.suggested && index > 0) declinedAfter += queue[index - 1].id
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
        if (on) { shuffleAroundCurrent(); smart = settings.settings.value.smartShuffle } else {
            forgetIdeas()
            val order = unshuffled.orEmpty()
            // A new song that is playing may finish, after the song it was heard behind.
            queue = if (playing == null || playing in order) order else order.inserted(homeOfCurrent(order), listOf(playing))
            unshuffled = null
            index = queue.indexOf(playing)
            orderJob?.cancel(); orderJob = null
            rough = false
        }
        commit()
    }

    override fun setSmartShuffle(on: Boolean) {
        if (current == null) return
        if (settings.settings.value.smartShuffle != on) settings.update { it.copy(smartShuffle = on) }
        if (unshuffled != null && on == smart) return
        if (unshuffled == null) shuffleAroundCurrent()
        if (on) smart = true else forgetIdeas()
        commit()
    }

    override fun keepSuggestion(index: Int, keep: Boolean) {
        if (!keep) {
            val mine = queue.getOrNull(index)?.takeIf { smart && !it.track.suggested && !it.track.recommended } ?: return
            val idea = Entry(mine.id, mine.track.copy(suggested = true))
            queue = queue.map { if (it === mine) idea else it }
            unshuffled = unshuffled?.filter { it !== mine }
            if (prepared === mine) prepared = idea
            return commit()
        }
        val idea = queue.getOrNull(index)?.takeIf { it.track.suggested } ?: return
        val mine = Entry(idea.id, idea.track.mine())
        queue = queue.map { if (it === idea) mine else it }
        unshuffled = unshuffled?.let { list ->
            if (idea in list) list.map { if (it === idea) mine else it } else list.inserted(list.indexOfLast { !it.track.recommended } + 1, listOf(mine))
        }
        if (prepared === idea) prepared = mine
        commit()
    }

    private fun Track.mine() = if (recommended || suggested) copy(recommended = false, suggested = false) else this

    /** Where in [list] something belongs that comes after the playing song, which itself may be new to the list. */
    private fun homeOfCurrent(list: List<Entry>): Int {
        for (i in index downTo 0) list.indexOf(queue[i]).let { if (it >= 0) return it + 1 }
        return 0
    }

    /** The playing song first, then the listener's songs, then Autoplay's. */
    private fun shuffleAroundCurrent() {
        val playing = current
        unshuffled = queue
        val (offered, chosen) = queue.filter { it !== playing }.partition { it.track.recommended }
        val own = listOfNotNull(playing).let { it + mixed(chosen, it) }
        queue = own + mixed(offered, own)
        if (playing != null) index = 0
    }

    /** [list] in an order to be heard in after [before]. A long one is only shuffled for now, and [arrange] does the rest. */
    private fun mixed(list: List<Entry>, before: List<Entry>): List<Entry> {
        if (list.size <= AT_ONCE) return spreadOut(list.map { it.track }, before.takeLast(2).map { it.track }, lately(), clock(), random).map(list::get)
        rough = true
        val heard = lately()
        val last = before.lastOrNull()?.track?.lead()?.key
        val plain = list.shuffled(random)
        // The first one stays, since the engine gets it ready at once.
        val first = plain.firstOrNull { it.track.lead().key != last && it.track.videoId !in heard } ?: plain.first()
        return listOf(first) + plain.filter { it !== first }
    }

    /** Puts a long list in its real order away from the main thread. What plays and what follows stay. */
    private fun arrange() {
        orderJob?.cancel()
        val job = scope.launch(start = CoroutineStart.LAZY) {
            while (unshuffled != null) {
                val seen = queue
                val from = minOf(index + 2, seen.size)
                val end = maxOf(seen.indexOfLast { !it.track.recommended } + 1, from)
                val coming = seen.subList(from, end)
                val before = seen.subList(maxOf(from - 2, 0), from).map { it.track }
                val heard = lately(); val now = clock(); val seed = random.nextInt()
                val order = withContext(worker) { spreadOut(coming.map { it.track }, before, heard, now, Random(seed)) }
                // Something changed meanwhile, so once more.
                if (queue !== seen || minOf(index + 2, seen.size) != from) continue
                queue = seen.subList(0, from) + order.map(coming::get) + seen.subList(end, seen.size)
                break
            }
            orderJob = null
            commit()
        }
        orderJob = job
        job.start()
    }

    // Smart shuffle

    /** Takes the coming new songs out of the queue, to be placed again. */
    private fun shelveIdeas() {
        val coming = queue.drop(index + 2).filter { it.track.suggested }
        if (coming.isEmpty()) return
        ideas.addAll(0, coming.map { it.track })
        drop(coming.toSet())
    }

    /** Ends Smart shuffle. Only a new song that is playing stays. */
    private fun forgetIdeas() {
        smart = false
        cutOffFromIdeas = false
        ideasJob?.cancel(); ideasJob = null
        ideas.clear(); askedAbout.clear(); declinedAfter.clear(); sounded.clear()
        compared = null
        val gone = queue.filter { it.track.suggested && it !== current }
        if (gone.isNotEmpty()) drop(gone.toSet())
    }

    private fun isMine(track: Track): Boolean {
        val artist = track.lead().key
        return unshuffled.orEmpty().any { !it.track.suggested && (it.track.videoId == track.videoId || it.track.lead().key == artist && it.track.songKey == track.songKey) }
    }

    /** Gives the new songs their places: one after every four or five of the listener's, a few ahead, never right behind what plays. */
    private fun weave() {
        if (!smart || rough || orderJob != null || index < 0) return
        // A new round of a repeated queue.
        if (index == 0 && repeat == RepeatMode.All) queue.filter { it.id in sounded && it !== current }.let { if (it.isNotEmpty()) drop(it.toSet()) }
        if (compared !== unshuffled) {
            // The rest of a long playlist may bring a song that was new until now.
            compared = unshuffled
            ideas.removeAll(::isMine)
            queue.filterIndexed { i, it -> i > index && it.track.suggested && isMine(it.track) }.let { if (it.isNotEmpty()) drop(it.toSet()) }
        }
        var since = 0
        for (i in index downTo 0) { if (queue[i].track.suggested || queue[i].id in declinedAfter) break; since++ }
        val line = ArrayList(queue)
        val placed = ArrayList<String>()
        var at = index + 1
        var ahead = 0
        while (at < line.size && ahead < IDEAS_WITHIN && !line[at].track.recommended) {
            val before = line[at - 1]
            val here = line[at]
            if (here.track.suggested) since = 0 else {
                if (at > index + 1 && since >= 4 + before.id % 2) fitting(before.track, here.track)?.let {
                    line.add(at++, entry(it))
                    placed += it.videoId
                    since = 0
                }
                since = if (here.id in declinedAfter) 0 else since + 1
                ahead++
            }
            at++
        }
        if (placed.isEmpty()) return
        queue = line
        settings.update { it.copy(suggestedSongs = (it.suggestedSongs - placed.toSet() + placed).takeLast(IDEAS_KEPT)) }
    }

    /** A new song to stand between these two, by none of their artists. */
    private fun fitting(before: Track, after: Track): Track? {
        val near = (before.artists + before.lead() + after.artists + after.lead()).mapTo(HashSet()) { it.key }
        val blocked = settings.settings.value.blockedArtists
        ideas.removeAll { listOf(it).without(blocked).isEmpty() }
        val at = ideas.indexOfFirst { idea -> idea.lead().key !in near && idea.artists.none { it.key in near } }
        return if (at < 0) null else ideas.removeAt(at)
    }

    /**
     * Asks the radios of two of the listener's songs for new ones, when those at hand run out: about once in two
     * hours of music. Without an answer it stays a plain shuffle, and a later song asks again.
     */
    private fun fetchIdeas() {
        if (!smart || ideasJob != null || ideas.size >= IDEAS_LOW || rough || orderJob != null) return
        val now = clock()
        while (askedAt.isNotEmpty() && now - askedAt.first() !in 0 until HOUR_MS) askedAt.removeFirst()
        if (now < askAgainAt || askedAt.size >= ASK_AN_HOUR) return
        val coming = queue.drop(index).takeWhile { !it.track.recommended }.filter { !it.track.suggested }.map { it.track }
        // Too short for a single one to find a place.
        if (coming.size < 5) return
        val near = coming.take(25).filter { it.videoId !in askedAbout }.ifEmpty { askedAbout.clear(); coming.take(25) }
        val seeds = near.shuffled(random).distinctBy { it.lead().key }.take(minOf(2, ASK_AN_HOUR - askedAt.size))
        val asked = generation
        val job = scope.launch(start = CoroutineStart.LAZY) {
            var unreachable = false
            val found = seeds.map { seed ->
                askedAt.addLast(clock())
                askedAbout += seed.videoId
                try { music.radio(seed.videoId) } catch (stop: CancellationException) { throw stop } catch (error: Exception) { if (error is MusicError.Offline) unreachable = true; emptyList() }
            }
            val mine = unshuffled.orEmpty().map { it.track }
            val known = heard + settings.settings.value.suggestedSongs + ideas.map { it.videoId } + queue.map { it.track.videoId }
            val recent = lately()
            val fresh = withContext(worker) {
                val keys = mine.mapTo(HashSet()) { it.songKey }
                found.map { songs -> songs.filter { song -> song.videoId !in known && song.videoId !in recent && song.songKey.let { it !in recent && keys.add(it) } } }
            }
            if (asked != generation || !smart) return@launch
            // Some of those nearest to the song rather than always the first ones, and from both radios in turn.
            val picks = fresh.map { songs -> songs.take(15).shuffled(random).distinctBy { it.lead().key }.take(IDEAS_EACH) }
            for (i in 0 until IDEAS_EACH) picks.forEach { songs -> songs.getOrNull(i)?.let { ideas += it.copy(recommended = false, suggested = true, setVideoId = null) } }
            cutOffFromIdeas = unreachable && picks.all { it.isEmpty() }
            if (picks.all { it.isEmpty() }) askAgainAt = clock() + ASK_AGAIN_MS
            compared = null
            ideasJob = null
            commit()
        }
        ideasJob = job
        job.start()
        if (ideasJob != null) publish()
    }

    /** The connection is back, so what it kept from being found is looked for at once. */
    private fun ideasAgain() {
        if (!smart || !cutOffFromIdeas) return
        askAgainAt = 0
        fetchIdeas()
    }

    private fun newSongs() = when {
        !smart || ideas.isNotEmpty() || (index + 1 until queue.size).any { queue[it].track.suggested } -> NewSongs.Ready
        ideasJob != null || orderJob != null -> NewSongs.Looking
        cutOffFromIdeas -> NewSongs.Offline
        else -> NewSongs.Ready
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
            position() > RESTART_AFTER_MS || (index == 0 && repeat != RepeatMode.All) -> seekTo(0)
            index == 0 -> advance(queue.lastIndex)
            else -> advance(index - 1)
        }
        commit()
    }

    override fun seekTo(ms: Long) {
        val to = ms.coerceAtLeast(0)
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
        engine.setVolume(1f)
        sleepAt = minutes?.takeIf { it > 0 }?.let { clock() + it * 60_000L }
        val end = sleepAt
        if (end != null) sleepJob = scope.launch {
            delay(end - SLEEP_FADE_MS - clock())
            while (clock() < end) {
                if (view().playing) engine.setVolume((end - clock()).toFloat() / SLEEP_FADE_MS)
                delay(SLEEP_STEP_MS)
            }
            sleepAt = null
            stayStopped()
            if (waiting) finish() else if (parkedAt == null) engine.pause()
            engine.setVolume(1f)
            commit()
        }
        publish()
    }

    override fun sleepAfterTrack(on: Boolean) {
        sleepAfterTrack = on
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
                arrived(0)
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
        arrived(fromMs)
        engine.load(queue[at].track, fromMs, true)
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
        current?.let { remember(it.track.videoId); if (it.track.suggested) sounded += it.id }
    }

    private fun park(atMs: Long) {
        waiting = false
        stayStopped()
        parkedAt = atMs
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

    private fun mayRefill() = autoplay && repeat == RepeatMode.Off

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
                        val chosen = queue.lastOrNull { !it.track.recommended && !it.track.suggested } ?: queue.last()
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
        cancelMore()
        clearTrouble()
        sleepAfterTrack = false
        unshuffled = null
        forgetIdeas()
        orderJob?.cancel(); orderJob = null
        rough = false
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
        weave()
        engineNext()
        fetchMore()
        publish()
        save()
        if (rough) { rough = false; arrange() }
        fetchIdeas()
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
            smart = smart,
            newSongs = newSongs(),
            repeat = repeat,
            autoplay = autoplay,
            contextTitle = contextTitle,
            contextPlaylistId = contextPlaylistId,
            sleepAtEpochMs = sleepAt,
            sleepAfterTrack = sleepAfterTrack,
            error = error,
        )
    }

    private fun save() {
        savedAt = clock()
        val shape = listOf(queue, unshuffled, repeat, contextTitle, contextPlaylistId, smart)
        if (shape != savedQueue) {
            savedQueue = shape
            val places = queue.withIndex().associate { (i, it) -> it.id to i }
            storage.save(SavedQueue(queue.map { it.track }, unshuffled?.mapNotNull { places[it.id] }, repeat, contextTitle, contextPlaylistId, smart))
        }
        val at = SavedPosition(index, current?.track?.videoId.orEmpty(), position())
        if (at != savedPosition) storage.save(at)
        savedPosition = at
    }

    private fun restore() {
        val (saved, at) = storage.load() ?: return
        if (saved.tracks.isEmpty()) return
        queue = saved.tracks.map(::entry)
        // Every song once, except that those mixed in may be missing.
        unshuffled = saved.unshuffled?.takeIf { order ->
            val places = order.toSet()
            places.size == order.size && places.all { it in queue.indices } && queue.indices.all { it in places || queue[it].track.suggested }
        }?.map(queue::get)
        smart = saved.smart && unshuffled != null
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
        /** Lists up to this long are put in order within a frame. */
        const val AT_ONCE = 300
        /** New songs are placed among this many of the listener's coming ones. */
        const val IDEAS_WITHIN = 14
        const val IDEAS_LOW = 2
        /** From each radio, so that no song's likes fill the whole queue. */
        const val IDEAS_EACH = 4
        const val IDEAS_KEPT = 500
        const val ASK_AN_HOUR = 6
        const val ASK_AGAIN_MS = 5 * 60_000L
        const val HOUR_MS = 3_600_000L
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
