package tide.ui.screens

import androidx.compose.foundation.lazy.layout.LazyLayoutCacheWindow
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import tide.ui.state.Pager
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
import tide.ui.parts.*
import tide.ui.theme.Icons
import tide.ui.theme.Tide

/** The bar over a page: back, the page's name once its heading has scrolled away, and actions. */
@Composable
fun PageBar(title: String, scrolled: Boolean, modifier: Modifier = Modifier, ground: Color = Tide.colors.window, actions: @Composable RowScope.() -> Unit = {}) {
    val ui = LocalUi.current
    val edges = LocalEdges.current
    val seen by animateFloatAsState(if (scrolled) 1f else 0f, if (Tide.motion) tween(160) else snap())
    Row(
        modifier.fillMaxWidth().drawBehind {
            if (seen == 0f) return@drawBehind
            drawRect(ground, alpha = seen)
            // Rows sink under the bar instead of being cut by it.
            val soft = 16.dp.toPx()
            drawRect(Brush.verticalGradient(listOf(ground.copy(alpha = seen), ground.copy(alpha = 0f)), size.height, size.height + soft), Offset(0f, size.height), Size(size.width, soft))
        }.padding(top = edges.top, start = 4.dp, end = 4.dp).heightIn(min = 54.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconAction(Icons.Back, "Back") { ui.back() }
        Box(Modifier.weight(1f).padding(horizontal = 6.dp)) {
            androidx.compose.animation.AnimatedVisibility(scrolled, enter = fadeIn(), exit = fadeOut()) { Words(title, Tide.type.card) }
        }
        actions()
    }
}

/**
 * Rows are made, and their covers asked for, a good screen before they are seen, and stay a while after: making a shelf
 * takes longer than one frame has, and would show as a stutter at the edge.
 */
internal val Ready = LazyLayoutCacheWindow(aheadFraction = 1.5f, behindFraction = 1f)

/** True once the list has left its heading behind. */
@Composable
fun LazyListState.scrolledPast(px: Int = 220): Boolean {
    val past by remember(this) { derivedStateOf { firstVisibleItemIndex > 0 || firstVisibleItemScrollOffset > px } }
    return past
}

/**
 * Fetches the next page while fewer than [ahead] items are left below the screen, early enough that the end is rarely
 * seen. A short page can leave the end as near as it was, and is then followed by another.
 */
@Composable
fun LazyListState.LoadMore(pager: Pager<*>, ahead: Int = 24) {
    val near by remember(this, ahead) { derivedStateOf { val last = layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0; layoutInfo.totalItemsCount > 0 && last >= layoutInfo.totalItemsCount - ahead } }
    LaunchedEffect(pager, near, pager.canLoadMore, pager.turn) { if ((near || pager.kept > 0) && pager.canLoadMore) pager.more() }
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
fun rememberDownloaded(): Set<String> = LocalUi.current.downloaded.collectAsState().value
