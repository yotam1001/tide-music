package tide.ui.screens

import tide.ui.DarkSystemBars
import tide.ui.theme.dressed
import tide.ui.theme.LocalPalette
import androidx.compose.ui.draw.drawBehind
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
import androidx.compose.ui.semantics.stateDescription
import tide.ui.player.SmallWave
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
/** Artists' pictures are wide banners, often with a name across them; much narrower than this and the name is cut. */
private const val Banner = 1.3f

/**
 * The frame albums and playlists share. On a phone the heading scrolls away with the list;
 * with more width it stays on the left while the songs scroll on the right.
 */
@Composable
private fun CollectionFrame(title: String, artUrl: String?, list: androidx.compose.foundation.lazy.LazyListState, actions: @Composable RowScope.() -> Unit, picture: @Composable (Dp) -> Unit, heading: @Composable (wide: Boolean) -> Unit, songs: LazyListScope.(wide: Boolean) -> Unit) {
    val edges = LocalEdges.current
    val c = Tide.colors
    val art = rememberArtColor(artUrl)
    val glow = c.glow(art)
    CompositionLocalProvider(LocalPalette provides remember(c, art) { c.dressed(art) }) { BoxWithConstraints(Modifier.fillMaxSize()) {
        val wide = maxWidth >= WideAt
        val across = maxWidth
        val left = min(maxWidth * .38f, 340.dp)
        if (wide) Row(Modifier.fillMaxSize().glow(glow, c.window, maxHeight)) {
            Column(Modifier.width(left).fillMaxHeight().verticalScroll(rememberScrollState()).padding(top = edges.top + 54.dp, bottom = edges.bottom + 16.dp)) { heading(true) }
            LazyColumn(Modifier.weight(1f).fillMaxHeight(), list, contentPadding = PaddingValues(top = edges.top + 54.dp, bottom = edges.bottom + 24.dp)) { songs(true) }
        } else LazyColumn(Modifier.fillMaxSize(), list, contentPadding = PaddingValues(bottom = edges.bottom + 24.dp), cacheWindow = Ready) {
            item(key = " heading") {
                // The cover runs from edge to edge and melts into the page; it lags behind the scroll a little.
                val pull = rememberStretch()
                Box(Modifier.fillMaxWidth().then(pull.watch).drawBehind { drawRect(Brush.verticalGradient(0f to glow, .62f to glow.copy(alpha = .62f), 1f to glow.copy(alpha = 0f))) }) {
                    Box(Modifier.fillMaxWidth().height(across).graphicsLayer {
                        val gone = if (list.firstVisibleItemIndex == 0) list.firstVisibleItemScrollOffset.toFloat() else size.height
                        translationY = gone * .35f
                        stretch(pull)
                        alpha = 1f - (gone / size.height).coerceIn(0f, 1f) * .8f
                        compositingStrategy = CompositingStrategy.Offscreen
                    }.drawWithContent {
                        drawContent()
                        drawRect(Brush.verticalGradient(0f to Color.Black.copy(alpha = .68f), .10f to Color.Black.copy(alpha = .46f), .30f to Color.Transparent))
                        drawRect(Brush.verticalGradient(.40f to Color.Black, .74f to Color.Black.copy(alpha = .34f), 1f to Color.Transparent), blendMode = BlendMode.DstIn)
                    }) { picture(across) }
                    Column(Modifier.padding(top = across * .70f)) { heading(false) }
                }
            }
            songs(false)
        }
        val scrolled = list.scrolledPast(700)
        OverPhoto(!wide && !scrolled) { PageBar(title, !wide && scrolled, actions = actions) }
    } }
}

/** While [on], what [content] draws and the phone's own clock are white, because a cover lies behind them. */
@Composable
internal fun OverPhoto(on: Boolean, content: @Composable () -> Unit) {
    val c = Tide.colors
    DarkSystemBars(on)
    CompositionLocalProvider(LocalPalette provides if (on) c.copy(text = c.onPhoto) else c, LocalOverPhoto provides on, content = content)
}

/** [buttons] sit in one row under the words, the large play button last. */
@Composable
private fun Heading(card: Card, kindWord: String, by: @Composable () -> Unit, meta: String, wide: Boolean, buttons: @Composable RowScope.() -> Unit) {
    val side = LocalEdges.current.side
    BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = side)) {
        val room = maxWidth
        Column {
            if (wide) Box(Modifier.padding(bottom = 18.dp).shadow(18.dp, RoundedCornerShape(12.dp))) { CardArt(card, min(room, 240.dp), corner = 12.dp) }
            val big = Tide.type.hero.copy(fontSize = Tide.type.hero.fontSize * 1.18f, lineHeight = Tide.type.hero.lineHeight * 1.18f)
            Words(card.title.ifEmpty { kindWord }, if (card.title.length > 28) Tide.type.hero else big, Modifier.semantics { heading() }, lines = 4)
            by()
            if (meta.isNotEmpty()) Words(meta, Tide.type.meta, Modifier.padding(top = 4.dp), Tide.colors.text.copy(alpha = .76f), lines = 2)
            // Glyphs have air around them; this lines the first one up with the words.
            Row(Modifier.fillMaxWidth().offset(x = (-12).dp).padding(top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) { buttons() }
        }
    }
}

/** Shuffle and play, or pause when this is already what plays. */
@Composable
private fun RowScope.PlayPair(contextId: String?, enabled: Boolean, onPlay: () -> Unit, onShuffle: () -> Unit) {
    val ui = LocalUi.current
    val queue by ui.queue.collectAsState()
    val now by ui.now.collectAsState()
    val mine = contextId != null && queue.contextPlaylistId == contextId && now.track != null
    Spacer(Modifier.weight(1f))
    val settings by ui.graph.settings.settings.collectAsState()
    Box(Modifier.semantics { if (settings.smartShuffle) stateDescription = "Smart" }, Alignment.Center) {
        IconAction(Icons.Shuffle, "Shuffle", glyph = 25.dp, enabled = enabled, onLong = "Choose how to shuffle" to { ui.sheet = Sheet.HowToShuffle(onShuffle) }, onClick = onShuffle)
        if (settings.smartShuffle) SmallWave(Modifier.align(Alignment.BottomCenter).padding(bottom = 3.dp))
    }
    PlayCircle(mine && now.playing, Modifier.padding(start = 8.dp).offset(x = 12.dp), enabled = enabled) { if (mine) ui.player.togglePlay() else onPlay() }
}

@Composable
private fun DownloadAll(tracks: List<Track>, what: String) {
    val ui = LocalUi.current
    val saved = rememberDownloaded()
    val done = remember(saved, tracks) { tracks.isNotEmpty() && tracks.all { it.videoId in saved } }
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
    }, { side -> ArtFill(card.artworkUrl, card.id + "\n" + card.title, card.cover(), side) }, { wide ->
        Heading(
            card, "Album",
            {
                val name = artists.joinToString(", ") { it.name }.ifEmpty { tracks.firstOrNull()?.artist.orEmpty() }
                if (name.isNotEmpty()) Words(name, Tide.type.strong, Modifier.clip(RoundedCornerShape(6.dp)).clickable(onClickLabel = "Go to artist") { tracks.firstOrNull()?.let { ui.openArtist(it.copy(artists = artists, artist = name)) } }.padding(vertical = 6.dp), lines = 2)
            },
            if (page == null) card.subtitle else joined(page.year, count(tracks.size, "song"), tracks.sumOf { it.durationSeconds ?: 0 }.takeIf { it > 0 }?.let(::length)), wide,
        ) {
            DownloadAll(tracks, "album")
            PlayPair(page?.audioPlaylistId ?: card.id, tracks.isNotEmpty(), { ui.play(tracks, title = card.title, playlistId = page?.audioPlaylistId) }, { ui.play(tracks, title = card.title, playlistId = page?.audioPlaylistId, shuffle = true) })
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
    list.LoadMore(model.tracks)
    fun play(index: Int = 0, shuffle: Boolean = false, from: List<Track> = shown) { ui.act("Couldn't play ${card.title}") { model.play(if (plain) null else from, index, shuffle) } }

    CollectionFrame(card.title, card.artworkUrl, list, {
        if (page?.saved != null && !page.owned) SaveAction(page.saved) { model.setSaved(it) }
        IconAction(Icons.More, "Options for ${card.title}") { ui.sheet = Sheet.PlaylistMenu(card) }
    }, { side -> ArtFill(card.artworkUrl.takeIf { card.id != LIKED_ID }, card.id + "\n" + card.title, card.cover(), side) }, { wide ->
        Column {
            Heading(
                card, "Playlist",
                { // YouTube's words about Liked Songs speak of its own settings.
                    val about = page?.description.orEmpty().takeIf { card.id != LIKED_ID }.orEmpty(); if (about.isNotBlank()) Words(about, Tide.type.body, Modifier.padding(top = 4.dp), Tide.colors.text.copy(alpha = .8f), lines = 3) },
                if (page == null) card.subtitle else if (model.tracks.hasMore || model.tracks.stale) card.subtitle.ifEmpty { "Playlist" } else joined(count(all.size, "song"), all.sumOf { it.durationSeconds ?: 0 }.takeIf { it > 0 }?.let(::length)), wide,
            ) {
                DownloadAll(all, "playlist")
                if (all.isNotEmpty() && !wide) Tools(model, owned, editing, sorting) { sorting = it }
                PlayPair(card.id, all.isNotEmpty(), { play() }, { play(shuffle = true) })
            }
            if (all.isNotEmpty() && !wide) ToolPanel(model, field, sorting) { sorting = it }
        }
    }) { wide ->
        if (all.isNotEmpty() && wide) item(key = " tools") { Row(Modifier.padding(horizontal = 6.dp)) { Tools(model, owned, editing, sorting) { sorting = it } }; ToolPanel(model, field, sorting) { sorting = it } }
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
private fun Tools(model: PlaylistModel, owned: Boolean, editing: Boolean, sorting: Boolean, onSorting: (Boolean) -> Unit) {
    val on = Tide.colors.accentInk
    val off = Tide.colors.text
    if (editing) Chip("Done", true, icon = Icons.Check) { model.editing = false }
    else {
        IconAction(Icons.Search, "Find", tint = if (model.find != null) on else off) { onSorting(false); model.search(if (model.find == null) "" else null) }
        IconAction(Icons.Sort, if (model.sort == SortBy.Own) "Sort" else "Sorted by ${model.sort.label}", tint = if (sorting || model.sort != SortBy.Own) on else off) { onSorting(!sorting) }
        if (owned) IconAction(Icons.Edit, "Edit", tint = off, glyph = 21.dp) { onSorting(false); model.order(SortBy.Own); model.editing = true }
    }
}

/** What a tool opens: the search field, or the ways to sort. */
@Composable
private fun ToolPanel(model: PlaylistModel, field: FocusRequester, sorting: Boolean, onSorting: (Boolean) -> Unit) {
    Column(Modifier.padding(horizontal = LocalEdges.current.side)) {
        if (model.find != null) {
            Field(
                model.find.orEmpty(), { model.search(it) }, "Find in this playlist", Modifier.fillMaxWidth().padding(vertical = 4.dp).focusRequester(field), Icons.Search, ImeAction.Search,
                trailing = { IconAction(Icons.Close, "Close search", tint = Tide.colors.muted, glyph = 20.dp) { model.search(null) } },
            )
            LaunchedEffect(Unit) { field.requestFocus() }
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
    val art = rememberArtColor(card.artworkUrl)
    val glow = c.glow(art)
    CompositionLocalProvider(LocalPalette provides remember(c, art) { c.dressed(art) }) { BoxWithConstraints(Modifier.fillMaxSize()) {
        val wide = maxWidth >= WideAt
        val photo = if (wide) min(maxHeight * .62f, 340.dp) else maxWidth / Banner
        LazyColumn(Modifier.fillMaxSize(), list, contentPadding = PaddingValues(bottom = edges.bottom + 24.dp), cacheWindow = Ready) {
            item(key = " top") {
                val pull = rememberStretch()
                Box(Modifier.fillMaxWidth().then(pull.watch).then(if (wide) Modifier.glow(glow, c.window, 900.dp) else Modifier.carriedDown(card.artworkUrl, photo, c.window))) {
                    Box(Modifier.align(Alignment.TopEnd).then(if (wide) Modifier.width(photo * 1.25f) else Modifier.fillMaxWidth()).height(photo).graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen; stretch(pull) }.drawWithContent {
                        drawContent()
                        // The photograph sinks into the page, so the name always has even ground.
                        if (wide) {
                            val rtl = layoutDirection == LayoutDirection.Rtl
                            drawRect(Brush.horizontalGradient(0f to if (rtl) Color.Black else Color.Transparent, .5f to Color.Black, 1f to if (rtl) Color.Transparent else Color.Black), blendMode = BlendMode.DstIn)
                            drawRect(Brush.verticalGradient(.55f to Color.Black, 1f to Color.Transparent), blendMode = BlendMode.DstIn)
                        } else {
                            drawRect(Brush.verticalGradient(0f to Color.Black.copy(alpha = .66f), .12f to Color.Black.copy(alpha = .44f), .32f to Color.Transparent))
                            drawRect(Brush.verticalGradient(.66f to Color.Black, .86f to Color.Black.copy(alpha = .42f), 1f to Color.Transparent), blendMode = BlendMode.DstIn)
                        }
                    }) { ArtFill(card.artworkUrl, card.title, Cover.Artist, if (wide) photo else photo * Banner, ratio = if (wide) 1f else Banner) }
                    Column(Modifier.fillMaxWidth().then(if (wide) Modifier.heightIn(min = photo) else Modifier).padding(horizontal = edges.side), Arrangement.Bottom) {
                        // On a phone the name comes under the picture, which may well have the same name on it.
                        Spacer(Modifier.height(if (wide) edges.top + 110.dp else photo - 14.dp))
                        Words(card.title, Tide.type.hero.copy(fontSize = Tide.type.hero.fontSize * 1.2f, lineHeight = Tide.type.hero.lineHeight * 1.2f), Modifier.semantics { heading() }, lines = 3)
                        if (card.subtitle.isNotEmpty()) Words(card.subtitle, Tide.type.meta, Modifier.padding(top = 2.dp), c.text.copy(alpha = .8f), lines = 2)
                        Row(Modifier.fillMaxWidth().padding(top = 12.dp, bottom = 6.dp), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
                            val songs = page?.topSongs.orEmpty()
                            val subscribed = page?.subscribed
                            if (subscribed != null) QuietButton(if (subscribed) "Subscribed" else "Subscribe", icon = if (subscribed) Icons.Check else Icons.Plus) {
                                val before = loader.value
                                loader.value = before?.copy(subscribed = !subscribed)
                                ui.act(if (subscribed) "Couldn't unsubscribe" else "Couldn't subscribe", if (subscribed) "Unsubscribed from ${card.title}" else "Subscribed to ${card.title}", undo = { loader.value = before }) { ui.music.setSubscribed(card.id, !subscribed) }
                            }
                            if (songs.isNotEmpty()) IconAction(Icons.Radio, "Start radio") { ui.player.playRadio(songs.first()); ui.say("Starting radio") }
                            Spacer(Modifier.weight(1f))
                            val queue by ui.queue.collectAsState()
                            val mine = queue.contextTitle == card.title && now.track != null
                            PlayCircle(mine && now.playing, enabled = songs.isNotEmpty()) { if (mine) ui.player.togglePlay() else ui.play(songs, title = card.title) }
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
        val scrolled = list.scrolledPast(500)
        OverPhoto(!wide && !scrolled) { PageBar(card.title, scrolled) }
    } }
}
