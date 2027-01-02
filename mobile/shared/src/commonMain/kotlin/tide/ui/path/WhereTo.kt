package tide.ui.path

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import tide.data.cleanTitle
import tide.data.listenerKey
import tide.model.CardKind
import tide.model.SearchFilter
import tide.model.Track
import tide.ui.parts.*
import tide.ui.state.SearchModel
import tide.ui.state.TideUi
import tide.ui.state.toTrack
import tide.ui.theme.*

/** Where should it go? The first song as it will stand on the path, the same search as everywhere, and the covers of what was played lately. */
@Composable
internal fun WhereTo(ui: TideUi, stage: PathStage) = BoxWithConstraints(Modifier.fillMaxSize().background(Ground)) {
    val from = stage.from
    val bars = screenInsets()
    val direction = LocalLayoutDirection.current
    val side = maxOf(24.dp, bars.calculateStartPadding(direction), bars.calculateEndPadding(direction))
    val inner = minOf(maxWidth - side * 2, 720.dp)
    val focus = LocalFocusManager.current
    val search = remember(stage) { SearchModel(ui).apply { narrow(SearchFilter.Songs) } }
    val known by produceState(emptyList<Track>(), stage) {
        val plays = ui.graph.listening?.plays(listenerKey(ui.graph.session.account.value)).orEmpty()
        value = (plays.asReversed().map { it.track } + ui.queue.value.queue).distinctBy { it.videoId }.filter { it.videoId != from.videoId }.distinctBy { it.artworkUrl ?: it.videoId }.take(24)
    }
    fun go(to: Track) { focus.clearFocus(); if (to.videoId == from.videoId) ui.say("That's where the path begins. Pick another song.") else ui.path = PathStage(from, to, before = stage) }
    val results = search.results
    val asking = search.text.isEmpty()
    val typing = !asking || WindowInsets.ime.getBottom(LocalDensity.current) > 0
    val low = maxHeight < 520.dp
    // As high as on the path itself, until the keyboard needs the room.
    val tall by animateDpAsState(if (typing || low) bars.calculateTopPadding() + 92.dp else maxHeight * .40f, if (Tide.motion) tween(280) else snap())
    val (name, _) = large(from.cleanTitle, inner, if (typing || low) 28.dp else minOf(46.dp, maxHeight * .072f).coerceAtLeast(24.dp))
    val grid = rememberLazyGridState()
    if (results != null) { val near by remember(results) { derivedStateOf { (grid.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0) >= grid.layoutInfo.totalItemsCount - 6 } }; LaunchedEffect(results, near, results.canLoadMore) { if (near && results.canLoadMore) results.more() } }
    Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
        val need = rememberNeed(from.artworkUrl, 12..21)
        Box(Modifier.fillMaxWidth().height(tall).clip(RoundedCornerShape(0.dp))) {
            Box(Modifier.fillMaxWidth().requiredHeight(this@BoxWithConstraints.maxHeight * .50f).align(Alignment.Center)) { ArtFill(from.artworkUrl, from.album.ifEmpty { from.title }, Cover.Song, maxOf(this@BoxWithConstraints.maxWidth, this@BoxWithConstraints.maxHeight * .5f)) }
            Spacer(Modifier.matchParentSize().drawBehind { drawRect(Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = need * .8f), Color.Black.copy(alpha = need)), size.height * .36f, size.height)); drawRect(Brush.verticalGradient(listOf(Color.Black.copy(alpha = .34f), Color.Transparent), endY = 84.dp.toPx())) })
            Column(Modifier.align(Alignment.BottomStart).padding(horizontal = side).padding(bottom = 20.dp).widthIn(max = inner).semantics(mergeDescendants = true) { contentDescription = "From ${from.cleanTitle}, ${from.artist}" }) { LargeName(from.cleanTitle, name); Words(from.artist, Tide.type.body, Modifier.padding(top = 3.dp), Color.White.copy(alpha = .88f)) }
        }
        LazyVerticalGrid(GridCells.Adaptive(if (asking) 96.dp else 104.dp), Modifier.widthIn(max = inner + side * 2).fillMaxSize(), grid, PaddingValues(start = side, end = side, bottom = bars.calculateBottomPadding() + 24.dp), verticalArrangement = Arrangement.spacedBy(12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            item(key = "ask", span = { GridItemSpan(maxLineSpan) }) {
                Column {
                    val (ask, _) = large("Where to?", inner, 46.dp)
                    if (asking) LargeName("Where to?", ask, Modifier.padding(top = 22.dp).semantics { heading() })
                    Field(search.text, search::type, "Any song", Modifier.fillMaxWidth().padding(top = 16.dp, bottom = 10.dp), Icons.Search, ImeAction.Search, onDone = { focus.clearFocus(); search.submit() },
                        trailing = if (search.text.isNotEmpty()) ({ IconAction(Icons.Close, "Clear", tint = Tide.colors.muted, glyph = 20.dp) { search.type("") } }) else null)
                }
            }
            if (results != null) {
                val error = results.error
                val songs = results.items.flatMap { it.cards }.filter { it.kind == CardKind.Song }.map { it.toTrack() }
                when {
                    results.initial -> item(key = "wait", span = { GridItemSpan(maxLineSpan) }) { Box(Modifier.fillMaxWidth().padding(40.dp), Alignment.Center) { LevelBars(true, 30.dp, Color.White) } }
                    error != null && songs.isEmpty() -> item(key = "error", span = { GridItemSpan(maxLineSpan) }) { Failed(error) { results.retry() } }
                    songs.isEmpty() -> item(key = "none", span = { GridItemSpan(maxLineSpan) }) { Notice(Icons.Search, "Nothing found", "Check the spelling or try fewer words.") }
                    else -> itemsIndexed(songs, key = { i, song -> "$i ${song.videoId}" }) { _, song -> Pick(song, named = true) { go(song) } }
                }
            } else if (!asking) {
                items(search.suggestions.found.filter { it.kind == CardKind.Song }.map { it.toTrack() }, key = { "found ${it.videoId}" }) { song -> Pick(song, named = true) { go(song) } }
                items(search.suggestions.words.distinct(), key = { "word $it" }, span = { GridItemSpan(maxLineSpan) }) { word ->
                    Row(Modifier.fillMaxWidth().clickable(onClickLabel = "Search", role = Role.Button) { focus.clearFocus(); search.submit(word) }.heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) { Icon(Icons.Search, null, Modifier.size(19.dp), Tide.colors.muted); Words(word, Tide.type.row, Modifier.padding(start = 16.dp), lines = 2) }
                }
            } else items(known, key = { it.videoId }) { song -> Pick(song, named = false) { go(song) } }
        }
    }
    CompositionLocalProvider(LocalOverPhoto provides true) { IconAction(Icons.Close, "Close", Modifier.align(Alignment.TopEnd).padding(top = bars.calculateTopPadding() + 8.dp, end = side - 12.dp), Color.White) { ui.path = null } }
}

/** A song to go to. What was played lately is known by its cover; what was searched for also says its name. */
@Composable
private fun Pick(song: Track, named: Boolean, onClick: () -> Unit) = Column(Modifier.clip(RoundedCornerShape(14.dp)).clickable(onClickLabel = "Go there", role = Role.Button, onClick = onClick).semantics(mergeDescendants = true) { contentDescription = "${song.cleanTitle}, ${song.artist}" }) {
    Box(Modifier.fillMaxWidth().aspectRatio(1f).clip(RoundedCornerShape(14.dp))) { ArtFill(song.artworkUrl, song.album.ifEmpty { song.title }, Cover.Song, 130.dp) }
    if (named) { Words(song.cleanTitle, Tide.type.label, Modifier.padding(top = 7.dp)); Words(song.artist, Tide.type.meta, Modifier.padding(bottom = 4.dp), Tide.colors.muted) }
}
