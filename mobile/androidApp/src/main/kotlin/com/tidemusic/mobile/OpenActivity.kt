package com.tidemusic.mobile

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.provider.MediaStore
import android.widget.Toast

/**
 * The door for other apps: YouTube links, shared text and "Play … on Tide". Shows nothing itself.
 * Kept apart from [MainActivity] so that an unfinished sign-in on top of that one stays open.
 */
class OpenActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null && accept()) startActivity(
            // The launcher's own way in: it brings Tide forward as it was left.
            Intent(this, MainActivity::class.java).setAction(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
        finish()
    }

    private fun accept(): Boolean {
        val tide = (application as TideApplication).tide
        // Another app can put anything in an intent, even what cannot be read.
        val text = try {
            when (intent.action) {
                MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH -> {
                    tide.playback.playFromSearch(intent)
                    return true
                }
                Intent.ACTION_VIEW -> intent.dataString
                Intent.ACTION_SEND -> intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()
                else -> null
            }
        } catch (_: RuntimeException) {
            null
        }
        if (text != null && tide.open(text)) return true
        Toast.makeText(this, R.string.link_unknown, Toast.LENGTH_LONG).show()
        return false
    }
}
