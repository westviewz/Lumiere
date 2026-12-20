package com.lumiere.app.ui.music

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.lumiere.app.data.Accounts
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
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
import com.lumiere.app.music.MusicLibraryQuery
import com.lumiere.app.music.MusicLibrarySort
import com.lumiere.app.music.MusicLibraryStore
import com.lumiere.app.music.MusicLibraryTrack
import com.lumiere.app.music.MusicMessageId
import com.lumiere.app.music.MusicMetadataNormalizer
import com.lumiere.app.music.MusicOfflineStore
import com.lumiere.app.music.MusicPlaylist
import com.lumiere.app.music.MusicTrackAvailability
import com.lumiere.app.ui.components.TmButton
import com.lumiere.app.ui.components.TmDropdownMenu
import com.lumiere.app.ui.components.TmSecondaryButton
import com.lumiere.app.ui.components.TvConfirm
import com.lumiere.app.ui.components.dpadLeavesFieldOnTv
import com.lumiere.app.ui.components.rememberLessMotion
import com.lumiere.app.ui.i18n.LocalStrings
import com.lumiere.app.ui.icons.TmIcons
import com.lumiere.app.ui.theme.Corner
import com.lumiere.app.ui.theme.Tone
import com.lumiere.app.ui.theme.Tv
import com.lumiere.app.ui.theme.focusRing
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

internal const val MUSIC_LIBRARY_SCREEN_TAG = "music-library-screen"
internal const val MUSIC_LIBRARY_CHIPS_TAG = "music-library-chips"
internal const val MUSIC_ARTIST_DETAIL_TAG = "music-artist-detail"
internal const val MUSIC_ALBUM_DETAIL_TAG = "music-album-detail"
internal const val MUSIC_PLAYLIST_DETAIL_TAG = "music-playlist-detail"
internal const val MUSIC_CREATE_PLAYLIST_BTN_TAG = "music-create-playlist-btn"
internal const val MUSIC_PLAYLIST_NAME_INPUT_TAG = "music-playlist-name-input"
private const val ASYNC_LIBRARY_QUERY_THRESHOLD = 300

/**
 * Primary Music Library browser covering All Songs, Recently Added, Recently Played, Albums,
 * Artists, and Playlists with sorting, filtering, artwork placeholders, and empty/loading states.
 */
@Composable
internal fun MusicLibraryScreen(
    section: MusicLibrarySection,
    filterQuery: String,
    librarySnapshot: MusicLibraryStore.Snapshot,
    recentlyAdded: List<MusicLibraryTrack>,
    recentlyPlayed: List<MusicLibraryTrack>,
    offlineSnapshot: MusicOfflineStore.Snapshot,
    artworkCache: MusicArtworkCache?,
    activeTrackId: MusicMessageId?,
    bottomClearance: Dp,
    tv: Boolean,
    firstFocus: FocusRequester?,
    queryTracks: (MusicLibraryQuery) -> List<MusicLibraryTrack>,
    queryArtists: (String) -> List<MusicArtistGroup>,
    queryAlbums: (String) -> List<MusicAlbumGroup>,
    onSelectSection: (MusicLibrarySection) -> Unit,
    onFilterQueryChange: (String) -> Unit,
    onPlayTracks: (List<MusicLibraryTrack>, Int) -> Unit,
    onShuffleTracks: (List<MusicLibraryTrack>) -> Unit,
    onPlayNext: (MusicLibraryTrack) -> Unit,
    onAddToQueue: (MusicLibraryTrack) -> Unit,
    onAddToPlaylist: (MusicLibraryTrack) -> Unit,
    onToggleOffline: (MusicLibraryTrack) -> Unit,
    onOpenArtist: (MusicArtistGroup) -> Unit,
    onOpenAlbum: (MusicAlbumGroup) -> Unit,
    onOpenPlaylist: (MusicPlaylist) -> Unit,
    onCreatePlaylist: (String) -> Unit,
    onRenamePlaylist: (String, String) -> Unit,
    onDeletePlaylist: (String) -> Unit,
    onOpenSources: () -> Unit,
    onRequestArtworkEnrich: ((MusicLibraryTrack) -> Unit)? = null,
    onCancelOffline: ((MusicLibraryTrack) -> Unit)? = null,
    isOffline: Boolean = false,
    onlineEpoch: Int = 0,
    modifier: Modifier = Modifier,
    categories: List<com.lumiere.app.music.MusicBrowseCategory> = emptyList(),
    onBrowseCategory: (String) -> Unit = {},
    onBrowseAllCategories: () -> Unit = {},
) {
    val s = LocalStrings.current
    var sortOrder by remember { mutableStateOf(MusicLibrarySort.TitleAsc) }
    var offlineOnly by remember { mutableStateOf(false) }
    var showCreatePlaylistDialog by remember { mutableStateOf(false) }
    var renameTarget by remember { mutableStateOf<MusicPlaylist?>(null) }
    var deleteTarget by remember { mutableStateOf<MusicPlaylist?>(null) }

    val offlineReadyIds = remember(offlineSnapshot) {
        offlineSnapshot.completedEntries.mapTo(HashSet(offlineSnapshot.completedEntries.size)) { it.stableId }
    }
    val needle = remember(filterQuery) { MusicMetadataNormalizer.normalizeSearchKey(filterQuery) }
    val libraryProfile by Accounts.activeFolder.collectAsStateWithLifecycle()
    val resultsRevision = if (sortOrder == MusicLibrarySort.RecentlyPlayed) librarySnapshot.seq else librarySnapshot.catalogRevision
    val largeLibrary = librarySnapshot.tracksById.size > ASYNC_LIBRARY_QUERY_THRESHOLD
    val initialSongs = remember(section, needle, sortOrder, librarySnapshot, recentlyAdded, recentlyPlayed, offlineOnly, offlineReadyIds) {
        if (largeLibrary && section == MusicLibrarySection.AllSongs) {
            null
        } else {
            val base = when (section) {
                MusicLibrarySection.AllSongs -> queryTracks(
                    MusicLibraryQuery(query = filterQuery, sort = sortOrder),
                )
                MusicLibrarySection.RecentlyAdded -> filterTrackList(recentlyAdded, needle)
                MusicLibrarySection.RecentlyPlayed -> filterTrackList(recentlyPlayed, needle)
                MusicLibrarySection.Albums,
                MusicLibrarySection.Artists,
                MusicLibrarySection.Playlists,
                -> emptyList()
            }
            if (offlineOnly) base.filter { it.stableId in offlineReadyIds } else base
        }
    }
    var asyncSongs by remember(section, filterQuery, sortOrder, libraryProfile, resultsRevision, offlineOnly, offlineReadyIds) {
        mutableStateOf<List<MusicLibraryTrack>?>(null)
    }
    LaunchedEffect(largeLibrary, section, filterQuery, sortOrder, libraryProfile, resultsRevision, offlineOnly, offlineReadyIds) {
        if (!largeLibrary || section != MusicLibrarySection.AllSongs) return@LaunchedEffect
        asyncSongs = withContext(Dispatchers.Default) {
            val base = queryTracks(MusicLibraryQuery(query = filterQuery, sort = sortOrder))
            if (offlineOnly) base.filter { it.stableId in offlineReadyIds } else base
        }
    }
    val shownSongs = initialSongs ?: asyncSongs.orEmpty()

    val syncArtists = remember(section, filterQuery, librarySnapshot) {
        when {
            section != MusicLibrarySection.Artists -> emptyList()
            filterQuery.isBlank() -> librarySnapshot.artists
            !largeLibrary -> queryArtists(filterQuery)
            else -> null
        }
    }
    var asyncArtists by remember(section, filterQuery, libraryProfile, librarySnapshot.catalogRevision) { mutableStateOf<List<MusicArtistGroup>>(emptyList()) }
    LaunchedEffect(largeLibrary, section, filterQuery, libraryProfile, librarySnapshot.catalogRevision) {
        if (!largeLibrary || section != MusicLibrarySection.Artists || filterQuery.isBlank()) return@LaunchedEffect
        delay(80L)
        asyncArtists = withContext(Dispatchers.Default) { queryArtists(filterQuery) }
    }
    val shownArtists = syncArtists ?: asyncArtists

    val syncAlbums = remember(section, filterQuery, librarySnapshot) {
        when {
            section != MusicLibrarySection.Albums -> emptyList()
            filterQuery.isBlank() -> librarySnapshot.albums
            !largeLibrary -> queryAlbums(filterQuery)
            else -> null
        }
    }
    var asyncAlbums by remember(section, filterQuery, libraryProfile, librarySnapshot.catalogRevision) { mutableStateOf<List<MusicAlbumGroup>>(emptyList()) }
    LaunchedEffect(largeLibrary, section, filterQuery, libraryProfile, librarySnapshot.catalogRevision) {
        if (!largeLibrary || section != MusicLibrarySection.Albums || filterQuery.isBlank()) return@LaunchedEffect
        delay(80L)
        asyncAlbums = withContext(Dispatchers.Default) { queryAlbums(filterQuery) }
    }
    val shownAlbums = syncAlbums ?: asyncAlbums
    val shownPlaylists = remember(section, needle, librarySnapshot.playlists) {
        if (section != MusicLibrarySection.Playlists) {
            emptyList()
        } else if (needle.isEmpty()) {
            librarySnapshot.playlists
        } else {
            librarySnapshot.playlists.filter {
                MusicMetadataNormalizer.normalizeComparisonKey(it.name).contains(needle)
            }
        }
    }

    val horizontalPad = if (tv) Tv.SafeH else 16.dp
    val libraryIsEmpty = librarySnapshot.activeTrackCount == 0

    LazyColumn(
        modifier = modifier
            .fillMaxSize()
            .testTag(MUSIC_LIBRARY_SCREEN_TAG),
        contentPadding = PaddingValues(
            start = horizontalPad,
            end = horizontalPad,
            top = 8.dp,
            bottom = bottomClearance,
        ),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item(key = "section_chips") {
            val tabs = listOf(
                MusicLibrarySection.AllSongs to s.musicLibraryAllSongs,
                MusicLibrarySection.RecentlyAdded to s.musicLibraryRecentlyAdded,
                MusicLibrarySection.RecentlyPlayed to s.musicLibraryRecentlyPlayed,
                MusicLibrarySection.Albums to s.musicLibraryAlbums,
                MusicLibrarySection.Artists to s.musicLibraryArtists,
                MusicLibrarySection.Playlists to s.musicLibraryPlaylists,
            )
            val chipRowState = rememberLazyListState()
            val selectedTabIdx = tabs.indexOfFirst { it.first == section }.coerceAtLeast(0)
            val lessMotion = rememberLessMotion()
            LaunchedEffect(selectedTabIdx, lessMotion) {
                if (lessMotion) chipRowState.scrollToItem(selectedTabIdx)
                else chipRowState.animateScrollToItem(selectedTabIdx)
            }
            LazyRow(
                state = chipRowState,
                modifier = Modifier.testTag(MUSIC_LIBRARY_CHIPS_TAG),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                itemsIndexed(tabs, key = { _, pair -> pair.first.name }) { index, (tab, label) ->
                    MusicPillAction(
                        label = label,
                        selected = section == tab,
                        focusRequester = if (index == 0) firstFocus else null,
                        onClick = { onSelectSection(tab) },
                    )
                }
            }
        }

        item(key = "filter_bar") {
            MusicSearchBar(
                value = filterQuery,
                onValueChange = onFilterQueryChange,
                placeholder = s.musicSearchHint,
                tv = tv,
            )
        }

        if (isOffline || offlineOnly) {
            if (section == MusicLibrarySection.AllSongs || section == MusicLibrarySection.RecentlyAdded || section == MusicLibrarySection.RecentlyPlayed) {
                item(key = "offline_filter_chip") {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        MusicPillAction(
                            label = s.musicOfflineOnlyFilter(count = offlineReadyIds.size),
                            selected = offlineOnly,
                            icon = TmIcons.Download,
                            onClick = { offlineOnly = !offlineOnly },
                        )
                    }
                }
            }
        }

        if (section == MusicLibrarySection.AllSongs && filterQuery.isBlank() && !offlineOnly) {
            musicBrowseCards(categories.take(8), librarySnapshot.tracksById, artworkCache, tv, onBrowseCategory)
            if (categories.size > 8) item(key = "all_music_categories") {
                MusicPillAction(label = s.musicActionSeeAll, onClick = onBrowseAllCategories)
            }
        }
        if (section == MusicLibrarySection.AllSongs) {
            item(key = "sort_chips") {
                val sortOptions = listOf(
                    MusicLibrarySort.TitleAsc to s.musicSortTitle,
                    MusicLibrarySort.RecentlyAdded to s.musicSortRecentAdded,
                    MusicLibrarySort.RecentlyPlayed to s.musicSortRecentPlayed,
                    MusicLibrarySort.ArtistAsc to s.musicSortArtist,
                    MusicLibrarySort.AlbumAsc to s.musicSortAlbum,
                    MusicLibrarySort.DurationDesc to s.musicSortDuration,
                )
                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(sortOptions, key = { it.first.name }) { (option, label) ->
                        MusicPillAction(
                            label = label,
                            selected = sortOrder == option,
                            icon = if (sortOrder == option) TmIcons.Sort else null,
                            onClick = { sortOrder = option },
                        )
                    }
                }
            }
        }

        if (libraryIsEmpty && section != MusicLibrarySection.Playlists) {
            item(key = "library_empty_root") {
                MusicEmptyCard(
                    title = s.musicHomeEmptyTitle,
                    body = s.musicHomeEmptyBody,
                    icon = TmIcons.MusicMode,
                    actionLabel = s.musicHomeEmptyCta,
                    onAction = onOpenSources,
                )
            }
            return@LazyColumn
        }

        when (section) {
            MusicLibrarySection.AllSongs,
            MusicLibrarySection.RecentlyAdded,
            MusicLibrarySection.RecentlyPlayed,
            -> {
                if (shownSongs.isNotEmpty()) {
                    item(key = "songs_toolbar") {
                        LibraryPlayAllBar(
                            countLabel = s.musicCountSongs(count = shownSongs.size),
                            onPlayAll = { onPlayTracks(shownSongs, 0) },
                            onShuffle = { onShuffleTracks(shownSongs) },
                        )
                    }
                    itemsIndexed(
                        items = shownSongs,
                        key = { _, track -> "lib:${track.stableId.storageKey}" },
                    ) { index, track ->
                        val currentTrack = librarySnapshot.tracksById[track.stableId] ?: track
                        val entry = offlineSnapshot.entriesById[track.stableId]
                        MusicTrackRow(
                            track = currentTrack,
                            artworkCache = artworkCache,
                            isCurrent = track.stableId == activeTrackId,
                            offlineEntry = entry,
                            onPlay = { onPlayTracks(shownSongs, index) },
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
                } else if (initialSongs == null && asyncSongs == null) {
                    item(key = "songs_loading") { Text(s.musicSearching, color = Tone.muted) }
                } else {
                    item(key = "songs_no_match") {
                        MusicEmptyCard(
                            title = s.musicLibraryEmptyTitle,
                            body = s.musicLibraryEmptyBody,
                            icon = TmIcons.Search,
                            actionLabel = s.musicNavSources,
                            onAction = onOpenSources,
                        )
                    }
                }
            }

            MusicLibrarySection.Albums -> {
                if (shownAlbums.isEmpty()) {
                    item(key = "albums_empty") {
                        MusicEmptyCard(
                            title = s.musicLibraryEmptyTitle,
                            body = s.musicLibraryEmptyBody,
                            icon = TmIcons.MusicMode,
                            actionLabel = s.musicNavSources,
                            onAction = onOpenSources,
                        )
                    }
                } else {
                    items(shownAlbums, key = { "alb:${it.key}" }) { album ->
                        val rep = album.representativeTrackId?.let { librarySnapshot.tracksById[it] }
                        val duration = formatMusicDuration(album.totalDurationSec)
                        val subtitle = buildString {
                            append(album.artistDisplayName.ifBlank { s.musicUnknownArtist })
                            append(" · ")
                            append(s.musicCountSongs(count = album.trackCount))
                            if (album.year > 0) append(" · ${album.year}")
                            if (duration.isNotBlank()) append(" · $duration")
                        }
                        MusicGroupListCard(
                            title = album.displayName.ifBlank { s.musicUnknownAlbum },
                            subtitle = subtitle,
                            artworkCache = artworkCache,
                            artworkCacheKey = rep?.artworkCacheKey.orEmpty(),
                            thumbnailFileId = rep?.thumbnailFileId ?: 0,
                            miniThumbnail = rep?.miniThumbnail,
                            trackId = rep?.stableId,
                            onClick = { onOpenAlbum(album) },
                        )
                    }
                }
            }

            MusicLibrarySection.Artists -> {
                if (shownArtists.isEmpty()) {
                    item(key = "artists_empty") {
                        MusicEmptyCard(
                            title = s.musicLibraryEmptyTitle,
                            body = s.musicLibraryEmptyBody,
                            icon = TmIcons.MusicMode,
                            actionLabel = s.musicNavSources,
                            onAction = onOpenSources,
                        )
                    }
                } else {
                    items(shownArtists, key = { "art:${it.key}" }) { artist ->
                        val rep = artist.representativeTrackId?.let { librarySnapshot.tracksById[it] }
                        val subtitle = s.musicCountSongs(count = artist.trackCount)
                        MusicGroupListCard(
                            title = artist.displayName.ifBlank { s.musicUnknownArtist },
                            subtitle = subtitle,
                            artworkCache = artworkCache,
                            artworkCacheKey = rep?.artworkCacheKey.orEmpty(),
                            thumbnailFileId = rep?.thumbnailFileId ?: 0,
                            miniThumbnail = rep?.miniThumbnail,
                            trackId = rep?.stableId,
                            onClick = { onOpenArtist(artist) },
                        )
                    }
                }
            }

            MusicLibrarySection.Playlists -> {
                item(key = "playlist_create_row") {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = s.musicLibraryPlaylists,
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = Tone.text,
                        )
                        TmButton(
                            onClick = { showCreatePlaylistDialog = true },
                            modifier = Modifier.testTag(MUSIC_CREATE_PLAYLIST_BTN_TAG),
                        ) {
                            Icon(TmIcons.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(s.musicPlaylistCreate)
                        }
                    }
                }
                if (showCreatePlaylistDialog) {
                    item(key = "playlist_create_editor") {
                        MusicPlaylistNameCard(
                            title = s.musicPlaylistCreate,
                            initialName = "",
                            hint = s.musicPlaylistNameHint,
                            confirmLabel = s.listsSave,
                            onSave = { name ->
                                showCreatePlaylistDialog = false
                                onCreatePlaylist(name)
                            },
                            onDismiss = { showCreatePlaylistDialog = false },
                        )
                    }
                }
                renameTarget?.let { target ->
                    item(key = "playlist_rename_editor") {
                        MusicPlaylistNameCard(
                            title = s.musicPlaylistRename,
                            initialName = target.name,
                            hint = s.musicPlaylistNameHint,
                            confirmLabel = s.listsSave,
                            onSave = { newName ->
                                renameTarget = null
                                onRenamePlaylist(target.id, newName)
                            },
                            onDismiss = { renameTarget = null },
                        )
                    }
                }
                if (shownPlaylists.isEmpty()) {
                    item(key = "playlists_empty") {
                        MusicEmptyCard(
                            title = s.musicLibraryPlaylists,
                            body = s.musicPlaylistEmpty,
                            icon = TmIcons.List,
                            actionLabel = s.musicPlaylistCreate,
                            onAction = { showCreatePlaylistDialog = true },
                        )
                    }
                } else {
                    items(shownPlaylists, key = { "pl:${it.id}" }) { playlist ->
                        val rep = playlist.trackIds.firstOrNull()?.let { librarySnapshot.tracksById[it] }
                        val plTracks = playlist.trackIds.mapNotNull { librarySnapshot.tracksById[it] }
                        var menuOpen by remember { mutableStateOf(false) }
                        MusicGroupListCard(
                            title = playlist.name,
                            subtitle = s.musicCountSongs(count = playlist.trackIds.size),
                            artworkCache = artworkCache,
                            artworkCacheKey = rep?.artworkCacheKey.orEmpty(),
                            thumbnailFileId = rep?.thumbnailFileId ?: 0,
                            miniThumbnail = rep?.miniThumbnail,
                            trackId = rep?.stableId,
                            onClick = { onOpenPlaylist(playlist) },
                            trailing = {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    if (plTracks.isNotEmpty()) {
                                        IconButton(onClick = { onPlayTracks(plTracks, 0) }) {
                                            Icon(TmIcons.Play, contentDescription = s.musicActionPlay, tint = Tone.accent)
                                        }
                                    }
                                    Box {
                                        IconButton(onClick = { menuOpen = true }) {
                                            Icon(TmIcons.MoreVert, contentDescription = playlist.name, tint = Tone.muted)
                                        }
                                        TmDropdownMenu(
                                            expanded = menuOpen,
                                            onDismissRequest = { menuOpen = false },
                                        ) {
                                            DropdownMenuItem(
                                                text = { Text(s.musicPlaylistRename, color = Tone.text) },
                                                onClick = {
                                                    menuOpen = false
                                                    renameTarget = playlist
                                                },
                                            )
                                            DropdownMenuItem(
                                                text = { Text(s.musicPlaylistDeleteTitle, color = Tone.text) },
                                                onClick = {
                                                    menuOpen = false
                                                    deleteTarget = playlist
                                                },
                                            )
                                        }
                                    }
                                }
                            },
                        )
                    }
                }
            }
        }
    }

    deleteTarget?.let { playlist ->
        TvConfirm(
            title = s.musicPlaylistDeleteTitle,
            message = s.musicPlaylistDeleteMessage(name = playlist.name),
            confirmLabel = s.commonDelete,
            onConfirm = {
                deleteTarget = null
                onDeletePlaylist(playlist.id)
            },
            onDismiss = { deleteTarget = null },
        )
    }
}

/** Artist detail screen displaying artist albums rail and songs. */
@Composable
internal fun MusicArtistDetailScreen(
    artistKey: String,
    displayName: String,
    albums: List<MusicAlbumGroup>,
    tracks: List<MusicLibraryTrack>,
    libraryTracksById: Map<MusicMessageId, MusicLibraryTrack>,
    offlineSnapshot: MusicOfflineStore.Snapshot,
    artworkCache: MusicArtworkCache?,
    activeTrackId: MusicMessageId?,
    bottomClearance: Dp,
    tv: Boolean,
    onOpenAlbum: (MusicAlbumGroup) -> Unit,
    onPlayTracks: (List<MusicLibraryTrack>, Int) -> Unit,
    onShuffleTracks: (List<MusicLibraryTrack>) -> Unit,
    onPlayNext: (MusicLibraryTrack) -> Unit,
    onAddToQueue: (MusicLibraryTrack) -> Unit,
    onAddToPlaylist: (MusicLibraryTrack) -> Unit,
    onToggleOffline: (MusicLibraryTrack) -> Unit,
    onRequestArtworkEnrich: ((MusicLibraryTrack) -> Unit)? = null,
    onCancelOffline: ((MusicLibraryTrack) -> Unit)? = null,
    isOffline: Boolean = false,
    onlineEpoch: Int = 0,
    modifier: Modifier = Modifier,
) {
    val s = LocalStrings.current
    val horizontalPad = if (tv) Tv.SafeH else 16.dp
    val rep = tracks.firstOrNull()

    LazyColumn(
        modifier = modifier
            .fillMaxSize()
            .testTag(MUSIC_ARTIST_DETAIL_TAG),
        contentPadding = PaddingValues(start = horizontalPad, end = horizontalPad, top = 8.dp, bottom = bottomClearance),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item(key = "artist_banner") {
            MusicDetailBanner(
                title = displayName.ifBlank { s.musicUnknownArtist },
                subtitle = s.musicCountSongs(count = tracks.size),
                artworkCache = artworkCache,
                repTrack = rep,
                canPlay = tracks.isNotEmpty(),
                onPlayAll = { onPlayTracks(tracks, 0) },
                onShuffle = { onShuffleTracks(tracks) },
            )
        }
        if (albums.isNotEmpty()) {
            item(key = "artist_albums_header") {
                MusicSectionHeader(title = s.musicLibraryAlbums)
            }
            item(key = "artist_albums_rail") {
                LazyRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    items(albums, key = { "art-alb:${it.key}" }) { album ->
                        val albumRep = album.representativeTrackId?.let { libraryTracksById[it] }
                        MusicSquareCard(
                            title = album.displayName.ifBlank { s.musicUnknownAlbum },
                            subtitle = s.musicCountSongs(count = album.trackCount),
                            artworkCache = artworkCache,
                            artworkCacheKey = albumRep?.artworkCacheKey.orEmpty(),
                            thumbnailFileId = albumRep?.thumbnailFileId ?: 0,
                            miniThumbnail = albumRep?.miniThumbnail,
                            isActive = false,
                            track = albumRep,
                            onClick = { onOpenAlbum(album) },
                        )
                    }
                }
            }
        }
        if (tracks.isEmpty()) {
            item(key = "artist_empty") {
                MusicEmptyCard(
                    title = s.musicLibraryEmptyTitle,
                    body = s.musicLibraryEmptyBody,
                    icon = TmIcons.Audio,
                )
            }
        } else {
            item(key = "artist_tracks_header") {
                MusicSectionHeader(title = s.musicLibraryAllSongs)
            }
            itemsIndexed(tracks, key = { _, t -> "art-tr:${t.stableId.storageKey}" }) { index, track ->
                val entry = offlineSnapshot.entriesById[track.stableId]
                MusicTrackRow(
                    track = track,
                    artworkCache = artworkCache,
                    isCurrent = track.stableId == activeTrackId,
                    offlineEntry = entry,
                    onPlay = { onPlayTracks(tracks, index) },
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
    }
}

/** Album detail screen showing album artwork, artist attribution, and numbered tracklist. */
@Composable
internal fun MusicAlbumDetailScreen(
    displayName: String,
    tracks: List<MusicLibraryTrack>,
    offlineSnapshot: MusicOfflineStore.Snapshot,
    artworkCache: MusicArtworkCache?,
    activeTrackId: MusicMessageId?,
    bottomClearance: Dp,
    tv: Boolean,
    onPlayTracks: (List<MusicLibraryTrack>, Int) -> Unit,
    onShuffleTracks: (List<MusicLibraryTrack>) -> Unit,
    onPlayNext: (MusicLibraryTrack) -> Unit,
    onAddToQueue: (MusicLibraryTrack) -> Unit,
    onAddToPlaylist: (MusicLibraryTrack) -> Unit,
    onToggleOffline: (MusicLibraryTrack) -> Unit,
    onRequestArtworkEnrich: ((MusicLibraryTrack) -> Unit)? = null,
    onCancelOffline: ((MusicLibraryTrack) -> Unit)? = null,
    isOffline: Boolean = false,
    onlineEpoch: Int = 0,
    modifier: Modifier = Modifier,
) {
    val s = LocalStrings.current
    val horizontalPad = if (tv) Tv.SafeH else 16.dp
    val rep = tracks.firstOrNull()
    val artistLabel = rep?.albumArtist?.ifBlank { rep.artist }?.ifBlank { s.musicUnknownArtist }
        ?: s.musicUnknownArtist
    val yearSuffix = rep?.year?.takeIf { it > 0 }?.let { " · $it" }.orEmpty()

    LazyColumn(
        modifier = modifier
            .fillMaxSize()
            .testTag(MUSIC_ALBUM_DETAIL_TAG),
        contentPadding = PaddingValues(start = horizontalPad, end = horizontalPad, top = 8.dp, bottom = bottomClearance),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item(key = "album_banner") {
            MusicDetailBanner(
                title = displayName.ifBlank { s.musicUnknownAlbum },
                subtitle = "$artistLabel · ${s.musicCountSongs(count = tracks.size)}$yearSuffix",
                artworkCache = artworkCache,
                repTrack = rep,
                canPlay = tracks.isNotEmpty(),
                onPlayAll = { onPlayTracks(tracks, 0) },
                onShuffle = { onShuffleTracks(tracks) },
            )
        }
        if (tracks.isEmpty()) {
            item(key = "album_empty") {
                MusicEmptyCard(
                    title = s.musicLibraryEmptyTitle,
                    body = s.musicLibraryEmptyBody,
                    icon = TmIcons.Audio,
                )
            }
        } else {
            itemsIndexed(tracks, key = { _, t -> "alb-tr:${t.stableId.storageKey}" }) { index, track ->
                val entry = offlineSnapshot.entriesById[track.stableId]
                MusicTrackRow(
                    track = track,
                    artworkCache = artworkCache,
                    isCurrent = track.stableId == activeTrackId,
                    offlineEntry = entry,
                    onPlay = { onPlayTracks(tracks, index) },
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
    }
}

/** Playlist detail screen with play/shuffle, rename/delete, and track reordering/removal. */
@Composable
internal fun MusicPlaylistDetailScreen(
    playlist: MusicPlaylist?,
    tracks: List<MusicLibraryTrack>,
    offlineSnapshot: MusicOfflineStore.Snapshot,
    artworkCache: MusicArtworkCache?,
    activeTrackId: MusicMessageId?,
    bottomClearance: Dp,
    tv: Boolean,
    onPlayTracks: (List<MusicLibraryTrack>, Int) -> Unit,
    onShuffleTracks: (List<MusicLibraryTrack>) -> Unit,
    onRenamePlaylist: (String, String) -> Unit,
    onDeletePlaylist: (String) -> Unit,
    onMoveTrack: (String, Int, Int) -> Unit,
    onRemoveTrack: (String, MusicMessageId) -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val s = LocalStrings.current
    var showRename by remember { mutableStateOf(false) }
    var showDeleteConfirm by remember { mutableStateOf(false) }
    val horizontalPad = if (tv) Tv.SafeH else 16.dp

    if (playlist == null) {
        Box(
            modifier = modifier.fillMaxSize().padding(20.dp),
            contentAlignment = Alignment.Center,
        ) {
            MusicEmptyCard(
                title = s.musicLibraryEmptyTitle,
                body = s.musicPlaylistEmpty,
                icon = TmIcons.List,
                actionLabel = s.commonBack,
                onAction = onBack,
            )
        }
        return
    }

    LazyColumn(
        modifier = modifier
            .fillMaxSize()
            .testTag(MUSIC_PLAYLIST_DETAIL_TAG),
        contentPadding = PaddingValues(start = horizontalPad, end = horizontalPad, top = 8.dp, bottom = bottomClearance),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item(key = "playlist_banner") {
            MusicDetailBanner(
                title = playlist.name,
                subtitle = s.musicCountSongs(count = tracks.size),
                artworkCache = artworkCache,
                repTrack = tracks.firstOrNull(),
                canPlay = tracks.isNotEmpty(),
                onPlayAll = { onPlayTracks(tracks, 0) },
                onShuffle = { onShuffleTracks(tracks) },
                extraActions = {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        MusicPillAction(
                            label = s.musicPlaylistRename,
                            selected = false,
                            icon = TmIcons.Edit,
                            onClick = { showRename = true },
                        )
                        MusicPillAction(
                            label = s.musicPlaylistDeleteTitle,
                            selected = false,
                            icon = TmIcons.Delete,
                            onClick = { showDeleteConfirm = true },
                        )
                    }
                },
            )
        }

        if (tracks.isEmpty()) {
            item(key = "playlist_empty") {
                MusicEmptyCard(
                    title = playlist.name,
                    body = s.musicPlaylistEmpty,
                    icon = TmIcons.List,
                )
            }
        } else {
            itemsIndexed(tracks, key = { index, t -> "pl-tr:$index:${t.stableId.storageKey}" }) { index, track ->
                MusicTrackRow(
                    track = track,
                    artworkCache = artworkCache,
                    isCurrent = track.stableId == activeTrackId,
                    offlineEntry = offlineSnapshot.entriesById[track.stableId],
                    onPlay = { onPlayTracks(tracks, index) },
                    extraMenuContent = { close ->
                        if (index > 0) {
                            DropdownMenuItem(
                                text = { Text(s.musicQueueMoveUp, color = Tone.text) },
                                onClick = {
                                    close()
                                    onMoveTrack(playlist.id, index, index - 1)
                                },
                            )
                        }
                        if (index < tracks.lastIndex) {
                            DropdownMenuItem(
                                text = { Text(s.musicQueueMoveDown, color = Tone.text) },
                                onClick = {
                                    close()
                                    onMoveTrack(playlist.id, index, index + 1)
                                },
                            )
                        }
                        DropdownMenuItem(
                            text = { Text(s.listsRemove, color = Tone.text) },
                            onClick = {
                                close()
                                onRemoveTrack(playlist.id, track.stableId)
                            },
                        )
                    },
                )
            }
        }
        if (showRename) {
            item(key = "playlist_detail_rename") {
                MusicPlaylistNameCard(
                    title = s.musicPlaylistRename,
                    initialName = playlist.name,
                    hint = s.musicPlaylistNameHint,
                    confirmLabel = s.listsSave,
                    onSave = { newName ->
                        showRename = false
                        onRenamePlaylist(playlist.id, newName)
                    },
                    onDismiss = { showRename = false },
                )
            }
        }
    }

    if (showDeleteConfirm) {
        TvConfirm(
            title = s.musicPlaylistDeleteTitle,
            message = s.musicPlaylistDeleteMessage(name = playlist.name),
            confirmLabel = s.commonDelete,
            onConfirm = {
                showDeleteConfirm = false
                onDeletePlaylist(playlist.id)
                onBack()
            },
            onDismiss = { showDeleteConfirm = false },
        )
    }
}

@Composable
private fun LibraryPlayAllBar(
    countLabel: String,
    onPlayAll: () -> Unit,
    onShuffle: () -> Unit,
) {
    val s = LocalStrings.current
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(countLabel, style = MaterialTheme.typography.labelLarge, color = Tone.muted)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TmButton(onClick = onPlayAll, modifier = Modifier.weight(1f)) {
                Icon(TmIcons.PlaySolid, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(6.dp))
                Text(s.musicActionPlayAll, maxLines = 1, softWrap = false)
            }
            TmSecondaryButton(onClick = onShuffle, modifier = Modifier.weight(1f)) {
                Icon(TmIcons.Shuffle, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(6.dp))
                Text(s.musicActionShuffleAll, maxLines = 1, softWrap = false)
            }
        }
    }
}

@Composable
private fun MusicDetailBanner(
    title: String,
    subtitle: String,
    artworkCache: MusicArtworkCache?,
    repTrack: MusicLibraryTrack?,
    canPlay: Boolean,
    onPlayAll: () -> Unit,
    onShuffle: () -> Unit,
    extraActions: (@Composable () -> Unit)? = null,
) {
    val s = LocalStrings.current
    val shape = RoundedCornerShape(Corner.Large)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(Tone.surface)
            .border(1.dp, Tone.outline.copy(alpha = 0.55f), shape)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            MusicArtworkThumb(
                artworkCache = artworkCache,
                artworkCacheKey = repTrack?.artworkCacheKey.orEmpty(),
                thumbnailFileId = repTrack?.thumbnailFileId ?: 0,
                miniThumbnail = repTrack?.miniThumbnail,
                trackId = repTrack?.stableId,
                title = title,
                modifier = Modifier.size(76.dp),
                maxDecodePx = 280,
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = Tone.text,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = Tone.muted,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (canPlay) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TmButton(onClick = onPlayAll) {
                    Icon(TmIcons.PlaySolid, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(s.musicActionPlayAll)
                }
                TmSecondaryButton(onClick = onShuffle) {
                    Icon(TmIcons.Shuffle, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(s.musicActionShuffleAll)
                }
            }
        }
        extraActions?.invoke()
    }
}

@Composable
private fun MusicGroupListCard(
    title: String,
    subtitle: String,
    artworkCache: MusicArtworkCache?,
    artworkCacheKey: String,
    thumbnailFileId: Int,
    miniThumbnail: ByteArray?,
    onClick: () -> Unit,
    trailing: (@Composable () -> Unit)? = null,
    trackId: MusicMessageId? = null,
) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val shape = RoundedCornerShape(Corner.Medium)
    val bg = if (focused) Tone.focusFill else Tone.surface
    val fg = if (focused) Tone.onFocusFill else Tone.text
    val sub = if (focused) Tone.onFocusFill.copy(alpha = 0.8f) else Tone.muted

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(bg)
            .border(1.dp, Tone.outline.copy(alpha = 0.55f), shape)
            .focusRing(focused = focused, shape = shape, filled = true, rest = bg)
            .clickable(
                interactionSource = interaction,
                indication = null,
                role = Role.Button,
                onClick = onClick,
            )
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        MusicArtworkThumb(
            artworkCache = artworkCache,
            artworkCacheKey = artworkCacheKey,
            thumbnailFileId = thumbnailFileId,
            miniThumbnail = miniThumbnail,
            trackId = trackId,
            title = title,
            modifier = Modifier.size(52.dp),
            isActive = false,
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Medium,
                color = fg,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(2.dp))
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = sub,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (trailing != null) {
            trailing()
        } else {
            Icon(
                imageVector = TmIcons.ChevronRight,
                contentDescription = null,
                tint = sub,
                modifier = Modifier.size(18.dp),
            )
        }
    }
}

@Composable
private fun MusicPlaylistNameCard(
    title: String,
    initialName: String,
    hint: String,
    confirmLabel: String,
    onSave: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val s = LocalStrings.current
    var text by remember(initialName) { mutableStateOf(initialName) }
    val shape = RoundedCornerShape(Corner.Large)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(Tone.surface)
            .border(1.dp, Tone.accent.copy(alpha = 0.55f), shape)
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
            color = Tone.text,
        )
        OutlinedTextField(
            value = text,
            onValueChange = { text = it },
            singleLine = true,
            placeholder = { Text(hint, color = Tone.muted) },
            modifier = Modifier
                .fillMaxWidth()
                .dpadLeavesFieldOnTv()
                .testTag(MUSIC_PLAYLIST_NAME_INPUT_TAG),
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.End,
        ) {
            TmSecondaryButton(onClick = onDismiss) {
                Text(s.commonCancel)
            }
            Spacer(Modifier.width(8.dp))
            TmButton(
                onClick = {
                    val trimmed = text.trim()
                    if (trimmed.isNotEmpty()) onSave(trimmed)
                },
                enabled = text.isNotBlank(),
            ) {
                Text(confirmLabel)
            }
        }
    }
}

private fun filterTrackList(tracks: List<MusicLibraryTrack>, needle: String): List<MusicLibraryTrack> {
    if (needle.isEmpty()) return tracks
    return tracks.filter { track ->
        MusicMetadataNormalizer.matchesSearchQuery(
            needle,
            track.title,
            track.rawTitle,
            track.artist,
            track.performer,
            track.albumArtist,
            track.album,
            track.fileName,
        )
    }
}
