@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package tide.player

import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Bundle
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.session.CommandButton
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSession.MediaItemsWithStartPosition
import androidx.media3.session.MediaSessionService
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionError
import androidx.media3.session.SessionResult
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.SettableFuture
import com.tidemusic.shared.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import tide.model.Rating

/** Keeps playback alive outside the app and connects it to the system's media controls. */
class PlaybackService : MediaLibraryService() {
    private val scope = MainScope()
    private lateinit var playback: AndroidPlayback
    private lateinit var library: CarLibrary
    private var session: MediaLibrarySession? = null
    private val ratings get() = playback.ratings

    override fun onCreate() {
        super.onCreate()
        playback = (application as PlaybackHost).playback
        library = CarLibrary(
            playback.music, "LM",
            CarLibrary.Titles(getString(R.string.car_home), getString(R.string.car_playlists), getString(R.string.car_liked), getString(R.string.shuffle)),
        )
        setMediaNotificationProvider(
            DefaultMediaNotificationProvider.Builder(this).setNotificationId(NOTIFICATION).setChannelId(CHANNEL).setChannelName(R.string.playback_channel).build()
                .apply { setSmallIcon(R.drawable.ic_tide_status) },
        )
        setListener(object : Listener {
            override fun onForegroundServiceStartNotAllowedException() {
                // Sound without a foreground service would be cut off at a random moment.
                if (playback.player.state.value.engine.playing) playback.player.togglePlay()
            }
        })
        val open = packageManager.getLaunchIntentForPackage(packageName)
            ?.let { PendingIntent.getActivity(this, 0, it, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT) }
        val player = ControllerPlayer(playback.player, playback.settings, scope).forSession()
        session = MediaLibrarySession.Builder(this, player, Callbacks())
            .apply { if (open != null) setSessionActivity(open) }
            .setMediaButtonPreferences(buttons())
            // Clients count the seconds themselves between changes.
            .setPeriodicPositionUpdateEnabled(false)
            .build()
            .also(::addSession)
        scope.launch {
            combine(playback.player.state.map { it.current?.videoId }, playback.listener.map { it.who }, ::Pair).distinctUntilChanged().collectLatest { (id, who) ->
                if (id == null) return@collectLatest
                // Songs skipped past are not worth a request.
                delay(3_000)
                if (id in ratings.values.value) return@collectLatest
                val rating = quietly { playback.music.rating(id) } ?: return@collectLatest
                if (playback.listener.value.who == who) ratings.putIfAbsent(id, rating)
            }
        }
        scope.launch {
            combine(playback.player.state, ratings.values) { now, known -> listOf(now.shuffle, now.repeat, now.current?.let { known[it.videoId] }) }
                .distinctUntilChanged().collect { refreshButtons() }
        }
        scope.launch {
            playback.listener.map { it.who }.distinctUntilChanged().drop(1).collect {
                library.clear()
                // A car keeps what it was shown until told otherwise.
                for (node in CarLibrary.OWN) session?.notifyChildrenChanged(node, Int.MAX_VALUE, null)
            }
        }
        scope.launch {
            playback.player.state.map { it.error }.distinctUntilChanged().collect { if (it != null) session?.sendError(SessionError(SessionError.ERROR_UNKNOWN, it)) }
        }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo) = session

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val act: (PlayerController.() -> Unit)? = when (intent?.action) {
            TOGGLE -> PlayerController::togglePlay
            NEXT -> PlayerController::next
            PREVIOUS -> PlayerController::previous
            else -> null
        }
        if (act == null) return super.onStartCommand(intent, flags, startId)
        // The widget starts this as a foreground service, which must show itself at once.
        ServiceCompat.startForeground(this, NOTIFICATION, placeholder(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        playback.player.act()
        if (playback.player.state.value.current == null) {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf()
        } else triggerNotificationUpdate()
        return super.onStartCommand(intent, flags, startId)
    }

    private fun placeholder(): Notification {
        createChannel(this, CHANNEL, R.string.playback_channel)
        return NotificationCompat.Builder(this, CHANNEL).setSmallIcon(R.drawable.ic_tide_status)
            .setContentTitle(playback.player.state.value.current?.title).setSilent(true).build()
    }

    /** Swiping the app away ends a paused session but not a playing one. */
    override fun onTaskRemoved(rootIntent: Intent?) {
        if (!playback.player.state.value.engine.playing) pauseAllPlayersAndStopSelf()
    }

    override fun onDestroy() {
        scope.cancel()
        session?.run { player.release(); release() }
        session = null
        super.onDestroy()
    }

    private fun buttons(): List<CommandButton> {
        val now = playback.player.state.value
        val liked = now.current?.let { ratings.values.value[it.videoId] } == Rating.Liked
        fun button(icon: Int, name: Int, command: SessionCommand) =
            CommandButton.Builder(icon).setDisplayName(getString(name)).setSessionCommand(command).setSlots(CommandButton.SLOT_OVERFLOW).build()
        return listOf(
            button(if (liked) CommandButton.ICON_HEART_FILLED else CommandButton.ICON_HEART_UNFILLED, if (liked) R.string.unlike else R.string.like, LIKE),
            button(if (now.shuffle) CommandButton.ICON_SHUFFLE_ON else CommandButton.ICON_SHUFFLE_OFF, R.string.shuffle, SHUFFLE),
            button(
                when (now.repeat) {
                    RepeatMode.Off -> CommandButton.ICON_REPEAT_OFF
                    RepeatMode.All -> CommandButton.ICON_REPEAT_ALL
                    RepeatMode.One -> CommandButton.ICON_REPEAT_ONE
                },
                R.string.repeat, REPEAT,
            ),
        )
    }

    private fun refreshButtons() { session?.setMediaButtonPreferences(buttons()) }

    private suspend fun like() {
        val id = playback.player.state.value.current?.videoId ?: return
        val who = playback.listener.value.who
        fun sameListener() = playback.listener.value.who == who
        val before = ratings.values.value[id] ?: playback.music.rating(id)
        // The tap was for the account that was listening then.
        if (!sameListener()) return
        val after = if (before == Rating.Liked) Rating.None else Rating.Liked
        ratings.put(id, after)
        try { playback.music.rate(id, after) } catch (error: Exception) {
            if (sameListener()) ratings.put(id, before)
            throw error
        }
    }

    private inner class Callbacks : MediaLibrarySession.Callback {
        override fun onConnect(session: MediaSession, controller: MediaSession.ControllerInfo): MediaSession.ConnectionResult {
            val commands = if (session.mayBrowse(controller)) MediaSession.ConnectionResult.DEFAULT_SESSION_AND_LIBRARY_COMMANDS
            else MediaSession.ConnectionResult.DEFAULT_SESSION_COMMANDS
            return MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                .setAvailableSessionCommands(commands.buildUpon().add(LIKE).add(SHUFFLE).add(REPEAT).build())
                .build()
        }

        /** The library is the listener's own; other apps only get the controls. */
        private fun MediaSession.mayBrowse(client: MediaSession.ControllerInfo) = client.packageName == packageName || client.isTrusted ||
            isAutoCompanionController(client) || isAutomotiveController(client) || isMediaNotificationController(client)

        override fun onCustomCommand(session: MediaSession, controller: MediaSession.ControllerInfo, customCommand: SessionCommand, args: Bundle): ListenableFuture<SessionResult> {
            when (customCommand.customAction) {
                LIKE.customAction -> return answer({ SessionResult(SessionError.ERROR_UNKNOWN) }) { like(); SessionResult(SessionResult.RESULT_SUCCESS) }
                SHUFFLE.customAction -> playback.player.setShuffle(!playback.player.state.value.shuffle)
                REPEAT.customAction -> playback.player.setRepeat(RepeatMode.entries[(playback.player.state.value.repeat.ordinal + 1) % RepeatMode.entries.size])
                else -> return Futures.immediateFuture(SessionResult(SessionError.ERROR_NOT_SUPPORTED))
            }
            return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
        }

        override fun onGetLibraryRoot(session: MediaLibrarySession, browser: MediaSession.ControllerInfo, params: LibraryParams?) =
            Futures.immediateFuture(LibraryResult.ofItem(library.root(), params))

        override fun onGetChildren(session: MediaLibrarySession, browser: MediaSession.ControllerInfo, parentId: String, page: Int, pageSize: Int, params: LibraryParams?) =
            page(params, page, pageSize) { library.children(parentId) }

        override fun onSearch(session: MediaLibrarySession, browser: MediaSession.ControllerInfo, query: String, params: LibraryParams?): ListenableFuture<LibraryResult<Void>> {
            scope.launch { session.notifySearchResultChanged(browser, query, quietly { library.search(query) }?.size ?: 0, params) }
            return Futures.immediateFuture(LibraryResult.ofVoid())
        }

        override fun onGetSearchResult(session: MediaLibrarySession, browser: MediaSession.ControllerInfo, query: String, page: Int, pageSize: Int, params: LibraryParams?) =
            page(params, page, pageSize) { library.search(query) }

        private fun page(params: LibraryParams?, page: Int, size: Int, load: suspend () -> List<MediaItem>): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> =
            answer({ LibraryResult.ofError(SessionError.ERROR_IO) }) {
                LibraryResult.ofItemList(load().drop((page.toLong() * size).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()).take(size), params)
            }

        override fun onSetMediaItems(
            mediaSession: MediaSession, controller: MediaSession.ControllerInfo, mediaItems: List<MediaItem>, startIndex: Int, startPositionMs: Long,
        ): ListenableFuture<MediaItemsWithStartPosition> = answer({ throw it }) {
            val asked = mediaItems.getOrNull(startIndex.coerceAtLeast(0)) ?: throw UnsupportedOperationException()
            // "Play music" without a name carries on with the queue.
            val resume = asked.mediaId.isEmpty() && asked.requestMetadata.searchQuery.isNullOrBlank() && playback.player.state.value.current != null
            val request = if (resume) null else library.request(asked) ?: throw UnsupportedOperationException()
            start(if (request == null) asked else request.tracks[request.start].mediaItem(asked.mediaId, request))
        }

        /** The saved queue is already in the controller, so there is only something to show. */
        override fun onPlaybackResumption(mediaSession: MediaSession, controller: MediaSession.ControllerInfo, isForPlayback: Boolean): ListenableFuture<MediaItemsWithStartPosition> {
            val now = playback.player.state.value
            val track = now.current ?: return Futures.immediateFailedFuture(UnsupportedOperationException())
            return Futures.immediateFuture(MediaItemsWithStartPosition(ImmutableList.of(track.mediaItem(track.videoId)), 0, now.engine.positionMs))
        }

        private fun start(item: MediaItem) = MediaItemsWithStartPosition(ImmutableList.of(item), 0, C.TIME_UNSET)
    }

    private fun <T> answer(failed: (Exception) -> T, load: suspend () -> T): ListenableFuture<T> {
        val future = SettableFuture.create<T>()
        scope.launch {
            try {
                future.set(load())
            } catch (stop: CancellationException) {
                future.cancel(false)
                throw stop
            } catch (error: Exception) {
                try { future.set(failed(error)) } catch (final: Exception) { future.setException(final) }
            }
        }
        return future
    }

    private suspend fun <T> quietly(block: suspend () -> T): T? = try { block() } catch (stop: CancellationException) { throw stop } catch (_: Exception) { null }

    companion object {
        const val TOGGLE = "tide.action.TOGGLE"
        const val NEXT = "tide.action.NEXT"
        const val PREVIOUS = "tide.action.PREVIOUS"
        private const val CHANNEL = "playback"
        private const val NOTIFICATION = 1001
        private val LIKE = SessionCommand("tide.LIKE", Bundle.EMPTY)
        private val SHUFFLE = SessionCommand("tide.SHUFFLE", Bundle.EMPTY)
        private val REPEAT = SessionCommand("tide.REPEAT", Bundle.EMPTY)

        /** A button outside the app, such as the widget's. */
        internal fun button(context: Context, action: String): PendingIntent = PendingIntent.getForegroundService(
            context, action.hashCode(), Intent(context, PlaybackService::class.java).setAction(action), PendingIntent.FLAG_IMMUTABLE,
        )
    }
}
