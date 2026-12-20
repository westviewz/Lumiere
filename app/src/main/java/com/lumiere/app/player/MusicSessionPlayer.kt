package com.lumiere.app.player

import androidx.media3.common.FlagSet
import androidx.media3.common.Player
import com.lumiere.app.music.MusicRepeatMode
import java.util.concurrent.CopyOnWriteArraySet

/**
 * Media3 [Player] wrapper exposed to [androidx.media3.session.MediaSession] and [PlaybackService].
 *
 * Subclasses [StateChangeOnlyPlayer] to preserve Lumiere's loading-noise Binder optimization while
 * translating notification, lock-screen, Bluetooth, and headset Next/Previous/Repeat/Shuffle/Stop
 * commands into [MusicPlaybackController] queue operations.
 */
class MusicSessionPlayer(
    delegate: Player,
    private val callbacks: Callbacks,
) : StateChangeOnlyPlayer(delegate) {

    interface Callbacks {
        fun canGoNext(): Boolean
        fun canGoPrevious(): Boolean
        fun currentRepeatMode(): MusicRepeatMode
        fun isShuffleEnabled(): Boolean
        fun onSkipToNext()
        fun onSkipToPrevious()
        fun onSetRepeatMode(mode: MusicRepeatMode)
        fun onSetShuffleEnabled(enabled: Boolean)
        fun onStopFromSession()
    }

    private val sessionListeners = CopyOnWriteArraySet<Player.Listener>()

    override fun addListener(listener: Player.Listener) {
        sessionListeners.add(listener)
        super.addListener(listener)
    }

    override fun removeListener(listener: Player.Listener) {
        sessionListeners.remove(listener)
        super.removeListener(listener)
    }

    override fun getAvailableCommands(): Player.Commands {
        val builder = Player.Commands.Builder()
            .addAll(super.getAvailableCommands())
            .addAll(
                Player.COMMAND_PLAY_PAUSE,
                Player.COMMAND_STOP,
                Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM,
                Player.COMMAND_GET_CURRENT_MEDIA_ITEM,
                Player.COMMAND_GET_METADATA,
                Player.COMMAND_GET_TIMELINE,
                Player.COMMAND_SET_REPEAT_MODE,
                Player.COMMAND_SET_SHUFFLE_MODE,
            )
            .removeAll(
                Player.COMMAND_SEEK_TO_NEXT,
                Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
                Player.COMMAND_SEEK_TO_PREVIOUS,
                Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
            )
        if (callbacks.canGoNext()) {
            builder.addAll(Player.COMMAND_SEEK_TO_NEXT, Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
        }
        if (callbacks.canGoPrevious()) {
            builder.addAll(Player.COMMAND_SEEK_TO_PREVIOUS, Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)
        }
        return builder.build()
    }

    override fun isCommandAvailable(command: Int): Boolean = availableCommands.contains(command)

    override fun seekToNext() = callbacks.onSkipToNext()

    override fun seekToNextMediaItem() = callbacks.onSkipToNext()

    override fun seekToPrevious() = callbacks.onSkipToPrevious()

    override fun seekToPreviousMediaItem() = callbacks.onSkipToPrevious()

    override fun hasNextMediaItem(): Boolean = callbacks.canGoNext()

    override fun hasPreviousMediaItem(): Boolean = callbacks.canGoPrevious()

    override fun getRepeatMode(): Int = toMedia3Repeat(callbacks.currentRepeatMode())

    override fun setRepeatMode(repeatMode: Int) {
        callbacks.onSetRepeatMode(fromMedia3Repeat(repeatMode))
    }

    override fun getShuffleModeEnabled(): Boolean = callbacks.isShuffleEnabled()

    override fun setShuffleModeEnabled(shuffleModeEnabled: Boolean) {
        callbacks.onSetShuffleEnabled(shuffleModeEnabled)
    }

    override fun stop() {
        super.stop()
        callbacks.onStopFromSession()
    }

    /** Pushes queue capability/mode updates to [MediaSession] even when ExoPlayer itself stays on the same item. */
    fun notifyQueueControlsChanged(
        repeatChanged: Boolean = false,
        shuffleChanged: Boolean = false,
    ) {
        val commands = availableCommands
        val media3Repeat = toMedia3Repeat(callbacks.currentRepeatMode())
        val shuffle = callbacks.isShuffleEnabled()
        val flags = FlagSet.Builder().add(Player.EVENT_AVAILABLE_COMMANDS_CHANGED).apply {
            if (repeatChanged) add(Player.EVENT_REPEAT_MODE_CHANGED)
            if (shuffleChanged) add(Player.EVENT_SHUFFLE_MODE_ENABLED_CHANGED)
        }.build()
        val events = Player.Events(flags)
        for (listener in sessionListeners) {
            listener.onAvailableCommandsChanged(commands)
            if (repeatChanged) listener.onRepeatModeChanged(media3Repeat)
            if (shuffleChanged) listener.onShuffleModeEnabledChanged(shuffle)
            listener.onEvents(this, events)
        }
    }

    companion object {
        fun toMedia3Repeat(mode: MusicRepeatMode): Int = when (mode) {
            MusicRepeatMode.Off -> Player.REPEAT_MODE_OFF
            MusicRepeatMode.All -> Player.REPEAT_MODE_ALL
            MusicRepeatMode.One -> Player.REPEAT_MODE_ONE
        }

        fun fromMedia3Repeat(repeatMode: Int): MusicRepeatMode = when (repeatMode) {
            Player.REPEAT_MODE_ALL -> MusicRepeatMode.All
            Player.REPEAT_MODE_ONE -> MusicRepeatMode.One
            else -> MusicRepeatMode.Off
        }
    }
}
