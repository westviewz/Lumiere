package com.lumiere.app.ui.music

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.aspectRatio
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathMeasure
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.sin
import com.lumiere.app.i18n.Translator
import com.lumiere.app.music.MusicArtworkCache
import com.lumiere.app.music.MusicLyricsDocument
import com.lumiere.app.music.MusicDownloadStage
import com.lumiere.app.music.MusicLibraryTrack
import com.lumiere.app.music.MusicOfflineEntry
import com.lumiere.app.music.MusicPlaybackPhase
import com.lumiere.app.music.MusicQueueItem
import com.lumiere.app.music.MusicQueueState
import com.lumiere.app.music.MusicRepeatMode
import com.lumiere.app.ui.components.Haptic
import com.lumiere.app.ui.components.TmSecondaryButton
import com.lumiere.app.ui.components.rememberHaptics
import com.lumiere.app.ui.i18n.LocalStrings
import com.lumiere.app.ui.icons.TmIcons
import com.lumiere.app.ui.theme.Corner
import com.lumiere.app.ui.theme.Danger
import com.lumiere.app.ui.theme.Success
import com.lumiere.app.ui.theme.Tone
import com.lumiere.app.ui.theme.Tv
import com.lumiere.app.ui.theme.focusRing
import kotlinx.coroutines.flow.StateFlow

internal const val MUSIC_NOW_PLAYING_TAG = "music-now-playing-screen"
internal const val MUSIC_NOW_PLAY_PAUSE_TAG = "music-now-play-pause"
internal const val MUSIC_NOW_SHUFFLE_TAG = "music-now-shuffle"
internal const val MUSIC_NOW_REPEAT_TAG = "music-now-repeat"
internal const val MUSIC_NOW_QUEUE_BTN_TAG = "music-now-queue-btn"
internal const val MUSIC_NOW_LYRICS_BTN_TAG = "music-now-lyrics-btn"
internal const val MUSIC_NOW_CANCEL_OFFLINE_BTN_TAG = "music-now-cancel-offline-btn"
internal const val MUSIC_NOW_ARTWORK_SLIDER_TAG = "music-now-artwork-slider"
internal const val MUSIC_NOW_WAVEFORM_SLIDER_TAG = "music-now-waveform-slider"

private const val WAVEFORM_BAR_COUNT = 52

/**
 * Full-screen Now Playing surface wired to the shared Media3 [MusicPlaybackController].
 * Uses Lumiere's native dark palette and cyan accents across phone, tablet, and Android TV.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun MusicNowPlayingScreen(
    playbackState: MusicQueueState,
    positionFlow: StateFlow<Long>,
    metaTrack: MusicLibraryTrack?,
    artworkCache: MusicArtworkCache?,
    offlineEntry: MusicOfflineEntry?,
    tv: Boolean,
    onBack: () -> Unit,
    onTogglePlayPause: () -> Unit,
    onPrevious: () -> Unit,
    onNext: () -> Unit,
    onSeekTo: (Long) -> Unit,
    onToggleShuffle: () -> Unit,
    onCycleRepeatMode: () -> Unit,
    onOpenQueue: () -> Unit,
    onOpenLyrics: () -> Unit,
    onToggleOffline: (MusicLibraryTrack) -> Unit,
    onRetryOffline: () -> Unit,
    onRetryPlayback: () -> Unit,
    onCancelOffline: () -> Unit = {},
    onOpenDownloads: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
    lyricsDocument: MusicLyricsDocument? = null,
) {
    val s = LocalStrings.current
    val active = playbackState.activeTrack
    val statusTop = with(LocalDensity.current) {
        WindowInsets.statusBarsIgnoringVisibility.getTop(this).toDp()
    }
    val navBottom = with(LocalDensity.current) {
        WindowInsets.navigationBars.getBottom(this).toDp()
    }

        val isPlaying = playbackState.phase == MusicPlaybackPhase.Playing
        val playButtonFocus = remember { FocusRequester() }
        LaunchedEffect(tv) {
            if (tv) runCatching { playButtonFocus.requestFocus() }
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
            .testTag(MUSIC_NOW_PLAYING_TAG),
    ) {
        MusicBackHeader(
            title = s.musicNowPlayingTitle,
            onBack = onBack,
            backIcon = TmIcons.ChevronDown,
        )

        Spacer(Modifier.height(10.dp))

        if (active == null) {
            Box(
                modifier = Modifier.weight(1f).fillMaxWidth(),
                contentAlignment = Alignment.Center,
            ) {
                MusicEmptyCard(
                    title = s.musicQueueEmpty,
                    body = s.musicHomeEmptyBody,
                    icon = TmIcons.MusicMode,
                    actionLabel = s.commonBack,
                    onAction = onBack,
                )
            }
            return@Column
        }

        val durationMs = playbackState.trackDurationMs.takeIf { it > 0L } ?: active.durationMs
        val safeDurationMs = durationMs.coerceAtLeast(1L)
        val seekEnabled = durationMs > 0L && playbackState.error == null
        var scrubFraction by remember(active.stableId) { mutableStateOf<Float?>(null) }
        val haptic = rememberHaptics()

        val beginOrMoveScrub: (Float) -> Unit = { fraction ->
            if (scrubFraction == null) haptic(Haptic.GestureStart)
            scrubFraction = fraction.coerceIn(0f, 1f)
        }
        val finishScrub: (Float) -> Unit = { fraction ->
            val clamped = fraction.coerceIn(0f, 1f)
            scrubFraction = null
            onSeekTo((clamped * safeDurationMs).toLong())
            haptic(Haptic.GestureEnd)
        }
        val cancelScrub: () -> Unit = {
            scrubFraction = null
        }

        BoxWithConstraints(
            modifier = Modifier.weight(1f).fillMaxWidth(),
        ) {
            val boxMaxWidth = maxWidth
            val wide = tv || boxMaxWidth >= 600.dp
            if (wide) {
                Row(
                    modifier = Modifier.fillMaxSize(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(28.dp),
                ) {
                    Column(
                        modifier = Modifier.weight(0.45f),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        NowPlayingArtworkSliderFrame(
                            positionFlow = positionFlow,
                            basePositionMs = playbackState.positionMs,
                            isPlaying = isPlaying,
                            durationMs = durationMs,
                            scrubFraction = scrubFraction,
                            enabled = seekEnabled,
                            onScrubChange = beginOrMoveScrub,
                            onScrubFinish = finishScrub,
                            onScrubCancel = cancelScrub,
                            modifier = Modifier
                                .widthIn(max = 320.dp)
                                .fillMaxWidth()
                                .aspectRatio(1f),
                        ) {
                            MusicArtworkThumb(
                                artworkCache = artworkCache,
                                artworkCacheKey = metaTrack?.artworkCacheKey?.ifBlank { active.artworkCacheKey }
                                    ?: active.artworkCacheKey,
                                thumbnailFileId = metaTrack?.thumbnailFileId ?: 0,
                                miniThumbnail = metaTrack?.miniThumbnail,
                                trackId = active.stableId,
                                title = active.title,
                                modifier = Modifier.fillMaxSize(),
                                cornerRadius = Corner.ExtraLarge,
                                isActive = playbackState.isPlaying,
                                maxDecodePx = 640,
                                placeholderIconSize = 56.dp,
                            )
                        }
                        NowPlayingLyricLine(lyricsDocument, positionFlow, playbackState)
                        NowPlayingElapsedStamp(
                            positionFlow = positionFlow,
                            basePositionMs = playbackState.positionMs,
                            isPlaying = isPlaying,
                            durationMs = durationMs,
                            scrubFraction = scrubFraction,
                        )
                    }
                    Column(
                        modifier = Modifier
                            .weight(0.55f)
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(14.dp),
                    ) {
                        NowPlayingDetailsBlock(
                            active = active,
                            metaTrack = metaTrack,
                            playbackState = playbackState,
                            centered = false,
                            onRetryPlayback = onRetryPlayback,
                            onOpenDownloads = onOpenDownloads,
                        )
                        NowPlayingWaveformSlider(
                            trackSeed = active.stableId.chatId * 31L + active.stableId.messageId,
                            positionFlow = positionFlow,
                            basePositionMs = playbackState.positionMs,
                            isPlaying = isPlaying,
                            durationMs = durationMs,
                            scrubFraction = scrubFraction,
                            enabled = seekEnabled,
                            tv = tv,
                            onScrubChange = beginOrMoveScrub,
                            onScrubFinish = finishScrub,
                            onScrubCancel = cancelScrub,
                            onSeekTo = onSeekTo,
                        )
                        NowPlayingTransportRow(
                            playbackState = playbackState,
                            playFocus = playButtonFocus,
                            onPrevious = onPrevious,
                            onTogglePlayPause = onTogglePlayPause,
                            onNext = onNext,
                            onToggleShuffle = onToggleShuffle,
                            onCycleRepeatMode = onCycleRepeatMode,
                        )
                        NowPlayingBottomPills(
                            active = active,
                            metaTrack = metaTrack,
                            queueSize = playbackState.items.size,
                            offlineEntry = offlineEntry,
                            onOpenQueue = onOpenQueue,
                            onToggleOffline = onToggleOffline,
                            onRetryOffline = onRetryOffline,
                            onCancelOffline = onCancelOffline,
                        )
                        NowPlayingLyricsCard(lyricsDocument, positionFlow, playbackState, onSeekTo, onOpenLyrics)
                    }
                }
            } else {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState()),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.SpaceBetween,
                ) {
                    val artSize = (boxMaxWidth * 0.68f).coerceIn(184.dp, 268.dp)
                    NowPlayingArtworkSliderFrame(
                        positionFlow = positionFlow,
                        basePositionMs = playbackState.positionMs,
                        isPlaying = isPlaying,
                        durationMs = durationMs,
                        scrubFraction = scrubFraction,
                        enabled = seekEnabled,
                        onScrubChange = beginOrMoveScrub,
                        onScrubFinish = finishScrub,
                        onScrubCancel = cancelScrub,
                        modifier = Modifier.size(artSize),
                    ) {
                        MusicArtworkThumb(
                            artworkCache = artworkCache,
                            artworkCacheKey = metaTrack?.artworkCacheKey?.ifBlank { active.artworkCacheKey }
                                ?: active.artworkCacheKey,
                            thumbnailFileId = metaTrack?.thumbnailFileId ?: 0,
                            miniThumbnail = metaTrack?.miniThumbnail,
                            trackId = active.stableId,
                            title = active.title,
                            modifier = Modifier.fillMaxSize(),
                            cornerRadius = Corner.ExtraLarge,
                            isActive = playbackState.isPlaying,
                            maxDecodePx = 640,
                            placeholderIconSize = 56.dp,
                        )
                    }
                    Spacer(Modifier.height(8.dp))
                    NowPlayingLyricLine(lyricsDocument, positionFlow, playbackState)
                    NowPlayingElapsedStamp(
                        positionFlow = positionFlow,
                        basePositionMs = playbackState.positionMs,
                        isPlaying = isPlaying,
                        durationMs = durationMs,
                        scrubFraction = scrubFraction,
                    )
                    Spacer(Modifier.height(10.dp))
                    NowPlayingDetailsBlock(
                        active = active,
                        metaTrack = metaTrack,
                        playbackState = playbackState,
                        centered = true,
                        onRetryPlayback = onRetryPlayback,
                        onOpenDownloads = onOpenDownloads,
                    )
                    Spacer(Modifier.height(14.dp))
                    NowPlayingWaveformSlider(
                        trackSeed = active.stableId.chatId * 31L + active.stableId.messageId,
                        positionFlow = positionFlow,
                        basePositionMs = playbackState.positionMs,
                        isPlaying = isPlaying,
                        durationMs = durationMs,
                        scrubFraction = scrubFraction,
                        enabled = seekEnabled,
                        tv = tv,
                        onScrubChange = beginOrMoveScrub,
                        onScrubFinish = finishScrub,
                        onScrubCancel = cancelScrub,
                        onSeekTo = onSeekTo,
                    )
                    Spacer(Modifier.height(12.dp))
                    NowPlayingTransportRow(
                        playbackState = playbackState,
                        playFocus = playButtonFocus,
                        onPrevious = onPrevious,
                        onTogglePlayPause = onTogglePlayPause,
                        onNext = onNext,
                        onToggleShuffle = onToggleShuffle,
                        onCycleRepeatMode = onCycleRepeatMode,
                    )
                    Spacer(Modifier.height(14.dp))
                    NowPlayingBottomPills(
                        active = active,
                        metaTrack = metaTrack,
                        queueSize = playbackState.items.size,
                        offlineEntry = offlineEntry,
                        onOpenQueue = onOpenQueue,
                        onToggleOffline = onToggleOffline,
                        onRetryOffline = onRetryOffline,
                        onCancelOffline = onCancelOffline,
                    )
                    if (lyricsDocument?.hasSynced == true || lyricsDocument?.hasPlain == true) {
                        Spacer(Modifier.height(18.dp))
                        NowPlayingLyricsCard(lyricsDocument, positionFlow, playbackState, onSeekTo, onOpenLyrics)
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun NowPlayingDetailsBlock(
    active: MusicQueueItem,
    metaTrack: MusicLibraryTrack?,
    playbackState: MusicQueueState,
    centered: Boolean,
    onRetryPlayback: () -> Unit,
    onOpenDownloads: (() -> Unit)? = null,
) {
    val s = LocalStrings.current
    val align = if (centered) TextAlign.Center else TextAlign.Start
    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = if (centered) Alignment.CenterHorizontally else Alignment.Start,
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(
            text = active.title.ifBlank { s.musicUntitledTrack },
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.SemiBold,
            color = Tone.text,
            textAlign = align,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        val artistLine = active.artist.ifBlank { s.musicUnknownArtist }
        val albumSuffix = active.album.ifBlank { metaTrack?.album.orEmpty() }
            .takeIf { it.isNotBlank() }
            ?.let { " · $it" }
            .orEmpty()
        Text(
            text = "$artistLine$albumSuffix",
            style = MaterialTheme.typography.bodyMedium,
            color = Tone.muted,
            textAlign = align,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )

        if (playbackState.phase == MusicPlaybackPhase.Buffering) {
            Spacer(Modifier.height(4.dp))
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                CircularProgressIndicator(
                    modifier = Modifier.size(14.dp),
                    strokeWidth = 2.dp,
                    color = Tone.accent,
                )
                Text(
                    text = s.musicNowBuffering,
                    style = MaterialTheme.typography.labelMedium,
                    color = Tone.accent,
                )
            }
        }

        playbackState.error?.let { err ->
            Spacer(Modifier.height(6.dp))
            val shape = RoundedCornerShape(Corner.Medium)
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(shape)
                    .background(Tone.surface)
                    .border(1.dp, Danger.copy(alpha = 0.6f), shape)
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Icon(TmIcons.Warning, contentDescription = null, tint = Danger, modifier = Modifier.size(18.dp))
                    Text(
                        text = err.message.ifBlank { s.musicNowPlaybackError },
                        style = MaterialTheme.typography.bodySmall,
                        color = Tone.text,
                        modifier = Modifier.weight(1f),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (err.recoverable) {
                        TmSecondaryButton(onClick = onRetryPlayback) {
                            Text(s.musicActionRetry)
                        }
                    }
                    if (onOpenDownloads != null) {
                        MusicPillAction(
                            label = s.musicOfflineDownloadsBtn,
                            icon = TmIcons.Download,
                            onClick = onOpenDownloads,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun NowPlayingElapsedStamp(
    positionFlow: StateFlow<Long>,
    basePositionMs: Long,
    isPlaying: Boolean,
    durationMs: Long,
    scrubFraction: Float?,
) {
    val livePos by if (isPlaying) {
        positionFlow.collectAsStateWithLifecycle()
    } else {
        remember(basePositionMs) { mutableLongStateOf(basePositionMs) }
    }
    val safeDuration = durationMs.coerceAtLeast(1L)
    val shownMs = scrubFraction?.let { (it * safeDuration).toLong() }
        ?: livePos.coerceAtLeast(basePositionMs).coerceIn(0L, safeDuration)
    Text(
        text = if (durationMs > 0L) formatMusicDurationMs(shownMs) else "--:--",
        style = MaterialTheme.typography.labelLarge,
        fontWeight = FontWeight.Medium,
        color = if (scrubFraction != null) Tone.accent else Tone.muted,
    )
}

/**
 * Framed rounded-square artwork surrounded by a clockwise progress track & circular thumb dot
 * synced to playback position; dragging along the perimeter ring seeks continuously.
 */
@Composable
private fun NowPlayingArtworkSliderFrame(
    positionFlow: StateFlow<Long>,
    basePositionMs: Long,
    isPlaying: Boolean,
    durationMs: Long,
    scrubFraction: Float?,
    enabled: Boolean,
    onScrubChange: (Float) -> Unit,
    onScrubFinish: (Float) -> Unit,
    onScrubCancel: () -> Unit,
    modifier: Modifier = Modifier,
    artwork: @Composable () -> Unit,
) {
    Box(
        modifier = modifier,
        contentAlignment = Alignment.Center,
    ) {
        val frameShape = RoundedCornerShape(Corner.ExtraLarge + 4.dp)
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(11.dp)
                .clip(frameShape)
                .background(Tone.surface)
                .border(1.dp, Tone.outline.copy(alpha = 0.25f), frameShape)
                .padding(5.dp),
            contentAlignment = Alignment.Center,
        ) {
            artwork()
        }

        NowPlayingArtworkRingCanvas(
            positionFlow = positionFlow,
            basePositionMs = basePositionMs,
            isPlaying = isPlaying,
            durationMs = durationMs,
            scrubFraction = scrubFraction,
            enabled = enabled,
            onScrubChange = onScrubChange,
            onScrubFinish = onScrubFinish,
            onScrubCancel = onScrubCancel,
            modifier = Modifier.fillMaxSize(),
        )
    }
}

@Composable
private fun NowPlayingArtworkRingCanvas(
    positionFlow: StateFlow<Long>,
    basePositionMs: Long,
    isPlaying: Boolean,
    durationMs: Long,
    scrubFraction: Float?,
    enabled: Boolean,
    onScrubChange: (Float) -> Unit,
    onScrubFinish: (Float) -> Unit,
    onScrubCancel: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val livePos by if (isPlaying) {
        positionFlow.collectAsStateWithLifecycle()
    } else {
        remember(basePositionMs) { mutableLongStateOf(basePositionMs) }
    }
    val safeDuration = durationMs.coerceAtLeast(1L)
    val fraction = (
        scrubFraction
            ?: (livePos.coerceAtLeast(basePositionMs).coerceIn(0L, safeDuration).toFloat() / safeDuration.toFloat())
        ).coerceIn(0f, 1f)
    val s = LocalStrings.current
    val trackColor = Tone.outline.copy(alpha = 0.35f)
    val activeColor = if (enabled) Tone.accent else Tone.muted.copy(alpha = 0.45f)
    val thumbFill = Tone.background
    val density = LocalDensity.current
    val ringBandPx = with(density) { 30.dp.toPx() }

    Box(
        modifier = modifier
            .testTag(MUSIC_NOW_ARTWORK_SLIDER_TAG)
            .semantics {
                contentDescription = s.musicNowPlayingTitle
                progressBarRangeInfo = ProgressBarRangeInfo(fraction, 0f..1f)
            }
            .pointerInput(enabled, safeDuration) {
                if (!enabled) return@pointerInput
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val cx = size.width * 0.5f
                    val cy = size.height * 0.5f
                    val dx = down.position.x - cx
                    val dy = down.position.y - cy
                    val innerThreshold = (minOf(size.width, size.height) * 0.5f - ringBandPx).coerceAtLeast(0f)
                    if (maxOf(abs(dx), abs(dy)) < innerThreshold) {
                        return@awaitEachGesture
                    }
                    down.consume()
                    var lastFraction = clockwiseAngleFraction(dx, dy)
                    onScrubChange(lastFraction)
                    var finished = false
                    try {
                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull { it.id == down.id } ?: break
                            if (!change.pressed) {
                                change.consume()
                                finished = true
                                onScrubFinish(lastFraction)
                                break
                            }
                            change.consume()
                            var nextFraction = clockwiseAngleFraction(change.position.x - cx, change.position.y - cy)
                            if (lastFraction > 0.85f && nextFraction < 0.15f) {
                                nextFraction = 1f
                            } else if (lastFraction < 0.15f && nextFraction > 0.85f) {
                                nextFraction = 0f
                            }
                            lastFraction = nextFraction
                            onScrubChange(lastFraction)
                        }
                    } finally {
                        if (!finished) onScrubCancel()
                    }
                }
            }
            .drawWithCache {
                val inset = 6.dp.toPx()
                val strokeWidth = 3.dp.toPx()
                val radius = (Corner.ExtraLarge + 8.dp).toPx()
                val thumbOuterRadius = 5.5.dp.toPx()
                val thumbStrokeWidth = 2.5.dp.toPx()
                val fullPath = buildClockwiseRoundedRectPath(
                    left = inset,
                    top = inset,
                    right = size.width - inset,
                    bottom = size.height - inset,
                    radius = radius,
                )
                val measure = PathMeasure().apply { setPath(fullPath, false) }
                val progressPath = Path()
                val topCenter = Offset(size.width * 0.5f, inset)
                onDrawBehind {
                    drawPath(
                        path = fullPath,
                        color = trackColor,
                        style = Stroke(width = strokeWidth, cap = StrokeCap.Round, join = StrokeJoin.Round),
                    )
                    val totalLen = measure.length
                    if (totalLen > 0f && fraction > 0.001f) {
                        progressPath.reset()
                        val targetLen = (totalLen * fraction).coerceIn(0f, totalLen)
                        measure.getSegment(0f, targetLen, progressPath, true)
                        drawPath(
                            path = progressPath,
                            color = activeColor,
                            style = Stroke(width = strokeWidth, cap = StrokeCap.Round, join = StrokeJoin.Round),
                        )
                    }
                    if (enabled && totalLen > 0f) {
                        val thumbPos = if (fraction <= 0.001f || fraction >= 0.999f) {
                            topCenter
                        } else {
                            val pt = measure.getPosition(totalLen * fraction)
                            if (pt == Offset.Unspecified) topCenter else pt
                        }
                        drawCircle(
                            color = thumbFill,
                            radius = thumbOuterRadius,
                            center = thumbPos,
                        )
                        drawCircle(
                            color = activeColor,
                            radius = thumbOuterRadius,
                            center = thumbPos,
                            style = Stroke(width = thumbStrokeWidth),
                        )
                    }
                }
            },
    )
}

/** Vertical-bar waveform main seekbar matching Lumiere dark + cyan palette. */
@Composable
private fun NowPlayingWaveformSlider(
    trackSeed: Long,
    positionFlow: StateFlow<Long>,
    basePositionMs: Long,
    isPlaying: Boolean,
    durationMs: Long,
    scrubFraction: Float?,
    enabled: Boolean,
    tv: Boolean,
    onScrubChange: (Float) -> Unit,
    onScrubFinish: (Float) -> Unit,
    onScrubCancel: () -> Unit,
    onSeekTo: (Long) -> Unit,
) {
    val livePos by if (isPlaying) {
        positionFlow.collectAsStateWithLifecycle()
    } else {
        remember(basePositionMs) { mutableLongStateOf(basePositionMs) }
    }
    val positionMs = livePos.coerceAtLeast(basePositionMs)
    val safeDuration = durationMs.coerceAtLeast(1L)
    val shownMs = scrubFraction?.let { (it * safeDuration).toLong() } ?: positionMs.coerceIn(0L, safeDuration)
    val progress = (shownMs.toFloat() / safeDuration.toFloat()).coerceIn(0f, 1f)
    val bars = remember(trackSeed) { generateMusicWaveform(trackSeed, WAVEFORM_BAR_COUNT) }
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val s = LocalStrings.current

    val activeColor = if (enabled) Tone.accent else Tone.muted.copy(alpha = 0.45f)
    val inactiveColor = Tone.muted.copy(alpha = if (enabled) 0.30f else 0.16f)
    val frameShape = RoundedCornerShape(Corner.Medium)

    Column(modifier = Modifier.fillMaxWidth()) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(44.dp)
                .clip(frameShape)
                .then(
                    if (tv) {
                        Modifier
                            .focusRing(focused = focused, shape = frameShape, filled = false)
                            .focusable(enabled = enabled, interactionSource = interaction)
                            .onPreviewKeyEvent { ev ->
                                if (enabled && ev.type == KeyEventType.KeyDown) {
                                    when (ev.key) {
                                        Key.DirectionLeft -> {
                                            onSeekTo((shownMs - 10_000L).coerceAtLeast(0L))
                                            true
                                        }
                                        Key.DirectionRight -> {
                                            onSeekTo((shownMs + 10_000L).coerceAtMost(safeDuration))
                                            true
                                        }
                                        else -> false
                                    }
                                } else {
                                    false
                                }
                            }
                    } else {
                        Modifier
                    },
                )
                .testTag(MUSIC_NOW_WAVEFORM_SLIDER_TAG)
                .semantics {
                    contentDescription = s.musicNowPlayingTitle
                    progressBarRangeInfo = ProgressBarRangeInfo(progress, 0f..1f)
                    if (enabled) {
                        setProgress { target ->
                            val clamped = target.coerceIn(0f, 1f)
                            onSeekTo((clamped * safeDuration).toLong())
                            true
                        }
                    }
                }
                .pointerInput(enabled, safeDuration) {
                    if (!enabled) return@pointerInput
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        down.consume()
                        val width = size.width.toFloat().coerceAtLeast(1f)
                        var current = (down.position.x / width).coerceIn(0f, 1f)
                        onScrubChange(current)
                        var finished = false
                        try {
                            while (true) {
                                val event = awaitPointerEvent()
                                val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                if (!change.pressed) {
                                    change.consume()
                                    finished = true
                                    onScrubFinish(current)
                                    break
                                }
                                change.consume()
                                current = (change.position.x / width).coerceIn(0f, 1f)
                                onScrubChange(current)
                            }
                        } finally {
                            if (!finished) onScrubCancel()
                        }
                    }
                },
        ) {
            Canvas(modifier = Modifier.fillMaxSize().padding(horizontal = 4.dp, vertical = 4.dp)) {
                val count = bars.size
                if (count == 0 || size.width <= 0f || size.height <= 0f) return@Canvas
                val slotWidth = size.width / count.toFloat()
                val barWidth = minOf(3.dp.toPx(), slotWidth * 0.56f).coerceAtLeast(1.5.dp.toPx())
                val corner = CornerRadius(barWidth * 0.5f, barWidth * 0.5f)
                val maxBarH = size.height
                val minBarH = 5.dp.toPx().coerceAtMost(maxBarH)
                val activeIndex = ((progress * (count - 1))).toInt().coerceIn(0, count - 1)
                for (i in 0 until count) {
                    val barFrac = i.toFloat() / (count - 1).coerceAtLeast(1)
                    val x = i * slotWidth + (slotWidth - barWidth) * 0.5f
                    val boost = if (i == activeIndex && enabled && progress > 0f) 1.08f else 1f
                    val rawH = (minBarH + (maxBarH - minBarH) * bars[i]) * boost
                    val barH = rawH.coerceIn(minBarH, maxBarH)
                    val top = (maxBarH - barH) * 0.5f
                    drawRoundRect(
                        color = if (barFrac <= progress && (progress > 0f || i == 0 && scrubFraction != null)) {
                            activeColor
                        } else {
                            inactiveColor
                        },
                        topLeft = Offset(x, top),
                        size = Size(barWidth, barH),
                        cornerRadius = corner,
                    )
                }
            }
        }
        Spacer(Modifier.height(2.dp))
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 4.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = formatMusicDurationMs(shownMs),
                style = MaterialTheme.typography.labelMedium,
                color = Tone.muted,
            )
            val remainingMs = (safeDuration - shownMs).coerceAtLeast(0L)
            val totalLabel = if (durationMs > 0L) "-${formatMusicDurationMs(remainingMs)} / ${formatMusicDurationMs(durationMs)}" else "--:--"
            Text(
                text = totalLabel,
                style = MaterialTheme.typography.labelMedium,
                color = Tone.muted,
            )
        }
    }
}

private fun clockwiseAngleFraction(dx: Float, dy: Float): Float {
    val angle = atan2(dx.toDouble(), (-dy).toDouble())
    val normalized = ((angle / (2.0 * PI)) + 1.0) % 1.0
    return normalized.toFloat().coerceIn(0f, 1f)
}

private fun buildClockwiseRoundedRectPath(
    left: Float,
    top: Float,
    right: Float,
    bottom: Float,
    radius: Float,
): Path {
    val width = (right - left).coerceAtLeast(1f)
    val height = (bottom - top).coerceAtLeast(1f)
    val r = radius.coerceIn(0f, minOf(width, height) * 0.5f)
    val midX = (left + right) * 0.5f
    return Path().apply {
        moveTo(midX, top)
        if (right - r > midX) {
            lineTo(right - r, top)
        }
        if (r > 0f) {
            arcTo(
                rect = Rect(right - 2f * r, top, right, top + 2f * r),
                startAngleDegrees = -90f,
                sweepAngleDegrees = 90f,
                forceMoveTo = false,
            )
        }
        lineTo(right, bottom - r)
        if (r > 0f) {
            arcTo(
                rect = Rect(right - 2f * r, bottom - 2f * r, right, bottom),
                startAngleDegrees = 0f,
                sweepAngleDegrees = 90f,
                forceMoveTo = false,
            )
        }
        lineTo(left + r, bottom)
        if (r > 0f) {
            arcTo(
                rect = Rect(left, bottom - 2f * r, left + 2f * r, bottom),
                startAngleDegrees = 90f,
                sweepAngleDegrees = 90f,
                forceMoveTo = false,
            )
        }
        lineTo(left, top + r)
        if (r > 0f) {
            arcTo(
                rect = Rect(left, top, left + 2f * r, top + 2f * r),
                startAngleDegrees = 180f,
                sweepAngleDegrees = 90f,
                forceMoveTo = false,
            )
        }
        lineTo(midX, top)
        close()
    }
}

internal fun generateMusicWaveform(seed: Long, count: Int = WAVEFORM_BAR_COUNT): FloatArray {
    var x = seed xor 0x5DEECE66DL
    return FloatArray(count) { idx ->
        x = x * 6364136223846793005L + 1442695040888963407L
        val raw = ((x ushr 33).toInt() and 0x7FFF) / 32767f
        val pos = idx.toFloat() / (count - 1).coerceAtLeast(1)
        val phrase = 0.65f + 0.35f * sin(pos * PI.toFloat())
        val accentBeat = if (idx % 4 == 0) 0.16f else 0f
        ((0.20f + raw * 0.64f) * phrase + accentBeat).coerceIn(0.18f, 1.0f)
    }
}

@Composable
private fun NowPlayingTransportRow(
    playbackState: MusicQueueState,
    playFocus: FocusRequester,
    onPrevious: () -> Unit,
    onTogglePlayPause: () -> Unit,
    onNext: () -> Unit,
    onToggleShuffle: () -> Unit,
    onCycleRepeatMode: () -> Unit,
) {
    val s = LocalStrings.current
    val isPlaying = playbackState.phase == MusicPlaybackPhase.Playing || playbackState.playWhenReady
    val repeatLabel = when (playbackState.repeatMode) {
        MusicRepeatMode.Off -> s.musicNowRepeatOff
        MusicRepeatMode.All -> s.musicNowRepeatAll
        MusicRepeatMode.One -> s.musicNowRepeatOne
    }

    Row(
        modifier = Modifier
            .widthIn(max = 360.dp)
            .fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        TransportRoundButton(
            icon = TmIcons.Shuffle,
            label = s.musicNowShuffle,
            active = playbackState.shuffleEnabled,
            onClick = onToggleShuffle,
            modifier = Modifier.testTag(MUSIC_NOW_SHUFFLE_TAG),
        )
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            TransportRoundButton(
                icon = TmIcons.SkipPrevious,
                label = s.musicNowSkipPrevious,
                active = false,
                enabled = playbackState.hasPreviousAction || isPlaying,
                onClick = onPrevious,
            )
            PlayPauseCenterButton(
                isPlaying = isPlaying,
                isBuffering = playbackState.phase == MusicPlaybackPhase.Buffering,
                label = if (isPlaying) s.musicNowPause else s.musicNowPlay,
                focusRequester = playFocus,
                onClick = onTogglePlayPause,
            )
            TransportRoundButton(
                icon = TmIcons.SkipNext,
                label = s.musicNowSkipNext,
                active = false,
                enabled = playbackState.hasNext,
                onClick = onNext,
            )
        }
        Box(contentAlignment = Alignment.TopEnd) {
            TransportRoundButton(
                icon = TmIcons.Repeat,
                label = repeatLabel,
                active = playbackState.repeatMode != MusicRepeatMode.Off,
                onClick = onCycleRepeatMode,
                modifier = Modifier.testTag(MUSIC_NOW_REPEAT_TAG),
            )
            if (playbackState.repeatMode == MusicRepeatMode.One) {
                Box(
                    modifier = Modifier
                        .size(16.dp)
                        .clip(CircleShape)
                        .background(Tone.accent),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = "1",
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Bold,
                        color = Tone.onAccent,
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun NowPlayingBottomPills(
    active: MusicQueueItem,
    metaTrack: MusicLibraryTrack?,
    queueSize: Int,
    offlineEntry: MusicOfflineEntry?,
    onOpenQueue: () -> Unit,
    onToggleOffline: (MusicLibraryTrack) -> Unit,
    onRetryOffline: () -> Unit,
    onCancelOffline: () -> Unit,
) {
    val s = LocalStrings.current
    FlowRow(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        MusicPillAction(
            label = "${s.musicQueueTitle} ($queueSize)",
            selected = false,
            icon = TmIcons.List,
            onClick = onOpenQueue,
        )
        val offlineTrack = metaTrack ?: active.toFallbackLibraryTrack()
        if (offlineTrack.canBeSaved) {
            val stage = offlineEntry?.stage
            val isReady = offlineEntry?.isOfflineReady == true
            val isActive = stage?.isActiveTransfer == true
            val isPaused = stage == MusicDownloadStage.Paused
            val isFailed = stage == MusicDownloadStage.Failed ||
                stage == MusicDownloadStage.FileMissing
            val label = when {
                isReady -> s.musicDownloadsSaved
                isActive -> {
                    val pct = offlineEntry.progressFraction?.let { Translator.messages.formatter.percent(it.toDouble()) }
                    pct ?: s.notifyDownloadingForLater
                }
                isFailed -> s.musicActionRetry
                isPaused -> s.musicDownloadsPaused
                else -> s.musicActionDownloadOffline
            }
            val icon = when {
                isReady -> TmIcons.CheckCircle
                isFailed -> TmIcons.Warning
                else -> TmIcons.Download
            }
            MusicPillAction(
                label = label,
                selected = isReady || isActive,
                icon = icon,
                onClick = {
                    when {
                        isFailed || isPaused -> onRetryOffline()
                        !isActive -> onToggleOffline(offlineTrack)
                    }
                },
            )
            if (isActive || isPaused || isFailed) {
                MusicPillAction(
                    label = s.commonCancel,
                    selected = false,
                    icon = TmIcons.Close,
                    onClick = onCancelOffline,
                    modifier = Modifier.testTag(MUSIC_NOW_CANCEL_OFFLINE_BTN_TAG),
                )
            }
        }
    }
}

@Composable
private fun PlayPauseCenterButton(
    isPlaying: Boolean,
    isBuffering: Boolean,
    label: String,
    focusRequester: FocusRequester,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val bg = if (focused) Tone.focusFill else Tone.accent
    val fg = if (focused) Tone.onFocusFill else Tone.onAccent

    Box(
        modifier = Modifier
            .size(64.dp)
            .focusRequester(focusRequester)
            .clip(CircleShape)
            .background(bg)
            .focusRing(focused = focused, shape = CircleShape, filled = true, rest = bg)
            .clickable(
                interactionSource = interaction,
                indication = null,
                role = Role.Button,
                onClickLabel = label,
                onClick = onClick,
            )
            .semantics { contentDescription = label }
            .testTag(MUSIC_NOW_PLAY_PAUSE_TAG),
        contentAlignment = Alignment.Center,
    ) {
        if (isBuffering) {
            CircularProgressIndicator(
                modifier = Modifier.size(26.dp),
                strokeWidth = 2.5.dp,
                color = fg,
            )
        } else {
            Icon(
                imageVector = if (isPlaying) TmIcons.PauseSolid else TmIcons.PlaySolid,
                contentDescription = null,
                tint = fg,
                modifier = Modifier.size(30.dp),
            )
        }
    }
}

@Composable
private fun TransportRoundButton(
    icon: ImageVector,
    label: String,
    active: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val bg = when {
        focused -> Tone.focusFill
        active -> Tone.accent.copy(alpha = 0.16f)
        else -> Tone.surface
    }
    val tint = when {
        !enabled -> Tone.muted.copy(alpha = 0.4f)
        focused -> Tone.onFocusFill
        active -> Tone.accent
        else -> Tone.text
    }

    Box(
        modifier = modifier
            .size(46.dp)
            .clip(CircleShape)
            .background(bg)
            .border(1.dp, if (active) Tone.accent else Tone.outline.copy(alpha = 0.55f), CircleShape)
            .focusRing(focused = focused, shape = CircleShape, filled = true, rest = bg)
            .clickable(
                interactionSource = interaction,
                indication = null,
                enabled = enabled,
                role = Role.Button,
                onClickLabel = label,
                onClick = onClick,
            )
            .semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = tint,
            modifier = Modifier.size(22.dp),
        )
    }
}

internal fun MusicQueueItem.toFallbackLibraryTrack(): MusicLibraryTrack = MusicLibraryTrack(
    chatId = chatId,
    messageId = messageId,
    cachedFileId = cachedFileId,
    title = title,
    artist = artist,
    album = album,
    durationSec = durationSec,
    mimeType = mimeType,
    format = format,
    artworkCacheKey = artworkCacheKey,
    canBeSaved = canBeSaved,
)
