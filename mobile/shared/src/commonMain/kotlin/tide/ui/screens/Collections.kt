package tide.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.min
import kotlinx.coroutines.launch
import tide.data.MusicError
import tide.model.*
import tide.player.DownloadStatus
import tide.ui.parts.*
import tide.ui.state.*
import tide.ui.theme.Icons
import tide.ui.theme.Tide

private val WideAt = 680.dp

/**
 * The frame albums and playlists share. On a phone the heading scrolls away with the list;
 * with more width it stays on the left while the songs scroll on the right.
 */
@Composable
private fun CollectionFrame(title: String, artUrl: String?, list: androidx.compose.foundation.lazy.LazyListState, actions: @Composable RowScope.() -> Unit, heading: @Composable (wide: Boolean) -> Unit, songs: LazyListScope.(wide: Boolean) -> Unit) {
    val edges = LocalEdges.current
    val c = Tide.colors
    val glow = c.glow(rememberArtColor(artUrl))
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val wide = maxWidth >= WideAt
        val left = min(maxWidth * .38f, 340.dp)
        if (wide) Row(Modifier.fillMaxSize().glow(glow, c.window, maxHeight)) {
            Column(Modifier.width(left).fillMaxHeight().verticalScroll(rememberScrollState()).padding(top = edges.top + 54.dp, bottom = edges.bottom + 16.dp)) { heading(true) }
            LazyColumn(Modifier.weight(1f).fillMaxHeight(), list, contentPadding = PaddingValues(top = edges.top + 54.dp, bottom = edges.bottom + 24.dp)) { songs(true) }
        } else LazyColumn(Modifier.fillMaxSize(), list, contentPadding = PaddingValues(bottom = edges.bottom + 24.dp)) {
            item(key = " heading") { Column(Modifier.glow(glow, c.window, 460.dp).padding(top = edges.top + 50.dp)) { heading(false) } }
            songs(false)
        }
        PageBar(title, !wide && list.scrolledPast(520), actions = actions)
    }
}

@Composable
private fun Heading(card: Card, kindWord: String, by: @Composable () -> Unit, meta: String, wide: Boolean, buttons: @Composable RowScope.() -> Unit) {
    val side = LocalEdges.current.side
    BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = side)) {
        val art = if (wide) min(maxWidth, 240.dp) else min(maxWidth * .56f, 260.dp)
        Column {
            Box(Modifier.shadow(18.dp, RoundedCornerShape(8.dp))) { CardArt(card, art, corner = 8.dp) }
            Words(card.title.ifEmpty { kindWord }, if (card.title.length > 28) Tide.type.page else Tide.type.hero, Modifier.padding(top = 18.dp).semantics { heading() }, lines = 4)
            by()
            if (meta.isNotEmpty()) Words(meta, Tide.type.meta, Modifier.padding(top = 4.dp), Tide.colors.text.copy(alpha = .74f), lines = 2)
            Row(Modifier.padding(top = 14.dp, bottom = 10.dp), Arrangement.spacedBy(8.dp), Alignment.CenterVertically, content = buttons)
        }
    }
}

/** Play, or pause when this is already what plays. */
@Composable
private fun RowScope.PlayPair(contextId: String?, enabled: Boolean, onPlay: () -> Unit, onShuffle: () -> Unit) {
    val ui = LocalUi.current
    val queue by ui.queue.collectAsState()
    val now by ui.now.collectAsState()
    val mine = contextId != null && queue.contextPlaylistId == contextId && now.track != null
    MainButton(if (mine && now.playing) "Pause" else "Play", icon = if (mine && now.playing) Icons.Pause else Icons.Play, enabled = enabled) { if (mine) ui.player.togglePlay() else onPlay() }
    QuietButton("Shuffle", icon = Icons.Shuffle, enabled = enabled, onClick = onShuffle)
}

@Composable
private fun DownloadAll(tracks: List<Track>, what: String) {
    val ui = LocalUi.current
    val items by ui.graph.downloads.items.collectAsState()
    val done = remember(items, tracks) { val ids = items.filter { it.status == DownloadStatus.Done }.mapTo(HashSet()) { it.track.videoId }; tracks.isNotEmpty() && tracks.all { it.videoId in ids } }
    IconAction(if (done) Icons.Downloaded else Icons.Download, if (done) "Remove $what from downloads" else "Download $what", tint = if (done) Tide.colors.accentInk else Tide.colors.text, enabled = tracks.isNotEmpty()) {
        if (done) { ui.graph.downloads.remove(tracks.mapTo(HashSet()) { it.videoId }); ui.say("Removed from downloads") } else ui.download(tracks)
    }
}

private fun joined(vararg parts: String?) = parts.filter { !it.isNullOrEmpty() }.joinToString(" · ")

@Composable
fun AlbumScreen(route: Route.Album) {
    val ui = LocalUi.current
    val loader = remember(route.card.id) { ui.album(route.card.id) }
    LaunchedEffect(loader) { loader.ensure() }
    val page = loader.value
    val card = page?.card ?: route.card
    val tracks = page?.tracks.orEmpty()
    val current by ui.currentId.collectAsState()
    val now by ui.now.collectAsState()
    val downloaded = rememberDownloaded()
    val list = rememberLazyListState()
    val artists = card.artists.ifEmpty { tracks.firstOrNull()?.artists.orEmpty() }
    CollectionFrame(card.title, card.artworkUrl, list, {
        if (page?.saved != null && page.audioPlaylistId != null) SaveAction(page.saved) { saved ->
            val before = loader.value
            loader.value = before?.copy(saved = saved)
            ui.act("Couldn't change your library", if (saved) "Saved to your library" else "Removed from your library", undo = { loader.value = before }) { ui.music.setAlbumSaved(page.audioPlaylistId, saved) }
        }
        IconAction(Icons.More, "Options for ${card.title}") { ui.sheet = Sheet.PlaylistMenu(card) }
    }, { wide ->
        Heading(
            card, "Album",
            {
                val name = artists.joinToString(", ") { it.name }.ifEmpty { tracks.firstOrNull()?.artist.orEmpty() }
                if (name.isNotEmpty()) Words(name, Tide.type.strong, Modifier.clip(RoundedCornerShape(6.dp)).clickable(onClickLabel = "Go to artist") { tracks.firstOrNull()?.let { ui.openArtist(it.copy(artists = artists, artist = name)) } }.padding(vertical = 6.dp), lines = 2)
            },
            if (page == null) card.subtitle else joined(page.year, count(tracks.size, "song"), tracks.sumOf { it.durationSeconds ?: 0 }.takeIf { it > 0 }?.let(::length)), wide,
        ) {
            PlayPair(page?.audioPlaylistId ?: card.id, tracks.isNotEmpty(), { ui.play(tracks, title = card.title, playlistId = page?.audioPlaylistId) }, { ui.play(tracks, title = card.title, playlistId = page?.audioPlaylistId, shuffle = true) })
            DownloadAll(tracks, "album")
        }
    }) {
        val error = loader.error
        when {
            page != null -> itemsIndexed(tracks, key = { i, t -> "$i ${t.videoId}" }) { i, track ->
                SongRow(
                    track, track.videoId == current, now.playing, number = i + 1, showTime = true, downloaded = track.videoId in downloaded,
                    // Inside an album the artist only matters when it differs.
                    detail = if (track.artist == artists.joinToString(", ") { it.name }) "" else track.artist, onMenu = { ui.sheet = Sheet.Song(track) },
                ) { ui.play(tracks, i, card.title, page.audioPlaylistId) }
            }
            error != null -> item { Failed(error) { loader.reload() } }
            else -> item { RowBones(8) }
        }
    }
}

@Composable
private fun SaveAction(saved: Boolean, onChange: (Boolean) -> Unit) =
    IconAction(if (saved) Icons.Check else Icons.Plus, if (saved) "Remove from library" else "Save to library", tint = if (saved) Tide.colors.accentInk else Tide.colors.text) { onChange(!saved) }

@Composable
fun PlaylistScreen(route: Route.Playlist) {
    val ui = LocalUi.current
    val model = remember(route.card.id) { ui.playlist(route.card) }
    LaunchedEffect(model) { model.ensure() }
    val page = model.page.value
    val seed = route.card
    // YouTube Music's own art for the liked list is a stock picture; Tide's heart is clearer.
    val card = (page?.card ?: seed).let { if (it.id == LIKED_ID) LikedSongs else it.copy(artworkUrl = it.artworkUrl ?: seed.artworkUrl, title = it.title.ifEmpty { seed.title }) }
    val owned = page?.owned == true && seed.id != LIKED_ID
    val all = model.tracks.items
    val shown = remember(all, model.find, model.sort) { model.shown(all, model.find, model.sort) }
    val keys = remember(shown) { uniqueKeys(shown) { it.setVideoId ?: it.videoId } }
    val current by ui.currentId.collectAsState()
    val now by ui.now.collectAsState()
    val downloaded = rememberDownloaded()
    val scope = rememberCoroutineScope()
    val list = rememberLazyListState()
    val plain = model.find.isNullOrBlank() && model.sort == SortBy.Own
    val editing = model.editing && owned && plain
    val reorder = rememberReorder(list, keys) { from, to -> model.move(from, to) }
    val order = reorder.order?.takeIf { it.size == shown.size }
    val field = remember { FocusRequester() }
    var sorting by remember { mutableStateOf(false) }
    list.LoadMore(model.tracks.hasMore) { model.tracks.more() }
    fun play(index: Int = 0, shuffle: Boolean = false, from: List<Track> = shown) { ui.act("Couldn't play ${card.title}") { model.play(if (plain) null else from, index, shuffle) } }

    CollectionFrame(card.title, card.artworkUrl, list, {
        if (page?.saved != null && !page.owned) SaveAction(page.saved) { model.setSaved(it) }
        IconAction(Icons.More, "Options for ${card.title}") { ui.sheet = Sheet.PlaylistMenu(card) }
    }, { wide ->
        Column {
            Heading(
                card, "Playlist",
                { val about = page?.description.orEmpty(); if (about.isNotBlank()) Words(about, Tide.type.body, Modifier.padding(top = 4.dp), Tide.colors.text.copy(alpha = .8f), lines = 3) },
                if (page == null) card.subtitle else if (model.tracks.hasMore) card.subtitle.ifEmpty { "Playlist" } else joined(count(all.size, "song"), all.sumOf { it.durationSeconds ?: 0 }.takeIf { it > 0 }?.let(::length)), wide,
            ) {
                PlayPair(card.id, all.isNotEmpty(), { play() }, { play(shuffle = true) })
                DownloadAll(all, "playlist")
            }
            if (all.isNotEmpty() && !wide) Tools(model, owned, editing, field, sorting, { sorting = it })
        }
    }) { wide ->
        if (all.isNotEmpty() && wide) item(key = " tools") { Tools(model, owned, editing, field, sorting, { sorting = it }) }
        val error = model.page.error
        when {
            page != null || all.isNotEmpty() -> {
                itemsIndexed(order ?: shown.indices.toList(), key = { _, source -> keys[source] }) { at, source ->
                    val track = shown[source]
                    val key = keys[source]
                    SongRow(
                        track, track.videoId == current, now.playing,
                        Modifier.lifted(reorder, key).background(if (reorder.heldKey == key) Tide.colors.raised else Color.Transparent).semantics {
                            if (editing) customActions = listOfNotNull(
                                if (at > 0) CustomAccessibilityAction("Move up") { model.move(source, source - 1); true } else null,
                                if (at < shown.lastIndex) CustomAccessibilityAction("Move down") { model.move(source, source + 1); true } else null,
                            )
                        },
                        downloaded = track.videoId in downloaded, onMenu = { ui.sheet = Sheet.Song(track, if (owned) SongOrigin.Playlist(card.id) else SongOrigin.Elsewhere) },
                        trailing = if (editing) ({ IconAction(Icons.Trash, "Remove ${track.title}", tint = Tide.colors.muted, glyph = 20.dp) { model.remove(track) }; DragHandle(reorder, key, track.title) }) else null,
                    ) { if (!editing) play(source) }
                }
                if (shown.isEmpty() && all.isNotEmpty() && !model.tracks.hasMore) item(key = " none") { Notice(Icons.Search, "No match in this playlist", "Try part of a title, an artist or an album.") }
                tail(model.tracks, { RowBones(8) }) {
                    if (seed.id == LIKED_ID) Notice(Icons.Like, "No liked songs yet", "Tap the thumb on a song you love and it lands here.")
                    else Notice(Icons.Note, "This playlist is empty", "Find a song, open its menu and choose Add to playlist.") { MainButton("Find music", icon = Icons.Search) { ui.select(Tab.Search) } }
                }
            }
            error != null -> item(key = " error") { Failed(error) { model.page.reload() } }
            else -> item(key = " bones") { RowBones(8) }
        }
    }
}

@Composable
private fun Tools(model: PlaylistModel, owned: Boolean, editing: Boolean, field: FocusRequester, sorting: Boolean, onSorting: (Boolean) -> Unit) {
    val edges = LocalEdges.current
    Column(Modifier.padding(horizontal = edges.side)) {
        if (model.find != null) Field(
            model.find.orEmpty(), { model.search(it) }, "Find in this playlist", Modifier.fillMaxWidth().padding(vertical = 4.dp).focusRequester(field), Icons.Search, ImeAction.Search,
            trailing = { IconAction(Icons.Close, "Close search", tint = Tide.colors.muted, glyph = 20.dp) { model.search(null) } },
        ).also { LaunchedEffect(Unit) { field.requestFocus() } }
        else FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (editing) Chip("Done", true, icon = Icons.Check) { model.editing = false }
            else {
                Chip("Find", false, icon = Icons.Search) { onSorting(false); model.search("") }
                Chip(if (model.sort == SortBy.Own) "Sort" else model.sort.label, sorting, icon = Icons.Sort) { onSorting(!sorting) }
                if (owned) Chip("Edit", false, icon = Icons.Edit) { onSorting(false); model.order(SortBy.Own); model.editing = true }
            }
        }
        if (sorting) FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) { SortBy.entries.forEach { by -> Chip(by.label, by == model.sort) { model.order(by); onSorting(false) } } }
    }
}

@Composable
fun ArtistScreen(route: Route.Artist) {
    val ui = LocalUi.current
    val loader = remember(route.card.id) { ui.artist(route.card.id) }
    LaunchedEffect(loader) { loader.ensure() }
    val page = loader.value
    val card = page?.card ?: route.card
    val current by ui.currentId.collectAsState()
    val now by ui.now.collectAsState()
    val edges = LocalEdges.current
    val c = Tide.colors
    val list = rememberLazyListState()
    val glow = c.glow(rememberArtColor(card.artworkUrl))
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val wide = maxWidth >= WideAt
        val photo = if (wide) min(maxHeight * .62f, 340.dp) else min(maxWidth * .92f, 400.dp)
        LazyColumn(Modifier.fillMaxSize(), list, contentPadding = PaddingValues(bottom = edges.bottom + 24.dp)) {
            item(key = " top") {
                Box(Modifier.fillMaxWidth().glow(glow, c.window, 900.dp)) {
                    Box(Modifier.align(Alignment.TopEnd).then(if (wide) Modifier.width(photo * 1.25f) else Modifier.fillMaxWidth()).height(photo).then(if (wide) Modifier.graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen } else Modifier).drawWithContent {
                        drawContent()
                        // The photograph sinks into the page, so the name always has even ground.
                        if (wide) {
                            val rtl = layoutDirection == LayoutDirection.Rtl
                            drawRect(Brush.horizontalGradient(0f to if (rtl) Color.Black else Color.Transparent, .5f to Color.Black, 1f to if (rtl) Color.Transparent else Color.Black), blendMode = BlendMode.DstIn)
                            drawRect(Brush.verticalGradient(.55f to Color.Black, 1f to Color.Transparent), blendMode = BlendMode.DstIn)
                        } else drawRect(Brush.verticalGradient(0f to Color.Black.copy(alpha = .28f), .22f to Color.Transparent, .42f to Color.Transparent, .8f to c.window.copy(alpha = .78f), 1f to c.window))
                    }) { ArtFill(card.artworkUrl, card.title, Cover.Artist, photo) }
                    Column(Modifier.fillMaxWidth().heightIn(min = photo).padding(horizontal = edges.side), Arrangement.Bottom) {
                        Spacer(Modifier.height(edges.top + 110.dp))
                        Words(card.title, Tide.type.hero.copy(fontSize = Tide.type.hero.fontSize * 1.2f, lineHeight = Tide.type.hero.lineHeight * 1.2f), Modifier.semantics { heading() }, lines = 3)
                        if (card.subtitle.isNotEmpty()) Words(card.subtitle, Tide.type.meta, Modifier.padding(top = 2.dp), c.text.copy(alpha = .8f), lines = 2)
                        FlowRow(Modifier.padding(top = 14.dp, bottom = 6.dp), Arrangement.spacedBy(8.dp), Arrangement.spacedBy(6.dp)) {
                            val songs = page?.topSongs.orEmpty()
                            MainButton("Play", icon = Icons.Play, enabled = songs.isNotEmpty()) { ui.play(songs, title = card.title) }
                            if (songs.isNotEmpty()) QuietButton("Radio", icon = Icons.Radio) { ui.player.playRadio(songs.first()); ui.say("Starting radio") }
                            val subscribed = page?.subscribed
                            if (subscribed != null) QuietButton(if (subscribed) "Subscribed" else "Subscribe", icon = if (subscribed) Icons.Check else Icons.Plus) {
                                val before = loader.value
                                loader.value = before?.copy(subscribed = !subscribed)
                                ui.act(if (subscribed) "Couldn't unsubscribe" else "Couldn't subscribe", if (subscribed) "Unsubscribed from ${card.title}" else "Subscribed to ${card.title}", undo = { loader.value = before }) { ui.music.setSubscribed(card.id, !subscribed) }
                            }
                        }
                    }
                }
            }
            val error = loader.error
            when {
                page != null -> {
                    if (page.topSongs.isNotEmpty()) {
                        item(key = " songs") {
                            SectionTitle("Top songs", Modifier.padding(top = 12.dp, bottom = 4.dp), if (page.songsPlaylistId != null) "See all" else null) { ui.open(Route.Playlist(Card(CardKind.Playlist, page.songsPlaylistId!!, "${card.title}: songs", artworkUrl = card.artworkUrl))) }
                        }
                        itemsIndexed(page.topSongs.take(5), key = { i, t -> "$i ${t.videoId}" }) { i, track ->
                            SongRow(track, track.videoId == current, now.playing, detail = track.album.ifEmpty { track.artist }, onMenu = { ui.sheet = Sheet.Song(track) }) { ui.play(page.topSongs, i, card.title) }
                        }
                    }
                    itemsIndexed(page.shelves, key = { i, s -> "shelf $i ${s.title}" }) { _, shelf -> ShelfView(shelf, 146.dp) }
                    if (page.description.isNotBlank()) item(key = " about") {
                        var open by remember { mutableStateOf(false) }
                        Column(Modifier.padding(top = 26.dp)) {
                            SectionTitle("About")
                            Words(page.description, Tide.type.body, Modifier.padding(horizontal = edges.side, vertical = 8.dp).widthIn(max = 640.dp), c.muted, lines = if (open) 200 else 4)
                            TextAction(if (open) "Show less" else "Read more", Modifier.padding(start = edges.side - 12.dp)) { open = !open }
                        }
                    }
                }
                error != null -> item { Failed(error) { loader.reload() } }
                else -> { item { RowBones(5) }; item { ShelfBones(1, 146.dp) } }
            }
        }
        PageBar(card.title, list.scrolledPast(500))
    }
}
