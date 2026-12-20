package com.lumiere.app.music

import androidx.compose.runtime.Immutable

/** Lifecycle stage of one explicitly requested offline Music download. */
enum class MusicDownloadStage {
    Queued,
    Running,
    Paused,
    WaitingForNetwork,
    WaitingForWifi,
    Moving,
    Completed,
    Failed,
    FileMissing,
    ;

    val isActiveTransfer: Boolean
        get() = this == Queued || this == Running || this == WaitingForNetwork || this == WaitingForWifi || this == Moving

    val isResumable: Boolean
        get() = this == Paused || this == Failed || this == FileMissing
}

/** Structured classification of Music offline download failures for safe retry & UI feedback. */
enum class MusicDownloadFailureKind {
    Offline,
    InsufficientStorage,
    NotSavable,
    DeletedOrGone,
    ExpiredReference,
    DestinationUnavailable,
    PermissionDenied,
    Unknown,
}

/**
 * Persisted offline state for a single canonical Music track [stableId] (`chatId`, `messageId`).
 * Kept isolated from Video Mode's `OfflineDownloads` / `ResumeRecord` lists so Video UI and
 * `VideosOnlyTest` invariants remain completely untouched.
 */
@Immutable
data class MusicOfflineEntry(
    val stableId: MusicMessageId,
    val cachedFileId: Int = 0,
    val title: String,
    val artist: String = "",
    val album: String = "",
    val fileName: String = "",
    val mimeType: String = "",
    val durationSec: Int = 0,
    val sizeBytes: Long = 0L,
    val downloadedBytes: Long = 0L,
    val movedBytes: Long = 0L,
    val stage: MusicDownloadStage,
    val localPath: String? = null,
    val failureKind: MusicDownloadFailureKind? = null,
    val failureMessage: String? = null,
    val updatedAtMs: Long = 0L,
    val completedAtMs: Long = 0L,
) {
    val chatId: Long get() = stableId.chatId
    val messageId: Long get() = stableId.messageId
    val isOfflineReady: Boolean get() = stage == MusicDownloadStage.Completed && !localPath.isNullOrBlank()

        val progressFraction: Float?
        get() = when {
            stage == MusicDownloadStage.Completed -> 1f
            sizeBytes <= 0L -> null
            stage == MusicDownloadStage.Moving -> (movedBytes.toFloat() / sizeBytes.toFloat()).coerceIn(0f, 1f)
            else -> (downloadedBytes.toFloat() / sizeBytes.toFloat()).coerceIn(0f, 1f)
        }
}
