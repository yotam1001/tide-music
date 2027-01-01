package com.tidemusic.mobile

import android.app.Application
import tide.AndroidTide
import tide.player.PlaybackHost

class TideApplication : Application(), PlaybackHost {
    val tide by lazy { AndroidTide(this) }
    override val playback get() = tide.playback
}
