package tide.ui.path

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import tide.data.cleanTitle
import tide.data.listenerKey
import tide.model.CardKind
import tide.model.SearchFilter
import tide.model.Track
import tide.ui.parts.*
import tide.ui.screens.LoadMore
import tide.ui.screens.PageBar
import tide.ui.state.Route
import tide.ui.state.SearchModel
import tide.ui.state.toTrack
import tide.ui.theme.Icons
import tide.ui.theme.Tide
import tide.ui.theme.mix

/** Asks where the path should end, with the same search as everywhere, for songs only. */
@Composable
internal fun PathPicker(from: Track) {
    val ui = LocalUi.current
    val c = Tide.colors
    val edges = LocalEdges.current
    val focus = LocalFocusManager.current
    val search = remember { SearchModel(ui).apply { narrow(SearchFilter.Songs) } }
    val list = rememberLazyListState()
    val art = rememberArtColor(from.artworkUrl)
    val water = (art ?: c.accent).let { if (c.light) it.mix(androidx.compose.ui.graphics.Color.Black, .74f) else it.mix(androidx.compose.ui.graphics.Color.White, .46f) }
    // What the listener knows is the likeliest place to want to go.
    val known by produceState(emptyList<Track>()) {
        val plays = ui.graph.listening?.plays(listenerKey(ui.graph.session.account.value)).orEmpty()
        value = (plays.asReversed().map { it.track } + ui.queue.value.queue).distinctBy { it.videoId }.filter { it.videoId != from.videoId }.take(20)
    }
    fun go(to: Track) { focus.clearFocus(); if (to.videoId == from.videoId) ui.say("That's where the path begins. Pick another song.") else ui.open(Route.Path(from, to)) }
    val results = search.results
    if (results != null) list.LoadMore(results)
    val asking = search.text.isEmpty()
    Box(Modifier.fillMaxSize().glow(c.glow(art), c.window, 420.dp)) {
        Column(Modifier.fillMaxSize().padding(top = edges.top + 54.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Column(Modifier.widthIn(max = 640.dp)) {
                if (asking) {
                    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
                    Row(Modifier.fillMaxWidth().padding(horizontal = edges.side), verticalAlignment = Alignment.CenterVertically) {
                        TrackArt(from, 72.dp, Modifier.shadow(14.dp, RoundedCornerShape(14.dp)), corner = 14.dp)
                        Column(Modifier.weight(1f).padding(start = 16.dp)) {
                            Words("From", Tide.type.label, color = water)
                            Words(from.cleanTitle, Tide.type.section, lines = 2)
                            Words(from.artist, Tide.type.meta, color = c.muted)
                        }
                    }
                    Words(
                        "Where to?", Tide.type.hero.copy(fontSize = 52.sp, lineHeight = 56.sp),
                        Modifier.fillMaxWidth().drawBehind {
                            // The water sets out from the cover, and waits for an answer.
                            val x = (edges.side + 36.dp).toPx(); val end = size.width * .92f
                            fun at(v: Float) = if (rtl) size.width - v else v
                            val river = River(listOf(Offset(at(x), 0f), Offset(at(end), size.height * .62f), Offset(at(size.width * 1.1f), size.height)))
                            flow(river, Path(), 0f, 2f, Brush.horizontalGradient(if (rtl) listOf(water.copy(alpha = 0f), water) else listOf(water, water.copy(alpha = 0f)), 0f, size.width), .8f, .2f)
                        }.padding(start = edges.side, end = edges.side, top = 62.dp, bottom = 4.dp).semantics { heading() },
                    )
                }
                Field(
                    search.text, search::type, "Any song", Modifier.fillMaxWidth().padding(horizontal = edges.side, vertical = 10.dp), Icons.Search, ImeAction.Search,
                    onDone = { focus.clearFocus(); search.submit() },
                    trailing = if (search.text.isNotEmpty()) ({ IconAction(Icons.Close, "Clear", tint = c.muted, glyph = 20.dp) { search.type("") } }) else null,
                )
                LazyColumn(Modifier.fillMaxSize(), list, contentPadding = PaddingValues(bottom = edges.bottom + 24.dp)) {
                    when {
                        results != null -> {
                            val error = results.error
                            val cards = results.items.flatMap { it.cards }.filter { it.kind == CardKind.Song }
                            when {
                                results.initial -> item { RowBones(8) }
                                error != null && cards.isEmpty() -> item { Failed(error) { results.retry() } }
                                cards.isEmpty() -> item { Notice(Icons.Search, "Nothing found", "Check the spelling or try fewer words.") }
                                else -> itemsIndexed(cards, key = { i, card -> "$i ${card.id}" }) { _, card -> CardRow(card) { go(card.toTrack()) } }
                            }
                        }
                        !asking -> {
                            items(search.suggestions.found.filter { it.kind == CardKind.Song }, key = { "found ${it.id}" }) { card -> CardRow(card) { go(card.toTrack()) } }
                            items(search.suggestions.words.distinct(), key = { "word $it" }) { word ->
                                Row(Modifier.fillMaxWidth().clickable(onClickLabel = "Search", role = Role.Button) { focus.clearFocus(); search.submit(word) }.heightIn(min = 50.dp).padding(horizontal = edges.side), verticalAlignment = Alignment.CenterVertically) {
                                    Icon(Icons.Search, null, Modifier.size(19.dp), c.muted); Words(word, Tide.type.row, Modifier.padding(start = 16.dp), lines = 2)
                                }
                            }
                        }
                        known.isNotEmpty() -> {
                            item { SectionTitle("Songs you played lately", Modifier.padding(top = 10.dp, bottom = 4.dp)) }
                            items(known, key = { it.videoId }) { track -> SongRow(track, active = false, playing = false, choosable = false, onMenu = null) { go(track) } }
                        }
                    }
                }
            }
        }
        PageBar("Path", false)
    }
}
