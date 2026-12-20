package com.lumiere.app.ui.music

import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.StateFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lumiere.app.music.MusicArtworkCache
import com.lumiere.app.music.MusicPlaybackPhase
import com.lumiere.app.music.MusicQueueItem
import com.lumiere.app.music.MusicQueueState
import com.lumiere.app.ui.browse.BAR_MARGIN
import com.lumiere.app.ui.browse.BAR_SHADOW
import com.lumiere.app.ui.browse.BAR_SIDE_MARGIN
import com.lumiere.app.ui.i18n.LocalStrings
import com.lumiere.app.ui.icons.TmIcons
import com.lumiere.app.ui.theme.Corner
import com.lumiere.app.ui.theme.Motion
import com.lumiere.app.ui.theme.Tone
import com.lumiere.app.ui.theme.Tv
import com.lumiere.app.ui.theme.focusRing
import com.lumiere.app.ui.theme.rememberReducedMotion
import kotlin.math.roundToInt

const val MUSIC_MINI_BAR_TAG = "music-mini-bar"
const val MUSIC_MINI_PREVIOUS_TAG = "music-mini-previous"
const val MUSIC_MINI_PLAY_PAUSE_TAG = "music-mini-play-pause"
const val MUSIC_MINI_NEXT_TAG = "music-mini-next"
const val MUSIC_BOTTOM_PILL_TAG = "music-bottom-pill"

/**
 * Compact active playback bar pinned cleanly above Music navigation when a track is loaded.
 * Displays artwork, title, artist, linear playback progress, Play/Pause, Next, and opens
 * Now Playing when tapped.
 */
@Composable
internal fun MusicMiniBar(
    playbackState: MusicQueueState,
    artworkCache: MusicArtworkCache?,
    onOpenNowPlaying: () -> Unit,
    onTogglePlayPause: () -> Unit,
    onNext: () -> Unit,
    modifier: Modifier = Modifier,
    positionFlow: StateFlow<Long>? = null,
    onPrevious: (() -> Unit)? = null,
    thumbnailFileId: Int = 0,
    miniThumbnail: ByteArray? = null,
    overrideArtworkCacheKey: String = "",
    tv: Boolean = false,
) {
    val active: MusicQueueItem = playbackState.activeTrack ?: return
    if (playbackState.phase == MusicPlaybackPhase.Idle && !playbackState.playWhenReady) return

    val s = LocalStrings.current
    val shape = RoundedCornerShape(Corner.Large)
    val durationMs = playbackState.effectiveDurationMs

    val barInteraction = remember { MutableInteractionSource() }
    val barFocused by barInteraction.collectIsFocusedAsState()
    val playing = playbackState.isPlaying || playbackState.playWhenReady

    Column(
        modifier = modifier
            .fillMaxWidth()
            .then(if (tv) Modifier else Modifier.shadow(6.dp, shape))
            .clip(shape)
            .background(if (barFocused) Tone.focusFill else Tone.surface.copy(alpha = 0.98f))
            .border(1.dp, if (barFocused) Tone.accent else Tone.outline, shape)
            .focusRing(focused = barFocused, shape = shape, filled = true, rest = Tone.surface)
            .clickable(
                interactionSource = barInteraction,
                indication = null,
                role = Role.Button,
                onClickLabel = s.musicMiniBarOpen,
                onClick = onOpenNowPlaying,
            )
            .testTag(MUSIC_MINI_BAR_TAG),
    ) {
        if (playbackState.phase == MusicPlaybackPhase.Buffering) {
            LinearProgressIndicator(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(2.dp),
                color = Tone.accent,
                trackColor = Tone.surfaceHigh,
            )
        } else {
            MiniBarProgressLine(
                positionFlow = positionFlow,
                fallbackPositionMs = playbackState.positionMs,
                durationMs = durationMs,
                isPlaying = playbackState.isPlaying,
            )
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            MusicArtworkThumb(
                artworkCache = artworkCache,
                artworkCacheKey = overrideArtworkCacheKey.ifBlank { active.artworkCacheKey },
                thumbnailFileId = thumbnailFileId,
                miniThumbnail = miniThumbnail,
                trackId = active.stableId,
                title = active.title,
                modifier = Modifier.size(40.dp),
                cornerRadius = Corner.Small,
                isActive = true,
            )

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = active.title.ifBlank { s.musicUntitledTrack },
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = if (barFocused) Tone.onFocusFill else Tone.text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = active.artist.ifBlank { s.musicUnknownArtist },
                    style = MaterialTheme.typography.bodySmall,
                    color = if (barFocused) Tone.onFocusFill.copy(alpha = 0.85f) else Tone.muted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            if (onPrevious != null) {
                MiniControlButton(
                    icon = TmIcons.SkipPrevious,
                    label = s.musicNowSkipPrevious,
                    onClick = onPrevious,
                    enabled = playbackState.hasPreviousAction || playbackState.isPlaying,
                    buttonSize = 34.dp,
                    modifier = Modifier.testTag(MUSIC_MINI_PREVIOUS_TAG),
                )
            }

            MiniControlButton(
                icon = if (playing) TmIcons.PauseSolid else TmIcons.PlaySolid,
                label = if (playing) s.musicActionPause else s.musicActionPlay,
                onClick = onTogglePlayPause,
                emphasized = true,
                buttonSize = 38.dp,
                modifier = Modifier.testTag(MUSIC_MINI_PLAY_PAUSE_TAG),
            )

            MiniControlButton(
                icon = TmIcons.SkipNext,
                label = s.playerNext,
                onClick = onNext,
                enabled = playbackState.hasNext,
                buttonSize = 34.dp,
                modifier = Modifier.testTag(MUSIC_MINI_NEXT_TAG),
            )
        }
    }
}

@Composable
private fun MiniBarProgressLine(
    positionFlow: StateFlow<Long>?,
    fallbackPositionMs: Long,
    durationMs: Long,
    isPlaying: Boolean,
) {
    val livePos by if (isPlaying && positionFlow != null) {
        positionFlow.collectAsStateWithLifecycle()
    } else {
        remember(fallbackPositionMs) { mutableLongStateOf(fallbackPositionMs) }
    }
    val progress = if (durationMs > 0L) {
        (livePos.coerceAtLeast(fallbackPositionMs).toFloat() / durationMs.toFloat()).coerceIn(0f, 1f)
    } else {
        0f
    }
    LinearProgressIndicator(
        progress = { progress },
        modifier = Modifier
            .fillMaxWidth()
            .height(2.dp),
        color = Tone.accent,
        trackColor = Tone.surfaceHigh,
    )
}

@Composable
private fun MiniControlButton(
    icon: ImageVector,
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    emphasized: Boolean = false,
    enabled: Boolean = true,
    buttonSize: androidx.compose.ui.unit.Dp = 38.dp,
) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val bg = when {
        focused -> Tone.focusFill
        emphasized -> Tone.accent
        else -> Tone.surfaceHigh
    }
    val fg = when {
        focused -> Tone.onFocusFill
        emphasized -> Tone.onAccent
        enabled -> Tone.text
        else -> Tone.muted.copy(alpha = 0.45f)
    }
    Box(
        modifier = modifier
            .size(buttonSize)
            .clip(CircleShape)
            .background(bg)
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
            tint = fg,
            modifier = Modifier.size(18.dp),
        )
    }
}

/** Lumiere-native floating Music navigation pill mirroring Video Mode's floating pill proportions. */
@Composable
internal fun MusicBottomPill(
    currentTab: MusicTab,
    activeOfflineCount: Int,
    onSelectTab: (MusicTab) -> Unit,
    modifier: Modifier = Modifier,
) {
    val s = LocalStrings.current
    val reduced = rememberReducedMotion() || Motion.reduced
    val tabs = remember(s, activeOfflineCount) {
        listOf(
            Triple(MusicTab.Home, s.musicNavHome, TmIcons.Home),
            Triple(MusicTab.Library, s.musicNavLibrary, TmIcons.Audio),
            Triple(MusicTab.Search, s.musicNavSearch, TmIcons.Search),
            Triple(MusicTab.Downloads, s.musicNavDownloads, TmIcons.Download),
        )
    }
    BoxWithConstraints(
        modifier = modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(horizontal = BAR_SIDE_MARGIN)
            .padding(bottom = BAR_MARGIN),
        contentAlignment = Alignment.Center,
    ) {
        val pillMaxWidth = minOf(maxWidth, 480.dp)
        val slotWidth = ((pillMaxWidth - 16.dp) / tabs.size).coerceAtLeast(64.dp)
        val totalWidth = slotWidth * tabs.size + 16.dp
        val activeIndex = tabs.indexOfFirst { it.first == currentTab }.coerceAtLeast(0)
        val stepPx = with(LocalDensity.current) { slotWidth.toPx() }
        val animatedIndex = remember { Animatable(activeIndex.toFloat()) }

        LaunchedEffect(activeIndex) {
            if (reduced) animatedIndex.snapTo(activeIndex.toFloat())
            else animatedIndex.animateTo(activeIndex.toFloat(), Motion.standard(Motion.Fast))
        }

        Box(
            modifier = Modifier
                .widthIn(min = totalWidth)
                .height(64.dp)
                .shadow(BAR_SHADOW, CircleShape)
                .clip(CircleShape)
                .background(Tone.surface.copy(alpha = 0.96f))
                .border(1.dp, Tone.outline, CircleShape)
                .padding(horizontal = 8.dp)
                .testTag(MUSIC_BOTTOM_PILL_TAG),
            contentAlignment = Alignment.CenterStart,
        ) {
            Box(
                Modifier
                    .offset { IntOffset((animatedIndex.value * stepPx).roundToInt(), 0) }
                    .size(slotWidth, 50.dp)
                    .clip(CircleShape)
                    .background(Tone.accent),
            )

            Row(
                modifier = Modifier.selectableGroup(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                tabs.forEach { (tab, label, icon) ->
                    val selectedNow = tab == currentTab
                    val badge = if (tab == MusicTab.Downloads && activeOfflineCount > 0) activeOfflineCount else 0
                    val tint = if (selectedNow) Tone.onAccent else Tone.text
                    Column(
                        modifier = Modifier
                            .size(slotWidth, 50.dp)
                            .clip(CircleShape)
                            .clickable(
                                role = Role.Tab,
                                onClick = { onSelectTab(tab) },
                            )
                            .semantics {
                                role = Role.Tab
                                selected = selectedNow
                                contentDescription = if (badge > 0) "$label ($badge)" else label
                            }
                            .testTag("music-tab-${tab.name.lowercase()}"),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center,
                    ) {
                        Box(contentAlignment = Alignment.TopEnd) {
                            Icon(
                                imageVector = icon,
                                contentDescription = null,
                                tint = tint,
                                modifier = Modifier.size(21.dp),
                            )
                            if (badge > 0) {
                                Box(
                                    modifier = Modifier
                                        .offset(x = 6.dp, y = (-4).dp)
                                        .clip(CircleShape)
                                        .background(if (selectedNow) Tone.surface else Tone.accent)
                                        .padding(horizontal = 4.dp, vertical = 1.dp),
                                ) {
                                    Text(
                                        text = badge.toString(),
                                        fontSize = 9.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = if (selectedNow) Tone.accent else Tone.onAccent,
                                    )
                                }
                            }
                        }
                        Spacer(Modifier.height(2.dp))
                        Text(
                            text = label,
                            fontSize = 11.sp,
                            fontWeight = if (selectedNow) FontWeight.SemiBold else FontWeight.Medium,
                            color = tint,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}

/** D-pad navigable sub-navigation strip positioned directly beneath `TvTopBar` on Android TV. */
@Composable
internal fun TvMusicStrip(
    currentTab: MusicTab,
    isSourcesOpen: Boolean,
    activeOfflineCount: Int,
    firstFocus: FocusRequester,
    onSelectTab: (MusicTab) -> Unit,
    onOpenSources: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val s = LocalStrings.current
    Row(
        modifier = modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = Tv.SafeH, vertical = 6.dp)
            .selectableGroup(),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        MusicPillAction(
            label = s.musicNavHome,
            icon = TmIcons.Home,
            selected = !isSourcesOpen && currentTab == MusicTab.Home,
            onClick = { onSelectTab(MusicTab.Home) },
            focusRequester = firstFocus,
        )
        MusicPillAction(
            label = s.musicNavLibrary,
            icon = TmIcons.Audio,
            selected = !isSourcesOpen && currentTab == MusicTab.Library,
            onClick = { onSelectTab(MusicTab.Library) },
        )
        MusicPillAction(
            label = s.musicNavSearch,
            icon = TmIcons.Search,
            selected = !isSourcesOpen && currentTab == MusicTab.Search,
            onClick = { onSelectTab(MusicTab.Search) },
        )
        val offlineLabel = if (activeOfflineCount > 0) "${s.musicNavDownloads} ($activeOfflineCount)" else s.musicNavDownloads
        MusicPillAction(
            label = offlineLabel,
            icon = TmIcons.Download,
            selected = !isSourcesOpen && currentTab == MusicTab.Downloads,
            onClick = { onSelectTab(MusicTab.Downloads) },
        )
        MusicPillAction(
            label = s.musicNavSources,
            icon = TmIcons.Channel,
            selected = isSourcesOpen,
            onClick = onOpenSources,
        )
    }
}
