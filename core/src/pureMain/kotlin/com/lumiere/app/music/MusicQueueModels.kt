package com.lumiere.app.music

import androidx.compose.runtime.Immutable

/** Repeat policy for the shared Music queue. */
enum class MusicRepeatMode {
    Off,
    All,
    One,
    ;

    fun next(): MusicRepeatMode = when (this) {
        Off -> All
        All -> One
        One -> Off
    }
}

/** High-level playback lifecycle reported by the shared Music controller for UI, mini-player, and notification sync. */
enum class MusicPlaybackPhase {
    Idle,
    Buffering,
    Ready,
    Playing,
    Paused,
    Ended,
    Error,
}

/** Non-fatal playback error surfaced on [MusicQueueState] without corrupting queue identity. */
@Immutable
data class MusicPlaybackError(
    val message: String,
    val recoverable: Boolean = true,
)

/**
 * One item in the active Music queue backed by canonical Telegram message identity [stableId].
 *
 * Ephemeral TDLib `cachedFileId` values are optional optimization hints only; [stableId] remains the
 * permanent identity across app restarts and Phase 7 streaming/offline recovery.
 */
@Immutable
data class MusicQueueItem(
    val stableId: MusicMessageId,
    val title: String,
    val artist: String = "",
    val album: String = "",
    val durationSec: Int = 0,
    val mimeType: String = "",
    val format: String = "",
    val artworkCacheKey: String = "",
    val cachedFileId: Int = 0,
    val canBeSaved: Boolean = true,
    val mediaUri: String? = null,
) {
    val chatId: Long get() = stableId.chatId
    val messageId: Long get() = stableId.messageId
    val durationMs: Long get() = if (durationSec > 0) durationSec * 1000L else 0L

    companion object {
        fun fromLibraryTrack(
            track: MusicLibraryTrack,
            mediaUri: String? = null,
        ): MusicQueueItem = MusicQueueItem(
            stableId = track.stableId,
            title = track.title,
            artist = track.artist,
            album = track.album,
            durationSec = track.durationSec,
            mimeType = track.mimeType,
            format = track.format,
            artworkCacheKey = track.artworkCacheKey,
            cachedFileId = track.cachedFileId,
            canBeSaved = track.canBeSaved,
            mediaUri = mediaUri,
        )
    }
}

/**
 * Immutable snapshot of the shared Music queue and playback position.
 *
 * Separated cleanly from Video Mode playback state while allowing Android playback orchestration
 * to share a single Media3/ExoPlayer infrastructure and feed synchronized lyrics timing directly.
 */
@Immutable
data class MusicQueueState(
    val items: List<MusicQueueItem> = emptyList(),
    val currentIndex: Int = MusicQueueMachine.NO_INDEX,
    val shuffleEnabled: Boolean = false,
    val shuffleOrder: List<Int> = emptyList(),
    val repeatMode: MusicRepeatMode = MusicRepeatMode.Off,
    val positionMs: Long = 0L,
    val trackDurationMs: Long = 0L,
    val phase: MusicPlaybackPhase = MusicPlaybackPhase.Idle,
    val playWhenReady: Boolean = false,
    val audioFocusHeld: Boolean = false,
    val pausedForVideo: Boolean = false,
    val error: MusicPlaybackError? = null,
) {
    val isEmpty: Boolean get() = items.isEmpty()

    val activeTrack: MusicQueueItem? get() = items.getOrNull(currentIndex)

    val isPlaying: Boolean get() = phase == MusicPlaybackPhase.Playing

    val isActiveSession: Boolean
        get() = activeTrack != null && phase != MusicPlaybackPhase.Idle

    val effectiveDurationMs: Long
        get() = if (trackDurationMs > 0L) trackDurationMs else (activeTrack?.durationMs ?: 0L)

    /** Effective index traversal sequence respecting [shuffleEnabled] and [shuffleOrder] integrity. */
    val playbackOrder: List<Int>
        get() = when {
            items.isEmpty() -> emptyList()
            shuffleEnabled && MusicQueueMachine.isValidPermutation(shuffleOrder, items.size) -> shuffleOrder
            else -> items.indices.toList()
        }

    val playbackOrderPosition: Int
        get() = if (currentIndex in items.indices) playbackOrder.indexOf(currentIndex) else -1

    val hasNext: Boolean
        get() {
            if (items.isEmpty() || currentIndex !in items.indices) return false
            if (repeatMode == MusicRepeatMode.All) return true
            if (!shuffleEnabled) return currentIndex < items.lastIndex
            val order = playbackOrder
            val pos = playbackOrderPosition
            return pos in 0 until (order.size - 1)
        }

    val hasPreviousTrack: Boolean
        get() {
            if (items.isEmpty() || currentIndex !in items.indices) return false
            if (repeatMode == MusicRepeatMode.All) return true
            if (!shuffleEnabled) return currentIndex > 0
            return playbackOrderPosition > 0
        }

    /** True when pressing Previous either steps backward or restarts the current track from 0 ms. */
    val hasPreviousAction: Boolean
        get() = activeTrack != null && (hasPreviousTrack || positionMs > 0L)

    /** Phase 5/8 bridge: resolves active synced lyrics line against current [positionMs]. */
    fun lyricsState(document: MusicLyricsDocument?): LyricsPlaybackState? =
        document?.stateAt(positionMs)
}
