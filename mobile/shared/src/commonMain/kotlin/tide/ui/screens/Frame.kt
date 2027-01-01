package tide.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.pulltorefresh.PullToRefreshDefaults
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import tide.player.DownloadStatus
import tide.ui.parts.*
import tide.ui.theme.Icons
import tide.ui.theme.Tide

/** The bar over a page: back, the page's name once its heading has scrolled away, and actions. */
@Composable
fun PageBar(title: String, scrolled: Boolean, modifier: Modifier = Modifier, ground: Color = Tide.colors.window, actions: @Composable RowScope.() -> Unit = {}) {
    val ui = LocalUi.current
    val edges = LocalEdges.current
    Row(
        modifier.fillMaxWidth().drawBehind { if (scrolled) drawRect(ground) }.padding(top = edges.top, start = 4.dp, end = 4.dp).heightIn(min = 54.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconAction(Icons.Back, "Back") { ui.back() }
        Box(Modifier.weight(1f).padding(horizontal = 6.dp)) {
            androidx.compose.animation.AnimatedVisibility(scrolled, enter = fadeIn(), exit = fadeOut()) { Words(title, Tide.type.card) }
        }
        actions()
    }
}

/** True once the list has left its heading behind. */
@Composable
fun LazyListState.scrolledPast(px: Int = 220): Boolean {
    val past by remember(this) { derivedStateOf { firstVisibleItemIndex > 0 || firstVisibleItemScrollOffset > px } }
    return past
}

/** Calls [load] as the end comes near. */
@Composable
fun LazyListState.LoadMore(enabled: Boolean, load: () -> Unit) {
    val near by remember(this) { derivedStateOf { val last = layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0; layoutInfo.totalItemsCount > 0 && last >= layoutInfo.totalItemsCount - 6 } }
    val go by rememberUpdatedState(load)
    LaunchedEffect(near, enabled) { if (near && enabled) go() }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun Refreshable(onRefresh: () -> Job, modifier: Modifier = Modifier, content: @Composable BoxScope.() -> Unit) {
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val state = rememberPullToRefreshState()
    val top = LocalEdges.current.top
    PullToRefreshBox(
        busy, { busy = true; scope.launch { try { onRefresh().join() } finally { busy = false } } }, modifier.fillMaxSize(), state,
        indicator = { PullToRefreshDefaults.Indicator(state, busy, Modifier.align(Alignment.TopCenter).padding(top = top), containerColor = Tide.colors.raised, color = Tide.colors.accentInk) },
        content = content,
    )
}

/** Songs whose file is on this phone. */
@Composable
fun rememberDownloaded(): Set<String> {
    val items by LocalUi.current.graph.downloads.items.collectAsState()
    return remember(items) { items.filter { it.status == DownloadStatus.Done }.mapTo(HashSet()) { it.track.videoId } }
}
