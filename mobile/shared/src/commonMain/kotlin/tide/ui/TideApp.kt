package tide.ui

import androidx.compose.material3.Text
import androidx.compose.runtime.Composable

@Composable
fun TideApp(graph: tide.AppGraph) { Text("Tide " + graph.platform.versionName) }
