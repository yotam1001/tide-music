package tide

import androidx.compose.ui.window.ComposeUIViewController
import tide.ui.TideApp

@Suppress("FunctionName", "unused") // Called from Swift.
fun MainViewController() = ComposeUIViewController { TideApp() }
