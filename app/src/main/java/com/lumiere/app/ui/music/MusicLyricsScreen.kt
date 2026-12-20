package com.lumiere.app.ui.music

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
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
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.lumiere.app.music.LyricsKind
import com.lumiere.app.music.MusicLibraryTrack
import com.lumiere.app.music.MusicLyricsDocument
import com.lumiere.app.music.MusicPlaybackPhase
import com.lumiere.app.music.MusicQueueState
import com.lumiere.app.music.TrackLyricsOutcome
import com.lumiere.app.ui.components.rememberLessMotion
import com.lumiere.app.ui.i18n.LocalStrings
import com.lumiere.app.ui.icons.TmIcons
import com.lumiere.app.ui.theme.Corner
import com.lumiere.app.ui.theme.Tone
import com.lumiere.app.ui.theme.Tv
import kotlinx.coroutines.flow.StateFlow

internal const val MUSIC_LYRICS_SCREEN_TAG = "music-lyrics-screen"
internal const val MUSIC_LYRICS_INSTRUMENTAL_TAG = "music-lyrics-instrumental"

private sealed interface LyricsLoadUiState {
    data object Idle : LyricsLoadUiState
    data object Loading : LyricsLoadUiState
    data class Ready(val document: MusicLyricsDocument) : LyricsLoadUiState
    data object Empty : LyricsLoadUiState
    data class Failed(val reason: String) : LyricsLoadUiState
}

/**
 * Synchronized and plain lyrics screen powered by [MusicLyricsCoordinator] (LRCLIB) and
 * [MusicLyricsDocument.stateAt]. Paused playback freezes position tracking so no unnecessary UI
 * recompositions or auto-scroll work occur while paused.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun MusicLyricsScreen(
    playbackState: MusicQueueState,
    positionFlow: StateFlow<Long>,
    metaTrack: MusicLibraryTrack?,
    tv: Boolean,
    onLoadLyrics: suspend (MusicLibraryTrack, Boolean) -> TrackLyricsOutcome,
    onSeekTo: (Long) -> Unit,
    onTogglePlayPause: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    preloadedLyrics: MusicLyricsDocument? = null,
) {
    val s = LocalStrings.current
    val active = playbackState.activeTrack
    val statusTop = with(LocalDensity.current) {
        WindowInsets.statusBarsIgnoringVisibility.getTop(this).toDp()
    }
    val navBottom = with(LocalDensity.current) {
        WindowInsets.navigationBars.getBottom(this).toDp()
    }

    var retryNonce by remember { mutableIntStateOf(0) }
    var uiState by remember(active?.stableId, preloadedLyrics) {
        mutableStateOf<LyricsLoadUiState>(preloadedLyrics?.let { LyricsLoadUiState.Ready(it) } ?: LyricsLoadUiState.Idle)
    }

    LaunchedEffect(active?.stableId, metaTrack?.title, metaTrack?.artist, preloadedLyrics, retryNonce) {
        if (preloadedLyrics != null && retryNonce == 0) {
            uiState = LyricsLoadUiState.Ready(preloadedLyrics)
            return@LaunchedEffect
        }
        val lookupTrack = metaTrack ?: active?.toFallbackLibraryTrack()
        if (lookupTrack == null) {
            uiState = LyricsLoadUiState.Empty
            return@LaunchedEffect
        }
        uiState = LyricsLoadUiState.Loading
        val outcome = onLoadLyrics(lookupTrack, retryNonce > 0)
        uiState = when (outcome) {
            is TrackLyricsOutcome.Available -> LyricsLoadUiState.Ready(outcome.document)
            TrackLyricsOutcome.NotFound -> LyricsLoadUiState.Empty
            is TrackLyricsOutcome.TransientFailure -> LyricsLoadUiState.Failed(outcome.reason)
            TrackLyricsOutcome.AbortedByProfileSwitch -> LyricsLoadUiState.Empty
        }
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
            .testTag(MUSIC_LYRICS_SCREEN_TAG),
    ) {
        MusicBackHeader(
            title = s.musicLyricsTitle,
            onBack = onBack,
            trailing = {
                val readyDoc = (uiState as? LyricsLoadUiState.Ready)?.document
                val badge = when (readyDoc?.kind) {
                    LyricsKind.Synced -> s.musicLyricsSyncedBadge
                    LyricsKind.Plain -> s.musicLyricsPlainBadge
                    LyricsKind.Instrumental -> s.musicLyricsInstrumental
                    LyricsKind.None,
                    null,
                    -> null
                }
                if (badge != null) {
                    Box(
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(Tone.surfaceHigh)
                            .border(1.dp, Tone.outline.copy(alpha = 0.55f), CircleShape)
                            .padding(horizontal = 10.dp, vertical = 5.dp),
                    ) {
                        Text(
                            text = badge,
                            style = MaterialTheme.typography.labelSmall,
                            color = Tone.accent,
                        )
                    }
                }
            },
        )

        if (active != null) {
            Spacer(Modifier.height(6.dp))
            Text(
                text = "${active.title.ifBlank { s.musicUntitledTrack }} · ${active.artist.ifBlank { s.musicUnknownArtist }}",
                style = MaterialTheme.typography.bodySmall,
                color = Tone.muted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(horizontal = 4.dp),
            )
        }

        Spacer(Modifier.height(10.dp))

        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            when (val current = uiState) {
                LyricsLoadUiState.Idle,
                LyricsLoadUiState.Loading,
                -> {
                    Column(
                        modifier = Modifier.align(Alignment.Center),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        CircularProgressIndicator(color = Tone.accent)
                        Text(s.musicLyricsLoading, style = MaterialTheme.typography.bodyMedium, color = Tone.muted)
                    }
                }
                LyricsLoadUiState.Empty -> {
                    Box(Modifier.align(Alignment.Center)) {
                        MusicEmptyCard(
                            title = s.musicLyricsTitle,
                            body = s.musicLyricsEmpty,
                            icon = TmIcons.Audio,
                            actionLabel = s.musicLyricsRetry,
                            onAction = { retryNonce++ },
                        )
                    }
                }
                is LyricsLoadUiState.Failed -> {
                    Box(Modifier.align(Alignment.Center)) {
                        MusicEmptyCard(
                            title = s.musicLyricsTitle,
                            body = current.reason.ifBlank { s.musicLyricsError },
                            icon = TmIcons.Warning,
                            actionLabel = s.musicLyricsRetry,
                            onAction = { retryNonce++ },
                        )
                    }
                }
                is LyricsLoadUiState.Ready -> {
                    val doc = current.document
                    when (doc.kind) {
                        LyricsKind.None -> Box(Modifier.align(Alignment.Center)) {
                            MusicEmptyCard(
                                title = s.musicLyricsTitle,
                                body = s.musicLyricsEmpty,
                                icon = TmIcons.Audio,
                            )
                        }
                        LyricsKind.Instrumental -> Box(Modifier.align(Alignment.Center)) {
                            MusicEmptyCard(
                                title = s.musicLyricsInstrumental,
                                body = s.musicLyricsEmpty,
                                icon = TmIcons.MusicMode,
                            )
                        }
                        LyricsKind.Plain -> PlainLyricsList(lines = doc.plainLines)
                        LyricsKind.Synced -> SyncedLyricsBody(
                            document = doc,
                            playbackState = playbackState,
                            positionFlow = positionFlow,
                            onSeekTo = onSeekTo,
                        )
                    }
                }
            }
        }

        if (active != null) {
            Spacer(Modifier.height(8.dp))
            LyricsCompactTransportBar(
                playbackState = playbackState,
                onTogglePlayPause = onTogglePlayPause,
                onBack = onBack,
            )
        }
    }
}

@Composable
private fun SyncedLyricsBody(
    document: MusicLyricsDocument,
    playbackState: MusicQueueState,
    positionFlow: StateFlow<Long>,
    onSeekTo: (Long) -> Unit,
) {
    val s = LocalStrings.current
    val isPlaying = playbackState.phase == MusicPlaybackPhase.Playing
    // Freeze live tick updates when playback is paused so scrolling and recompositions stay idle.
    val livePosMs by if (isPlaying) {
        positionFlow.collectAsStateWithLifecycle()
    } else {
        remember(playbackState.positionMs) { mutableLongStateOf(playbackState.positionMs) }
    }
    val lyricState = remember(document, livePosMs) { document.stateAt(livePosMs) }
    val listState = rememberLazyListState()
    val lessMotion = rememberLessMotion()

    LaunchedEffect(lyricState.activeIndex, isPlaying) {
        if (isPlaying && lyricState.activeIndex >= 0) {
            val target = (lyricState.activeIndex - 1).coerceAtLeast(0)
            if (lessMotion) {
                listState.scrollToItem(target)
            } else {
                listState.animateScrollToItem(target)
            }
        }
    }

    LazyColumn(
        state = listState,
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (lyricState.isInInstrumentalGap) {
            item(key = "instrumental_gap") {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(Corner.Medium))
                        .background(Tone.surface)
                        .border(1.dp, Tone.accent.copy(alpha = 0.45f), RoundedCornerShape(Corner.Medium))
                        .padding(horizontal = 14.dp, vertical = 10.dp)
                        .testTag(MUSIC_LYRICS_INSTRUMENTAL_TAG),
                ) {
                    Text(
                        text = s.musicLyricsInstrumental,
                        style = MaterialTheme.typography.labelLarge,
                        color = Tone.accent,
                    )
                }
            }
        }
        itemsIndexed(
            items = document.syncedLines,
            key = { index, line -> "sync:$index:${line.timeMs}" },
        ) { index, line ->
            val isActive = index == lyricState.activeIndex
            val isPast = lyricState.activeIndex >= 0 && index < lyricState.activeIndex
            val shape = RoundedCornerShape(Corner.Medium)
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(shape)
                    .background(if (isActive) Tone.accent.copy(alpha = 0.14f) else Tone.background)
                    .then(
                        if (isActive) Modifier.border(1.dp, Tone.accent.copy(alpha = 0.45f), shape) else Modifier,
                    )
                    .clickable(role = Role.Button, onClick = { onSeekTo(line.timeMs) })
                    .padding(horizontal = 14.dp, vertical = 10.dp),
            ) {
                Text(
                    text = line.text.ifBlank { s.musicLyricsInstrumental },
                    style = if (isActive) MaterialTheme.typography.titleLarge else MaterialTheme.typography.bodyLarge,
                    fontWeight = if (isActive) FontWeight.SemiBold else FontWeight.Normal,
                    color = when {
                        isActive -> Tone.accent
                        isPast -> Tone.muted
                        else -> Tone.text
                    },
                )
            }
        }
    }
}

@Composable
private fun PlainLyricsList(lines: List<String>) {
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        items(lines) { line ->
            Text(
                text = line,
                style = MaterialTheme.typography.bodyLarge,
                color = Tone.text,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 6.dp),
            )
        }
    }
}

@Composable
private fun LyricsCompactTransportBar(
    playbackState: MusicQueueState,
    onTogglePlayPause: () -> Unit,
    onBack: () -> Unit,
) {
    val s = LocalStrings.current
    val isPlaying = playbackState.phase == MusicPlaybackPhase.Playing || playbackState.playWhenReady
    val shape = RoundedCornerShape(Corner.Large)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(Tone.surface)
            .border(1.dp, Tone.outline.copy(alpha = 0.55f), shape)
            .padding(horizontal = 14.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        MusicPillAction(
            label = s.musicNowPlayingTitle,
            selected = false,
            icon = TmIcons.ArrowBack,
            onClick = onBack,
        )
        IconButton(onClick = onTogglePlayPause) {
            Icon(
                imageVector = if (isPlaying) TmIcons.PauseSolid else TmIcons.PlaySolid,
                contentDescription = if (isPlaying) s.musicNowPause else s.musicNowPlay,
                tint = Tone.accent,
            )
        }
    }
}
