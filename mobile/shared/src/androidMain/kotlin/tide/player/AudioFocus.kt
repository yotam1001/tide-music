package tide.player

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Handler
import android.os.Looper

/**
 * One claim on the phone's sound for both crossfading players, which would otherwise take it from
 * each other. Also hears when headphones are pulled out. The system lowers the volume for short
 * notification sounds by itself.
 */
internal class AudioFocus(
    private val context: Context,
    private val onPause: () -> Unit,
    private val onInterrupted: () -> Unit,
    private val onReturned: () -> Unit,
) {
    enum class Answer { Granted, Later, Refused }

    private val manager = context.getSystemService(AudioManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private var held = false
    private var listening = false
    private val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
        .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
        .setAcceptsDelayedFocusGain(true)
        .setOnAudioFocusChangeListener({ change ->
            when (change) {
                AudioManager.AUDIOFOCUS_GAIN -> { held = true; onReturned() }
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> { held = false; onInterrupted() }
                AudioManager.AUDIOFOCUS_LOSS -> { held = false; onPause() }
            }
        }, main)
        .build()
    private val noisy = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) onPause()
        }
    }

    fun claim(): Answer {
        if (!listening) {
            // A protected system broadcast, so no exported flag is needed.
            context.registerReceiver(noisy, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY), null, main)
            listening = true
        }
        if (held) return Answer.Granted
        return when (manager.requestAudioFocus(request)) {
            AudioManager.AUDIOFOCUS_REQUEST_GRANTED -> { held = true; Answer.Granted }
            AudioManager.AUDIOFOCUS_REQUEST_DELAYED -> Answer.Later
            else -> Answer.Refused
        }
    }

    fun release() {
        if (listening) context.unregisterReceiver(noisy)
        listening = false
        manager.abandonAudioFocusRequest(request)
        held = false
    }
}
