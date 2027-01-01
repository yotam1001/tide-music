package tide.player

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.SearchManager
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import com.tidemusic.shared.R
import io.ktor.client.HttpClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import okio.FileSystem
import okio.Path.Companion.toOkioPath
import tide.SettingsStore
import tide.data.MusicError
import tide.data.MusicService
import tide.data.Ratings
import tide.data.SessionStore
import tide.jam.JamController
import tide.jam.JamEngine
import tide.model.Account
import tide.widget.NowPlayingWidget

/** The Application implements this, so a headset button, a car or the widget can start playback without the app open. */
interface PlaybackHost {
    val playback: AndroidPlayback
}

/** Everything that plays on Android. One per process, built on the main thread. */
class AndroidPlayback(
    context: Context,
    val music: MusicService,
    resolver: StreamResolver,
    val settings: SettingsStore,
    private val session: SessionStore,
    jamHttp: HttpClient,
    private val scope: CoroutineScope = MainScope(),
    val ratings: Ratings = Ratings(),
) {
    private val app = context.applicationContext
    private val store = AudioStore(app, resolver) { settings.settings.value.cacheLimitMb * 1024L * 1024 }
    val downloads = AndroidDownloads(app, store, settings, scope)
    private val engine = JamEngine(AndroidAudioEngine(app, store, downloads::saved), scope)
    private val queue = TidePlayerController(
        engine, music, settings, FileQueueStorage(FileSystem.SYSTEM, app.filesDir.toOkioPath() / "player", scope), scope, System::currentTimeMillis,
    )
    val jams = JamController(jamHttp, queue, engine, scope, session)
    /** What the interface, notification, widget and car all use. In a Jam it shows the shared queue. */
    val player: PlayerController = jams.player

    internal val listener: StateFlow<Account?> get() = session.account
    /** True when YouTube no longer accepts the saved session. */
    internal val rejected: StateFlow<Boolean> get() = session.rejected

    internal val library = CarLibrary(
        music, { downloads.items.value.filter { it.status == DownloadStatus.Done }.map { it.track } },
        CarLibrary.Titles(
            app.getString(R.string.car_home), app.getString(R.string.car_playlists), app.getString(R.string.car_liked),
            app.getString(R.string.car_downloads), app.getString(R.string.shuffle), app.getString(R.string.car_songs),
        ),
        SystemClock::elapsedRealtime,
    )
    private var asking: Job? = null

    /** "Play … on Tide", from an assistant that opens the app to do it. */
    fun playFromSearch(intent: Intent) {
        asking?.cancel()
        asking = scope.launch {
            val spoken = spoken(intent.getStringExtra(SearchManager.QUERY), intent.extras)
            if (spoken.query.isEmpty() && player.state.value.current != null) {
                if (!player.state.value.engine.playing) player.togglePlay()
                return@launch
            }
            val request = try { library.request(spoken) } catch (_: MusicError) { null } ?: return@launch
            player.start(request, scope)
        }
    }

    init {
        scope.launch {
            listener.map { it.who }.distinctUntilChanged().collect {
                ratings.clear()
                library.clear()
            }
        }
        scope.launch {
            player.state.map { it.engine.playing }.distinctUntilChanged().collect { playing ->
                if (playing) try {
                    app.startService(Intent(app, PlaybackService::class.java))
                } catch (_: IllegalStateException) {
                    // In the background the service that received the button is already running.
                }
            }
        }
        scope.launch {
            player.state.map { it.current to it.engine.playing }.distinctUntilChanged().collect { NowPlayingWidget.refresh(app) }
        }
        scope.launch { settings.settings.map { it.cacheLimitMb }.distinctUntilChanged().collect { downloads.trimCache() } }
    }
}

/** Who is listening, not their picture or name. */
internal val Account?.who get() = this?.run { Triple(index, pageId, handle) }

/** [SettingsStore] in the app's private files. */
fun androidSettings(context: Context, scope: CoroutineScope = MainScope()): SettingsStore =
    SettingsStoreImpl(FileSystem.SYSTEM, context.filesDir.toOkioPath() / "settings.json", scope)

internal fun createChannel(context: Context, id: String, name: Int) {
    val channel = NotificationChannel(id, context.getString(name), NotificationManager.IMPORTANCE_LOW).apply { setShowBadge(false) }
    context.getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
}
