package tide.player

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.SearchManager
import android.content.Context
import android.content.Intent
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.tidemusic.shared.R
import io.ktor.client.HttpClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import okio.FileSystem
import okio.Path.Companion.toOkioPath
import tide.SettingsStore
import tide.cast.Casting
import tide.cast.androidCasting
import tide.data.LyricsStore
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
    lyrics: LyricsStore,
    private val scope: CoroutineScope = MainScope(),
    val ratings: Ratings = Ratings(),
) {
    private val app = context.applicationContext
    private val store = AudioStore(app, resolver) { settings.settings.value.cacheLimitMb * 1024L * 1024 }
    val downloads = AndroidDownloads(app, store, settings, music, lyrics, scope)
    private val cast = androidCasting(app, AndroidAudioEngine(app, store, downloads::saved), resolver, settings, { downloads.saved(it)?.file?.toOkioPath() }, scope)
    /** Speakers and TVs the music can move to. */
    val casting: Casting get() = cast
    private val engine = JamEngine(cast.engine, scope).also(cast::stayHereDuring)
    private val audio = app.getSystemService(AudioManager::class.java)
    private val queue = TidePlayerController(
        engine, music, settings, FileQueueStorage(FileSystem.SYSTEM, app.filesDir.toOkioPath() / "player", scope), scope, System::currentTimeMillis,
        // What another app plays by then is not to be cut off.
        online = connection(app), mayResume = { !audio.isMusicActive },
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

    /** For when music that an outage stopped is no longer expected back. */
    internal fun stayStopped() = queue.stayStopped()

    /** Prepares the song that play would continue with. */
    internal fun getReady() = queue.getReady()

    /** "Play … on Tide", from an assistant that opens the app to do it. */
    fun playFromSearch(intent: Intent) {
        asking?.cancel()
        val voice = spoken(intent.getStringExtra(SearchManager.QUERY), intent.extras)
        asking = scope.launch {
            if (voice.query.isEmpty() && player.state.value.current != null) {
                if (!player.state.value.engine.playing) player.togglePlay()
                return@launch
            }
            val request = try { library.request(voice) } catch (_: MusicError) { null } ?: return@launch
            player.start(request, scope)
        }
    }

    init {
        cast.lookBack()
        // Headphones that are gone must not turn into the loudspeaker. Without sound the system doesn't warn of that itself.
        audio.registerAudioDeviceCallback(object : AudioDeviceCallback() {
            override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>) { if (removed.any { it.isSink }) stayStopped() }
        }, Handler(Looper.getMainLooper()))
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

/** Whether the phone is really online, as the system last found out. */
private fun connection(context: Context): Flow<Boolean> = callbackFlow {
    val manager = context.getSystemService(ConnectivityManager::class.java)
    val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
            trySend(capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) && capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED))
        }
        override fun onLost(network: Network) { trySend(false) }
    }
    manager.registerDefaultNetworkCallback(callback)
    awaitClose { manager.unregisterNetworkCallback(callback) }
}.distinctUntilChanged()

/** Who is listening, not their picture or name. */
internal val Account?.who get() = this?.run { Triple(index, pageId, handle) }

/** [SettingsStore] in the app's private files. */
fun androidSettings(context: Context, scope: CoroutineScope = MainScope()): SettingsStore =
    SettingsStoreImpl(FileSystem.SYSTEM, context.filesDir.toOkioPath() / "settings.json", scope)

internal fun createChannel(context: Context, id: String, name: Int) {
    val channel = NotificationChannel(id, context.getString(name), NotificationManager.IMPORTANCE_LOW).apply { setShowBadge(false) }
    context.getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
}
