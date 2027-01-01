@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package tide.player

import android.content.Context
import android.content.Intent
import androidx.media3.session.MediaButtonReceiver

/**
 * A headset's play button while nothing of Tide runs. Android ends an app that starts a foreground
 * service and then has nothing to show in it, so without a song to go on with the button does nothing.
 */
class HeadsetReceiver : MediaButtonReceiver() {
    override fun shouldStartForegroundService(context: Context, intent: Intent): Boolean =
        (context.applicationContext as PlaybackHost).playback.player.state.value.current != null
}
