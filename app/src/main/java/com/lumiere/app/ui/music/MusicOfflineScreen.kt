package com.lumiere.app.ui.music

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.lumiere.app.i18n.Translator
import com.lumiere.app.music.MusicArtworkCache
import com.lumiere.app.music.MusicDownloadStage
import com.lumiere.app.music.MusicLibraryTrack
import com.lumiere.app.music.MusicMessageId
import com.lumiere.app.music.MusicOfflineEntry
import com.lumiere.app.music.MusicOfflineStore
import com.lumiere.app.ui.i18n.LocalStrings
import com.lumiere.app.ui.icons.TmIcons
import com.lumiere.app.ui.theme.Corner
import com.lumiere.app.ui.theme.Danger
import com.lumiere.app.ui.theme.Tone
import com.lumiere.app.ui.theme.Tv
import com.lumiere.app.ui.theme.focusRing

const val MUSIC_OFFLINE_TAG = "music-offline-screen"

/**
 * Dedicated Offline Music view driven directly by Phase 7's [MusicOfflineManager] snapshot.
 * Displays active/queued/paused transfers, retryable failures, completed offline tracks, and
 * storage usage without duplicating download engines or touching Video downloads.
 */
@Composable
internal fun MusicOfflineScreen(
    offlineSnapshot: MusicOfflineStore.Snapshot,
    libraryTracksById: Map<MusicMessageId, MusicLibraryTrack>,
    artworkCache: MusicArtworkCache?,
    activeTrackId: MusicMessageId?,
    storageLabel: String?,
    freeBytes: Long?,
    bottomClearance: Dp,
    tv: Boolean,
    firstFocus: FocusRequester,
    onPlayOfflineTracks: (List<MusicOfflineEntry>, Int) -> Unit,
    onPause: (MusicMessageId) -> Unit,
    onResumeOrRetry: (MusicMessageId) -> Unit,
    onCancel: (MusicMessageId) -> Unit,
    onRemoveOffline: (MusicMessageId) -> Unit,
    onExploreLibrary: () -> Unit,
    onCancelAll: () -> Unit = {},
    isOffline: Boolean = false,
    isRetryingConnection: Boolean = false,
    offlineRetryFeedback: String? = null,
    onRetryConnection: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val s = LocalStrings.current
    val horizontalPad = if (tv) Tv.SafeH else 16.dp
    val entries = offlineSnapshot.entries
    val completed = offlineSnapshot.completedEntries
    val activeAndPaused = remember(entries) {
        entries.filter {
            it.stage.isActiveTransfer || it.stage == MusicDownloadStage.Paused
        }
    }
    val failed = remember(entries) {
        entries.filter {
            it.stage == MusicDownloadStage.Failed || it.stage == MusicDownloadStage.FileMissing
        }
    }

    LazyColumn(
        modifier = modifier
            .fillMaxSize()
            .testTag(MUSIC_OFFLINE_TAG),
        contentPadding = PaddingValues(
            start = horizontalPad,
            end = horizontalPad,
            top = if (tv) 8.dp else 10.dp,
            bottom = bottomClearance + 20.dp,
        ),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        item(key = "storage_summary") {
            MusicOfflineStorageCard(
                totalOfflineBytes = offlineSnapshot.totalOfflineBytes,
                completedCount = completed.size,
                storageLabel = storageLabel,
                freeBytes = freeBytes,
            )
        }

        if (isOffline) {
            item(key = "offline_mode_strip") {
                MusicOfflineStrip(
                    isRetrying = isRetryingConnection,
                    retryFeedback = offlineRetryFeedback,
                    showDownloadsButton = false,
                    onOpenDownloads = {},
                    onRetry = onRetryConnection,
                )
            }
        }

        if (entries.isEmpty()) {
            item(key = "offline_empty") {
                MusicEmptyCard(
                    title = s.musicDownloadsEmptyTitle,
                    body = s.musicDownloadsEmptyBody,
                    icon = TmIcons.Download,
                    actionLabel = s.musicNavLibrary,
                    onAction = onExploreLibrary,
                    focusRequester = firstFocus,
                )
            }
            return@LazyColumn
        }

        if (activeAndPaused.isNotEmpty()) {
            item(key = "active_header") {
                MusicSectionHeader(
                    title = s.musicDownloadsActive,
                    actionLabel = s.musicDownloadsCancelAll,
                    onAction = onCancelAll,
                )
            }
            items(
                items = activeAndPaused,
                key = { "dl_act:${it.stableId.storageKey}" },
            ) { entry ->
                val libTrack = libraryTracksById[entry.stableId]
                MusicTransferRow(
                    entry = entry,
                    artworkCache = artworkCache,
                    thumbnailFileId = libTrack?.thumbnailFileId ?: 0,
                    miniThumbnail = libTrack?.miniThumbnail,
                    artworkCacheKey = libTrack?.artworkCacheKey.orEmpty(),
                    onPause = { onPause(entry.stableId) },
                    onResumeOrRetry = { onResumeOrRetry(entry.stableId) },
                    onCancel = { onCancel(entry.stableId) },
                )
            }
        }

        if (failed.isNotEmpty()) {
            item(key = "failed_header") {
                MusicSectionHeader(
                    title = s.musicDownloadsFailed,
                    actionLabel = if (activeAndPaused.isEmpty()) s.musicDownloadsCancelAll else null,
                    onAction = if (activeAndPaused.isEmpty()) onCancelAll else null,
                )
            }
            items(
                items = failed,
                key = { "dl_fail:${it.stableId.storageKey}" },
            ) { entry ->
                val libTrack = libraryTracksById[entry.stableId]
                MusicTransferRow(
                    entry = entry,
                    artworkCache = artworkCache,
                    thumbnailFileId = libTrack?.thumbnailFileId ?: 0,
                    miniThumbnail = libTrack?.miniThumbnail,
                    artworkCacheKey = libTrack?.artworkCacheKey.orEmpty(),
                    onPause = {},
                    onResumeOrRetry = { onResumeOrRetry(entry.stableId) },
                    onCancel = { onCancel(entry.stableId) },
                )
            }
        }

        if (completed.isNotEmpty()) {
            item(key = "saved_header") {
                MusicSectionHeader(
                    title = s.musicDownloadsSaved,
                    actionLabel = if (completed.isNotEmpty()) s.musicActionPlayAll else null,
                    onAction = if (completed.isNotEmpty()) {
                        { onPlayOfflineTracks(completed, 0) }
                    } else null,
                )
            }
            itemsIndexed(
                items = completed,
                key = { _, entry -> "dl_done:${entry.stableId.storageKey}" },
            ) { index, entry ->
                val libTrack = libraryTracksById[entry.stableId]
                MusicCompletedOfflineRow(
                    entry = entry,
                    artworkCache = artworkCache,
                    thumbnailFileId = libTrack?.thumbnailFileId ?: 0,
                    miniThumbnail = libTrack?.miniThumbnail,
                    artworkCacheKey = libTrack?.artworkCacheKey.orEmpty(),
                    isCurrent = entry.stableId == activeTrackId,
                    onPlay = { onPlayOfflineTracks(completed, index) },
                    onRemoveOffline = { onRemoveOffline(entry.stableId) },
                )
            }
        }
    }
}

@Composable
private fun MusicOfflineStorageCard(
    totalOfflineBytes: Long,
    completedCount: Int,
    storageLabel: String?,
    freeBytes: Long?,
) {
    val s = LocalStrings.current
    val formatter = Translator.messages.formatter
    val usedText = formatter.bytes(totalOfflineBytes.coerceAtLeast(0L))
    val line = if (freeBytes != null && freeBytes >= 0L) {
        s.musicDownloadsStorageFree(used = usedText, count = completedCount, free = formatter.bytes(freeBytes))
    } else {
        s.musicDownloadsStorageUsed(used = usedText, count = completedCount)
    }
    val shape = RoundedCornerShape(Corner.Large)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(Tone.surface)
            .border(1.dp, Tone.outline.copy(alpha = 0.55f), shape)
            .padding(16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(
            imageVector = TmIcons.Download,
            contentDescription = null,
            tint = Tone.accent,
            modifier = Modifier.size(24.dp),
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = s.musicDownloadsTitle,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                color = Tone.text,
            )
            Spacer(Modifier.height(2.dp))
            Text(
                text = line,
                style = MaterialTheme.typography.bodySmall,
                color = Tone.muted,
            )
            if (!storageLabel.isNullOrBlank()) {
                Text(
                    text = storageLabel,
                    style = MaterialTheme.typography.labelSmall,
                    color = Tone.accent,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun MusicTransferRow(
    entry: MusicOfflineEntry,
    artworkCache: MusicArtworkCache?,
    thumbnailFileId: Int,
    miniThumbnail: ByteArray?,
    artworkCacheKey: String,
    onPause: () -> Unit,
    onResumeOrRetry: () -> Unit,
    onCancel: () -> Unit,
) {
    val s = LocalStrings.current
    val shape = RoundedCornerShape(Corner.Medium)
    val statusText = when (entry.stage) {
        MusicDownloadStage.Running -> {
            val frac = entry.progressFraction
            if (frac != null) Translator.messages.formatter.percent(frac.toDouble()) else s.notifyDownloadingForLater
        }
        MusicDownloadStage.Moving -> s.musicDownloadsMoving
        MusicDownloadStage.Queued -> s.gridStageWaiting
        MusicDownloadStage.WaitingForNetwork -> s.musicDownloadsWaitingNetwork
        MusicDownloadStage.WaitingForWifi -> s.musicDownloadsWaitingWifi
        MusicDownloadStage.Paused -> s.musicDownloadsPaused
        MusicDownloadStage.Failed,
        MusicDownloadStage.FileMissing,
        -> entry.failureMessage?.takeIf { it.isNotBlank() } ?: s.musicDownloadsFailed
        MusicDownloadStage.Completed -> s.musicDownloadsSaved
    }
    val isFailed = entry.stage == MusicDownloadStage.Failed || entry.stage == MusicDownloadStage.FileMissing
    val isRunning = entry.stage == MusicDownloadStage.Running || entry.stage == MusicDownloadStage.Moving

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(Tone.surface)
            .border(1.dp, if (isFailed) Danger.copy(alpha = 0.5f) else Tone.outline.copy(alpha = 0.55f), shape)
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            MusicArtworkThumb(
                artworkCache = artworkCache,
                artworkCacheKey = artworkCacheKey,
                thumbnailFileId = thumbnailFileId,
                miniThumbnail = miniThumbnail,
                trackId = entry.stableId,
                title = entry.title,
                modifier = Modifier.size(44.dp),
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = entry.title.ifBlank { s.musicUntitledTrack },
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.Medium,
                    color = Tone.text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = statusText,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (isFailed) Danger else Tone.muted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (isRunning) {
                IconButton(onClick = onPause, modifier = Modifier.size(36.dp)) {
                    Icon(TmIcons.Pause, contentDescription = s.musicActionPause, tint = Tone.text, modifier = Modifier.size(18.dp))
                }
            } else {
                IconButton(onClick = onResumeOrRetry, modifier = Modifier.size(36.dp)) {
                    Icon(
                        imageVector = if (isFailed) TmIcons.Refresh else TmIcons.Play,
                        contentDescription = if (isFailed) s.musicActionRetry else s.musicActionResume,
                        tint = Tone.accent,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
            IconButton(onClick = onCancel, modifier = Modifier.size(36.dp)) {
                Icon(TmIcons.Close, contentDescription = s.commonCancel, tint = Tone.muted, modifier = Modifier.size(18.dp))
            }
        }

        if (isRunning || entry.stage == MusicDownloadStage.Paused) {
            val frac = entry.progressFraction
            if (frac != null) {
                LinearProgressIndicator(
                    progress = { frac },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(3.dp)
                        .clip(RoundedCornerShape(Corner.ExtraSmall)),
                    color = if (isRunning) Tone.accent else Tone.muted,
                    trackColor = Tone.surfaceHigh,
                )
            } else if (isRunning) {
                LinearProgressIndicator(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(3.dp)
                        .clip(RoundedCornerShape(Corner.ExtraSmall)),
                    color = Tone.accent,
                    trackColor = Tone.surfaceHigh,
                )
            }
        }
    }
}

@Composable
private fun MusicCompletedOfflineRow(
    entry: MusicOfflineEntry,
    artworkCache: MusicArtworkCache?,
    thumbnailFileId: Int,
    miniThumbnail: ByteArray?,
    artworkCacheKey: String,
    isCurrent: Boolean,
    onPlay: () -> Unit,
    onRemoveOffline: () -> Unit,
) {
    val s = LocalStrings.current
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val shape = RoundedCornerShape(Corner.Medium)
    val bg = when {
        focused -> Tone.focusFill
        isCurrent -> Tone.accent.copy(alpha = 0.12f)
        else -> Tone.surface
    }
    val sizeLabel = Translator.messages.formatter.bytes(entry.sizeBytes.coerceAtLeast(0L))
    val artistLabel = entry.artist.ifBlank { s.musicUnknownArtist }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(bg)
            .border(1.dp, if (isCurrent) Tone.accent.copy(alpha = 0.45f) else Tone.outline.copy(alpha = 0.55f), shape)
            .focusRing(focused = focused, shape = shape, filled = true, rest = bg)
            .clickable(
                interactionSource = interaction,
                indication = null,
                role = Role.Button,
                onClick = onPlay,
            )
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        MusicArtworkThumb(
            artworkCache = artworkCache,
            artworkCacheKey = artworkCacheKey,
            thumbnailFileId = thumbnailFileId,
            miniThumbnail = miniThumbnail,
            trackId = entry.stableId,
            title = entry.title,
            modifier = Modifier.size(46.dp),
            isActive = isCurrent,
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = entry.title.ifBlank { s.musicUntitledTrack },
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = if (isCurrent) FontWeight.SemiBold else FontWeight.Medium,
                color = if (focused) Tone.onFocusFill else if (isCurrent) Tone.accent else Tone.text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = "$artistLabel | $sizeLabel | ${formatMusicDuration(entry.durationSec)}",
                style = MaterialTheme.typography.bodySmall,
                color = if (focused) Tone.onFocusFill.copy(alpha = 0.85f) else Tone.muted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        IconButton(onClick = onRemoveOffline, modifier = Modifier.size(36.dp)) {
            Icon(
                imageVector = TmIcons.Delete,
                contentDescription = s.musicActionRemoveOffline,
                tint = if (focused) Tone.onFocusFill else Danger,
                modifier = Modifier.size(18.dp),
            )
        }
    }
}
