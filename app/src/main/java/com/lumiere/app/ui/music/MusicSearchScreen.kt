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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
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
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.lumiere.app.data.Accounts
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import com.lumiere.app.music.MusicAlbumGroup
import com.lumiere.app.music.MusicBrowseCategory
import com.lumiere.app.music.MusicArtistGroup
import com.lumiere.app.music.MusicArtworkCache
import com.lumiere.app.music.MusicLibraryQuery
import com.lumiere.app.music.MusicLibrarySort
import com.lumiere.app.music.MusicLibraryStore
import com.lumiere.app.music.MusicLibraryTrack
import com.lumiere.app.music.MusicMessageId
import com.lumiere.app.music.MusicMetadataNormalizer
import com.lumiere.app.music.MusicOfflineStore
import com.lumiere.app.music.MusicSearchScope
import com.lumiere.app.music.MusicSourceSpec
import com.lumiere.app.music.MusicTrackAvailability
import com.lumiere.app.ui.i18n.LocalStrings
import com.lumiere.app.ui.icons.TmIcons
import com.lumiere.app.ui.theme.Corner
import com.lumiere.app.ui.theme.Tone
import com.lumiere.app.ui.theme.Tv
import com.lumiere.app.ui.theme.focusRing

internal const val MUSIC_SEARCH_SCREEN_TAG = "music-search-screen"
private const val ASYNC_SEARCH_THRESHOLD = 300

/**
 * Local Music Library search across songs, artists, and albums from selected Telegram sources.
 * Strictly respects selected-source privacy boundaries: never scans unselected Telegram chats.
 */
@Composable
internal fun MusicSearchScreen(
    query: String,
    librarySnapshot: MusicLibraryStore.Snapshot,
    offlineSnapshot: MusicOfflineStore.Snapshot,
    artworkCache: MusicArtworkCache?,
    activeTrackId: MusicMessageId?,
    bottomClearance: Dp,
    tv: Boolean,
    firstFocus: FocusRequester?,
    queryTracks: (MusicLibraryQuery) -> List<MusicLibraryTrack>,
    queryArtists: (String) -> List<MusicArtistGroup>,
    queryAlbums: (String) -> List<MusicAlbumGroup>,
    onQueryChange: (String) -> Unit,
    onPlayTracks: (List<MusicLibraryTrack>, Int) -> Unit,
    onPlayNext: (MusicLibraryTrack) -> Unit,
    onAddToQueue: (MusicLibraryTrack) -> Unit,
    onAddToPlaylist: (MusicLibraryTrack) -> Unit,
    onToggleOffline: (MusicLibraryTrack) -> Unit,
    onOpenArtist: (MusicArtistGroup) -> Unit,
    onOpenAlbum: (MusicAlbumGroup) -> Unit,
    onOpenLibrarySection: (MusicLibrarySection) -> Unit,
    onOpenSources: () -> Unit,
    onRequestArtworkEnrich: ((MusicLibraryTrack) -> Unit)? = null,
    sources: List<MusicSourceSpec> = emptyList(),
    onOpenSource: ((MusicSourceSpec) -> Unit)? = null,
    onCancelOffline: ((MusicLibraryTrack) -> Unit)? = null,
    isOffline: Boolean = false,
    onlineEpoch: Int = 0,
    modifier: Modifier = Modifier,
    categories: List<MusicBrowseCategory> = emptyList(),
    selectedCategoryId: String? = null,
    onCategoryChange: (String?) -> Unit = {},
    geminiPicks: MusicGeminiPicksUi? = null,
    classifications: Map<MusicMessageId, com.lumiere.app.music.MusicClassification> = emptyMap(),
) {
    val s = LocalStrings.current
    var scope by remember { mutableStateOf(MusicSearchScope.All) }
    var offlineOnly by remember { mutableStateOf(false) }

    val offlineReadyIds = remember(offlineSnapshot) {
        offlineSnapshot.completedEntries.mapTo(HashSet(offlineSnapshot.completedEntries.size)) { it.stableId }
    }
    val hasAnyLibraryMusic = remember(librarySnapshot) {
        librarySnapshot.activeTrackCount > 0
    }
    val searchProfile by Accounts.activeFolder.collectAsStateWithLifecycle()
    val trimmed = query.trim()
    val largeLibrary = librarySnapshot.tracksById.size > ASYNC_SEARCH_THRESHOLD

    val category = categories.firstOrNull { it.id == selectedCategoryId }
    val categoryMode = trimmed.isEmpty() && category != null
    val searchActive = trimmed.isNotEmpty() || categoryMode
    data class Results(
        val tracks: List<MusicLibraryTrack>,
        val artists: List<MusicArtistGroup>,
        val albums: List<MusicAlbumGroup>,
    )
    fun findResults(): Results {
        val base = when {
            categoryMode -> category!!.trackIds.mapNotNull(librarySnapshot.tracksById::get)
                .filter { it.isActiveInLibrary }
            trimmed.isNotEmpty() -> queryTracks(MusicLibraryQuery(query = trimmed, searchScope = scope,
                sort = MusicLibrarySort.TitleAsc, rankByRelevance = true))
            else -> emptyList()
        }
        return Results(
            if (offlineOnly) base.filter { it.stableId in offlineReadyIds } else base,
            if (!categoryMode && trimmed.isNotEmpty() && scope in listOf(MusicSearchScope.All, MusicSearchScope.Artist))
                queryArtists(trimmed) else emptyList(),
            if (!categoryMode && trimmed.isNotEmpty() && scope in listOf(MusicSearchScope.All, MusicSearchScope.Album))
                queryAlbums(trimmed) else emptyList(),
        )
    }
    val synchronous = remember(trimmed, scope, searchProfile, librarySnapshot.catalogRevision, sources, offlineOnly, offlineReadyIds, category) {
        if (largeLibrary && searchActive) null else findResults()
    }
    var asynchronous by remember(trimmed, scope, searchProfile, librarySnapshot.catalogRevision, sources, offlineOnly, offlineReadyIds, category) {
        mutableStateOf<Results?>(null)
    }
    LaunchedEffect(largeLibrary, trimmed, scope, searchProfile, librarySnapshot.catalogRevision, sources, offlineOnly, offlineReadyIds, category) {
        if (largeLibrary && searchActive) {
            if (!categoryMode) delay(60L)
            asynchronous = withContext(Dispatchers.Default) { findResults() }
        }
    }
    val results = synchronous ?: asynchronous
    val matchingTracks = results?.tracks.orEmpty()
    val matchingArtists = results?.artists.orEmpty()
    val matchingAlbums = results?.albums.orEmpty()
    val matchingSources = remember(trimmed, scope, sources, categoryMode) {
        if (trimmed.isEmpty() || categoryMode || scope !in listOf(MusicSearchScope.All, MusicSearchScope.Source)) emptyList()
        else sources.filter { MusicMetadataNormalizer.matchesSearchQuery(trimmed, it.title, it.topicName.orEmpty()) }
    }

    val horizontalPad = if (tv) Tv.SafeH else 16.dp

    LazyColumn(
        modifier = modifier
            .fillMaxSize()
            .testTag(MUSIC_SEARCH_SCREEN_TAG),
        contentPadding = PaddingValues(start = horizontalPad, end = horizontalPad, top = 8.dp, bottom = bottomClearance),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item(key = "search_input") {
            MusicSearchBar(
                value = query,
                onValueChange = { if (selectedCategoryId != null) onCategoryChange(null); onQueryChange(it) },
                placeholder = s.musicSearchHint,
                tv = tv,
            )
        }

        item(key = "scope_chips") {
            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                val scopes = listOf(
                    MusicSearchScope.All to s.musicSearchScopeAll,
                    MusicSearchScope.Title to s.musicSearchScopeTitle,
                    MusicSearchScope.Artist to s.musicSearchScopeArtist,
                    MusicSearchScope.Album to s.musicSearchScopeAlbum,
                    MusicSearchScope.Source to s.musicSearchScopeSource,
                )
                itemsIndexed(scopes, key = { _, pair -> pair.first.name }) { index, (itemScope, label) ->
                    MusicPillAction(
                        label = label,
                        selected = scope == itemScope,
                        focusRequester = if (index == 0) firstFocus else null,
                        onClick = { scope = itemScope },
                    )
                }
                if (isOffline || offlineOnly) {
                    item(key = "search_offline_only") {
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

        if (!hasAnyLibraryMusic) {
            item(key = "search_no_library") {
                MusicEmptyCard(
                    title = s.musicHomeEmptyTitle,
                    body = s.musicHomeEmptyBody,
                    icon = TmIcons.Search,
                    actionLabel = s.musicHomeEmptyCta,
                    onAction = onOpenSources,
                )
            }
            return@LazyColumn
        }

        if (trimmed.isEmpty() && !categoryMode) {
            item(key = "search_shortcuts") {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    MusicPillAction(
                        label = s.musicLibraryAllSongs,
                        selected = false,
                        icon = TmIcons.Audio,
                        onClick = { onOpenLibrarySection(MusicLibrarySection.AllSongs) },
                    )
                    MusicPillAction(
                        label = s.musicLibraryArtists,
                        selected = false,
                        onClick = { onOpenLibrarySection(MusicLibrarySection.Artists) },
                    )
                    MusicPillAction(
                        label = s.musicLibraryAlbums,
                        selected = false,
                        onClick = { onOpenLibrarySection(MusicLibrarySection.Albums) },
                    )
                }
            }
            musicBrowseCards(categories, librarySnapshot.tracksById, artworkCache, tv) { onCategoryChange(it) }
            if (geminiPicks?.configured == true) item(key = "gemini_music_picks") {
                MusicGeminiRecommendations(geminiPicks, librarySnapshot, artworkCache, activeTrackId,
                    onPlayTracks, isOffline, onRequestArtworkEnrich)
            }
            return@LazyColumn
        }

        if (categoryMode) {
            item(key = "category_selection") {
                MusicPillAction(label = category!!.label, selected = true, icon = TmIcons.Close,
                    onClick = { onCategoryChange(null) })
            }
        }
        if (results == null) {
            item(key = "search_loading") {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp, color = Tone.accent)
                    Text(s.musicSearching, color = Tone.muted)
                }
            }
            return@LazyColumn
        }

        if (matchingTracks.isEmpty() && matchingArtists.isEmpty() && matchingAlbums.isEmpty() && matchingSources.isEmpty()) {
            item(key = "search_no_matches") {
                MusicEmptyCard(
                    title = s.musicLibraryEmptyTitle,
                    body = s.musicLibraryEmptyBody,
                    icon = TmIcons.Search,
                )
            }
            return@LazyColumn
        }

        if (matchingSources.isNotEmpty()) {
            item(key = "search_sources_header") {
                MusicSectionHeader(title = s.musicSearchScopeSource)
            }
            item(key = "search_sources_row") {
                LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    items(matchingSources.take(12), key = { "ssrc:${it.chatId}:${it.topicId}" }) { source ->
                        SearchCompactChip(
                            title = source.title,
                            subtitle = source.topicName ?: s.musicSearchScopeSource,
                            icon = TmIcons.Channel,
                            onClick = { onOpenSource?.invoke(source) },
                        )
                    }
                }
            }
        }

        if (matchingArtists.isNotEmpty()) {
            item(key = "search_artists_header") {
                MusicSectionHeader(title = s.musicLibraryArtists)
            }
            item(key = "search_artists_row") {
                LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    items(matchingArtists.take(12), key = { "sa:${it.key}" }) { artist ->
                        SearchCompactChip(
                            title = artist.displayName.ifBlank { s.musicUnknownArtist },
                            subtitle = s.musicCountSongs(count = artist.trackCount),
                            icon = TmIcons.Chats,
                            onClick = { onOpenArtist(artist) },
                        )
                    }
                }
            }
        }

        if (matchingAlbums.isNotEmpty()) {
            item(key = "search_albums_header") {
                MusicSectionHeader(title = s.musicLibraryAlbums)
            }
            item(key = "search_albums_row") {
                LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    items(matchingAlbums.take(12), key = { "sal:${it.key}" }) { album ->
                        SearchCompactChip(
                            title = album.displayName.ifBlank { s.musicUnknownAlbum },
                            subtitle = album.artistDisplayName.ifBlank { s.musicUnknownArtist },
                            icon = TmIcons.Audio,
                            onClick = { onOpenAlbum(album) },
                        )
                    }
                }
            }
        }

        if (matchingTracks.isNotEmpty()) {
            item(key = "search_tracks_header") {
                MusicSectionHeader(title = "${s.musicLibraryAllSongs} (${matchingTracks.size})")
            }
            itemsIndexed(matchingTracks, key = { _, t -> "st:${t.stableId.storageKey}" }) { index, track ->
                val currentTrack = librarySnapshot.tracksById[track.stableId] ?: track
                val entry = offlineSnapshot.entriesById[track.stableId]
                MusicTrackRow(
                    track = currentTrack,
                    analysisLabel = classifications[track.stableId]?.let { analysis ->
                        listOf(analysis.language, analysis.genre, analysis.mood, analysis.year.takeIf { it > 0 }?.toString().orEmpty(),
                            analysis.artist, analysis.album).filter { it.isNotBlank() }.distinct().joinToString(" · ")
                            .ifBlank { s.musicGeminiAnalyzedUnknown }
                    },
                    artworkCache = artworkCache,
                    isCurrent = track.stableId == activeTrackId,
                    offlineEntry = entry,
                    onPlay = { onPlayTracks(matchingTracks, index) },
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

@Composable
private fun SearchCompactChip(
    title: String,
    subtitle: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val shape = RoundedCornerShape(Corner.Medium)
    val bg = if (focused) Tone.focusFill else Tone.surface
    val fg = if (focused) Tone.onFocusFill else Tone.text
    val sub = if (focused) Tone.onFocusFill.copy(alpha = 0.8f) else Tone.muted

    Row(
        modifier = Modifier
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
    ) {
        Icon(icon, contentDescription = null, tint = if (focused) fg else Tone.accent, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(10.dp))
        Column {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
                color = fg,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.labelSmall,
                color = sub,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
