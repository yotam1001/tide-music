package tide

import androidx.compose.ui.window.ComposeUIViewController
import tide.ui.TideApp

private val tideForProcess by lazy { IosTide() }

@Suppress("FunctionName", "unused") // Called from Swift.
fun MainViewController() = ComposeUIViewController { TideApp(tideForProcess.graph) }
