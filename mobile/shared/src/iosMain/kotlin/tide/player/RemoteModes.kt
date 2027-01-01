package tide.player

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import platform.MediaPlayer.MPChangeRepeatModeCommandEvent
import platform.MediaPlayer.MPChangeShuffleModeCommandEvent
import platform.MediaPlayer.MPFeedbackCommandEvent
import platform.MediaPlayer.MPRemoteCommandCenter
import platform.MediaPlayer.MPRemoteCommandHandlerStatusCommandFailed
import platform.MediaPlayer.MPRemoteCommandHandlerStatusSuccess
import platform.MediaPlayer.MPRepeatType
import platform.MediaPlayer.MPShuffleType

/**
 * Like, shuffle and repeat for the car, headsets and Siri. [NowPlaying] has the transport; these need the
 * queue and the account, which the engine doesn't know. One per process.
 */
@OptIn(ExperimentalForeignApi::class)
internal class RemoteModes(player: PlayerController, likes: Likes, scope: CoroutineScope) {
    init {
        val center = MPRemoteCommandCenter.sharedCommandCenter()
        center.likeCommand.localizedTitle = "Like"
        center.likeCommand.addTargetWithHandler { event ->
            // "Negative" is how iOS asks for a like to be taken back.
            likes.set((event as? MPFeedbackCommandEvent)?.negative != true)
            MPRemoteCommandHandlerStatusSuccess
        }
        center.changeShuffleModeCommand.addTargetWithHandler { event ->
            val asked = event as? MPChangeShuffleModeCommandEvent ?: return@addTargetWithHandler MPRemoteCommandHandlerStatusCommandFailed
            player.setShuffle(asked.shuffleType != MPShuffleType.MPShuffleTypeOff)
            MPRemoteCommandHandlerStatusSuccess
        }
        center.changeRepeatModeCommand.addTargetWithHandler { event ->
            val asked = event as? MPChangeRepeatModeCommandEvent ?: return@addTargetWithHandler MPRemoteCommandHandlerStatusCommandFailed
            player.setRepeat(asked.repeatType.mode)
            MPRemoteCommandHandlerStatusSuccess
        }
        scope.launch {
            likes.liked.collect { liked ->
                center.likeCommand.enabled = liked != null
                center.likeCommand.active = liked == true
            }
        }
        scope.launch {
            player.state.map { Triple(it.current != null, it.shuffle, it.repeat) }.distinctUntilChanged().collect { (loaded, shuffle, repeat) ->
                center.changeShuffleModeCommand.enabled = loaded
                center.changeShuffleModeCommand.currentShuffleType = if (shuffle) MPShuffleType.MPShuffleTypeItems else MPShuffleType.MPShuffleTypeOff
                center.changeRepeatModeCommand.enabled = loaded
                center.changeRepeatModeCommand.currentRepeatType = repeat.type
            }
        }
    }
}

@OptIn(ExperimentalForeignApi::class)
internal val MPRepeatType.mode get() = when (this) {
    MPRepeatType.MPRepeatTypeOne -> RepeatMode.One
    MPRepeatType.MPRepeatTypeAll -> RepeatMode.All
    else -> RepeatMode.Off
}

@OptIn(ExperimentalForeignApi::class)
internal val RepeatMode.type get() = when (this) {
    RepeatMode.Off -> MPRepeatType.MPRepeatTypeOff
    RepeatMode.All -> MPRepeatType.MPRepeatTypeAll
    RepeatMode.One -> MPRepeatType.MPRepeatTypeOne
}
