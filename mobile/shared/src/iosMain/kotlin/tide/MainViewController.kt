package tide

import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.window.ComposeUIViewController
import tide.data.LinkTarget
import tide.data.parseLink
import tide.ui.FollowTheme
import tide.ui.StatusBar
import tide.ui.TideApp

internal val tideForProcess by lazy { IosTide() }

/** Before any screen: a car or headset may start Tide in the background, and its play button must be heard. */
@Suppress("unused") // Called from Swift.
fun startTide() { tideForProcess }

/** A `tide:` address from another app or a shortcut. Anything that isn't a YouTube link is ignored. */
@Suppress("unused") // Called from Swift.
fun openLink(address: String) { linkIn(address)?.let { tideForProcess.incoming.value = it } }

/** `tide:https://music.youtube.com/…` or `tide://music.youtube.com/…` */
internal fun linkIn(address: String): LinkTarget? {
    val rest = address.substringAfter(':', "")
    return parseLink(if (rest.startsWith("//")) "https:$rest" else rest)
}

@Suppress("FunctionName", "unused", "DEPRECATION") // Called from Swift.
fun MainViewController() = ComposeUIViewController(configure = { delegate = StatusBar }) {
    val graph = tideForProcess.graph
    val settings by graph.settings.settings.collectAsState()
    FollowTheme(settings.theme)
    val incoming by tideForProcess.incoming.collectAsState()
    TideApp(graph, incoming) { tideForProcess.incoming.value = null }
}
