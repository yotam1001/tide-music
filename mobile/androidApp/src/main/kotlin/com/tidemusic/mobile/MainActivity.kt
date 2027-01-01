package com.tidemusic.mobile

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.LaunchedEffect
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
        val graph = tide.graph
        setContent {
            val settings by graph.settings.settings.collectAsState()
            val light = isLight(settings.theme)
            // The system picks its icon colour from its own theme, which can differ from Tide's.
            LaunchedEffect(light) {
                val bars = if (light) SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT) else SystemBarStyle.dark(Color.TRANSPARENT)
                enableEdgeToEdge(bars, bars)
            }
            TideApp(graph)
        }
        if (savedInstanceState == null) playFromSearch(intent)
        // Playback controls show without it; only download progress needs it, so ask at the first download.
        if (savedInstanceState == null && Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) lifecycleScope.launch {
            val before = graph.downloads.items.value.size
            graph.downloads.items.first { it.size > before }
            notifications.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        playFromSearch(intent)
    }

    private fun playFromSearch(intent: Intent?) {
        if (intent?.action == MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH) tide.playback.playFromSearch(intent)
    }

    override fun onStart() {
        super.onStart()
        tide.playback.jams.onForeground()
    }
}
