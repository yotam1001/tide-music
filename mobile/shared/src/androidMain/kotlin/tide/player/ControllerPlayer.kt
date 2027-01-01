@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package tide.player

import android.net.Uri
import android.os.Looper
import androidx.media3.common.C
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.SimpleBasePlayer
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import tide.SettingsStore
import tide.model.Track

/** What a browsing client asked to hear, carried through Media3 as an item's tag. */
internal class PlayRequest(val tracks: List<Track>, val start: Int = 0, val title: String = "", val playlistId: String? = null, val radio: Boolean = false, val shuffle: Boolean = false)

/**
 * The queue as the system sees it: notification, lock screen, headset, car and watch all act on
 * [PlayerController], never on the audio engine, so next and previous cover the whole queue.
 */
internal class ControllerPlayer(
    private val controller: PlayerController,
    private val settings: SettingsStore,
    scope: CoroutineScope,
) : SimpleBasePlayer(Looper.getMainLooper()) {
    private var stopped = false
    private var shown: List<Track>? = null
    private var shownFrom = -1
    private var items = emptyList<MediaItemData>()
    private var occurrences = IntArray(0)
    /** What the clients know, as of when they were told. */
    private var told: PlayerState? = null
    private val watching: Job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
        launch(start = CoroutineStart.UNDISPATCHED) { settings.settings.map { it.audio.speed }.distinctUntilChanged().collect { invalidateState() } }
        controller.state.collect {
            val revived = stopped && it.engine.playing
            if (revived) stopped = false
            // Every invalidation goes to each connected client, and they all count the seconds themselves.
            val same = told?.let { told -> sameButForTime(told, it, settings.settings.value.audio.speed) } == true
            if (revived || !same) invalidateState()
        }
    }

    override fun getState(): State {
        val now = controller.state.value
        val builder = State.Builder().setAvailableCommands(COMMANDS).setPlaybackParameters(PlaybackParameters(settings.settings.value.audio.speed))
        told = now
        if (now.current == null) return builder.setPlaybackState(Player.STATE_IDLE).build()
        // Long queues would be sent whole to every client at each change.
        val from = (now.index - BEHIND).coerceAtLeast(0)
        if (shown !== now.queue || shownFrom != from) {
            if (shown !== now.queue) occurrences = count(now.queue)
            shown = now.queue
            shownFrom = from
            items = (from until minOf(now.queue.size, now.index + AHEAD)).map { i -> data(now.queue[i], occurrences[i]) }
        }
        val engine = now.engine
        val live = if (engine.durationMs <= 0) items else items.toMutableList().also {
            val at = now.index - from
            it[at] = it[at].buildUpon().setDurationUs(engine.durationMs * 1000).setDefaultPositionUs(0).build()
        }
        val advancing = engine.playing && !engine.buffering
        val position = engine.positionMs + if (advancing) ((System.currentTimeMillis() - engine.positionAtEpochMs).coerceIn(0, 5_000) * settings.settings.value.audio.speed).toLong() else 0
        told = now.copy(engine = engine.copy(positionMs = position, positionAtEpochMs = System.currentTimeMillis()))
        return builder
            .setPlaylist(live)
            .setCurrentMediaItemIndex(now.index - from)
            .setPlayWhenReady(engine.playing, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
            .setPlaybackState(if (stopped) Player.STATE_IDLE else if (engine.buffering) Player.STATE_BUFFERING else Player.STATE_READY)
            .setContentPositionMs(
                if (advancing) PositionSupplier.getExtrapolating(position, settings.settings.value.audio.speed) else PositionSupplier.getConstant(position),
            )
            .setShuffleModeEnabled(now.shuffle)
            .setRepeatMode(
                when (now.repeat) {
                    RepeatMode.Off -> Player.REPEAT_MODE_OFF
                    RepeatMode.One -> Player.REPEAT_MODE_ONE
                    RepeatMode.All -> Player.REPEAT_MODE_ALL
                },
            )
            .build()
    }

    private fun data(track: Track, occurrence: Int) = MediaItemData.Builder("${track.videoId}#$occurrence")
        .setMediaItem(track.mediaItem(track.videoId))
        .setIsSeekable(true)
        .setDurationUs(track.durationSeconds?.let { it * C.MICROS_PER_SECOND } ?: C.TIME_UNSET)
        .build()

    /** The same song can sit in the queue twice, but every place needs its own name. */
    private fun count(queue: List<Track>): IntArray {
        val seen = HashMap<String, Int>()
        return IntArray(queue.size) { i -> (seen[queue[i].videoId] ?: 0).also { seen[queue[i].videoId] = it + 1 } }
    }

    override fun handleSetPlayWhenReady(playWhenReady: Boolean): ListenableFuture<*> = done {
        if (playWhenReady != controller.state.value.engine.playing) controller.togglePlay()
    }

    override fun handleSeek(mediaItemIndex: Int, positionMs: Long, seekCommand: Int): ListenableFuture<*> = done {
        val now = controller.state.value
        val to = mediaItemIndex + shownFrom
        when {
            mediaItemIndex == C.INDEX_UNSET -> Unit
            to != now.index -> controller.jumpTo(to)
            else -> controller.seekTo(if (positionMs == C.TIME_UNSET) 0 else positionMs)
        }
    }

    override fun handleSetMediaItems(mediaItems: List<MediaItem>, startIndex: Int, startPositionMs: Long): ListenableFuture<*> = done {
        val request = mediaItems.firstOrNull()?.localConfiguration?.tag as? PlayRequest ?: return@done
        if (request.radio) controller.playRadio(request.tracks.first())
        else controller.play(request.tracks, request.start, request.title, request.playlistId, request.shuffle)
    }

    override fun handlePrepare(): ListenableFuture<*> = done { stopped = false }
    override fun handleStop(): ListenableFuture<*> = done { stopped = true; controller.stop() }
    override fun handleRelease(): ListenableFuture<*> = done { watching.cancel() }
    override fun handleSetShuffleModeEnabled(shuffleModeEnabled: Boolean): ListenableFuture<*> = done { controller.setShuffle(shuffleModeEnabled) }
    override fun handleSetRepeatMode(repeatMode: Int): ListenableFuture<*> = done {
        controller.setRepeat(
            when (repeatMode) {
                Player.REPEAT_MODE_ONE -> RepeatMode.One
                Player.REPEAT_MODE_ALL -> RepeatMode.All
                else -> RepeatMode.Off
            },
        )
    }

    private inline fun done(action: () -> Unit): ListenableFuture<*> {
        action()
        return Futures.immediateVoidFuture()
    }

    /** Next at the end of the queue asks for more songs, so it must reach the controller too. */
    fun forSession(): Player = object : ForwardingPlayer(this) {
        override fun seekToNext() = controller.next()
        override fun seekToNextMediaItem() = controller.next()
        override fun seekToPrevious() = controller.previous()
        override fun seekToPreviousMediaItem() = controller.previous()
    }

    private companion object {
        const val BEHIND = 20
        const val AHEAD = 100
        val COMMANDS: Player.Commands = Player.Commands.Builder().addAll(
            Player.COMMAND_PLAY_PAUSE, Player.COMMAND_PREPARE, Player.COMMAND_STOP, Player.COMMAND_RELEASE,
            Player.COMMAND_SEEK_TO_DEFAULT_POSITION, Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM, Player.COMMAND_SEEK_TO_MEDIA_ITEM,
            Player.COMMAND_SEEK_TO_NEXT, Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
            Player.COMMAND_SEEK_TO_PREVIOUS, Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
            Player.COMMAND_SET_SHUFFLE_MODE, Player.COMMAND_SET_REPEAT_MODE, Player.COMMAND_SET_MEDIA_ITEM,
            Player.COMMAND_GET_CURRENT_MEDIA_ITEM, Player.COMMAND_GET_TIMELINE, Player.COMMAND_GET_METADATA,
        ).build()
    }
}

internal fun Track.mediaItem(id: String, request: PlayRequest? = null): MediaItem = MediaItem.Builder()
    .setMediaId(id)
    .apply { if (request != null) setUri("tide:request").setTag(request) }
    .setMediaMetadata(
        MediaMetadata.Builder()
            .setTitle(title)
            .setArtist(artist)
            .setAlbumTitle(album.ifEmpty { null })
            .setArtworkUri(artworkUrl?.let(Uri::parse))
            .setIsPlayable(true)
            .setIsBrowsable(false)
            .setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC)
            .build(),
    )
    .build()
