package tide.ui.state

import tide.player.Download
import tide.data.SavedHome
import tide.data.recapCards
import tide.data.SavedPlaylist
import tide.data.parseLink
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import tide.model.*

@Stable
class HomeModel(private val ui: TideUi) {
    val shelves = Pager(ui.scope, same = { it.title }) { ui.music.home(it) }
    val explore = Loader(ui.scope) { ui.music.explore() }
    var mood by mutableStateOf<MoodCategory?>(null); private set

    private var shownFor: String? = null
    private var keeping: Job? = null

    fun ensure() {
        shelves.ensure(); explore.ensure(); if (ui.graph.session.account.value != null) ui.library.playlists.ensure()
        val store = ui.graph.pages ?: return
        val who = ui.who ?: return
        if (shownFor == who) return
        shownFor = who
        // Last time's page at once; the one that was just asked for takes its place.
        keeping?.cancel()
        keeping = ui.scope.launch {
            store.home(who)?.let { old -> shelves.show(old.shelves); old.explore?.let(explore::show); ui.library.playlists.show(old.playlists) }
            // A moment after the real page, so that its covers and the playlists are there too; without a connection that can take long.
            var looks = 0
            // All of it, or the next start would again run into the end of a short page.
            do delay(4_000) while (!shelves.started || shelves.stale || (shelves.loading || shelves.canLoadMore) && looks++ < 8)
            store.keepHome(who, SavedHome(shelves.items.dropLast(shelves.kept).take(24), explore.value, ui.library.playlists.items.take(12)))
            recapCards(shelves.items.flatMap { it.cards }).let { if (it.isNotEmpty()) store.sawRecaps(who, it) }
        }
    }
    fun refresh(): Job = ui.scope.launch { explore.reload(); ui.library.playlists.takeIf { ui.graph.session.account.value != null }?.reload(); shelves.reload().join() }
    /** Whatever of this page failed is asked for once more. */
    fun again() {
        if (shelves.error != null) shelves.retry()
        if (explore.error != null) explore.reload() else explore.ensure()
        if (ui.library.playlists.error != null) ui.library.playlists.retry()
    }
    fun choose(next: MoodCategory?) { mood = next; next?.let { ui.mood(it.params).ensure() } }
    fun reset() {
        mood = null; shelves.reset()
        shownFor = null; keeping?.cancel()
        // Nothing of an account stays behind when it signs out.
        if (ui.graph.session.account.value == null) ui.graph.pages?.let { store -> ui.scope.launch { store.clear() } }
    }

    /** The desktop order, then whatever else the service lists as a mood. */
    val moods: List<MoodCategory> get() {
        val all = explore.value?.categories.orEmpty()
        val first = listOf("Chill", "Focus", "Workout", "Energize", "Feel good", "Party", "Romance", "Sleep", "Commute", "Throwback")
            .mapNotNull { name -> all.firstOrNull { it.title.equals(name, true) } ?: all.firstOrNull { it.title.startsWith(name, true) } }
        return first.ifEmpty { all.take(10) }.distinctBy { it.params }
    }

    val supermix: Card? get() = shelves.items.firstNotNullOfOrNull { shelf ->
        shelf.cards.firstOrNull { it.kind == CardKind.Playlist && it.id.startsWith("RDTMAK") && it.title.filterNot(Char::isWhitespace).lowercase() in setOf("mysupermix", "yoursupermix", "supermix") }
    }
}

@Stable
class SearchModel(private val ui: TideUi) {
    var text by mutableStateOf("")
        private set
    /** What the results on screen belong to; null while typing or exploring. */
    var submitted by mutableStateOf<String?>(null); private set
    var filter by mutableStateOf(SearchFilter.All); private set
    var suggestions by mutableStateOf(Suggestions()); private set
    var results by mutableStateOf<Pager<Shelf>?>(null); private set
    private var typing: Job? = null

    val recent get() = ui.graph.settings.settings.value.searchHistory
    val canGoBack get() = submitted != null || text.isNotEmpty()

    fun type(next: String) {
        if (next == text) return
        text = next; submitted = null; results = null
        typing?.cancel()
        if (next.isBlank()) { suggestions = Suggestions(); return }
        typing = ui.scope.launch {
            delay(180)
            // Suggestions are a help, not a page: when they fail the listener can still search.
            suggestions = try { ui.music.suggestions(next.trim()) } catch (e: CancellationException) { throw e } catch (_: Throwable) { Suggestions() }
        }
    }

    fun submit(query: String = text) {
        val clean = query.trim()
        if (clean.isEmpty()) return
        typing?.cancel()
        // A pasted link is an address, not words to look for.
        parseLink(clean)?.let { back(); ui.follow(it); return }
        text = clean; submitted = clean
        ui.graph.settings.update { s -> s.copy(searchHistory = (listOf(clean) + s.searchHistory.filter { !it.equals(clean, true) }).take(12)) }
        run()
    }

    fun narrow(next: SearchFilter) { if (filter != next) { filter = next; run() } }
    fun forget(query: String?) = ui.graph.settings.update { s -> s.copy(searchHistory = if (query == null) emptyList() else s.searchHistory - query) }
    fun back() { text = ""; submitted = null; results = null; suggestions = Suggestions(); filter = SearchFilter.All }

    private fun run() {
        val query = submitted ?: return
        val filter = filter
        results = Pager(ui.scope) { if (it == null) ui.music.search(query, filter) else ui.music.searchMore(it) }.also { it.reload() }
    }
}

@Stable
class LibraryModel(private val ui: TideUi) {
    var section by mutableStateOf(LibrarySection.Playlists)
    private val card: (Card) -> Any = { it.kind to it.id }
    val playlists = Pager(ui.scope, card) { from -> ui.music.libraryPlaylists(from).let { p -> p.copy(items = p.items.filter { it.id != LIKED_ID }) } }
    val albums = Pager(ui.scope, card) { ui.music.libraryAlbums(it) }
    val artists = Pager(ui.scope, card) { ui.music.libraryArtists(it) }
    val songs = Pager(ui.scope) { ui.music.librarySongs(it) }
    val history = Loader(ui.scope) { ui.music.history() }
    var downloadOrder by mutableStateOf(DownloadOrder.Recent)

    fun ensure() {
        if (ui.graph.session.account.value == null) return
        when (section) {
            LibrarySection.Playlists -> playlists.ensure()
            LibrarySection.Albums -> albums.ensure()
            LibrarySection.Artists -> artists.ensure()
            LibrarySection.Songs -> songs.ensure()
            LibrarySection.History -> history.ensure()
            LibrarySection.Downloads -> {}
        }
    }

    fun refresh(): Job = when (section) {
        LibrarySection.Playlists -> playlists.reload()
        LibrarySection.Albums -> albums.reload()
        LibrarySection.Artists -> artists.reload()
        LibrarySection.Songs -> songs.reload()
        LibrarySection.History -> history.reload()
        LibrarySection.Downloads -> ui.scope.launch { }
    }

    fun reset() {
        listOf(playlists, albums, artists).forEach { it.reset() }
        songs.reset(); history.reset()
        ensure()
    }
}

/** How downloads are laid out. */
enum class DownloadOrder(val label: String) { Recent("Newest first"), Artist("By artist"), Album("By album") }

/** Downloads under headings; one without a heading when they are only sorted. Newest is what was asked for last. */
internal fun arranged(items: List<Download>, by: DownloadOrder): List<Pair<String, List<Download>>> = when (by) {
    DownloadOrder.Recent -> listOf("" to items.asReversed())
    DownloadOrder.Artist -> items.groupBy { it.track.artists.firstOrNull()?.name ?: it.track.artist }.toList().sortedBy { it.first.lowercase() }.map { (artist, songs) -> artist to songs.sortedWith(compareBy({ it.track.album.lowercase() }, { it.track.title.lowercase() })) }
    DownloadOrder.Album -> items.groupBy { it.track.album }.toList().sortedBy { (album, _) -> album.lowercase().ifEmpty { "\uFFFF" } }.map { (album, songs) -> album.ifEmpty { "Singles and videos" } to songs }
}

enum class SortBy(val label: String) { Own("Playlist order"), Title("Title"), Artist("Artist"), Album("Album"), Length("Length") }

@Stable
class PlaylistModel(private val ui: TideUi, val card: Card) {
    val page: Loader<PlaylistPage> = ui.kept("playlist", card.id, SavedPlaylist.serializer(), { old -> old.page.also { tracks.show(it.tracks.items) } }, ::SavedPlaylist) { ui.music.playlist(card.id).also { tracks.start(it.tracks) } }
    val tracks = Pager(ui.scope) { from -> if (from == null) Page(emptyList<Track>()) else ui.music.playlistMore(from) }
    var find by mutableStateOf<String?>(null)
    var sort by mutableStateOf(SortBy.Own); private set
    var editing by mutableStateOf(false)
    private var old = false
    /** Counts presses of play, so only the last adds the rest of the list. */
    private var plays = 0

    val title get() = page.value?.card?.title ?: card.title
    fun ensure() { if (old) { old = false; page.reload() } else page.ensure() }
    fun stale() { old = true }
    fun rename(title: String) { page.value = page.value?.let { it.copy(card = it.card.copy(title = title)) } }

    /** Searching and sorting need the whole list, not the part already scrolled. */
    fun search(text: String?) { find = text; if (!text.isNullOrBlank()) ui.scope.launch { tracks.all() } }
    fun order(by: SortBy) { sort = by; editing = false; if (by != SortBy.Own) ui.scope.launch { tracks.all() } }

    fun shown(items: List<Track>, find: String?, sort: SortBy): List<Track> {
        val kept = if (find.isNullOrBlank()) items else items.filter { find.trim().let { q -> it.title.contains(q, true) || it.artist.contains(q, true) || it.album.contains(q, true) } }
        return when (sort) {
            SortBy.Own -> kept
            SortBy.Title -> kept.sortedBy { it.title.lowercase() }
            SortBy.Artist -> kept.sortedBy { it.artist.lowercase() }
            SortBy.Album -> kept.sortedBy { it.album.lowercase() }
            SortBy.Length -> kept.sortedBy { it.durationSeconds ?: Int.MAX_VALUE }
        }
    }

    /** Starts at once with what is loaded, then adds the rest of a long list behind it. */
    suspend fun play(list: List<Track>? = null, index: Int = 0, shuffle: Boolean = false) {
        val mine = ++plays
        // Last time's songs start at once; the list as it is today adds the rest.
        page.peek()
        if (page.value == null) page.reload().join() else page.ensure()
        if (page.value == null) page.error?.let { throw it }
        val first = list ?: tracks.items
        val old = tracks.stale
        if (first.isEmpty()) { ui.say("This playlist is empty"); return }
        ui.play(first, index, title, card.id, shuffle)
        if (list != null && list.size != tracks.items.size) return
        val known = first.mapTo(HashSet()) { it.videoId }
        if (old) page.settle()
        val rest = if (old) tracks.all().filter { it.videoId !in known } else tracks.all().drop(first.size)
        if (mine == plays && rest.isNotEmpty() && ui.player.state.value.contextPlaylistId == card.id) ui.player.extend(rest)
    }

    fun remove(track: Track) {
        val before = tracks.items
        tracks.items = before - track
        ui.act("Couldn't remove the song", "Removed from $title", undo = { tracks.items = before }) { ui.music.removeFromPlaylist(card.id, listOf(track)) }
    }

    fun move(from: Int, to: Int) {
        val before = tracks.items
        if (from == to || from !in before.indices || to !in before.indices) return
        val moved = before[from]
        val id = moved.setVideoId ?: return
        val after = before.toMutableList().apply { removeAt(from); add(to, moved) }
        tracks.items = after
        ui.act("Couldn't move the song", undo = { tracks.items = before }) { ui.music.moveInPlaylist(card.id, id, after.getOrNull(to + 1)?.setVideoId) }
    }

    fun setSaved(saved: Boolean) {
        val before = page.value
        page.value = before?.copy(saved = saved)
        ui.act("Couldn't change your library", if (saved) "Saved to your library" else "Removed from your library", undo = { page.value = before }) { ui.music.setPlaylistSaved(card.id, saved) }
    }
}
