package tide

import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.window.ComposeUIViewController
import tide.ui.FollowTheme
import tide.ui.StatusBar
import tide.ui.TideApp

private val tideForProcess by lazy { IosTide() }

@Suppress("FunctionName", "unused", "DEPRECATION") // Called from Swift.
fun MainViewController() = ComposeUIViewController(configure = { delegate = StatusBar }) {
    val graph = tideForProcess.graph
    val settings by graph.settings.settings.collectAsState()
    FollowTheme(settings.theme)
    TideApp(graph)
}
