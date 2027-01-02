package tide.ui.screens

import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import tide.model.Card
import tide.model.Track
import tide.player.Download
import tide.player.DownloadStatus
import tide.ui.moments.MomentsDoor
import tide.ui.parts.*
import tide.ui.state.*
import tide.ui.theme.Icons
import tide.ui.theme.Tide

@Composable
fun LibraryScreen() {
    val ui = LocalUi.current
    val library = ui.library
    val section = library.section
    val account by ui.graph.session.account.collectAsState()
    val downloaded = rememberDownloaded()
    val current by ui.currentId.collectAsState()
    val now by ui.now.collectAsState()
    val edges = LocalEdges.current
    val settings by ui.graph.settings.settings.collectAsState()
    val covers = settings.libraryCovers
    // Each section keeps its own place.
    val lists = LibrarySection.entries.associateWith { key(it) { rememberLazyListState() } }
    val list = lists.getValue(section)
    LaunchedEffect(section, account == null) { library.ensure() }
    LaunchedEffect(ui.topRequests) { if (ui.topRequests > 0) list.animateScrollToItem(0) }

    Column(Modifier.fillMaxSize().padding(top = edges.top)) {
        Row(Modifier.padding(start = edges.side, end = 8.dp, top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Words("Library", Tide.type.hero, Modifier.weight(1f).semantics { heading() })
            if (account != null && (section == LibrarySection.Playlists || section == LibrarySection.Artists)) IconAction(if (covers) Icons.Rows else Icons.Grid, if (covers) "Show as a list" else "Show as covers", tint = Tide.colors.muted) { ui.graph.settings.update { it.copy(libraryCovers = !covers) } }
            if (account != null) IconAction(Icons.Plus, "New playlist") { ui.sheet = Sheet.NewPlaylist() }
        }
        ChipRow(LibrarySection.entries.map { it.label }, section.ordinal) { library.section = LibrarySection.entries[it] }
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val maxAcross = maxWidth
            val columns = (maxWidth / 180.dp).toInt().coerceIn(2, 6)
            val tile = (maxWidth - edges.side * 2 - 14.dp * (columns - 1)) / columns
            val padding = PaddingValues(top = 8.dp, bottom = edges.bottom + 24.dp)
            when {
                section == LibrarySection.Downloads -> Downloads(list, padding, current, now.playing)
                account == null -> LazyColumn(Modifier.fillMaxSize(), contentPadding = padding) {
                    // Counted on the phone, so it is there without an account.
                    item { TideCard() }
                    item { MomentsDoor() }
                    item { SignInNotice("Your library lives in your account", "Sign in to see your playlists, songs, albums and artists here. Downloads work without an account.") }
                }
                else -> Refreshable({ library.refresh() }) {
                    LazyColumn(Modifier.fillMaxSize(), list, contentPadding = padding, cacheWindow = Ready) {
                        when (section) {
                            LibrarySection.Playlists -> {
                                val start: @Composable ColumnScope.() -> Unit = { MainButton("New playlist", icon = Icons.Plus) { ui.sheet = Sheet.NewPlaylist() } }
                                item(key = "pinned") { Column {
                                    val saved = downloaded.size
                                    Row(Modifier.padding(horizontal = edges.side, vertical = 6.dp), Arrangement.spacedBy(12.dp)) {
                                        Pinned("Liked Songs", "Every song you liked", Icons.Heart, Color(0xFFD65A80), Color(0xFF7A1F42), Modifier.weight(1f)) { ui.tap(LikedSongs) }
                                        Pinned("Downloads", if (saved == 0) "Nothing saved yet" else count(saved, "song"), Icons.Download, Color(0xFF3E8E9B), Color(0xFF123B52), Modifier.weight(1f)) { library.section = LibrarySection.Downloads }
                                    }
                                    TideCard()
                                    MomentsDoor()
                                } }
                                if (covers) grid(library.playlists, ui, columns, tile, Icons.Queue, "No playlists yet", "Make one for a mood, a trip or a person.", start)
                                else cards(library.playlists, ui, Icons.Queue, "No playlists yet", "Make one for a mood, a trip or a person.", start)
                            }
                            LibrarySection.Artists -> if (covers) grid(library.artists, ui, columns + 1, (maxAcross - edges.side * 2 - 14.dp * columns) / (columns + 1), Icons.Person, "No artists yet", "Artists you subscribe to or play a lot show up here.") else cards(library.artists, ui, Icons.Person, "No artists yet", "Artists you subscribe to or play a lot show up here.")
                            LibrarySection.Albums -> grid(library.albums, ui, columns, tile, Icons.Disc, "No albums yet", "Save an album and it shows up here.")
                            LibrarySection.Songs -> songs(library.songs, ui, current, now.playing, downloaded)
                            LibrarySection.History -> { item(key = "tide") { TideCard() }; history(library.history, ui, current, now.playing) }
                            LibrarySection.Downloads -> {}
                        }
                    }
                    when (section) {
                        LibrarySection.Playlists -> list.LoadMore(library.playlists)
                        LibrarySection.Artists -> list.LoadMore(library.artists)
                        LibrarySection.Albums -> list.LoadMore(library.albums)
                        LibrarySection.Songs -> list.LoadMore(library.songs)
                        else -> {}
                    }
                }
            }
        }
    }
}

/** What follows a growing list: skeletons, a retry, or nothing. */
internal fun <T : Any> LazyListScope.tail(pager: Pager<T>, bones: @Composable () -> Unit, empty: @Composable () -> Unit) {
    val error = pager.error
    when {
        pager.initial -> item(key = " bones") { bones() }
        error != null && pager.items.isEmpty() -> item(key = " error") { Failed(error) { pager.retry() } }
        error != null -> item(key = " more") { FailedRow(error) { pager.retry() } }
        pager.hasMore -> item(key = " more") { MoreComing() }
        pager.items.isEmpty() -> item(key = " empty") { empty() }
    }
}

private fun LazyListScope.cards(pager: Pager<Card>, ui: TideUi, icon: androidx.compose.ui.graphics.vector.ImageVector, title: String, body: String, action: @Composable ColumnScope.() -> Unit = {}) {
    items(pager.items, key = { it.id }) { card -> CardRow(card, Modifier.animateItem(), art = 56.dp, onMenu = menuFor(card)) { ui.tap(card) } }
    tail(pager, { RowBones(7, 56.dp) }) { Notice(icon, title, body, actions = action) }
}

/** One of the two shelves every library has. */
@Composable
private fun Pinned(title: String, detail: String, icon: androidx.compose.ui.graphics.vector.ImageVector, from: Color, to: Color, modifier: Modifier, onClick: () -> Unit) {
    val ink = Color(0xFFFFF8F6)
    Box(modifier.heightIn(min = 104.dp).clip(RoundedCornerShape(18.dp)).background(Brush.linearGradient(listOf(from, to))).tap(onClick, null, "Open")) {
        Box(Modifier.matchParentSize().drawBehind { tideLines(ink, lines = 9, turn = .6f, strength = .22f) })
        Icon(icon, null, Modifier.align(Alignment.TopEnd).padding(14.dp).size(24.dp), ink.copy(alpha = .92f))
        Column(Modifier.align(Alignment.BottomStart).padding(start = 14.dp, end = 14.dp, top = 44.dp, bottom = 12.dp)) {
            Words(title, Tide.type.card, color = ink, lines = 2)
            Words(detail, Tide.type.meta, color = ink.copy(alpha = .82f), lines = 2)
        }
    }
}

private fun LazyListScope.grid(pager: Pager<Card>, ui: TideUi, columns: Int, tile: Dp, icon: androidx.compose.ui.graphics.vector.ImageVector, title: String, body: String, action: @Composable ColumnScope.() -> Unit = {}) {
    items(pager.items.chunked(columns), key = { it.first().id }) { row ->
        Row(Modifier.padding(horizontal = LocalEdges.current.side, vertical = 7.dp), Arrangement.spacedBy(14.dp)) { row.forEach { card -> CardTile(card, tile, onMenu = menuFor(card)) { ui.tap(card) } } }
    }
    tail(pager, { ShelfBones(2, tile) }) { Notice(icon, title, body, actions = action) }
}

private fun LazyListScope.songs(pager: Pager<Track>, ui: TideUi, current: String?, playing: Boolean, downloaded: Set<String>) {
    if (pager.items.isNotEmpty()) item(key = " play") { PlayBar(pager.items.size, pager.hasMore, pager.items, "Your songs") }
    itemsIndexed(pager.items, key = { i, t -> "$i ${t.videoId}" }) { i, track ->
        SongRow(track, track.videoId == current, playing, downloaded = track.videoId in downloaded, onMenu = { ui.sheet = Sheet.Song(track) }) { ui.play(pager.items, i, "Your songs") }
    }
    tail(pager, { RowBones(9) }) { Notice(Icons.Note, "No songs yet", "Songs you save to your library show up here.") }
}

@Composable
private fun PlayBar(size: Int, more: Boolean, tracks: List<Track>, title: String) {
    val ui = LocalUi.current
    FlowRow(Modifier.fillMaxWidth().padding(horizontal = LocalEdges.current.side, vertical = 8.dp), Arrangement.spacedBy(10.dp), Arrangement.spacedBy(8.dp)) {
        MainButton("Play", icon = Icons.Play) { ui.play(tracks, title = title) }
        QuietButton("Shuffle", icon = Icons.Shuffle) { ui.play(tracks, title = title, shuffle = true) }
    }
}

private fun LazyListScope.history(loader: Loader<List<Pair<String, List<Track>>>>, ui: TideUi, current: String?, playing: Boolean) {
    val days = loader.value
    when {
        days != null && days.all { it.second.isEmpty() } -> item { Notice(Icons.History, "No history yet", "What you play in YouTube Music shows up here.") }
        days != null -> days.forEachIndexed { d, (day, tracks) ->
            item(key = "day $d") { SectionTitle(day, Modifier.padding(top = if (d == 0) 6.dp else 20.dp, bottom = 4.dp)) }
            itemsIndexed(tracks, key = { i, t -> "$d $i ${t.videoId}" }) { _, track -> SongRow(track, track.videoId == current, playing, onMenu = { ui.sheet = Sheet.Song(track) }) { ui.playSong(track) } }
        }
        loader.error != null -> item { Failed(loader.error!!) { loader.reload() } }
        else -> item { RowBones(9) }
    }
}

/** Reads the list of downloads itself: it changes several times a second while a song arrives, and the rest of the library has no part in that. */
@Composable
private fun Downloads(list: LazyListState, padding: PaddingValues, current: String?, playing: Boolean) {
    val ui = LocalUi.current
    val items by ui.graph.downloads.items.collectAsState()
    val order = ui.library.downloadOrder
    val groups = remember(items, order) { arranged(items, order) }
    // Plays in the order on the page.
    val done = remember(groups) { groups.flatMap { it.second }.filter { it.status == DownloadStatus.Done }.map { it.track } }
    // The same list until a song is added to it or goes: every row holds on to it, and would be made again at each step of a download.
    val ready = remember(done) { done }
    LazyColumn(Modifier.fillMaxSize(), list, contentPadding = padding, cacheWindow = Ready) { downloads(ui, items, groups, ready, current, playing) }
}

private fun LazyListScope.downloads(ui: TideUi, items: List<Download>, groups: List<Pair<String, List<Download>>>, ready: List<Track>, current: String?, playing: Boolean) {
    if (items.isEmpty()) { item { Notice(Icons.Download, "No downloads yet", "Download songs, albums or playlists from their menus to play them without a connection.") }; return }
    val order = ui.library.downloadOrder
    if (ready.isNotEmpty()) item(key = " play") { PlayBar(ready.size, false, ready, "Downloads") }
    if (items.size > 1) item(key = " order") { ChipRow(DownloadOrder.entries.map { it.label }, order.ordinal) { ui.library.downloadOrder = DownloadOrder.entries[it] } }
    groups.forEach { (heading, songs) ->
        if (heading.isNotEmpty()) item(key = " of $heading") { SectionTitle(heading, Modifier.padding(top = 18.dp, bottom = 2.dp)) }
        items(songs, key = { it.track.videoId }) { item ->
        val track = item.track
        val done = item.status == DownloadStatus.Done
        SongRow(
            track, track.videoId == current, playing, Modifier.animateItem(), downloaded = done,
            detail = when (item.status) { DownloadStatus.Done -> track.artist; DownloadStatus.Queued -> "Waiting to download"; DownloadStatus.Downloading -> "Downloading, ${(item.progress * 100).toInt()}%"; DownloadStatus.Failed -> item.reason ?: "Didn't download" },
            trailing = when (item.status) {
                DownloadStatus.Done -> null
                DownloadStatus.Failed -> ({ IconAction(Icons.Refresh, "Try ${track.title} again") { ui.graph.downloads.add(listOf(track)) }; IconAction(Icons.Close, "Remove ${track.title}") { ui.graph.downloads.remove(setOf(track.videoId)) } })
                else -> ({ ProgressRing(item.progress); IconAction(Icons.Close, "Cancel ${track.title}", tint = Tide.colors.muted) { ui.graph.downloads.remove(setOf(track.videoId)) } })
            },
            onMenu = { ui.sheet = Sheet.Song(track, SongOrigin.Downloads) },
        ) { if (done) ui.play(ready, ready.indexOf(track).coerceAtLeast(0), "Downloads") else ui.say("This song is still downloading") }
    }
    }
}

@Composable
private fun ProgressRing(progress: Float) {
    val c = Tide.colors
    Box(Modifier.size(22.dp).drawBehind {
        val w = 2.5.dp.toPx()
        drawCircle(c.rail, size.minDimension / 2 - w, style = androidx.compose.ui.graphics.drawscope.Stroke(w))
        drawArc(c.accentInk, -90f, 360f * progress.coerceIn(0f, 1f), false, androidx.compose.ui.geometry.Offset(w, w), Size(size.width - 2 * w, size.height - 2 * w), style = androidx.compose.ui.graphics.drawscope.Stroke(w, cap = androidx.compose.ui.graphics.StrokeCap.Round))
    })
}
