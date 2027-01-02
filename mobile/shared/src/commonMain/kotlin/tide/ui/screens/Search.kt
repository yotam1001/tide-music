package tide.ui.screens

import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.Color
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import tide.model.Card
import tide.model.CardKind
import tide.model.MoodCategory
import tide.model.SearchFilter
import tide.ui.parts.*
import tide.ui.state.*
import tide.ui.theme.ArtGradients
import tide.ui.theme.Icons
import tide.ui.theme.Tide
import tide.ui.theme.stableSeed

@Composable
fun SearchScreen() {
    val ui = LocalUi.current
    val search = ui.search
    val edges = LocalEdges.current
    val focus = LocalFocusManager.current
    val field = remember { FocusRequester() }
    val list = rememberLazyListState()
    val settings by ui.graph.settings.settings.collectAsState()
    val current by ui.currentId.collectAsState()
    val now by ui.now.collectAsState()
    LaunchedEffect(Unit) { ui.home.explore.ensure() }
    LaunchedEffect(ui.topRequests) { if (ui.topRequests > 0) { list.scrollToItem(0); if (ui.tab == Tab.Search) field.requestFocus() } }
    val keyboard = androidx.compose.ui.platform.LocalSoftwareKeyboardController.current
    LaunchedEffect(search.submitted, search.filter) { list.scrollToItem(0) }
    fun go(query: String) { keyboard?.hide(); focus.clearFocus(); search.submit(query) }
    val results = search.results
    if (results != null) list.LoadMore(results)

    Column(Modifier.fillMaxSize().padding(top = edges.top)) {
        if (!search.canGoBack) Words("Search", Tide.type.hero, Modifier.padding(start = edges.side, end = edges.side, top = 14.dp).semantics { heading() })
        Field(
            search.text, search::type, "Songs, artists, albums", Modifier.fillMaxWidth().padding(horizontal = edges.side, vertical = 10.dp).focusRequester(field), Icons.Search, ImeAction.Search,
            onDone = { go(search.text) },
            leading = if (search.canGoBack) ({ IconAction(Icons.Back, "Back to explore", tint = Tide.colors.muted) { focus.clearFocus(); search.back() } }) else null,
            trailing = if (search.text.isNotEmpty()) ({ IconAction(Icons.Close, "Clear", tint = Tide.colors.muted, glyph = 20.dp) { search.type(""); field.requestFocus() } }) else null,
        )
        if (search.submitted != null) ChipRow(SearchFilter.entries.map { if (it == SearchFilter.All) "Everything" else it.name }, search.filter.ordinal) { search.narrow(SearchFilter.entries[it]) }
        LazyColumn(Modifier.fillMaxSize(), list, contentPadding = PaddingValues(bottom = edges.bottom + 24.dp), cacheWindow = Ready) {
            when {
                results != null -> results(ui, results, search.filter, current, now.playing)
                search.text.isNotBlank() -> {
                    val matching = settings.searchHistory.filter { it.contains(search.text.trim(), true) }.take(3)
                    items(matching, key = { "past $it" }) { Suggestion(Icons.History, it, { search.type(it) }) { go(it) } }
                    // What was probably meant comes first: it opens or plays without a page of results in between.
                    items(search.suggestions.found, key = { "found ${it.kind} ${it.id}" }) { card ->
                        CardRow(card, active = card.kind == CardKind.Song && card.id == current, playing = now.playing, onPull = if (card.kind == CardKind.Song) ({ ui.addToQueue(listOf(card.toTrack())) }) else null, onMenu = menuFor(card)) { keyboard?.hide(); focus.clearFocus(); ui.tap(card) }
                    }
                    items((search.suggestions.words - matching.toSet()).distinct(), key = { "new $it" }) { Suggestion(Icons.Search, it, { search.type(it) }) { go(it) } }
                }
                else -> explore(ui, settings.searchHistory) { go(it) }
            }
        }
    }
}

@Composable
private fun Suggestion(icon: androidx.compose.ui.graphics.vector.ImageVector, text: String, onFill: (() -> Unit)?, onRemove: (() -> Unit)? = null, onClick: () -> Unit) {
    val side = LocalEdges.current.side
    Row(Modifier.fillMaxWidth().clickable(onClickLabel = "Search", role = Role.Button, onClick = onClick).heightIn(min = 50.dp).padding(start = side + 2.dp, end = side - 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, null, Modifier.size(19.dp), Tide.colors.muted)
        Words(text, Tide.type.row, Modifier.weight(1f).padding(start = 16.dp, top = 8.dp, bottom = 8.dp), lines = 2)
        if (onRemove != null) IconAction(Icons.Close, "Forget $text", tint = Tide.colors.muted, glyph = 17.dp, onClick = onRemove)
        else if (onFill != null) IconAction(Icons.Edit, "Edit $text", tint = Tide.colors.muted, glyph = 18.dp, onClick = onFill)
    }
}

private fun LazyListScope.results(ui: TideUi, pager: Pager<tide.model.Shelf>, filter: SearchFilter, current: String?, playing: Boolean) {
    val error = pager.error
    if (pager.initial) { item { RowBones(8) }; return }
    if (error != null && pager.items.isEmpty()) { item { Failed(error) { pager.retry() } }; return }
    if (pager.items.all { it.cards.isEmpty() }) { item { Notice(Icons.Search, "Nothing found", "Check the spelling or try fewer words.") }; return }
    pager.items.forEachIndexed { s, shelf ->
        val top = filter == SearchFilter.All && s == 0 && shelf.cards.size == 1
        if (filter == SearchFilter.All || (s == 0 && shelf.title.isNotEmpty() && pager.items.size > 1)) item(key = "title $s") { SectionTitle(shelf.title, Modifier.padding(top = if (s == 0) 12.dp else 22.dp, bottom = 6.dp)) }
        if (top) item(key = "top") { TopResult(shelf.cards[0]) }
        else itemsIndexed(shelf.cards, key = { i, card -> "$s $i ${card.id}" }, contentType = { _, c -> c.kind }) { _, card ->
            CardRow(card, active = card.kind == CardKind.Song && card.id == current, playing = playing, onPull = if (card.kind == CardKind.Song) ({ ui.addToQueue(listOf(card.toTrack())) }) else null, onMenu = menuFor(card)) { ui.tap(card) }
        }
    }
    if (error != null) item(key = " more") { FailedRow(error) { pager.retry() } } else if (pager.hasMore) item(key = " more") { MoreComing() }
}

@Composable
private fun TopResult(card: Card) {
    val ui = LocalUi.current
    val c = Tide.colors
    val tint = rememberArtColor(card.artworkUrl)
    Row(
        Modifier.fillMaxWidth().padding(horizontal = LocalEdges.current.side).clip(RoundedCornerShape(14.dp)).background(c.glow(tint)).tap({ ui.tap(card) }, menuFor(card), if (card.kind == CardKind.Song) "Play" else "Open").padding(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CardArt(card, 92.dp, corner = 8.dp)
        Column(Modifier.weight(1f).padding(start = 16.dp)) {
            Words(card.title, Tide.type.section, lines = 2)
            Words(card.subtitle, Tide.type.meta, Modifier.padding(top = 3.dp), c.text.copy(alpha = .76f), lines = 2)
        }
        if (card.kind != CardKind.Artist) IconAction(Icons.Play, "Play ${card.title}", Modifier.clip(RoundedCornerShape(24.dp)).background(c.accent), tint = c.onAccent) { if (card.kind == CardKind.Song) ui.tap(card) else ui.playAll(card) }
    }
}

private fun LazyListScope.explore(ui: TideUi, recent: List<String>, go: (String) -> Unit) {
    if (recent.isNotEmpty()) {
        item(key = "recent") { SectionTitle("Recent", Modifier.padding(top = 6.dp), "Clear") { ui.search.forget(null) } }
        items(recent.take(4), key = { "recent $it" }) { Suggestion(Icons.History, it, null, { ui.search.forget(it) }) { go(it) } }
    }
    val explore = ui.home.explore
    val page = explore.value
    val error = explore.error
    when {
        page != null -> {
            // What to listen to comes before what is new: moods first, then the releases, then every genre.
            val groups = page.categories.groupBy { it.group }.entries.toList()
            groups.firstOrNull()?.let { (group, moods) -> moods(group, moods, first = recent.isEmpty()) }
            itemsIndexed(page.shelves, key = { i, s -> "explore $i ${s.title}" }) { _, shelf -> ShelfView(shelf, 146.dp, songsAsRows = true) }
            groups.drop(1).forEach { (group, moods) -> moods(group, moods, first = false) }
        }
        error != null -> item(key = "error") { Failed(error) { explore.reload() } }
        else -> item(key = "bones") { ShelfBones(2, 146.dp) }
    }
}

private fun LazyListScope.moods(group: String, moods: List<MoodCategory>, first: Boolean) {
    item(key = "group $group") { SectionTitle(group, Modifier.padding(top = if (first) 8.dp else 22.dp, bottom = 10.dp)) }
    // In pieces, so that forty tiles are not all made for the two that show.
    items(moods.chunked(6).withIndex().toList(), key = { "moods $group ${it.index}" }, contentType = { "moods" }) { MoodTiles(it.value, it.index * 6, Modifier.padding(bottom = 10.dp)) }
}

/** Deep enough for white words, and far enough apart that two neighbours are never mistaken for each other. */
private val MoodInks = listOf(0xFFB23A5E, 0xFF2B6E8F, 0xFF8A4BB0, 0xFF1F7A63, 0xFFB5562F, 0xFF4457B8, 0xFF94742A, 0xFFA13B86, 0xFF35704A, 0xFF7A3F3A).map(::Color)

/** Moods as coloured sleeves, each with a tide of its own. */
@Composable
private fun MoodTiles(moods: List<MoodCategory>, from: Int, modifier: Modifier) {
    val ui = LocalUi.current
    BoxWithConstraints(modifier.padding(horizontal = LocalEdges.current.side)) {
        val columns = if (maxWidth >= 560.dp) 3 else 2
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            moods.withIndex().chunked(columns).forEach { row ->
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    row.forEach { (i, mood) ->
                        val seed = stableSeed(mood.title)
                        // In order rather than by name, so that neighbours always differ.
                        val ink = MoodInks[(from + i) % MoodInks.size]
                        Box(
                            Modifier.weight(1f).height(84.dp).clip(RoundedCornerShape(14.dp))
                                .drawWithCache {
                                    val ground = Brush.linearGradient(listOf(ink, lerp(ink, Color.Black, .46f)), Offset.Zero, Offset(size.width, size.height))
                                    onDrawBehind { drawRect(ground); tideLines(Color.White, lines = 8, turn = seed / 97 % 6 * .5f, strength = .30f) }
                                }
                                .clickable(role = Role.Button) { ui.open(Route.Mood(mood.title, mood.params)) }.padding(14.dp),
                        ) { Words(mood.title, Tide.type.card, Modifier.align(Alignment.BottomStart), Color.White, lines = 2) }
                    }
                    repeat(columns - row.size) { Spacer(Modifier.weight(1f)) }
                }
            }
        }
    }
}
