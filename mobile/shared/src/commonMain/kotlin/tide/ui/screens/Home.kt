package tide.ui.screens

import androidx.compose.foundation.lazy.LazyListPrefetchStrategy
import androidx.compose.foundation.lazy.grid.LazyGridPrefetchStrategy
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.ui.graphics.graphicsLayer
import tide.ui.theme.dressed
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.graphics.FilterQuality
import tide.ui.theme.playerPalette
import tide.ui.theme.LocalPalette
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
    val signedIn = account != null
    // The endless mix leads when the account has one; otherwise whatever YouTube Music puts first.
    val first = shelves.items.firstOrNull()
    val lead = if (!signedIn) null else home.supermix ?: first?.cards?.firstOrNull { it.artworkUrl != null && it.kind != CardKind.Artist }
    val label = if (lead != null && lead == home.supermix) "Made for you" else first?.title.orEmpty()
    if (mood == null) list.LoadMore(shelves, ahead = 16)
    // Last time's page hides that today's never came; it is fetched without anyone scrolling down to where it says so.
    shelves.error?.let { if (shelves.stale) ComesBack(it) { home.again() } }

    // What leads the page is not repeated right under it.
    val shown = remember(shelves.items, lead) { shelves.items.mapIndexedNotNull { i, shelf -> if (i > 0 || lead == null) shelf else shelf.copy(cards = shelf.cards - lead).takeIf { it.cards.isNotEmpty() } } }
    val again = rememberAgain()
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val wide = maxWidth >= 700.dp
        val room = maxWidth
        val tile = if (maxWidth >= 600.dp) 164.dp else 146.dp
        Refreshable({ home.refresh() }) {
            LazyColumn(Modifier.fillMaxSize(), list, contentPadding = PaddingValues(bottom = edges.bottom + 24.dp), cacheWindow = Ready) {
                item(key = " top", contentType = "top") {
                    Column(Modifier.softTop(now.track?.artworkUrl.takeIf { Tide.colors.wash != null } ?: (if (signedIn) lead?.artworkUrl else null) ?: now.track?.artworkUrl, Tide.colors.window, 500.dp).padding(top = edges.top)) {
                        HomeBar(account)
                        Moods(home.moods, mood) { home.choose(if (it == mood) null else it) }
                        if (mood == null) Feature(signedIn, lead, label, wide)
                    }
                }
                if (mood != null) moodShelves(ui, mood, tile)
                else {
                    fun shelves(from: Int, to: Int) = itemsIndexed(shown.subList(from, to), key = { i, s -> "${from + i} ${s.title}" }, contentType = { _, s -> if (s.songs) "songs" else "cards" }) { i, shelf -> ShelfView(shelf, if (from + i == 0) tile + 20.dp else tile, songsAsRows = true, room = room) }
                    // Under the first shelf, which is usually "Listen again": what hasn't been, for a while.
                    val above = minOf(1, shown.size)
                    shelves(0, above)
                    if (again.isNotEmpty() && !shelves.initial) item(key = " again", contentType = "again") { RediscoverShelf(again) }
                    shelves(above, shown.size)
                    val error = shelves.error
                    when {
                        shelves.initial -> item(key = " bones") { ShelfBones(3, tile) }
                        error != null && shelves.items.isEmpty() -> item(key = " error") { Failed(error) { home.again() } }
                        error != null -> item(key = " more") { FailedRow(error, itself = !shelves.stale) { home.again() } }
                        shelves.hasMore -> item(key = " more") { ShelfBones(2, tile) }
                        shelves.items.isEmpty() -> item(key = " empty") { Notice(Icons.Home, "Nothing here yet", "Play a few songs and your mixes will show up here.") { MainButton("Find music", icon = Icons.Search) { ui.select(Tab.Search) } } }
                        // Last time's page may still grow.
                        !shelves.stale -> item(key = " end") { HomeEnd() }
                    }
                }
            }
        }
        // What scrolls away sinks under the clock instead of running through it.
        val ground = Tide.colors.window
        Spacer(Modifier.fillMaxWidth().height(edges.top + 12.dp).graphicsLayer { alpha = if (list.firstVisibleItemIndex > 0) 1f else (list.firstVisibleItemScrollOffset / (48 * density)).coerceIn(0f, 1f) }
            .drawBehind { drawRect(Brush.verticalGradient(0f to ground.copy(alpha = .94f), .7f to ground.copy(alpha = .80f), 1f to ground.copy(alpha = 0f))) })
    }
}

/** Where Home stops, so that it doesn't look cut off or still loading: it says so, and offers somewhere to go on. */
@Composable
private fun HomeEnd() {
    val ui = LocalUi.current
    val c = Tide.colors
    Box(Modifier.fillMaxWidth().padding(top = 34.dp)) {
        Spacer(Modifier.matchParentSize().drawBehind { tideLines(c.accentInk, lines = 11, turn = .9f, strength = .34f) })
        Column(Modifier.fillMaxWidth().padding(horizontal = LocalEdges.current.side).padding(top = 30.dp, bottom = 56.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            androidx.compose.foundation.Image(rememberVectorPainter(Icons.Logo), null, Modifier.size(34.dp))
            Words("You're all caught up", Tide.type.section, Modifier.padding(top = 12.dp).semantics { heading() }, align = androidx.compose.ui.text.style.TextAlign.Center, lines = 2)
            Words("That's everything on Home for now.", Tide.type.meta, Modifier.padding(top = 3.dp, bottom = 16.dp), c.muted, lines = 2, align = androidx.compose.ui.text.style.TextAlign.Center)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterHorizontally), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                QuietButton("Moods and genres", icon = Icons.Search) { ui.select(Tab.Search) }
                QuietButton("Back to top") { ui.select(Tab.Home) }
            }
        }
    }
}

val Shelf.songs get() = cards.size >= 4 && cards.all { it.kind == CardKind.Song }

@Composable
fun MoreComing() = RowBones(4)

@Composable
private fun HomeBar(account: Account?) {
    val ui = LocalUi.current
    Row(Modifier.fillMaxWidth().padding(start = LocalEdges.current.side, end = 8.dp).heightIn(min = 56.dp), verticalAlignment = Alignment.CenterVertically) {
        // At the largest text sizes the greeting needs the logo's room, and a second line.
        val roomy = LocalDensity.current.fontScale < 1.3f
        if (roomy) androidx.compose.foundation.Image(rememberVectorPainter(Icons.Logo), null, Modifier.size(30.dp))
        Words(greeting(ui.clock.hour()), if (roomy) Tide.type.page else Tide.type.section, Modifier.padding(start = if (roomy) 12.dp else 0.dp).weight(1f).semantics { heading() }, lines = 2)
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
    LazyRow(Modifier.padding(bottom = 2.dp), contentPadding = PaddingValues(horizontal = LocalEdges.current.side), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        items(moods, key = { it.params }) { Chip(it.title, it == chosen) { onChoose(it) } }
    }
}

/** My Supermix and the six tiles, or an invitation to sign in. */
@Composable
private fun Feature(signedIn: Boolean, lead: Card?, label: String, wide: Boolean) {
    val ui = LocalUi.current
    val side = LocalEdges.current.side
    if (!signedIn) { Invitation(Modifier.padding(horizontal = side, vertical = 6.dp)); return }
    val supermix = ui.home.supermix
    val playlists = ui.library.playlists.items
    val settings by ui.graph.settings.settings.collectAsState()
    val pins = ui.pins(settings)
    val tiles = remember(playlists, supermix, pins) {
        // The library knows a playlist's newest name and cover.
        val mine = pins.map { pin -> playlists.firstOrNull { it.id == pin.id } ?: pin }
        val rest = playlists.filter { list -> list.id != supermix?.id && mine.none { it.id == list.id } }
        (listOf(LikedSongs) + mine + rest).let { it.take(maxOf(6, (mine.size + 2) / 2 * 2)) }
    }
    if (wide) Row(Modifier.padding(horizontal = side, vertical = 6.dp), Arrangement.spacedBy(12.dp)) {
        if (lead != null) Lead(lead, label, Modifier.weight(1f))
        QuickTiles(tiles, if (lead != null) 2 else 3, Modifier.weight(1f))
    } else Column(Modifier.padding(horizontal = side, vertical = 6.dp)) {
        if (lead != null) { Lead(lead, label, Modifier.fillMaxWidth()); Spacer(Modifier.height(10.dp)) }
        // Two to a row leaves the largest text no room for a name.
        QuickTiles(tiles, if (LocalDensity.current.fontScale < 1.5f) 2 else 1)
    }
}

/** The one large thing on Home. The page takes its colours from this cover, so the card is only a pane of glass on it. */
@Composable
private fun Lead(card: Card, label: String, modifier: Modifier) {
    val ui = LocalUi.current
    val page = Tide.colors
    val art = rememberArtColor(card.artworkUrl)
    CompositionLocalProvider(LocalPalette provides remember(page, art) { page.dressed(art) }) {
        val c = Tide.colors
        val shape = RoundedCornerShape(22.dp)
        BoxWithConstraints(
            modifier.heightIn(min = 176.dp).clip(shape).background(c.text.copy(alpha = if (c.light) .05f else .09f)).border(1.dp, c.text.copy(alpha = .07f), shape).tap({ ui.tap(card) }, menuFor(card), "Open"),
        ) {
            val large = LocalDensity.current.fontScale > 1.25f
            val cover = 132.dp
            if (!large || maxWidth > 420.dp) Box(Modifier.align(Alignment.CenterEnd).padding(end = 20.dp).shadow(20.dp, RoundedCornerShape(14.dp))) { CardArt(card, cover, corner = 14.dp) }
            Column(Modifier.fillMaxWidth(if (large && maxWidth <= 420.dp) 1f else .56f).heightIn(min = 176.dp).padding(start = 20.dp, top = 18.dp, bottom = 18.dp, end = 10.dp)) {
                if (label.isNotEmpty()) Words(label, Tide.type.tiny, color = c.accentInk)
                Words(card.title, Tide.type.section, Modifier.padding(top = 3.dp), lines = 2)
                if (card.subtitle.isNotEmpty() && card.subtitle != label) Words(card.subtitle, Tide.type.meta, Modifier.padding(top = 2.dp), c.muted)
                Spacer(Modifier.weight(1f).heightIn(min = 12.dp))
                PlayCircle(false, side = 50.dp) { if (card.kind == CardKind.Song) ui.tap(card) else ui.playAll(card) }
            }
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
                    Row(Modifier.weight(1f).height(54.dp).clip(RoundedCornerShape(12.dp)).background(c.text.copy(alpha = .065f)).tap({ ui.tap(card) }, { ui.sheet = Sheet.PlaylistMenu(card) }, "Open"), verticalAlignment = Alignment.CenterVertically) {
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
        Column(Modifier.padding(horizontal = 18.dp, vertical = 16.dp)) {
            Words("Bring your music", Tide.type.section, color = Color(0xFFFFF3EA), lines = 2)
            Words("Sign in with your YouTube Music account for your playlists, likes and mixes. Or just look around.", Tide.type.meta, Modifier.padding(top = 4.dp, bottom = 12.dp).widthIn(max = 420.dp), Color(0xFFF7DCD8), lines = 6)
            Box(Modifier.heightIn(min = 48.dp).clip(RoundedCornerShape(24.dp)).background(Color(0xFFFFF3EA)).clickable(!ui.signingIn, role = Role.Button) { ui.signIn() }.padding(horizontal = 24.dp, vertical = 8.dp), Alignment.Center) {
                Words(if (ui.signingIn) "Signing in" else "Sign in", Tide.type.strong, color = Color(0xFF6B1730))
            }
        }
    }
}

/** One shelf. Songs become short rows, three high, so more of them fit and each keeps its menu. */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
fun ShelfView(
    shelf: Shelf, side: Dp, songsAsRows: Boolean = false, modifier: Modifier = Modifier,
    /** The page's width, where it is known. What is in a shelf that has to measure it first can't be made ahead bit by bit. */
    room: Dp? = null,
) {
    val ui = LocalUi.current
    val edge = LocalEdges.current.side
    val keys = remember(shelf) { uniqueKeys(shelf.cards) { it.id } }
    Column(modifier.padding(top = 24.dp)) {
        SectionTitle(shelf.title, Modifier.padding(bottom = 10.dp))
        if (songsAsRows && shelf.songs) {
            val current by ui.currentId.collectAsState()
            val now by ui.now.collectAsState()
            val row = 64.dp * LocalDensity.current.fontScale.coerceIn(1f, 1.25f)
            val rows: @Composable (Dp) -> Unit = { across ->
                val width = (across - edge * 2 - 20.dp).coerceIn(240.dp, 340.dp)
                CompositionLocalProvider(LocalEdges provides LocalEdges.current.copy(side = 0.dp)) {
                    LazyHorizontalGrid(
                        GridCells.Fixed(3), Modifier.height(row * 3), rememberLazyGridState(prefetchStrategy = remember { LazyGridPrefetchStrategy(6) }),
                        contentPadding = PaddingValues(horizontal = edge), horizontalArrangement = Arrangement.spacedBy(16.dp),
                    ) {
                        itemsIndexed(shelf.cards, key = { i, _ -> keys[i] }) { _, card ->
                            val track = remember(card) { card.toTrack() }
                            SongRow(track, current == card.id, now.playing, Modifier.width(width), side = 0.dp, pulls = false, onMenu = { ui.sheet = Sheet.Song(track) }) { ui.playSong(track) }
                        }
                    }
                }
            }
            if (room != null) rows(room) else BoxWithConstraints { rows(maxWidth) }
        } else LazyRow(state = rememberLazyListState(prefetchStrategy = remember { LazyListPrefetchStrategy(4) }), contentPadding = PaddingValues(horizontal = edge), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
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
        LazyColumn(Modifier.fillMaxSize(), list, contentPadding = PaddingValues(bottom = edges.bottom + 24.dp), cacheWindow = Ready) {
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
