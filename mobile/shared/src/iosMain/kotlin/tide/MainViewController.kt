package tide

import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.window.ComposeUIViewController
import tide.ui.FollowTheme
import tide.ui.StatusBar
import tide.ui.TideApp

internal val tideForProcess by lazy { IosTide() }

/** Before any screen: a car or headset may start Tide in the background, and its play button must be heard. */
@Suppress("unused") // Called from Swift.
fun startTide() { tideForProcess }

@Suppress("FunctionName", "unused", "DEPRECATION") // Called from Swift.
fun MainViewController() = ComposeUIViewController(configure = { delegate = StatusBar }) {
    val graph = tideForProcess.graph
    val settings by graph.settings.settings.collectAsState()
    FollowTheme(settings.theme)
    TideApp(graph)
}
