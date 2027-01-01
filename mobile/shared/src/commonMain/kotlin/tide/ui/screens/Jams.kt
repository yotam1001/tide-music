package tide.ui.screens

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import tide.ui.jam.JamScreen
import tide.ui.jam.jamActions
import tide.ui.parts.LocalEdges
import tide.ui.parts.LocalUi
import tide.ui.state.Tab

@Suppress("DEPRECATION") // The replacement has no shared way to write plain text.
@Composable
fun JamsPage() {
    val ui = LocalUi.current
    val jams = ui.graph.jams ?: return
    val jam by jams.state.collectAsState()
    val queue by ui.queue.collectAsState()
    val edges = LocalEdges.current
    val clipboard = LocalClipboardManager.current
    val actions = remember(jams, clipboard) {
        jamActions(jams, { clipboard.setText(AnnotatedString(it)); ui.say("Invite copied") }, ui.graph.platform::share) { ui.select(Tab.Search) }
    }
    JamScreen(jam, queue, actions, padding = PaddingValues(edges.side, edges.top + 16.dp, edges.side, edges.bottom + 24.dp))
}
