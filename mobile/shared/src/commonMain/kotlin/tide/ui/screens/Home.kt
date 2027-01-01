package tide.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyHorizontalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import tide.model.Account
import tide.model.Card
import tide.model.CardKind
import tide.model.Shelf
import tide.ui.parts.*
import tide.ui.state.*
import tide.ui.theme.Icons
import tide.ui.theme.Tide
import tide.ui.theme.mix

@Composable
fun HomeScreen() {
    val ui = LocalUi.current
    val home = ui.home
    val account by ui.graph.session.account.collectAsState()
    val now by ui.now.collectAsState()
    val edges = LocalEdges.current
    val list = rememberLazyListState()
    LaunchedEffect(account == null) { home.ensure() }
    LaunchedEffect(ui.topRequests) { if (ui.topRequests > 0) list.animateScrollToItem(0) }
    val mood = home.mood
    val shelves = home.shelves
    if (mood == null) list.LoadMore(shelves.hasMore) { shelves.more() }
    val glow = Tide.colors.glow(now.track?.artworkUrl?.let { rememberArtColor(it) })

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val wide = maxWidth >= 700.dp
        val tile = if (maxWidth >= 600.dp) 164.dp else 146.dp
        Refreshable({ home.refresh() }) {
            LazyColumn(Modifier.fillMaxSize(), list, contentPadding = PaddingValues(bottom = edges.bottom + 24.dp)) {
                item(key = " top", contentType = "top") {
                    Column(Modifier.glow(glow, Tide.colors.window, 440.dp).padding(top = edges.top)) {
                        HomeBar(account)
                        Words(greeting(ui.clock.hour()), Tide.type.hero, Modifier.padding(start = edges.side, end = edges.side, top = 6.dp).semantics { heading() }, lines = 2)
                        Moods(home.moods, mood) { home.choose(if (it == mood) null else it) }
                        if (mood == null) Feature(account != null, shelves.items, wide)
                    }
                }
                if (mood != null) moodShelves(ui, mood, tile)
                else {
                    itemsIndexed(shelves.items, key = { i, s -> "$i ${s.title}" }, contentType = { _, s -> if (s.songs) "songs" else "cards" }) { _, shelf -> ShelfView(shelf, tile, songsAsRows = true) }
                    val error = shelves.error
                    when {
                        shelves.initial -> item(key = " bones") { ShelfBones(3, tile) }
                        error != null && shelves.items.isEmpty() -> item(key = " error") { Failed(error) { shelves.retry(); home.explore.ensure() } }
                        error != null -> item(key = " more") { FailedRow(error) { shelves.retry() } }
                        shelves.hasMore -> item(key = " more") { MoreComing() }
                        shelves.items.isEmpty() -> item(key = " empty") { Notice(Icons.Home, "Nothing here yet", "Play a few songs and your mixes will show up here.") { MainButton("Find music", icon = Icons.Search) { ui.select(Tab.Search) } } }
                    }
                }
            }
        }
    }
}

val Shelf.songs get() = cards.size >= 4 && cards.all { it.kind == CardKind.Song }

@Composable
fun MoreComing() = Box(Modifier.fillMaxWidth().height(72.dp).semantics { contentDescription = "Loading more" }, Alignment.Center) { CircularProgressIndicator(Modifier.size(24.dp), Tide.colors.accentInk, 2.5.dp) }

@Composable
private fun HomeBar(account: Account?) {
    val ui = LocalUi.current
    Row(Modifier.fillMaxWidth().padding(start = LocalEdges.current.side, end = 8.dp).heightIn(min = 56.dp), verticalAlignment = Alignment.CenterVertically) {
        androidx.compose.foundation.Image(rememberVectorPainter(Icons.Logo), null, Modifier.size(28.dp))
        Words("Tide", Tide.type.card, Modifier.padding(start = 10.dp).weight(1f))
        IconAction(Icons.Settings, "Settings") { ui.open(Route.Settings) }
        if (account != null) Box(Modifier.size(48.dp).clip(CircleShape).clickable(role = Role.Button) { ui.sheet = Sheet.Accounts }.semantics { contentDescription = "Account: ${account.name}" }, Alignment.Center) { Avatar(account, 30.dp) }
    }
}

@Composable
fun Avatar(account: Account, side: Dp) {
    val c = Tide.colors
    Box(Modifier.size(side).clip(CircleShape).background(c.selected), Alignment.Center) {
        if (account.avatarUrl != null) ArtFill(account.avatarUrl, account.name, Cover.Artist, side)
        else Words(account.name.trim().take(1).uppercase(), if (side > 36.dp) Tide.type.card else Tide.type.label, color = c.selectedInk)
    }
}

@Composable
private fun Moods(moods: List<tide.model.MoodCategory>, chosen: tide.model.MoodCategory?, onChoose: (tide.model.MoodCategory) -> Unit) {
    if (moods.isEmpty()) { Spacer(Modifier.height(if (LocalUi.current.home.explore.loading) 60.dp else 16.dp)); return }
    LazyRow(Modifier.padding(top = 6.dp, bottom = 6.dp), contentPadding = PaddingValues(horizontal = LocalEdges.current.side), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        items(moods, key = { it.params }) { Chip(it.title, it == chosen) { onChoose(it) } }
    }
}

/** My Supermix and the six tiles, or an invitation to sign in. */
@Composable
private fun Feature(signedIn: Boolean, shelves: List<Shelf>, wide: Boolean) {
    val ui = LocalUi.current
    val side = LocalEdges.current.side
    if (!signedIn) { Invitation(Modifier.padding(horizontal = side, vertical = 6.dp)); return }
    val supermix = ui.home.supermix
    val playlists = ui.library.playlists.items
    val tiles = remember(playlists, supermix) { (listOf(LikedSongs) + playlists.filter { it.id != supermix?.id }).take(6) }
    val art = remember(shelves) { shelves.flatMap { it.cards }.filter { it.artworkUrl != null && it.kind != CardKind.Artist }.distinctBy { it.artworkUrl }.take(4) }
    if (wide) Row(Modifier.padding(horizontal = side, vertical = 6.dp), Arrangement.spacedBy(12.dp)) {
        if (supermix != null) Supermix(supermix, art, Modifier.weight(1f), 178.dp)
        QuickTiles(tiles, if (supermix != null) 2 else 3, Modifier.weight(1f))
    } else Column(Modifier.padding(horizontal = side, vertical = 6.dp)) {
        if (supermix != null) { Supermix(supermix, art, Modifier.fillMaxWidth()); Spacer(Modifier.height(10.dp)) }
        QuickTiles(tiles, 2)
    }
}

@Composable
private fun Supermix(card: Card, art: List<Card>, modifier: Modifier, height: Dp = 156.dp) {
    val ui = LocalUi.current
    val c = Tide.colors
    BoxWithConstraints(modifier.heightIn(min = height).clip(RoundedCornerShape(14.dp)).background(c.text.copy(alpha = .085f)).clickable(onClickLabel = "Open") { ui.tap(card) }) {
        val large = LocalDensity.current.fontScale > 1.25f
        val cover = 112.dp
        val roomy = maxWidth > 420.dp
        // The covers lean out of the card, each a slice narrower than the last, as on desktop.
        Box(Modifier.matchParentSize()) {
            if (!large || roomy) Row(Modifier.align(Alignment.CenterEnd).wrapContentWidth(Alignment.Start, unbounded = true).offset(x = if (roomy) (-16).dp else 30.dp)) {
                art.take(if (roomy) 4 else 3).forEachIndexed { i, item ->
                    val width = if (i == 0) cover else 40.dp
                    Box(Modifier.zIndex(-i.toFloat()).offset(x = (-8 * i).dp).width(width).height(cover).shadow(8.dp, RoundedCornerShape(8.dp)).clip(RoundedCornerShape(8.dp))) { ArtFill(item.artworkUrl, item.title, item.cover(), cover) }
                }
            }
        }
        Column(Modifier.fillMaxWidth(if (large && !roomy) 1f else .54f).heightIn(min = height).padding(start = 16.dp, top = 14.dp, bottom = 14.dp), Arrangement.Center) {
            Words("My Supermix", Tide.type.section, lines = 2)
            Words("An endless mix for you", Tide.type.meta, Modifier.padding(top = 3.dp, bottom = 12.dp), c.text.copy(alpha = .78f), lines = 3)
            MainButton("Listen", icon = Icons.Play) { ui.playAll(card) }
        }
    }
}

@Composable
private fun QuickTiles(cards: List<Card>, columns: Int, modifier: Modifier = Modifier) {
    val ui = LocalUi.current
    val c = Tide.colors
    Column(modifier, Arrangement.spacedBy(8.dp)) {
        cards.chunked(columns).forEach { row ->
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                row.forEach { card ->
                    Row(Modifier.weight(1f).height(54.dp).clip(RoundedCornerShape(8.dp)).background(c.text.copy(alpha = .065f)).tap({ ui.tap(card) }, { ui.sheet = Sheet.PlaylistMenu(card) }, "Open"), verticalAlignment = Alignment.CenterVertically) {
                        CardArt(card, 54.dp, corner = 0.dp)
                        Words(card.title, Tide.type.label, Modifier.weight(1f).padding(horizontal = 10.dp), lines = 2)
                    }
                }
                repeat(columns - row.size) { Spacer(Modifier.weight(1f)) }
            }
        }
    }
}

@Composable
private fun Invitation(modifier: Modifier) {
    val ui = LocalUi.current
    Box(modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(Brush.linearGradient(listOf(Color(0xFF83203C), Color(0xFF3A1424))))) {
        Box(Modifier.matchParentSize().drawBehind { translate(top = size.height * .30f) { tideLines(Color(0xFFF7D9D2), lines = 11, turn = .4f, strength = .42f) } })
        Column(Modifier.padding(20.dp)) {
            Words("Bring your music", Tide.type.page, color = Color(0xFFFFF3EA), lines = 2)
            Words("Sign in with your YouTube Music account for your playlists, likes and mixes. Or just look around.", Tide.type.body, Modifier.padding(top = 6.dp, bottom = 16.dp).widthIn(max = 420.dp), Color(0xFFF7DCD8), lines = 6)
            Box(Modifier.heightIn(min = 48.dp).clip(RoundedCornerShape(24.dp)).background(Color(0xFFFFF3EA)).clickable(!ui.signingIn, role = Role.Button) { ui.signIn() }.padding(horizontal = 24.dp, vertical = 8.dp), Alignment.Center) {
                Words(if (ui.signingIn) "Signing in" else "Sign in", Tide.type.strong, color = Color(0xFF6B1730))
            }
        }
    }
}

/** One shelf. Songs become short rows, three high, so more of them fit and each keeps its menu. */
@Composable
fun ShelfView(shelf: Shelf, side: Dp, songsAsRows: Boolean = false, modifier: Modifier = Modifier) {
    val ui = LocalUi.current
    val edge = LocalEdges.current.side
    val keys = remember(shelf) { uniqueKeys(shelf.cards) { it.id } }
    Column(modifier.padding(top = 24.dp)) {
        SectionTitle(shelf.title, Modifier.padding(bottom = 10.dp))
        if (songsAsRows && shelf.songs) {
            val current by ui.currentId.collectAsState()
            val now by ui.now.collectAsState()
            val row = 64.dp * LocalDensity.current.fontScale.coerceIn(1f, 1.25f)
            BoxWithConstraints {
                val width = (maxWidth - edge * 2 - 20.dp).coerceIn(240.dp, 340.dp)
                CompositionLocalProvider(LocalEdges provides LocalEdges.current.copy(side = 0.dp)) {
                    LazyHorizontalGrid(GridCells.Fixed(3), Modifier.height(row * 3), contentPadding = PaddingValues(horizontal = edge), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                        itemsIndexed(shelf.cards, key = { i, _ -> keys[i] }) { _, card ->
                            val track = remember(card) { card.toTrack() }
                            SongRow(track, current == card.id, now.playing, Modifier.width(width), side = 0.dp, onMenu = { ui.sheet = Sheet.Song(track) }) { ui.playSong(track) }
                        }
                    }
                }
            }
        } else LazyRow(contentPadding = PaddingValues(horizontal = edge), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            itemsIndexed(shelf.cards, key = { i, _ -> keys[i] }, contentType = { _, c -> c.kind }) { _, card -> CardTile(card, side, onMenu = menuFor(card)) { ui.tap(card) } }
        }
    }
}

/** The long-press menu for a card, when it has one. */
@Composable
fun menuFor(card: Card): (() -> Unit)? {
    val ui = LocalUi.current
    return when (card.kind) {
        CardKind.Song -> ({ ui.sheet = Sheet.Song(card.toTrack()) })
        CardKind.Playlist, CardKind.Album -> ({ ui.sheet = Sheet.PlaylistMenu(card) })
        CardKind.Artist -> null
    }
}

private fun androidx.compose.foundation.lazy.LazyListScope.moodShelves(ui: TideUi, mood: tide.model.MoodCategory, tile: Dp) {
    val loader = ui.mood(mood.params)
    val shelves = loader.value
    when {
        shelves != null -> itemsIndexed(shelves, key = { i, s -> "mood $i ${s.title}" }) { _, shelf -> ShelfView(shelf, tile) }
        loader.error != null -> item { Failed(loader.error!!) { loader.reload() } }
        else -> item { ShelfBones(3, tile) }
    }
}

/** A mood or genre opened from Explore. */
@Composable
fun MoodScreen(route: Route.Mood) {
    val ui = LocalUi.current
    val loader = ui.mood(route.params)
    LaunchedEffect(loader) { loader.ensure() }
    val edges = LocalEdges.current
    val list = rememberLazyListState()
    Box(Modifier.fillMaxSize()) {
        LazyColumn(Modifier.fillMaxSize(), list, contentPadding = PaddingValues(bottom = edges.bottom + 24.dp)) {
            item { Box(Modifier.glow(Tide.colors.glow(null), Tide.colors.window, 260.dp).fillMaxWidth().padding(top = edges.top + 62.dp, start = edges.side, end = edges.side)) { Words(route.title, Tide.type.hero, Modifier.semantics { heading() }, lines = 2) } }
            val shelves = loader.value
            when {
                shelves != null -> itemsIndexed(shelves) { _, shelf -> ShelfView(shelf, 146.dp) }
                loader.error != null -> item { Failed(loader.error!!) { loader.reload() } }
                else -> item { ShelfBones(3, 146.dp) }
            }
        }
        PageBar(route.title, list.scrolledPast(120))
    }
}
