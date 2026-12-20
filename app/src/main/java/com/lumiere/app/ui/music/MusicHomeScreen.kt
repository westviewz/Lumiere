package com.lumiere.app.ui.music

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshDefaults
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.lumiere.app.music.MusicAlbumGroup
import com.lumiere.app.music.MusicArtistGroup
import com.lumiere.app.music.MusicArtworkCache
import com.lumiere.app.music.MusicLibraryStore
import com.lumiere.app.music.MusicLibraryTrack
import com.lumiere.app.music.MusicMessageId
import com.lumiere.app.music.MusicOfflineEntry
import com.lumiere.app.music.MusicOfflineStore
import com.lumiere.app.music.MusicPlaylist
import com.lumiere.app.music.MusicSourceSpec
import com.lumiere.app.ui.components.TouchPullRefresh
import com.lumiere.app.ui.i18n.LocalStrings
import com.lumiere.app.ui.icons.TmIcons
import com.lumiere.app.ui.theme.Corner
import com.lumiere.app.ui.theme.Tone
import com.lumiere.app.ui.theme.Tv
import com.lumiere.app.ui.theme.focusRing
import kotlinx.coroutines.delay

const val MUSIC_HOME_TAG = "music-home-screen"
const val MUSIC_HOME_SOURCES_CTA_TAG = "music-home-sources-cta"
internal const val MUSIC_HOME_CANCEL_SCAN_BTN_TAG = "music-home-cancel-scan-btn"
private const val HOME_QUEUE_LIMIT = 200

/**
 * Music Mode landing screen rendered from real persisted [MusicLibraryStore],
 * [MusicOfflineStore], and Telegram source state. Completely independent of Video Mode.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun MusicHomeScreen(
    librarySnapshot: MusicLibraryStore.Snapshot,
    recentlyPlayed: List<MusicLibraryTrack>,
    recentlyAdded: List<MusicLibraryTrack>,
    sources: List<MusicSourceSpec>,
    offlineSnapshot: MusicOfflineStore.Snapshot,
    artworkCache: MusicArtworkCache?,
    activeTrackId: MusicMessageId?,
    isScanning: Boolean,
    scanStatusLabel: String?,
    bottomClearance: Dp,
    tv: Boolean,
    firstFocus: FocusRequester,
    onPlayTracks: (List<MusicLibraryTrack>, Int) -> Unit,
    onShuffleTracks: (List<MusicLibraryTrack>) -> Unit,
    onPlayNext: (MusicLibraryTrack) -> Unit,
    onAddToQueue: (MusicLibraryTrack) -> Unit,
    onAddToPlaylist: (MusicLibraryTrack) -> Unit,
    onToggleOffline: (MusicLibraryTrack) -> Unit,
    onOpenLibrarySection: (MusicLibrarySection) -> Unit,
    onOpenArtist: (MusicArtistGroup) -> Unit,
    onOpenAlbum: (MusicAlbumGroup) -> Unit,
    onOpenPlaylist: (MusicPlaylist) -> Unit,
    onOpenSources: () -> Unit,
    onScanSourcesNow: () -> Unit,
    onOpenSearch: () -> Unit,
    onOpenDownloads: () -> Unit,
    onRequestArtworkEnrich: ((MusicLibraryTrack) -> Unit)? = null,
    onCancelScan: () -> Unit = {},
    onCancelOffline: ((MusicLibraryTrack) -> Unit)? = null,
    isOffline: Boolean = false,
    isRetryingConnection: Boolean = false,
    offlineRetryFeedback: String? = null,
    onlineEpoch: Int = 0,
    onRetryConnection: () -> Unit = {},
    onPlayOfflineEntries: (List<MusicOfflineEntry>, Int) -> Unit = { _, _ -> },
    modifier: Modifier = Modifier,
    geminiPicks: MusicGeminiPicksUi? = null,
) {
    val s = LocalStrings.current
    val tracksById = librarySnapshot.tracksById
    val horizontalPad = if (tv) Tv.SafeH else 16.dp
    val hasLibraryTracks = librarySnapshot.activeTrackCount > 0
    val completedOffline = offlineSnapshot.completedEntries
    val offlineCompletedTracks = remember(completedOffline, tracksById) {
        completedOffline.mapNotNull { tracksById[it.stableId] }
    }
    val libraryQueue = remember(librarySnapshot, recentlyAdded) {
        val seen = HashSet<MusicMessageId>(HOME_QUEUE_LIMIT)
        buildList(HOME_QUEUE_LIMIT) {
            for (track in recentlyAdded) {
                if (size >= HOME_QUEUE_LIMIT) break
                if (track.isActiveInLibrary && seen.add(track.stableId)) add(track)
            }
            if (size < HOME_QUEUE_LIMIT) {
                for (track in librarySnapshot.tracksById.values) {
                    if (size >= HOME_QUEUE_LIMIT) break
                    if (track.isActiveInLibrary && seen.add(track.stableId)) add(track)
                }
            }
        }
    }
    val recentPlayedQueue = remember(recentlyPlayed, libraryQueue) {
        val seen = HashSet<MusicMessageId>(HOME_QUEUE_LIMIT)
        buildList(HOME_QUEUE_LIMIT) {
            for (track in recentlyPlayed) {
                if (size >= HOME_QUEUE_LIMIT) break
                if (track.isActiveInLibrary && seen.add(track.stableId)) add(track)
            }
            for (track in libraryQueue) {
                if (size >= HOME_QUEUE_LIMIT) break
                if (seen.add(track.stableId)) add(track)
            }
        }
    }

    val listContent: @Composable () -> Unit = {
        LazyColumn(
            modifier = modifier
                .fillMaxSize()
                .testTag(MUSIC_HOME_TAG),
            contentPadding = PaddingValues(
                start = horizontalPad,
                end = horizontalPad,
                top = if (tv) 8.dp else 10.dp,
                bottom = bottomClearance + 24.dp,
            ),
            verticalArrangement = Arrangement.spacedBy(18.dp),
        ) {
            if (isOffline && !isScanning) {
                item(key = "offline_hero") {
                    MusicOfflineHeroCard(
                        offlineCount = completedOffline.size,
                        isRetrying = isRetryingConnection,
                        retryFeedback = offlineRetryFeedback,
                        onPlayOffline = { onPlayOfflineEntries(completedOffline, 0) },
                        onOpenDownloads = onOpenDownloads,
                        onRetry = onRetryConnection,
                    )
                }
            }

            if (isScanning || !scanStatusLabel.isNullOrBlank()) {
                item(key = "scan_status_pill") {
                    val shape = RoundedCornerShape(Corner.Medium)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(shape)
                            .background(Tone.surface)
                            .border(1.dp, Tone.accent.copy(alpha = 0.45f), shape)
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp,
                            color = Tone.accent,
                        )
                        Text(
                            text = scanStatusLabel ?: s.musicHomePullRefresh,
                            style = MaterialTheme.typography.bodySmall,
                            color = Tone.accent,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        if (isScanning) {
                            MusicPillAction(
                                label = s.commonCancel,
                                selected = false,
                                icon = TmIcons.Close,
                                onClick = onCancelScan,
                                modifier = Modifier.testTag(MUSIC_HOME_CANCEL_SCAN_BTN_TAG),
                            )
                        }
                    }
                }
            }

            if (!hasLibraryTracks) {
                val hasEnabled = sources.any { it.enabled }
                item(key = "empty") {
                    MusicEmptyCard(
                        title = s.musicHomeEmptyTitle,
                        body = if (hasEnabled) s.musicSourcesEmpty else s.musicHomeEmptyBody,
                        icon = TmIcons.MusicMode,
                        actionLabel = if (hasEnabled) s.musicActionScanNow else s.musicHomeEmptyCta,
                        onAction = if (hasEnabled) onScanSourcesNow else onOpenSources,
                        modifier = Modifier.testTag(MUSIC_HOME_SOURCES_CTA_TAG),
                    )
                }
                return@LazyColumn
            }

            item(key = "quick_actions") {
                MusicQuickRow(
                    offlineCount = completedOffline.size,
                    onPlayAll = {
                        if (isOffline && completedOffline.isNotEmpty()) {
                            onPlayOfflineEntries(completedOffline, 0)
                        } else {
                            onPlayTracks(libraryQueue, 0)
                        }
                    },
                    onShuffleAll = {
                        if (isOffline && offlineCompletedTracks.isNotEmpty()) {
                            onShuffleTracks(offlineCompletedTracks)
                        } else {
                            onShuffleTracks(libraryQueue)
                        }
                    },
                    onOpenAllSongs = { onOpenLibrarySection(MusicLibrarySection.AllSongs) },
                    onOpenAlbums = { onOpenLibrarySection(MusicLibrarySection.Albums) },
                    onOpenArtists = { onOpenLibrarySection(MusicLibrarySection.Artists) },
                    onOpenPlaylists = { onOpenLibrarySection(MusicLibrarySection.Playlists) },
                    onOpenDownloads = onOpenDownloads,
                )
            }

            if (geminiPicks?.configured == true) item(key = "gemini_home_picks") {
                MusicGeminiRecommendations(geminiPicks, librarySnapshot, artworkCache, activeTrackId,
                    onPlayTracks, isOffline, onRequestArtworkEnrich)
            }

            if (isOffline && completedOffline.isNotEmpty()) {
                item(key = "saved_offline_header") {
                    MusicSectionHeader(
                        title = s.musicOfflineSavedSection,
                        actionLabel = s.musicActionSeeAll,
                        onAction = onOpenDownloads,
                    )
                }
                item(key = "saved_offline_rail") {
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        itemsIndexed(
                            items = completedOffline.take(20),
                            key = { _, entry -> "so:${entry.stableId.storageKey}" },
                        ) { index, entry ->
                            val libTrack = tracksById[entry.stableId]
                            MusicSquareCard(
                                title = (libTrack?.title ?: entry.title).ifBlank { s.musicUntitledTrack },
                                subtitle = (libTrack?.artist ?: entry.artist).ifBlank { s.musicUnknownArtist },
                                artworkCache = artworkCache,
                                artworkCacheKey = libTrack?.artworkCacheKey.orEmpty(),
                                thumbnailFileId = libTrack?.thumbnailFileId ?: 0,
                                miniThumbnail = libTrack?.miniThumbnail,
                                isActive = entry.stableId == activeTrackId,
                                track = libTrack,
                                onlineEpoch = onlineEpoch,
                                onRequestArtworkEnrich = onRequestArtworkEnrich,
                                onClick = { onPlayOfflineEntries(completedOffline, index) },
                            )
                        }
                    }
                }
            }

            if (recentlyPlayed.isNotEmpty()) {
                item(key = "recently_played_header") {
                    MusicSectionHeader(
                        title = s.musicLibraryRecentlyPlayed,
                        actionLabel = s.musicActionSeeAll,
                        onAction = { onOpenLibrarySection(MusicLibrarySection.RecentlyPlayed) },
                    )
                }
                item(key = "recently_played_rail") {
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        itemsIndexed(
                            items = recentlyPlayed,
                            key = { _, track -> "rp:${track.stableId.storageKey}" },
                        ) { index, track ->
                            val trackOfflineReady = offlineSnapshot.entriesById[track.stableId]?.isOfflineReady == true
                            MusicSquareCard(
                                title = track.title.ifBlank { s.musicUntitledTrack },
                                subtitle = track.artist.ifBlank { s.musicUnknownArtist },
                                artworkCache = artworkCache,
                                artworkCacheKey = track.artworkCacheKey,
                                thumbnailFileId = track.thumbnailFileId,
                                miniThumbnail = track.miniThumbnail,
                                isActive = track.stableId == activeTrackId,
                                track = track,
                                onlineEpoch = onlineEpoch,
                                dimmedOffline = isOffline && !trackOfflineReady,
                                onRequestArtworkEnrich = onRequestArtworkEnrich,
                                onClick = { onPlayTracks(recentPlayedQueue, index) },
                            )
                        }
                    }
                }
            }

            if (recentlyAdded.isNotEmpty()) {
                item(key = "recently_added_header") {
                    MusicSectionHeader(
                        title = s.musicLibraryRecentlyAdded,
                        actionLabel = s.musicActionSeeAll,
                        onAction = { onOpenLibrarySection(MusicLibrarySection.RecentlyAdded) },
                    )
                }
                itemsIndexed(
                    items = recentlyAdded.take(6),
                    key = { _, track -> "ra:${track.stableId.storageKey}" },
                ) { index, track ->
                    val entry = offlineSnapshot.entriesById[track.stableId]
                    MusicTrackRow(
                        track = track,
                        artworkCache = artworkCache,
                        isCurrent = track.stableId == activeTrackId,
                        offlineEntry = entry,
                        onPlay = { onPlayTracks(libraryQueue, index) },
                        onPlayNext = { onPlayNext(track) },
                        onAddToQueue = { onAddToQueue(track) },
                        onAddToPlaylist = { onAddToPlaylist(track) },
                        onToggleOffline = { onToggleOffline(track) },
                        onCancelOffline = onCancelOffline?.let { cb -> { cb(track) } },
                        onRequestArtworkEnrich = onRequestArtworkEnrich,
                        onlineEpoch = onlineEpoch,
                        dimmedOffline = isOffline && entry?.isOfflineReady != true,
                    )
                }
            }

            if (librarySnapshot.albums.isNotEmpty()) {
                item(key = "albums_header") {
                    MusicSectionHeader(
                        title = s.musicLibraryAlbums,
                        actionLabel = s.musicActionSeeAll,
                        onAction = { onOpenLibrarySection(MusicLibrarySection.Albums) },
                    )
                }
                item(key = "albums_rail") {
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        items(
                            items = librarySnapshot.albums.take(12),
                            key = { "al:${it.key}" },
                        ) { album ->
                            val rep = album.representativeTrackId?.let { tracksById[it] }
                            MusicSquareCard(
                                title = album.displayName.ifBlank { s.musicUnknownAlbum },
                                subtitle = album.artistDisplayName.ifBlank { s.musicUnknownArtist },
                                artworkCache = artworkCache,
                                artworkCacheKey = rep?.artworkCacheKey.orEmpty(),
                                thumbnailFileId = rep?.thumbnailFileId ?: 0,
                                miniThumbnail = rep?.miniThumbnail,
                                isActive = false,
                                track = rep,
                                onlineEpoch = onlineEpoch,
                                onRequestArtworkEnrich = onRequestArtworkEnrich,
                                onClick = { onOpenAlbum(album) },
                            )
                        }
                    }
                }
            }

            if (librarySnapshot.artists.isNotEmpty()) {
                item(key = "artists_header") {
                    MusicSectionHeader(
                        title = s.musicLibraryArtists,
                        actionLabel = s.musicActionSeeAll,
                        onAction = { onOpenLibrarySection(MusicLibrarySection.Artists) },
                    )
                }
                item(key = "artists_rail") {
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        items(
                            items = librarySnapshot.artists.take(12),
                            key = { "ar:${it.key}" },
                        ) { artist ->
                            val rep = artist.representativeTrackId?.let { tracksById[it] }
                            MusicSquareCard(
                                title = artist.displayName.ifBlank { s.musicUnknownArtist },
                                subtitle = s.musicCountSongs(count = artist.trackCount),
                                artworkCache = artworkCache,
                                artworkCacheKey = rep?.artworkCacheKey.orEmpty(),
                                thumbnailFileId = rep?.thumbnailFileId ?: 0,
                                miniThumbnail = rep?.miniThumbnail,
                                isActive = false,
                                track = rep,
                                onlineEpoch = onlineEpoch,
                                onRequestArtworkEnrich = onRequestArtworkEnrich,
                                onClick = { onOpenArtist(artist) },
                            )
                        }
                    }
                }
            }

            if (librarySnapshot.playlists.isNotEmpty()) {
                item(key = "playlists_header") {
                    MusicSectionHeader(
                        title = s.musicLibraryPlaylists,
                        actionLabel = s.musicActionSeeAll,
                        onAction = { onOpenLibrarySection(MusicLibrarySection.Playlists) },
                    )
                }
                item(key = "playlists_rail") {
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        items(
                            items = librarySnapshot.playlists.take(12),
                            key = { "pl:${it.id}" },
                        ) { playlist ->
                            val rep = playlist.trackIds.firstOrNull()?.let { tracksById[it] }
                            MusicSquareCard(
                                title = playlist.name,
                                subtitle = s.musicCountSongs(count = playlist.trackIds.size),
                                artworkCache = artworkCache,
                                artworkCacheKey = rep?.artworkCacheKey.orEmpty(),
                                thumbnailFileId = rep?.thumbnailFileId ?: 0,
                                miniThumbnail = rep?.miniThumbnail,
                                isActive = false,
                                track = rep,
                                onClick = { onOpenPlaylist(playlist) },
                            )
                        }
                    }
                }
            }
        }
    }

    if (!tv) {
        var pulling by remember { mutableStateOf(false) }
        LaunchedEffect(pulling) {
            if (pulling) {
                delay(450)
                pulling = false
            }
        }
        val pull = rememberPullToRefreshState()
        TouchPullRefresh(
            isRefreshing = pulling,
            onRefresh = { pulling = true; onScanSourcesNow() },
            modifier = Modifier.fillMaxSize(),
            state = pull,
            indicator = {
                PullToRefreshDefaults.Indicator(
                    state = pull,
                    isRefreshing = pulling,
                    modifier = Modifier.align(Alignment.TopCenter),
                )
            },
        ) {
            listContent()
        }
    } else {
        listContent()
    }
}

@Composable
private fun MusicQuickRow(
    offlineCount: Int,
    onPlayAll: () -> Unit,
    onShuffleAll: () -> Unit,
    onOpenAllSongs: () -> Unit,
    onOpenAlbums: () -> Unit,
    onOpenArtists: () -> Unit,
    onOpenPlaylists: () -> Unit,
    onOpenDownloads: () -> Unit,
) {
    val s = LocalStrings.current
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            MusicPillAction(
                label = s.musicActionPlayAll,
                icon = TmIcons.PlaySolid,
                selected = true,
                onClick = onPlayAll,
            )
            MusicPillAction(
                label = s.musicActionShuffleAll,
                icon = TmIcons.Shuffle,
                onClick = onShuffleAll,
            )
            MusicPillAction(
                label = s.musicLibraryAllSongs,
                onClick = onOpenAllSongs,
            )
            MusicPillAction(
                label = s.musicLibraryAlbums,
                onClick = onOpenAlbums,
            )
            MusicPillAction(
                label = s.musicLibraryArtists,
                onClick = onOpenArtists,
            )
            MusicPillAction(
                label = s.musicLibraryPlaylists,
                onClick = onOpenPlaylists,
            )
        }
        if (offlineCount > 0) {
            val shape = RoundedCornerShape(Corner.Medium)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(shape)
                    .background(Tone.surfaceHigh)
                    .border(1.dp, Tone.outline.copy(alpha = 0.55f), shape)
                    .clickable(role = Role.Button, onClick = onOpenDownloads)
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Icon(TmIcons.Download, contentDescription = null, tint = Tone.accent, modifier = Modifier.size(18.dp))
                    Text(
                        text = s.musicHomeOfflineCard(count = offlineCount),
                        style = MaterialTheme.typography.bodyMedium,
                        color = Tone.text,
                    )
                }
                Icon(TmIcons.ChevronRight, contentDescription = null, tint = Tone.muted, modifier = Modifier.size(18.dp))
            }
        }
    }
}

@Composable
internal fun MusicSquareCard(
    title: String,
    subtitle: String,
    artworkCache: MusicArtworkCache?,
    artworkCacheKey: String,
    thumbnailFileId: Int,
    miniThumbnail: ByteArray?,
    isActive: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    track: MusicLibraryTrack? = null,
    onlineEpoch: Int = 0,
    dimmedOffline: Boolean = false,
    onRequestArtworkEnrich: ((MusicLibraryTrack) -> Unit)? = null,
) {
    if (track != null && onRequestArtworkEnrich != null) {
        LaunchedEffect(track.stableId, track.artworkCacheKey, track.thumbnailFileId, onlineEpoch) {
            if (track.artworkCacheKey.isBlank() && track.thumbnailFileId <= 0 && track.isActiveInLibrary) {
                onRequestArtworkEnrich(track)
            }
        }
    }
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val cardShape = RoundedCornerShape(Corner.Large)
    val bg = when {
        focused -> Tone.focusFill
        isActive -> Tone.accent.copy(alpha = 0.14f)
        else -> Tone.surface
    }
    Column(
        modifier = modifier
            .width(136.dp)
            .then(if (dimmedOffline) Modifier.alpha(0.62f) else Modifier)
            .clip(cardShape)
            .background(bg)
            .border(1.dp, if (isActive) Tone.accent else Tone.outline.copy(alpha = 0.55f), cardShape)
            .focusRing(focused = focused, shape = cardShape, filled = true, rest = bg)
            .clickable(
                interactionSource = interaction,
                indication = null,
                role = Role.Button,
                onClick = onClick,
            )
            .padding(10.dp),
    ) {
        MusicArtworkThumb(
            artworkCache = artworkCache,
            artworkCacheKey = artworkCacheKey,
            thumbnailFileId = thumbnailFileId,
            miniThumbnail = miniThumbnail,
            trackId = track?.stableId,
            title = title,
            modifier = Modifier
                .fillMaxWidth()
                .height(116.dp),
            cornerRadius = Corner.Medium,
            isActive = isActive,
            onThumbnailMissing = if (track != null && onRequestArtworkEnrich != null) {
                { onRequestArtworkEnrich(track) }
            } else null,
        )
        Spacer(Modifier.height(8.dp))
        Text(
            text = title,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.SemiBold,
            color = when {
                focused -> Tone.onFocusFill
                isActive -> Tone.accent
                else -> Tone.text
            },
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            text = subtitle,
            style = MaterialTheme.typography.bodySmall,
            color = if (focused) Tone.onFocusFill.copy(alpha = 0.85f) else Tone.muted,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
