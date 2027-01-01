package com.tidemusic.mobile

import android.Manifest
import android.app.ActivityManager
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import tide.ui.TideApp
import tide.ui.theme.isLight

class MainActivity : ComponentActivity() {
    private val tide get() = (application as TideApplication).tide
    private val notifications = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        if (!isTaskRoot && isSecond()) return finish()
        val graph = tide.graph
        setContent {
            val settings by graph.settings.settings.collectAsState()
            val light = isLight(settings.theme)
            // The system picks its icon colour from its own theme, which can differ from Tide's.
            // Before the pages say what they need, which has the last word.
            DisposableEffect(light) {
                val bars = if (light) SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT) else SystemBarStyle.dark(Color.TRANSPARENT)
                enableEdgeToEdge(bars, bars)
                onDispose { }
            }
            val incoming by tide.incoming.collectAsState()
            TideApp(graph, incoming, tide::opened)
        }
        // Playback controls show without it; only download progress needs it, so ask at the first download.
        if (savedInstanceState == null && Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) lifecycleScope.launch {
            val before = graph.downloads.items.value.size
            graph.downloads.items.first { it.size > before }
            notifications.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    /** Some launchers and older Androids put another one on top of what is open, such as the sign-in page. */
    private fun isSecond() = getSystemService(ActivityManager::class.java).appTasks.any {
        // A task can be gone by the time it is asked about.
        val task = try { it.taskInfo } catch (_: IllegalArgumentException) { null }
        task != null && task.id == taskId && task.baseActivity == componentName
    }

    override fun onStart() {
        super.onStart()
        tide.playback.jams.onForeground()
    }
}
