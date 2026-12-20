package com.lumiere.app.ui.music

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsIgnoringVisibility
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.lumiere.app.music.MusicArtworkCache
import com.lumiere.app.music.MusicLibraryTrack
import com.lumiere.app.music.MusicMessageId
import com.lumiere.app.music.MusicQueueItem
import com.lumiere.app.music.MusicQueueState
import com.lumiere.app.music.MusicRepeatMode
import com.lumiere.app.ui.components.TmSecondaryButton
import com.lumiere.app.ui.components.TvConfirm
import com.lumiere.app.ui.i18n.LocalStrings
import com.lumiere.app.ui.icons.TmIcons
import com.lumiere.app.ui.theme.Corner
import com.lumiere.app.ui.theme.Tone
import com.lumiere.app.ui.theme.Tv
import com.lumiere.app.ui.theme.focusRing

internal const val MUSIC_QUEUE_SCREEN_TAG = "music-queue-screen"
internal const val MUSIC_QUEUE_CLEAR_BTN_TAG = "music-queue-clear-btn"

/**
 * Interactive playing queue manager: tap to play any item, reorder tracks up/down, remove entries,
 * toggle shuffle/repeat, and clear the entire queue behind a confirmation dialog.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun MusicQueueScreen(
    playbackState: MusicQueueState,
    libraryTracksById: Map<MusicMessageId, MusicLibraryTrack>,
    artworkCache: MusicArtworkCache?,
    tv: Boolean,
    onJumpToIndex: (Int) -> Unit,
    onMoveItem: (Int, Int) -> Unit,
    onRemoveAt: (Int) -> Unit,
    onToggleShuffle: () -> Unit,
    onCycleRepeatMode: () -> Unit,
    onClearQueue: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val s = LocalStrings.current
    var showClearConfirm by remember { mutableStateOf(false) }

    val statusTop = with(LocalDensity.current) {
        WindowInsets.statusBarsIgnoringVisibility.getTop(this).toDp()
    }
    val navBottom = with(LocalDensity.current) {
        WindowInsets.navigationBars.getBottom(this).toDp()
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(Tone.background)
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
            .padding(
                start = if (tv) Tv.SafeH else 16.dp,
                end = if (tv) Tv.SafeH else 16.dp,
                top = if (tv) 14.dp else statusTop + 8.dp,
                bottom = if (tv) 16.dp else navBottom + 12.dp,
            )
            .testTag(MUSIC_QUEUE_SCREEN_TAG),
    ) {
        MusicBackHeader(
            title = "${s.musicQueueTitle} (${playbackState.items.size})",
            onBack = onBack,
            trailing = {
                if (playbackState.items.isNotEmpty()) {
                    TmSecondaryButton(
                        onClick = { showClearConfirm = true },
                        modifier = Modifier.testTag(MUSIC_QUEUE_CLEAR_BTN_TAG),
                    ) {
                        Text(s.musicQueueClear)
                    }
                }
            },
        )

        Spacer(Modifier.height(10.dp))

        val repeatLabel = when (playbackState.repeatMode) {
            MusicRepeatMode.Off -> s.musicNowRepeatOff
            MusicRepeatMode.All -> s.musicNowRepeatAll
            MusicRepeatMode.One -> s.musicNowRepeatOne
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            MusicPillAction(
                label = s.musicNowShuffle,
                selected = playbackState.shuffleEnabled,
                icon = TmIcons.Shuffle,
                onClick = onToggleShuffle,
            )
            MusicPillAction(
                label = repeatLabel,
                selected = playbackState.repeatMode != MusicRepeatMode.Off,
                icon = TmIcons.Repeat,
                onClick = onCycleRepeatMode,
            )
        }

        Spacer(Modifier.height(12.dp))

        if (playbackState.items.isEmpty()) {
            Box(
                modifier = Modifier.weight(1f).fillMaxWidth(),
                contentAlignment = Alignment.Center,
            ) {
                MusicEmptyCard(
                    title = s.musicQueueTitle,
                    body = s.musicQueueEmpty,
                    icon = TmIcons.List,
                    actionLabel = s.commonBack,
                    onAction = onBack,
                )
            }
        } else {
            LazyColumn(
                modifier = Modifier.weight(1f).fillMaxWidth(),
                contentPadding = PaddingValues(bottom = 16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                itemsIndexed(
                    items = playbackState.items,
                    key = { index, item -> "q:$index:${item.stableId.storageKey}" },
                ) { index, item ->
                    val meta = libraryTracksById[item.stableId]
                    QueueTrackRow(
                        item = item,
                        meta = meta,
                        artworkCache = artworkCache,
                        isCurrent = index == playbackState.currentIndex,
                        canMoveUp = index > 0,
                        canMoveDown = index < playbackState.items.lastIndex,
                        onPlay = { onJumpToIndex(index) },
                        onMoveUp = { onMoveItem(index, index - 1) },
                        onMoveDown = { onMoveItem(index, index + 1) },
                        onRemove = { onRemoveAt(index) },
                    )
                }
            }
        }
    }

    if (showClearConfirm) {
        TvConfirm(
            title = s.musicQueueClearTitle,
            message = s.musicQueueClearMessage,
            confirmLabel = s.musicQueueClear,
            onConfirm = {
                showClearConfirm = false
                onClearQueue()
            },
            onDismiss = { showClearConfirm = false },
        )
    }
}

@Composable
private fun QueueTrackRow(
    item: MusicQueueItem,
    meta: MusicLibraryTrack?,
    artworkCache: MusicArtworkCache?,
    isCurrent: Boolean,
    canMoveUp: Boolean,
    canMoveDown: Boolean,
    onPlay: () -> Unit,
    onMoveUp: () -> Unit,
    onMoveDown: () -> Unit,
    onRemove: () -> Unit,
) {
    val s = LocalStrings.current
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val shape = RoundedCornerShape(Corner.Medium)
    val bg = when {
        focused -> Tone.focusFill
        isCurrent -> Tone.accent.copy(alpha = 0.14f)
        else -> Tone.surface
    }
    val fg = when {
        focused -> Tone.onFocusFill
        isCurrent -> Tone.accent
        else -> Tone.text
    }
    val sub = if (focused) Tone.onFocusFill.copy(alpha = 0.8f) else Tone.muted

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(bg)
            .border(1.dp, if (isCurrent) Tone.accent.copy(alpha = 0.5f) else Tone.outline.copy(alpha = 0.55f), shape)
            .focusRing(focused = focused, shape = shape, filled = true, rest = bg)
            .clickable(
                interactionSource = interaction,
                indication = null,
                role = Role.Button,
                onClick = onPlay,
            )
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        MusicArtworkThumb(
            artworkCache = artworkCache,
            artworkCacheKey = meta?.artworkCacheKey ?: item.artworkCacheKey,
            thumbnailFileId = meta?.thumbnailFileId ?: 0,
            miniThumbnail = meta?.miniThumbnail,
            trackId = item.stableId,
            title = item.title,
            modifier = Modifier.size(44.dp),
            isActive = isCurrent,
        )
        Column(modifier = Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (isCurrent) {
                    Icon(
                        imageVector = TmIcons.PlaySolid,
                        contentDescription = null,
                        tint = fg,
                        modifier = Modifier.size(14.dp),
                    )
                    Spacer(Modifier.width(4.dp))
                }
                Text(
                    text = item.title.ifBlank { s.musicUntitledTrack },
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = if (isCurrent) FontWeight.SemiBold else FontWeight.Medium,
                    color = fg,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            val metaText = "${item.artist.ifBlank { s.musicUnknownArtist }} · ${formatMusicDuration(item.durationSec)}"
            Text(
                text = metaText,
                style = MaterialTheme.typography.bodySmall,
                color = sub,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        IconButton(onClick = onMoveUp, enabled = canMoveUp, modifier = Modifier.size(34.dp)) {
            Icon(
                imageVector = TmIcons.ChevronUp,
                contentDescription = s.musicQueueMoveUp,
                tint = if (canMoveUp) sub else sub.copy(alpha = 0.25f),
                modifier = Modifier.size(18.dp),
            )
        }
        IconButton(onClick = onMoveDown, enabled = canMoveDown, modifier = Modifier.size(34.dp)) {
            Icon(
                imageVector = TmIcons.ChevronDown,
                contentDescription = s.musicQueueMoveDown,
                tint = if (canMoveDown) sub else sub.copy(alpha = 0.25f),
                modifier = Modifier.size(18.dp),
            )
        }
        IconButton(onClick = onRemove, modifier = Modifier.size(34.dp)) {
            Icon(
                imageVector = TmIcons.Close,
                contentDescription = s.musicQueueRemove,
                tint = sub,
                modifier = Modifier.size(18.dp),
            )
        }
    }
}
