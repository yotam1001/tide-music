package tide.player

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.tidemusic.shared.R
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/** Shows download progress and keeps the process running until the list is done. */
class DownloadService : Service() {
    private val scope = MainScope()
    private val downloads get() = (application as PlaybackHost).playback.downloads

    override fun onBind(intent: Intent?) = null

    override fun onCreate() {
        super.onCreate()
        createChannel(this, CHANNEL, R.string.download_channel)
        scope.launch {
            // Updates more often than this are dropped by the system anyway.
            combine(downloads.items, downloads.busy, ::Pair).conflate().collect { (items, busy) ->
                if (busy) {
                    show(items)
                    delay(700)
                } else stopSelf()
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        show(downloads.items.value)
        if (!downloads.busy.value) stopSelf()
        return START_NOT_STICKY
    }

    private fun show(items: List<Download>) =
        ServiceCompat.startForeground(this, NOTIFICATION, notification(items), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)

    private fun notification(items: List<Download>): Notification {
        val now = items.firstOrNull { it.status == DownloadStatus.Downloading }
        val left = items.count { it.status == DownloadStatus.Downloading || it.status == DownloadStatus.Queued }
        val open = packageManager.getLaunchIntentForPackage(packageName)?.let { PendingIntent.getActivity(this, 0, it, PendingIntent.FLAG_IMMUTABLE) }
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_tide_status)
            .setContentTitle(resources.getQuantityString(R.plurals.downloading, left, left))
            .setContentText(now?.track?.title)
            .setProgress(100, ((now?.progress ?: 0f) * 100).toInt(), now == null)
            .setContentIntent(open)
            .setOngoing(true)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .build()
    }

    /** Android 15 allows six hours a day; the rest waits for the next time the app is open. */
    override fun onTimeout(startId: Int, fgsType: Int) = stopSelf()

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private companion object {
        const val CHANNEL = "downloads"
        const val NOTIFICATION = 1002
    }
}

/** Wakes the app when a suitable connection returns and songs are still waiting. */
class DownloadJob : JobService() {
    private val scope = MainScope()

    override fun onStartJob(params: JobParameters): Boolean {
        val downloads = (application as PlaybackHost).playback.downloads
        downloads.wake()
        if (!downloads.busy.value) return false
        scope.launch {
            downloads.busy.first { !it }
            jobFinished(params, false)
        }
        return true
    }

    override fun onStopJob(params: JobParameters) = true

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        internal fun schedule(context: Context, wifiOnly: Boolean, atLeastMs: Long) {
            val job = JobInfo.Builder(1002, ComponentName(context, DownloadJob::class.java))
                .setRequiredNetworkType(if (wifiOnly) JobInfo.NETWORK_TYPE_UNMETERED else JobInfo.NETWORK_TYPE_ANY)
                .setMinimumLatency(atLeastMs.coerceAtLeast(60_000))
                .build()
            context.getSystemService(JobScheduler::class.java).schedule(job)
        }
    }
}
