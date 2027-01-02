package tide.ui.state

import tide.data.SavedArtist
import tide.data.SavedAlbum
import kotlinx.serialization.KSerializer
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import tide.AppGraph
import tide.data.MusicError
import tide.data.without
import tide.data.LinkTarget
import tide.data.Filling
import tide.data.accountNumber
import tide.data.listenerKey
import tide.model.*
import tide.player.PlayerState
import tide.ui.localHour
import tide.ui.zoneOffsetMs
import kotlin.time.Clock

/** The wall clock, replaceable so renders and tests are repeatable. */
class TideClock(val now: () -> Long = { Clock.System.now().toEpochMilliseconds() }, val hour: () -> Int = ::localHour, val zone: (Long) -> Long = ::zoneOffsetMs)

/** Who and what is playing, without the position: it only changes when the screen should. */
data class NowPlaying(
    val track: Track? = null, val index: Int = -1, val playing: Boolean = false, val buffering: Boolean = false,
    val durationMs: Long = 0, val error: String? = null,
)

/** One line, with one thing to do about it or two. */
class Message(val text: String, val action: String? = null, val run: () -> Unit = {}, val other: String? = null, val runOther: () -> Unit = {})

/**
 * Everything the screens share: where the listener is, what is open over it, and the actions
 * every song, album and playlist offers. Lives as long as the graph, so turning the phone loses nothing.
 */
@Stable
class TideUi(val graph: AppGraph, val clock: TideClock = TideClock(), dispatcher: CoroutineDispatcher = Dispatchers.Main.immediate) {
    val scope = CoroutineScope(SupervisorJob() + dispatcher)
    val music get() = graph.music
    val player get() = graph.player

    // Where the listener is.

    var tab by mutableStateOf(Tab.Home); private set
    private val stacks = mapOf(
        Tab.Home to mutableStateListOf<Route>(Route.HomeRoot),
        Tab.Search to mutableStateListOf<Route>(Route.SearchRoot),
        Tab.Library to mutableStateListOf<Route>(Route.LibraryRoot),
        Tab.Jams to mutableStateListOf<Route>(Route.JamsRoot),
    )
    val tabs = Tab.entries.filter { it != Tab.Jams || graph.jams != null }
    val route: Route get() = stacks.getValue(tab).last()
    val depth: Int get() = stacks.getValue(tab).size
    /** Every open page, so what a closed one remembered can be let go. */
    val places: Set<String> get() = stacks.flatMapTo(HashSet()) { (tab, stack) -> stack.map { "$tab ${it.key}" } }
    val place: String get() = "$tab ${route.key}"
    var sheet by mutableStateOf<Sheet?>(null)
    var playerOpen by mutableStateOf(false)
    /** Lyrics being made into a picture, over the page and the player. */
    var lyricDraft by mutableStateOf<LyricDraft?>(null)
    /** What a picture of "Your tide" would say, while one is being made. */
    internal var poster by mutableStateOf<tide.ui.card.Poster?>(null)
    /** "Your tide" while it is told as a story, over everything else. */
    internal var tale by mutableStateOf<tide.ui.tale.Tale?>(null)
    /** A path from one song to another, over everything else. */
    internal var path by mutableStateOf<tide.ui.path.PathStage?>(null)
    /** Whether the story should begin by itself as soon as there is something to tell. */
    internal var taleDue by mutableStateOf(false)
    /** How the last picture looked, so the next one starts the same way. */
    var cardLook by mutableStateOf(CardLook.Cover)
    var cardShape by mutableStateOf(CardShape.Story)
    var panel by mutableStateOf(PlayerPanel.Art)
    /** What "Your tide" is about, where there is enough to say about it. */
    var tidePeriod by mutableStateOf(Period.Week)
    /** Whether the listener has chosen [tidePeriod]. Until then Tide picks the year around New Year. */
    internal var tidePicked = false; private set
    internal fun pickTide(period: Period) { tidePicked = true; tidePeriod = period }
    /** The songs to hear again that were shown last, and whose they are. */
    internal var again by mutableStateOf<Pair<String, List<tide.data.Again>>?>(null)
    /** Opens "Your tide" and tells it. */
    fun tellTide() { open(Route.YourTide); taleDue = true }
    /** Asks the screen in front to scroll to its top; the tab bar does this on a second tap. */
    var topRequests by mutableStateOf(0); private set

    fun select(next: Tab) {
        chosen = null
        if (tab == next) { if (depth > 1) stacks.getValue(tab).let { it.removeRange(1, it.size) } else topRequests++ }
        tab = next
    }

    fun open(route: Route) {
        sheet = null; lyricDraft = null; poster = null; tale = null; path = null; taleDue = false; playerOpen = false; chosen = null
        if (this.route.key != route.key) stacks.getValue(tab).add(route)
    }

    // Several songs at once.

    /** The chosen songs in the order they were chosen; null while rows play what is tapped. */
    var chosen by mutableStateOf<List<Track>?>(null); private set
    fun choose(track: Track) {
        val now = chosen.orEmpty()
        val without = now.filter { it.videoId != track.videoId }
        // Letting go of the last one ends it, as in every list a phone has.
        chosen = (if (without.size < now.size) without else now + track).ifEmpty { null }
    }
    fun stopChoosing() { chosen = null }
    /** Takes the chosen songs and ends the choosing. */
    fun withChosen(then: (List<Track>) -> Unit) { val songs = chosen ?: return; chosen = null; then(songs) }

    val canGoBack get() = chosen != null || sheet != null || lyricDraft != null || poster != null || tale != null || path != null || playerOpen || depth > 1 || home.mood != null || search.canGoBack || tab != Tab.Home

    fun back(): Boolean {
        when {
            sheet != null -> sheet = null
            lyricDraft != null -> lyricDraft = null
            poster != null -> poster = null
            tale != null -> tale = null
            path != null -> path = path?.back()
            chosen != null && !playerOpen -> chosen = null
            playerOpen && panel != PlayerPanel.Art -> panel = PlayerPanel.Art
            playerOpen -> playerOpen = false
            depth > 1 -> stacks.getValue(tab).removeAt(depth - 1)
            tab == Tab.Home && home.mood != null -> home.choose(null)
            tab == Tab.Search && search.canGoBack -> search.back()
            tab != Tab.Home -> tab = Tab.Home
            else -> return false
        }
        return true
    }

    /** How often a page has retried by itself since the listener last asked. */
    var quietRetries = 0

    fun savedPlace(): Pair<Tab, List<Route>> = tab to stacks.getValue(tab).toList()
    fun restore(place: Pair<Tab, List<Route>>) {
        if (depth > 1 || tab != Tab.Home || place.first !in tabs) return
        tab = place.first
        stacks.getValue(tab).apply { clear(); addAll(place.second.ifEmpty { listOf(Route.HomeRoot) }) }
    }

    // Playback, cut into pieces that change rarely.

    val now: StateFlow<NowPlaying> = slice { NowPlaying(it.current, it.index, it.engine.playing, it.engine.buffering, it.durationMs(), it.error) }
    /** Songs kept on the phone. Changes when one finishes, not at every step of its progress. */
    val downloaded: StateFlow<Set<String>> = graph.downloads.items.map { all -> all.filter { it.status == tide.player.DownloadStatus.Done }.mapTo(HashSet()) { it.track.videoId } as Set<String> }
        .distinctUntilChanged().stateIn(scope, SharingStarted.Eagerly, emptySet())
    val currentId: StateFlow<String?> = slice { it.current?.videoId }
    /** The queue and its switches: every field but the moving position. */
    val queue: StateFlow<PlayerState> = slice { it.copy(engine = tide.player.EngineState(), error = null) }

    private fun <T> slice(pick: (PlayerState) -> T): StateFlow<T> =
        player.state.map(pick).distinctUntilChanged().stateIn(scope, SharingStarted.Eagerly, pick(player.state.value))

    /** Where a finger on the record has the song, until it lets go: whatever shows the position follows it. */
    internal val scrubbed = MutableStateFlow<Long?>(null)

    /** Where playback is now, worked out from the engine's last report. */
    fun position(): Long {
        scrubbed.value?.let { return it }
        val state = player.state.value
        val engine = state.engine
        val moved = if (engine.playing && !engine.buffering) ((clock.now() - engine.positionAtEpochMs) * graph.settings.settings.value.audio.speed).toLong().coerceAtLeast(0) else 0
        val end = state.durationMs()
        return (engine.positionMs + moved).let { if (end > 0) it.coerceIn(0, end) else it.coerceAtLeast(0) }
    }

    // Screens.

    val home = HomeModel(this)
    val search = SearchModel(this)
    val library = LibraryModel(this)
    private val details = LinkedHashMap<String, Any>()

    @Suppress("UNCHECKED_CAST")
    private fun <T : Any> detail(key: String, make: () -> T): T {
        val kept = details.remove(key) as T? ?: make()
        details[key] = kept
        while (details.size > 24) details.remove(details.keys.first())
        return kept
    }
    fun album(id: String) = detail("album $id") { kept("album", id, SavedAlbum.serializer(), { it.page }, ::SavedAlbum) { music.album(id) } }
    fun playlist(card: Card) = detail("playlist ${card.id}") { PlaylistModel(this, card) }
    fun artist(id: String) = detail("artist $id") { kept("artist", id, SavedArtist.serializer(), { it.page }, ::SavedArtist) { music.artist(id) } }

    /** A page that is there at once the next time, as it was, until the real one has come. */
    internal fun <T : Any, S> kept(kind: String, id: String, type: KSerializer<S>, open: (S) -> T, save: (T) -> S, load: suspend () -> T): Loader<T> {
        val store = graph.pages ?: return Loader(scope, block = load)
        // Whose page it is was decided when it was asked for.
        val mine = who ?: "guest"
        return Loader(scope, { store.page(mine, kind, id, type)?.let(open) }, { if ((who ?: "guest") == mine) store.keep(mine, kind, id, type, save(it)) }, load)
    }
    fun mood(params: String) = detail("mood $params") { Loader(scope) { music.mood(params) } }
    internal fun path(from: Track, to: Track) = detail("path ${from.videoId} ${to.videoId}") { tide.ui.path.PathModel(this, from, to) }
    fun lyrics(track: Track) = detail("lyrics ${track.videoId}") { Loader(scope) { LyricsResult(music.lyrics(track)) } }

    // Messages.

    var message by mutableStateOf<Message?>(null)
    fun say(text: String, action: String? = null, run: () -> Unit = {}) { message = Message(text, action, run) }

    /** Runs an account or network action; a failure becomes one plain line. */
    fun act(failure: String, done: String? = null, undo: () -> Unit = {}, block: suspend () -> Unit): Job = scope.launch {
        try {
            block()
            if (done != null) say(done)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            undo()
            if (e is MusicError.NeedsSignIn || e is MusicError.SignedOut) say(shortProblem(failure, e), "Sign in") { signIn() } else say(shortProblem(failure, e))
        }
    }

    // Account.

    var signingIn by mutableStateOf(false); private set
    fun signIn() {
        if (signingIn) return
        signingIn = true
        act("Couldn't sign in") {
            try { if (graph.platform.signIn()) say("You're signed in") } finally { signingIn = false }
        }
    }

    // Songs.

    /** Ratings seen or set this session, shared with the lock screen and the car. */
    var ratings by mutableStateOf(graph.ratings.values.value); private set
    private fun keep(videoId: String, rating: Rating) { graph.ratings.put(videoId, rating); ratings = graph.ratings.values.value }
    val artColors = mutableStateMapOf<String, Color>()

    fun learnRating(videoId: String) {
        if (videoId in ratings || graph.session.account.value == null) return
        scope.launch {
            try { val account = graph.session.account.value
                music.rating(videoId).let { if (graph.session.account.value == account) graph.ratings.putIfAbsent(videoId, it) } } catch (e: CancellationException) { throw e } catch (_: Throwable) { }
        }
    }

    fun rate(track: Track, rating: Rating) {
        if (graph.session.account.value == null) { say("Sign in to like songs", "Sign in") { signIn() }; return }
        val before = ratings[track.videoId] ?: Rating.None
        val next = if (before == rating) Rating.None else rating
        keep(track.videoId, next)
        val done = when (next) { Rating.Liked -> "Added to Liked Songs"; Rating.Disliked -> "You'll hear less like this"; Rating.None -> "Rating removed" }
        act("Couldn't rate the song", done, undo = { keep(track.videoId, before) }) { music.rate(track.videoId, next) }
    }

    fun play(tracks: List<Track>, index: Int = 0, title: String = "", playlistId: String? = null, shuffle: Boolean = false) {
        if (tracks.isEmpty()) return
        player.play(tracks, index, title, playlistId, shuffle)
    }

    /** One song from a shelf or search starts with its radio behind it, so music keeps going. */
    fun playSong(track: Track) = player.playRadio(track)

    fun tap(card: Card) = when (card.kind) {
        CardKind.Song -> playSong(card.toTrack())
        CardKind.Album -> open(Route.Album(card))
        CardKind.Playlist -> open(Route.Playlist(card))
        CardKind.Artist -> open(Route.Artist(card))
    }

    /** Plays an album or a playlist without opening it. */
    fun playAll(card: Card, shuffle: Boolean = false) {
        act("Couldn't play ${card.title}") {
            if (card.kind == CardKind.Album) {
                val page = music.album(card.id)
                play(page.tracks, title = page.card.title, playlistId = page.audioPlaylistId, shuffle = shuffle)
            } else playlist(card).play(shuffle = shuffle)
        }
    }

    // New songs from Smart shuffle.

    /** Those the listener kept, and where each went; null while it is on its way. */
    internal val kept = mutableStateMapOf<String, Card?>()

    /** Puts a new song where it belongs: the listener's own playlist that plays, or else Liked Songs. False when it can't. */
    internal fun keepSong(track: Track): Boolean {
        val id = track.videoId
        if (id in kept) return false
        if (graph.session.account.value == null) { say("Sign in to keep songs", "Sign in") { signIn() }; return false }
        val before = ratings[id] ?: Rating.None
        kept[id] = null; mine(track, true)
        act("Couldn't keep ${track.title}", undo = { kept.remove(id); mine(track, false) }) {
            val place = ownList()
            put(track, place)
            kept[id] = place
            message = Message("Kept in ${place.title}", "Undo", { letGo(track, place, before) }, "Change") { sheet = Sheet.AddToPlaylist(listOf(track), place) }
        }
        return true
    }

    private fun letGo(track: Track, place: Card, before: Rating) {
        kept.remove(track.videoId); mine(track, false)
        act("Couldn't take it out of ${place.title}", undo = { kept[track.videoId] = place; mine(track, true) }) { take(track, place, before) }
    }

    /** Puts a kept song somewhere else. */
    internal fun moveKept(track: Track, from: Card, to: Card) {
        sheet = null
        if (from.id == to.id) return
        act("Couldn't move it to ${to.title}", "Kept in ${to.title}") { put(track, to); kept[track.videoId] = to; take(track, from, Rating.None) }
    }

    private fun mine(track: Track, yes: Boolean) { player.state.value.queue.indexOfFirst { it.videoId == track.videoId && it.suggested == yes }.let { if (it >= 0) player.keepSuggestion(it, yes) } }

    private suspend fun ownList(): Card {
        val queue = player.state.value
        val id = queue.contextPlaylistId?.takeIf { it.startsWith("PL") } ?: return LikedSongs
        val page = playlist(Card(CardKind.Playlist, id, queue.contextTitle)).also { it.ensure() }.page
        // Whose it is only the real page says, not the one kept from another day.
        page.settle()
        return page.value?.takeIf { it.owned }?.card ?: LikedSongs
    }

    private suspend fun put(track: Track, place: Card) {
        if (place.id == LIKED_ID) { music.rate(track.videoId, Rating.Liked); keep(track.videoId, Rating.Liked) }
        else { music.addToPlaylist(place.id, listOf(track.videoId)); (details["playlist ${place.id}"] as? PlaylistModel)?.stale() }
    }

    private suspend fun take(track: Track, place: Card, before: Rating) {
        if (place.id == LIKED_ID) { music.rate(track.videoId, before); keep(track.videoId, before); return }
        // Only the row's own number takes it out, and that stands in the list as it is now.
        val model = playlist(place)
        model.page.reload().join()
        val row = model.tracks.all().lastOrNull { it.videoId == track.videoId && it.setVideoId != null } ?: throw MusicError.Unavailable("It isn't there any more")
        music.removeFromPlaylist(place.id, listOf(row))
        model.stale()
    }

    fun playNext(tracks: List<Track>) { player.playNext(tracks); say(if (tracks.size == 1) "Plays next" else "${count(tracks.size, "song")} play next") }
    fun addToQueue(tracks: List<Track>) { player.addToQueue(tracks); say(if (tracks.size == 1) "Added to queue" else "${count(tracks.size, "song")} added to queue") }
    fun download(tracks: List<Track>) { graph.downloads.add(tracks); say(if (tracks.size == 1) "Downloading" else "Downloading ${count(tracks.size, "song")}") }

    fun addToPlaylist(card: Card, tracks: List<Track>) {
        sheet = null
        act("Couldn't add to ${card.title}", "Added to ${card.title}") {
            music.addToPlaylist(card.id, tracks.map { it.videoId })
            (details["playlist ${card.id}"] as? PlaylistModel)?.stale()
        }
    }

    fun createPlaylist(title: String, tracks: List<Track>) {
        sheet = null
        act("Couldn't create the playlist") {
            val id = music.createPlaylist(title, tracks.map { it.videoId })
            val card = Card(CardKind.Playlist, id, title, if (tracks.isEmpty()) "" else count(tracks.size, "song"))
            library.playlists.items = listOf(card) + library.playlists.items
            say("Created $title", "Open") { open(Route.Playlist(card)) }
        }
    }

    fun renamePlaylist(card: Card, title: String) {
        sheet = null
        act("Couldn't rename the playlist", "Renamed") {
            music.renamePlaylist(card.id, title)
            library.playlists.items = library.playlists.items.map { if (it.id == card.id) it.copy(title = title) else it }
            (details["playlist ${card.id}"] as? PlaylistModel)?.rename(title)
        }
    }

    fun deletePlaylist(card: Card) {
        sheet = null
        act("Couldn't delete the playlist", "Deleted ${card.title}") {
            music.deletePlaylist(card.id)
            library.playlists.items = library.playlists.items.filter { it.id != card.id }
            details.remove("playlist ${card.id}")
            stacks.values.forEach { stack -> stack.removeAll { it is Route.Playlist && it.card.id == card.id } }
        }
    }

    fun openArtist(track: Track) {
        val known = track.artists.filter { it.id.isNotEmpty() }
        when (known.size) {
            0 -> { search.submit(track.artist); sheet = null; path = null; playerOpen = false; tab = Tab.Search }
            1 -> open(Route.Artist(Card(CardKind.Artist, known[0].id, known[0].name)))
            else -> sheet = Sheet.Artists(track)
        }
    }

    fun openAlbum(track: Track) { track.albumId?.let { open(Route.Album(Card(CardKind.Album, it, track.album, track.artist, track.artworkUrl))) } }
    fun share(track: Track) = graph.platform.share("${track.title}, ${track.artist}\n${track.songUrl()}")
    fun share(card: Card) = graph.platform.share("${card.title}\n${card.url()}")

    // Home and recommendations, as this listener wants them.

    internal val who get() = graph.session.account.value?.let(::accountNumber)
    fun pins(settings: tide.Settings): List<Card> = who?.let { settings.pins[it] }.orEmpty()
    fun isPinned(card: Card) = pins(graph.settings.settings.value).any { it.id == card.id && it.kind == card.kind }

    fun pin(card: Card, on: Boolean) {
        val me = who ?: return
        graph.settings.update { s ->
            val rest = s.pins[me].orEmpty().filterNot { it.id == card.id && it.kind == card.kind }
            s.copy(pins = s.pins + (me to if (on) (rest + card).takeLast(MAX_PINS) else rest))
        }
        say(if (on) "Pinned to Home" else "Removed from Home")
    }

    /** True while older plays are being fetched. */
    var filling by mutableStateOf(false); private set
    private var filler: Job? = null
    private var fillingFor: String? = null

    /**
     * Gives a new "Your tide" something to show: the account's own YouTube Music history, fetched once. Not where Tide
     * has counted for two weeks already, and not after the listener deleted it, unless it is [asked] for.
     */
    fun fillTide(asked: Boolean = false) {
        val store = graph.listening ?: return
        val account = graph.session.account.value ?: return
        if (!graph.settings.settings.value.keepListening) return
        val who = listenerKey(account)
        if (filling && fillingFor == who) return
        filler?.cancel()
        filling = true; fillingFor = who
        val since = store.cleared.value
        filler = scope.launch {
            try {
                val thin = store.plays(who).none { it.at < clock.now() - THIN_MS }
                if (!asked && (store.filling(who) != Filling.Open || !thin)) return@launch
                val history = music.history()
                // Another account may have taken over while this one's history was on its way.
                if (graph.session.account.value == account && graph.settings.settings.value.keepListening) store.fill(who, history, clock.now(), clock.zone, since)
            } catch (e: CancellationException) { throw e } catch (e: Throwable) {
                // Tried again the next time the page opens. The page works without it.
                if (asked) say(shortProblem("Couldn't get your history", e))
            } finally { if (fillingFor == who) filling = false }
        }
    }

    fun forgetListening() { act("Couldn't delete your listening", "Your listening is deleted") { graph.listening?.clear(listenerKey(graph.session.account.value)) } }

    fun isBlocked(artist: ArtistRef) = graph.settings.settings.value.blockedArtists.any { it.same(artist) }

    fun block(artist: ArtistRef, on: Boolean) {
        graph.settings.update { s -> s.copy(blockedArtists = s.blockedArtists.filterNot { it.same(artist) } + if (on) listOf(artist) else emptyList()) }
        if (!on) { say("${artist.name} can be recommended again"); return }
        // What was already offered goes too; what the listener chose stays.
        val state = player.state.value
        val gone = state.queue.withIndex().filter { (i, t) -> i > state.index && (t.recommended || t.suggested) && listOf(t).without(listOf(artist)).isEmpty() }.map { it.index }
        gone.asReversed().forEach(player::removeAt)
        say("You won't be offered ${artist.name}", "Undo") { block(artist, false) }
    }

    private fun ArtistRef.same(other: ArtistRef) = if (id.isNotEmpty() && other.id.isNotEmpty()) id == other.id else name.equals(other.name, true)

    // Links.

    /** Shows what a link from another app leads to. A song plays at once: that is what sharing one is for. */
    fun follow(target: LinkTarget) {
        sheet = null; lyricDraft = null; poster = null; tale = null; path = null; taleDue = false
        when (target) {
            is LinkTarget.Song -> act("Couldn't play the song") {
                val track = music.trackOf(target.videoId) ?: throw MusicError.Unavailable("This song isn't available")
                playSong(track); playerOpen = true
            }
            is LinkTarget.Playlist -> open(Route.Playlist(Card(CardKind.Playlist, target.id, "Playlist")))
            is LinkTarget.Album -> open(Route.Album(Card(CardKind.Album, target.id, "Album")))
            is LinkTarget.Artist -> open(Route.Artist(Card(CardKind.Artist, target.id, "Artist")))
        }
    }

    // A newer Tide.

    private suspend fun lookForUpdate() {
        val updates = graph.updates ?: return
        val settings = graph.settings.settings.value
        if (!settings.checkForUpdates || clock.now() - settings.updateCheckedMs < UPDATE_EVERY_MS) return
        // The first page matters more.
        delay(20_000)
        val found = updates.newerThan(graph.platform.versionName)
        graph.settings.update { it.copy(updateCheckedMs = clock.now(), updateFound = found?.version.orEmpty()) }
        if (found != null) say("Tide ${found.version} is out", "See it") { graph.platform.openUrl(found.page) }
    }

    // The one thing Tide asks for.

    var askingStar by mutableStateOf(false); private set
    internal fun askStar() { askingStar = true }
    fun answerStar(open: Boolean) {
        askingStar = false
        graph.settings.update { it.copy(starAnswered = true) }
        if (open) graph.platform.openUrl(SOURCE_URL) else say("Closed for good. Tide won't ask again.")
    }

    init {
        if (!graph.settings.settings.value.starAnswered) {
            graph.settings.update { it.copy(launches = (it.launches + 1).coerceAtMost(STAR_AFTER_LAUNCHES), firstOpenedMs = if (it.firstOpenedMs == 0L) clock.now() else it.firstOpenedMs) }
            // Only someone who keeps coming back is asked, and never as they arrive.
            if (starDue(graph.settings.settings.value, clock.now())) scope.launch { delay(STAR_DELAY_MS); askStar() }
        }
        scope.launch { graph.ratings.values.collect { ratings = it } }
        scope.launch { lookForUpdate() }
        // A different listener means different pages.
        scope.launch {
            graph.session.account.map { it?.let { a -> a.index to (a.pageId ?: a.handle) } }.distinctUntilChanged().drop(1).collect {
                details.clear(); kept.clear(); graph.ratings.clear()
                home.reset(); library.reset()
                home.ensure()
                currentId.value?.let(::learnRating)
            }
        }
        scope.launch { currentId.collect { it?.let(::learnRating) } }
        scope.launch {
            now.map { it.error }.distinctUntilChanged().collect { reason ->
                if (reason == null) return@collect
                delay(50)
                // When the queue has already moved on, Skip would drop a song that is fine.
                val stuck = !now.value.playing && now.value.error != null
                if (stuck) say(reason, "Skip") { player.next() } else say(reason)
            }
        }
    }

    companion object {
        private var latest: TideUi? = null
        /** The same state for the same graph, across rotations and window changes. */
        fun of(graph: AppGraph): TideUi = latest?.takeIf { it.graph === graph } ?: TideUi(graph).also { latest?.scope?.coroutineContext?.get(Job)?.cancel(); latest = it }
    }
}

const val SOURCE_URL = "https://github.com/yotam1001/tide-music"
internal const val STAR_AFTER_LAUNCHES = 12
private const val STAR_AFTER_MS = 7 * 24 * 60 * 60_000L
private const val STAR_DELAY_MS = 10 * 60_000L

/** A dozen starts over at least a week. Phones close and reopen apps far more often than computers do. */
internal fun starDue(settings: tide.Settings, now: Long) =
    !settings.starAnswered && settings.launches >= STAR_AFTER_LAUNCHES && settings.firstOpenedMs > 0 && now - settings.firstOpenedMs >= STAR_AFTER_MS

private const val MAX_PINS = 8
/** Older than this, Tide's own record is enough. */
private const val THIN_MS = 14 * 24 * 60 * 60_000L
private const val UPDATE_EVERY_MS = 24 * 60 * 60_000L

class LyricsResult(val lyrics: Lyrics?)

fun PlayerState.durationMs(): Long = engine.durationMs.takeIf { it > 0 } ?: (current?.durationSeconds ?: 0) * 1000L
