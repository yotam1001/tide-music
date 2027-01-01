package tide.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.graphics.Bitmap
import android.view.View
import android.widget.RemoteViews
import coil3.SingletonImageLoader
import coil3.request.ImageRequest
import coil3.request.allowHardware
import coil3.toBitmap
import com.tidemusic.shared.R
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.launch
import tide.player.PlaybackHost
import tide.player.PlaybackService

/** The playing song with previous, play and next, on the home screen. */
class NowPlayingWidget : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) = refresh(context)

    companion object {
        private val scope = MainScope()
        private var loading: Job? = null
        private var cover: Pair<String, Bitmap>? = null

        internal fun refresh(context: Context) {
            val app = context.applicationContext
            val manager = AppWidgetManager.getInstance(app) ?: return
            val ids = manager.getAppWidgetIds(ComponentName(app, NowPlayingWidget::class.java))
            if (ids.isEmpty()) return
            val state = (app as? PlaybackHost)?.playback?.player?.state?.value ?: return
            val artwork = state.current?.artworkUrl
            manager.updateAppWidget(ids, views(app, state.current?.title, state.current?.artist, state.engine.playing, cover?.takeIf { it.first == artwork }?.second))
            loading?.cancel()
            if (artwork == null || cover?.first == artwork) return
            loading = scope.launch {
                val request = ImageRequest.Builder(app).data(artwork).size(SIZE).allowHardware(false).build()
                val bitmap = SingletonImageLoader.get(app).execute(request).image?.toBitmap(SIZE, SIZE) ?: return@launch
                cover = artwork to bitmap
                refresh(app)
            }
        }

        private fun views(context: Context, title: String?, artist: String?, playing: Boolean, cover: Bitmap?) =
            RemoteViews(context.packageName, R.layout.widget_now_playing).apply {
                setTextViewText(R.id.widget_title, title ?: context.getString(R.string.widget_idle))
                setTextViewText(R.id.widget_artist, artist.orEmpty())
                setViewVisibility(R.id.widget_artist, if (artist.isNullOrEmpty()) View.GONE else View.VISIBLE)
                if (cover != null) setImageViewBitmap(R.id.widget_cover, cover) else setImageViewResource(R.id.widget_cover, R.drawable.ic_tide_cover)
                setImageViewResource(R.id.widget_play, if (playing) R.drawable.ic_widget_pause else R.drawable.ic_widget_play)
                setContentDescription(R.id.widget_play, context.getString(if (playing) R.string.pause else R.string.play))
                setOnClickPendingIntent(R.id.widget_previous, PlaybackService.button(context, PlaybackService.PREVIOUS))
                setOnClickPendingIntent(R.id.widget_play, PlaybackService.button(context, PlaybackService.TOGGLE))
                setOnClickPendingIntent(R.id.widget_next, PlaybackService.button(context, PlaybackService.NEXT))
                context.packageManager.getLaunchIntentForPackage(context.packageName)?.let {
                    setOnClickPendingIntent(R.id.widget_root, PendingIntent.getActivity(context, 0, it, PendingIntent.FLAG_IMMUTABLE))
                }
            }

        private const val SIZE = 256
    }
}
