package com.tidemusic.mobile

import android.app.Application
import android.content.Context
import tide.AndroidTide
import tide.player.PlaybackHost
import tide.prepareCovers

class TideApplication : Application(), PlaybackHost {
    override fun attachBaseContext(base: Context) { super.attachBaseContext(base); prepareCovers() }

    val tide by lazy { AndroidTide(this) }
    override val playback get() = tide.playback
}
