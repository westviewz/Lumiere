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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.lumiere.app.data.Accounts
import com.lumiere.app.data.AppMode
import com.lumiere.app.data.ChatFolderSummary
import com.lumiere.app.data.ChatSummary
import com.lumiere.app.data.ChatSync
import com.lumiere.app.data.FolderMembership
import com.lumiere.app.data.NetworkMonitor
import com.lumiere.app.data.NetworkStatus
import com.lumiere.app.data.SettingsStore
import com.lumiere.app.data.Td
import com.lumiere.app.music.DiscoveredMusicTrack
import com.lumiere.app.music.MusicAlbumGroup
import com.lumiere.app.music.MusicArtistGroup
import com.lumiere.app.music.MusicArtworkCache
import com.lumiere.app.music.MusicChatAudioPage
import com.lumiere.app.music.MusicDownloadStage
import com.lumiere.app.music.MusicLibraryQuery
import com.lumiere.app.music.MusicLibraryRepository
import com.lumiere.app.music.MusicLibrarySort
import com.lumiere.app.music.MusicLibraryStore
import com.lumiere.app.music.MusicLibraryTrack
import com.lumiere.app.music.MusicLyricsDocument
import com.lumiere.app.music.MusicMessageId
import com.lumiere.app.music.MusicMessageResolution
import com.lumiere.app.music.MusicMetadataNormalizer
import com.lumiere.app.music.MusicOfflineEntry
import com.lumiere.app.music.MusicOfflineStore
import com.lumiere.app.music.MusicPlaybackPhase
import com.lumiere.app.music.MusicPlaylist
import com.lumiere.app.music.MusicQueueItem
import com.lumiere.app.music.MusicQueueState
import com.lumiere.app.music.MusicSearchScope
import com.lumiere.app.music.MusicSourceKey
import com.lumiere.app.music.MusicSourceSpec
import com.lumiere.app.music.MusicSourcesStore
import com.lumiere.app.music.MusicTopicSummary
import com.lumiere.app.music.MusicTrackAvailability
import com.lumiere.app.music.TrackLyricsOutcome
import com.lumiere.app.player.MusicRuntime
import com.lumiere.app.ui.browse.AppModeController
import com.lumiere.app.ui.browse.BRAND_TOP
import com.lumiere.app.ui.browse.PHONE_ACCOUNT_CLEARANCE
import com.lumiere.app.ui.browse.PhoneBrandModeHeader
import com.lumiere.app.ui.browse.TouchPage
import com.lumiere.app.ui.browse.TouchPageSpec
import com.lumiere.app.ui.components.PhoneSheet
import com.lumiere.app.ui.components.TmButton
import com.lumiere.app.ui.components.TmSecondaryButton
import com.lumiere.app.ui.components.rememberToast
import com.lumiere.app.ui.settings.rememberSaveLogs
import com.lumiere.app.ui.i18n.LocalStrings
import com.lumiere.app.ui.icons.TmIcons
import com.lumiere.app.ui.nav.BackHandler
import com.lumiere.app.ui.theme.Corner
import com.lumiere.app.ui.theme.Floating
import com.lumiere.app.ui.theme.FloatingTone
import com.lumiere.app.ui.theme.Tone
import com.lumiere.app.ui.theme.Tv
import com.lumiere.app.ui.theme.floatingBorder
import com.lumiere.app.ui.theme.focusRing
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap

const val MUSIC_ROOT_TAG = "music-root-placeholder"

/**
 * Root shell for Lumiere Music Mode (Phone, Tablet, Android TV).
 * Hosts independent tab and detail navigation, background discovery/artwork actions, offline
 * downloads, and live playback controls while keeping Video Mode state and routes isolated.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun MusicRootScreen(
    controller: AppModeController,
    tv: Boolean,
    tvHasReturnedToMode: Boolean = false,
    nav: MusicNavState = rememberMusicNavState(),
    onOpenGeneralSettings: () -> Unit = {},
    onBackToVideo: () -> Unit = { controller.onSelect(AppMode.Video) },
) {
    val context = LocalContext.current
    val appContext = remember(context) { context.applicationContext }
    val scope = rememberCoroutineScope()
    val toast = rememberToast()
    val onSaveLogs = rememberSaveLogs(say = { msg -> toast(msg) })

    val settingsStore = remember(appContext) { SettingsStore(appContext) }
    val libraryRepo = remember(appContext) { MusicRuntime.libraryRepository(appContext) }
    val discoveryRepo = remember(appContext) { MusicRuntime.discoveryRepository(appContext) }
    val sourcesStore = remember(appContext) { MusicRuntime.sourcesStore(appContext) }
    val offlineStore = remember(appContext) { MusicRuntime.offlineStore(appContext) }
    val offlineManager = remember(appContext) { MusicRuntime.offlineManager(appContext) }
    val playbackController = remember(appContext) { MusicRuntime.playbackController(appContext) }
    val artworkCache = remember(appContext) { MusicRuntime.artworkCache(appContext) }
    val artworkCoordinator = remember(appContext) { MusicRuntime.artworkCoordinator(appContext) }
    val lyricsCoordinator = remember(appContext) { MusicRuntime.lyricsCoordinator(appContext) }
    val storageDestination = remember(appContext) { MusicRuntime.storageDestination(appContext) }

    val librarySnapshot by libraryRepo.observedLibraryState.collectAsStateWithLifecycle()
    val sourcesSnapshot by sourcesStore.state.collectAsStateWithLifecycle()
    LaunchedEffect(libraryRepo, librarySnapshot.catalogRevision, sourcesSnapshot.sources) {
        withContext(Dispatchers.Default) { libraryRepo.prepareSearch() }
    }
    val offlineSnapshot by offlineStore.state.collectAsStateWithLifecycle()
    val playbackState by playbackController.state.collectAsStateWithLifecycle()
    val activeFolder by Accounts.activeFolder.collectAsStateWithLifecycle()
    val networkStatus by NetworkMonitor.status.collectAsStateWithLifecycle()
    val telegramConnected by Td.connected.collectAsStateWithLifecycle()
    val folders by Td.folders.collectAsStateWithLifecycle()
    val autoSync by settingsStore.musicAutoSync.collectAsStateWithLifecycle(initialValue = true)
    val cloudSyncEnabled by settingsStore.musicCloudSync.collectAsStateWithLifecycle(initialValue = false)
    val lookupArtwork by settingsStore.musicLookupArtwork.collectAsStateWithLifecycle(initialValue = true)
    val lookupLyrics by settingsStore.musicLookupLyrics.collectAsStateWithLifecycle(initialValue = true)
    val wifiOnlyDownloads by settingsStore.wifiOnlyDownloads.collectAsStateWithLifecycle(initialValue = false)

    val artworkSemaphore = remember { Semaphore(2) }
    val inFlightArtwork = remember(activeFolder) { ConcurrentHashMap.newKeySet<MusicMessageId>() }

    val scanUiState by MusicRuntime.scanState.collectAsStateWithLifecycle()
    var chatSync by remember(activeFolder) { mutableStateOf(ChatSync(emptyList())) }
    var folderMembership by remember(activeFolder) { mutableStateOf(FolderMembership()) }
    var isLoadingChats by remember(activeFolder) { mutableStateOf(false) }
    var freeBytes by remember(activeFolder) { mutableStateOf<Long?>(null) }
    var isRetryingConnection by remember { mutableStateOf(false) }
    var offlineRetryFeedback by remember { mutableStateOf<String?>(null) }
    var onlineEpoch by remember(activeFolder) { mutableIntStateOf(0) }
    val attemptedArtworkInEpoch = remember(activeFolder, onlineEpoch) { ConcurrentHashMap.newKeySet<MusicMessageId>() }
    var sawOfflineOrDisconnected by remember(activeFolder) { mutableStateOf(false) }
    LaunchedEffect(activeFolder, offlineSnapshot.entries.size) {
        freeBytes = withContext(Dispatchers.IO) {
            runCatching { storageDestination.freeBytes() }.getOrNull()
        }
    }
    val storageLabel = remember(activeFolder) {
        runCatching { storageDestination.destinationLabel() }.getOrNull()
    }
    val s = LocalStrings.current

    val hostOffline = com.lumiere.app.ui.browse.LocalOfflineHome.current.offline
    val settledDirectOffline = com.lumiere.app.ui.browse.rememberSettledOffline(
        networkStatus == NetworkStatus.Offline && !telegramConnected,
    )
    val isOffline = hostOffline || settledDirectOffline
    val isConnectedOnline = networkStatus != NetworkStatus.Offline && telegramConnected
    val organization = rememberMusicOrganization(librarySnapshot, isConnectedOnline)
    val geminiPicks = rememberMusicGeminiPicks(librarySnapshot, nav.currentDestination == MusicDestination.Settings, organization.classifications)
    val cloudOwner = remember(activeFolder) { Accounts.stamp }
    var cloudRunning by remember(cloudOwner) { mutableStateOf(false) }
    var cloudLastAt by remember(cloudOwner) { mutableStateOf(0L) }
    var cloudFailed by remember(cloudOwner) { mutableStateOf(false) }
    var cloudRequest by remember(cloudOwner) { mutableIntStateOf(0) }
    LaunchedEffect(cloudOwner, cloudSyncEnabled, isConnectedOnline, cloudRequest) {
        if (!cloudSyncEnabled || !isConnectedOnline || cloudOwner != Accounts.stamp || !settingsStore.musicCloudSyncNow()) return@LaunchedEffect
        while (true) {
            val synced = try {
                cloudRunning = true
                MusicRuntime.cloudSync(appContext).sync(cloudOwner)
            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (_: Exception) { false }
            finally { cloudRunning = false }
            if (cloudOwner == Accounts.stamp) {
                cloudFailed = !synced
                if (synced) cloudLastAt = System.currentTimeMillis()
            }
            kotlinx.coroutines.delay(3 * 60_000L)
        }
    }
    val cloudSyncUi = MusicCloudSyncUi(cloudSyncEnabled, cloudRunning, cloudFailed, cloudLastAt > 0,
        onToggle = { enabled -> scope.launch(com.lumiere.app.data.AccountOwner(cloudOwner)) { settingsStore.setMusicCloudSync(enabled) } },
        onSync = { if (!cloudRunning) cloudRequest++ })
    val enabledSourceKeys = sourcesSnapshot.sources.filter { it.enabled }.map { it.key }
    LaunchedEffect(activeFolder, autoSync, isConnectedOnline, enabledSourceKeys, sourcesSnapshot.manualTracks) {
        if (!autoSync || !isConnectedOnline || enabledSourceKeys.isEmpty() && sourcesSnapshot.manualTracks.isEmpty()) return@LaunchedEffect
        while (true) {
            val due = withContext(Dispatchers.IO) {
                val current = sourcesStore.currentSnapshot()
                val now = System.currentTimeMillis()
                current.manualTracks.any { it !in libraryRepo.observedLibraryState.value.tracksById } || current.sources.any { source ->
                    if (!source.enabled) false else {
                        val cursor = current.cursors[source.key]
                        cursor == null || !cursor.allDone || now - cursor.lastScannedAtMs >= 15 * 60_000L
                    }
                }
            }
            if (due && !MusicRuntime.scanState.value.isScanning) MusicRuntime.startScanAllSources(appContext)
            kotlinx.coroutines.delay(15 * 60_000L)
        }
    }

    val isScanning = scanUiState.isScanning
    val scanStatusLabel = if (scanUiState.isScanning) {
        val fallbackTitle = scanUiState.activeSourceKey?.let { key ->
            sourcesSnapshot.sources.firstOrNull { it.key == key }?.title
        } ?: s.musicNavSources
        s.musicSourcesScanning(
            title = scanUiState.sourceTitle ?: fallbackTitle,
            pages = scanUiState.pagesScanned,
            found = scanUiState.discoveredCount,
        )
    } else {
        null
    }

    fun refreshChats(forceNetwork: Boolean) {
        scope.launch {
            isLoadingChats = true
            try {
                val (loadedChats, loadedMembership) = withContext(Dispatchers.IO) {
                    discoveryRepo.availableChats(refreshFromNetwork = forceNetwork) to
                        discoveryRepo.folderMembership()
                }
                chatSync = loadedChats
                folderMembership = loadedMembership
            } finally {
                isLoadingChats = false
            }
        }
    }

    LaunchedEffect(isConnectedOnline, activeFolder) {
            if (!isConnectedOnline) {
            sawOfflineOrDisconnected = true
            inFlightArtwork.clear()
        } else {
            isRetryingConnection = false
            offlineRetryFeedback = null
            if (sawOfflineOrDisconnected) {
                sawOfflineOrDisconnected = false
                inFlightArtwork.clear()
                onlineEpoch++
                if (nav.currentDestination is MusicDestination.Sources && chatSync.chats.isEmpty()) {
                    refreshChats(forceNetwork = false)
                }
                if (lookupArtwork) {
                    scope.launch(Dispatchers.IO) {
                        runCatching { artworkCoordinator.enrichMissingTracks(limit = 30) }
                    }
                }
            }
        }
    }

    val scanAllSources: () -> Unit = {
        MusicRuntime.startScanAllSources(appContext)
    }

    LaunchedEffect(activeFolder, sourcesSnapshot.sources) {
        withContext(Dispatchers.IO) { libraryRepo.reconcileDisabledSources() }
    }

    LaunchedEffect(nav.currentDestination, activeFolder) {
        if (nav.currentDestination is MusicDestination.Sources && chatSync.chats.isEmpty()) {
            refreshChats(forceNetwork = false)
        }
    }

    if (!tv) {
        TouchPage(
            TouchPageSpec(
                current = null,
                hidden = nav.currentDestination != null,
                showBar = false,
                refresh = if (nav.tab == MusicTab.Home && nav.currentDestination == null) scanAllSources else null,
            ),
        )
    }

    MusicRootContent(
        controller = controller,
        tv = tv,
        tvHasReturnedToMode = tvHasReturnedToMode,
        nav = nav,
        librarySnapshot = librarySnapshot,
        recentlyPlayed = librarySnapshot.cachedRecentlyPlayed.orEmpty(),
        recentlyAdded = librarySnapshot.cachedRecentlyAdded.orEmpty(),
        sourcesSnapshot = sourcesSnapshot,
        offlineSnapshot = offlineSnapshot,
        playbackState = playbackState,
        artworkCache = artworkCache,
        storageLabel = storageLabel,
        freeBytes = freeBytes,
        isScanning = isScanning,
        scanStatusLabel = scanStatusLabel,
        onPlayTracks = { tracks, index ->
            scope.launch {
                val items = if (tracks.size > 200) {
                    withContext(Dispatchers.Default) { tracks.map { MusicQueueItem.fromLibraryTrack(it) } }
                } else {
                    tracks.map { MusicQueueItem.fromLibraryTrack(it) }
                }
                playbackController.playTracks(items, startIndex = index, playWhenReady = true)
            }
        },
        onShuffleTracks = { tracks ->
            if (tracks.isEmpty()) return@MusicRootContent
            scope.launch {
                val items = if (tracks.size > 200) {
                    withContext(Dispatchers.Default) { tracks.map { MusicQueueItem.fromLibraryTrack(it) } }
                } else {
                    tracks.map { MusicQueueItem.fromLibraryTrack(it) }
                }
                playbackController.setShuffleEnabled(true)
                playbackController.playTracks(items, startIndex = 0, playWhenReady = true)
            }
        },
        onPlayOfflineTracks = { entries, index ->
            val items = entries.map { entry ->
                val lib = librarySnapshot.tracksById[entry.stableId]
                if (lib != null) {
                    MusicQueueItem.fromLibraryTrack(lib)
                } else {
                    MusicQueueItem(
                        stableId = entry.stableId,
                        title = entry.title,
                        artist = entry.artist,
                        album = entry.album,
                        durationSec = entry.durationSec,
                        mimeType = entry.mimeType,
                        cachedFileId = entry.cachedFileId,
                    )
                }
            }
            scope.launch { playbackController.playTracks(items, startIndex = index, playWhenReady = true) }
        },
        onPlayNext = { track ->
            scope.launch { playbackController.playNext(MusicQueueItem.fromLibraryTrack(track)) }
        },
        onAddToQueue = { track ->
            scope.launch { playbackController.enqueue(listOf(MusicQueueItem.fromLibraryTrack(track))) }
        },
        onAddTrackToPlaylist = { playlistId, trackId ->
            scope.launch(Dispatchers.IO) { libraryRepo.addTrackToPlaylist(playlistId, trackId) }
        },
        onCreatePlaylistWithTrack = { name, trackId ->
            scope.launch(Dispatchers.IO) { libraryRepo.createPlaylist(name, listOf(trackId)) }
        },
        onToggleOffline = { track ->
            val existing = offlineSnapshot.entriesById[track.stableId]
            scope.launch {
                when {
                    existing?.isOfflineReady == true -> offlineManager.removeOffline(track.stableId)
                    existing?.stage?.isActiveTransfer == true -> offlineManager.cancel(track.stableId)
                    else -> offlineManager.enqueueDownload(track)
                }
                freeBytes = runCatching { storageDestination.freeBytes() }.getOrNull()
            }
        },
        onPauseOffline = { id -> scope.launch { offlineManager.pause(id) } },
        onResumeOrRetryOffline = { id -> scope.launch { offlineManager.retryOrResume(id) } },
        onCancelOffline = { id -> scope.launch { offlineManager.cancel(id) } },
        onCancelAllOffline = { MusicRuntime.cancelAllOfflineDownloads(appContext) },
        onRemoveOffline = { id ->
            scope.launch {
                offlineManager.removeOffline(id)
                freeBytes = withContext(Dispatchers.IO) {
                    runCatching { storageDestination.freeBytes() }.getOrNull()
                }
            }
        },
        onTogglePlayPause = { scope.launch { playbackController.togglePlayPause() } },
        onSkipNext = { scope.launch { playbackController.skipToNext() } },
        onScanSourcesNow = scanAllSources,
        onCancelScan = { MusicRuntime.cancelScan() },
        onRequestArtworkEnrich = { track ->
            if (NetworkMonitor.status.value != NetworkStatus.Offline &&
                Td.connected.value &&
                (track.thumbnailFileId > 0 || track.lastVerifiedAtMs <= 0L || lookupArtwork) &&
                attemptedArtworkInEpoch.add(track.stableId) &&
                inFlightArtwork.add(track.stableId)
            ) {
                scope.launch(Dispatchers.IO) {
                    try {
                        artworkSemaphore.withPermit {
                            if (track.thumbnailFileId > 0 || track.lastVerifiedAtMs <= 0L) {
                                runCatching { libraryRepo.verifyTrack(track.stableId) }
                            }
                            if (lookupArtwork && track.artworkCacheKey.isBlank()) {
                                artworkCoordinator.enrichTrack(track.stableId)
                            }
                        }
                    } finally {
                        inFlightArtwork.remove(track.stableId)
                    }
                }
            }
        },
        isOffline = isOffline,
        isRetryingConnection = isRetryingConnection,
        offlineRetryFeedback = offlineRetryFeedback,
        onlineEpoch = onlineEpoch,
        onRetryConnection = {
            if (!isRetryingConnection) {
                isRetryingConnection = true
                offlineRetryFeedback = s.musicOfflineChecking
                scope.launch {
                    try {
                        NetworkMonitor.recheck(appContext)
                        withContext(Dispatchers.IO) { Td.retryConnecting() }
                        kotlinx.coroutines.delay(1_500L)
                        offlineRetryFeedback = if (NetworkMonitor.status.value == NetworkStatus.Offline && !Td.connected.value) {
                            s.musicOfflineStillOffline
                        } else {
                            null
                        }
                    } finally {
                        isRetryingConnection = false
                    }
                }
            }
        },
        queryTracks = { query -> libraryRepo.tracks(query) },
        queryArtists = { query -> libraryRepo.artists(query) },
        queryAlbums = { query -> libraryRepo.albums(query) },
        tracksForArtist = { artistKey -> libraryRepo.tracksByArtist(artistKey) },
        albumsForArtist = { artistKey -> libraryRepo.albums(artistKey = artistKey) },
        tracksForAlbum = { albumKey -> libraryRepo.tracksByAlbum(albumKey) },
        tracksForSource = { chatId, topicId ->
            libraryRepo.tracks(
                MusicLibraryQuery(
                    sourceKey = if (topicId != 0) MusicSourceKey(chatId, topicId) else null,
                    chatId = if (topicId == 0) chatId else null,
                    sort = MusicLibrarySort.RecentlyAdded,
                ),
            )
        },
        playlistTracks = { playlistId -> libraryRepo.playlistTracks(playlistId) },
        onCreatePlaylist = { name -> scope.launch(Dispatchers.IO) { libraryRepo.createPlaylist(name) } },
        onRenamePlaylist = { id, newName -> scope.launch(Dispatchers.IO) { libraryRepo.renamePlaylist(id, newName) } },
        onDeletePlaylist = { id -> scope.launch(Dispatchers.IO) { libraryRepo.deletePlaylist(id) } },
        onMovePlaylistTrack = { plId, from, to -> scope.launch(Dispatchers.IO) { libraryRepo.movePlaylistTrack(plId, from, to) } },
        onRemovePlaylistTrack = { plId, trackId -> scope.launch(Dispatchers.IO) { libraryRepo.removeTrackFromPlaylist(plId, trackId) } },
        chatSync = chatSync,
        folders = folders,
        folderMembership = folderMembership,
        isLoadingChats = isLoadingChats,
        onRefreshChats = { refreshChats(forceNetwork = true) },
        onScanSource = { key -> MusicRuntime.startScanSource(appContext, key, forceFullRescan = false) },
        onFullRescanSource = { key -> MusicRuntime.startScanSource(appContext, key, forceFullRescan = true) },
        onSetSourceEnabled = { key, enabled ->
            scope.launch(Dispatchers.IO) { libraryRepo.setSourceEnabled(key, enabled) }
        },
        onRemoveSource = { key ->
            scope.launch(Dispatchers.IO) { libraryRepo.removeSource(key) }
        },
        onSelectChatSource = { chat, topic ->
            scope.launch(Dispatchers.IO) { discoveryRepo.selectSource(chat, topic) }
        },
        onLoadTopics = { chatId -> discoveryRepo.chatTopics(chatId) },
        onAddManualTrack = { chatId, messageId -> libraryRepo.addManualTrack(chatId, messageId) },
        onRemoveManualTrack = { id -> libraryRepo.removeManualTrack(id) },
        onPeekChatAudioPage = { chatId, topicId, audioCursor, docCursor, query ->
            discoveryRepo.peekChatAudioPage(
                chatId = chatId,
                topicId = topicId,
                audioFromMessageId = audioCursor,
                documentFromMessageId = docCursor,
                query = query,
            )
        },
        lyricsPositionFlow = playbackController.lyricsSyncPositionMs,
        onSeekTo = { positionMs -> scope.launch { playbackController.seekTo(positionMs) } },
        onSkipPrevious = { scope.launch { playbackController.skipToPrevious() } },
        onToggleShuffle = {
            scope.launch { playbackController.setShuffleEnabled(!playbackState.shuffleEnabled) }
        },
        onCycleRepeatMode = { scope.launch { playbackController.cycleRepeatMode() } },
        onJumpQueueIndex = { index -> scope.launch { playbackController.jumpToIndex(index, playWhenReady = true) } },
        onMoveQueueItem = { from, to -> scope.launch { playbackController.moveItem(from, to) } },
        onRemoveQueueIndex = { index -> scope.launch { playbackController.removeAt(index) } },
        onClearQueue = { scope.launch { playbackController.clear() } },
        onRetryPlayback = {
            scope.launch {
                val idx = playbackState.currentIndex
                if (idx in playbackState.items.indices) {
                    playbackController.jumpToIndex(idx, playWhenReady = true)
                } else {
                    playbackController.play()
                }
            }
        },
        onLoadLyrics = { track, forceRefresh ->
            lyricsCoordinator.lyricsForTrack(
                track = track,
                forceRefresh = forceRefresh,
                allowRemoteLookup = lookupLyrics || forceRefresh,
            )
        },
        lookupArtwork = lookupArtwork,
        lookupLyrics = lookupLyrics,
        wifiOnlyDownloads = wifiOnlyDownloads,
        onToggleLookupArtwork = { enabled ->
            scope.launch { settingsStore.setMusicLookupArtwork(enabled) }
        },
        onToggleLookupLyrics = { enabled ->
            scope.launch { settingsStore.setMusicLookupLyrics(enabled) }
        },
        onToggleWifiOnly = { enabled ->
            scope.launch { settingsStore.setWifiOnlyDownloads(enabled) }
        },
        autoSync = autoSync,
        onToggleAutoSync = { enabled -> scope.launch { settingsStore.setMusicAutoSync(enabled) } },
        organization = organization,
        cloudSyncUi = cloudSyncUi,
        onClearMetadataCaches = { owner ->
            withContext(Dispatchers.IO) {
                if (owner == Accounts.stamp) MusicRuntime.clearMetadataCaches(appContext, owner)
            }
            if (owner == Accounts.stamp) { attemptedArtworkInEpoch.clear(); onlineEpoch++ }
        },
        onOpenGeneralSettings = onOpenGeneralSettings,
        onSaveLogs = onSaveLogs,
        geminiPicks = geminiPicks,
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun MusicRootContent(
    controller: AppModeController,
    tv: Boolean,
    tvHasReturnedToMode: Boolean,
    nav: MusicNavState,
    librarySnapshot: MusicLibraryStore.Snapshot,
    recentlyPlayed: List<MusicLibraryTrack>,
    recentlyAdded: List<MusicLibraryTrack>,
    sourcesSnapshot: MusicSourcesStore.Snapshot,
    offlineSnapshot: MusicOfflineStore.Snapshot,
    playbackState: MusicQueueState,
    artworkCache: MusicArtworkCache?,
    storageLabel: String?,
    freeBytes: Long?,
    isScanning: Boolean,
    scanStatusLabel: String?,
    onPlayTracks: (List<MusicLibraryTrack>, Int) -> Unit,
    onShuffleTracks: (List<MusicLibraryTrack>) -> Unit,
    onPlayOfflineTracks: (List<MusicOfflineEntry>, Int) -> Unit,
    onPlayNext: (MusicLibraryTrack) -> Unit,
    onAddToQueue: (MusicLibraryTrack) -> Unit,
    onAddTrackToPlaylist: (String, MusicMessageId) -> Unit,
    onCreatePlaylistWithTrack: (String, MusicMessageId) -> Unit,
    onToggleOffline: (MusicLibraryTrack) -> Unit,
    onPauseOffline: (MusicMessageId) -> Unit,
    onResumeOrRetryOffline: (MusicMessageId) -> Unit,
    onCancelOffline: (MusicMessageId) -> Unit,
    onRemoveOffline: (MusicMessageId) -> Unit,
    onTogglePlayPause: () -> Unit,
    onSkipNext: () -> Unit,
    onScanSourcesNow: () -> Unit,
    onRequestArtworkEnrich: (MusicLibraryTrack) -> Unit,
    modifier: Modifier = Modifier,
    onCancelAllOffline: () -> Unit = {},
    onCancelScan: () -> Unit = {},
    onFullRescanSource: ((MusicSourceKey) -> Unit)? = null,
    isOffline: Boolean = false,
    isRetryingConnection: Boolean = false,
    offlineRetryFeedback: String? = null,
    onlineEpoch: Int = 0,
    onRetryConnection: () -> Unit = {},
    queryTracks: (MusicLibraryQuery) -> List<MusicLibraryTrack> = { query ->
        snapshotTracksByQuery(librarySnapshot, query)
    },
    queryArtists: (String) -> List<MusicArtistGroup> = { q ->
        snapshotArtistsByQuery(librarySnapshot, q)
    },
    queryAlbums: (String) -> List<MusicAlbumGroup> = { q ->
        snapshotAlbumsByQuery(librarySnapshot, q)
    },
    tracksForArtist: (String) -> List<MusicLibraryTrack> = { key ->
        val pregrouped = librarySnapshot.artists.firstOrNull { it.key == key }?.trackIds
        if (pregrouped != null) {
            pregrouped.mapNotNull { id ->
                librarySnapshot.tracksById[id]?.takeIf { it.availability == MusicTrackAvailability.Available }
            }
        } else {
            librarySnapshot.tracksById.values.filter {
                it.availability == MusicTrackAvailability.Available && it.artistKey == key
            }
        }
    },
    albumsForArtist: (String) -> List<MusicAlbumGroup> = { key ->
        librarySnapshot.albums.filter { it.artistKey == key }
    },
    tracksForAlbum: (String) -> List<MusicLibraryTrack> = { key ->
        val pregrouped = librarySnapshot.albums.firstOrNull { it.key == key }?.trackIds
        if (pregrouped != null) {
            pregrouped.mapNotNull { id ->
                librarySnapshot.tracksById[id]?.takeIf { it.availability == MusicTrackAvailability.Available }
            }
        } else {
            librarySnapshot.tracksById.values
                .filter { it.availability == MusicTrackAvailability.Available && it.albumKey == key }
                .sortedWith(compareBy({ it.discNumber }, { it.trackNumber }, { it.title }))
        }
    },
    tracksForSource: (Long, Int) -> List<MusicLibraryTrack> = { chatId, topicId ->
        librarySnapshot.tracksById.values
            .filter {
                it.availability == MusicTrackAvailability.Available &&
                    if (topicId != 0) MusicSourceKey(chatId, topicId) in it.sourceKeys else it.chatId == chatId
            }
            .sortedByDescending { it.addedAtMs }
    },
    playlistTracks: (String) -> List<MusicLibraryTrack> = { id ->
        librarySnapshot.playlists.firstOrNull { it.id == id }
            ?.trackIds
            ?.mapNotNull { librarySnapshot.tracksById[it] }
            .orEmpty()
    },
    onCreatePlaylist: (String) -> Unit = {},
    onRenamePlaylist: (String, String) -> Unit = { _, _ -> },
    onDeletePlaylist: (String) -> Unit = {},
    onMovePlaylistTrack: (String, Int, Int) -> Unit = { _, _, _ -> },
    onRemovePlaylistTrack: (String, MusicMessageId) -> Unit = { _, _ -> },
    chatSync: ChatSync = ChatSync(emptyList()),
    folders: List<ChatFolderSummary> = emptyList(),
    folderMembership: FolderMembership = FolderMembership(),
    isLoadingChats: Boolean = false,
    onRefreshChats: () -> Unit = {},
    onScanSource: (MusicSourceKey) -> Unit = {},
    onSetSourceEnabled: (MusicSourceKey, Boolean) -> Unit = { _, _ -> },
    onRemoveSource: (MusicSourceKey) -> Unit = {},
    onSelectChatSource: (ChatSummary, MusicTopicSummary?) -> Unit = { _, _ -> },
    onLoadTopics: suspend (Long) -> List<MusicTopicSummary> = { emptyList() },
    onAddManualTrack: suspend (Long, Long) -> MusicMessageResolution = { _, _ -> MusicMessageResolution.NotMusic },
    onRemoveManualTrack: suspend (MusicMessageId) -> Unit = {},
    onPeekChatAudioPage: suspend (Long, Int, Long, Long, String) -> MusicChatAudioPage = { _, _, _, _, _ -> MusicChatAudioPage(emptyList()) },
    lyricsPositionFlow: StateFlow<Long> = MutableStateFlow(playbackState.positionMs),
    onSeekTo: (Long) -> Unit = {},
    onSkipPrevious: () -> Unit = {},
    onToggleShuffle: () -> Unit = {},
    onCycleRepeatMode: () -> Unit = {},
    onJumpQueueIndex: (Int) -> Unit = {},
    onMoveQueueItem: (Int, Int) -> Unit = { _, _ -> },
    onRemoveQueueIndex: (Int) -> Unit = {},
    onClearQueue: () -> Unit = {},
    onRetryPlayback: () -> Unit = {},
    onLoadLyrics: suspend (MusicLibraryTrack, Boolean) -> TrackLyricsOutcome = { _, _ -> TrackLyricsOutcome.NotFound },
    lookupArtwork: Boolean = true,
    lookupLyrics: Boolean = true,
    wifiOnlyDownloads: Boolean = false,
    onToggleLookupArtwork: (Boolean) -> Unit = {},
    onToggleLookupLyrics: (Boolean) -> Unit = {},
    onToggleWifiOnly: (Boolean) -> Unit = {},
    onClearMetadataCaches: suspend (com.lumiere.app.data.AccountStamp) -> Unit = {},
    autoSync: Boolean = true,
    onToggleAutoSync: (Boolean) -> Unit = {},
    organization: MusicOrganizationUi = MusicOrganizationUi(),
    cloudSyncUi: MusicCloudSyncUi = MusicCloudSyncUi(),
    onOpenGeneralSettings: () -> Unit = {},
    onSaveLogs: (() -> Unit)? = null,
    geminiPicks: MusicGeminiPicksUi? = null,
) {
    val s = LocalStrings.current
    val browseProfile by Accounts.activeFolder.collectAsStateWithLifecycle()
    var browseCategories by remember(browseProfile) { mutableStateOf<List<com.lumiere.app.music.MusicBrowseCategory>>(emptyList()) }
    LaunchedEffect(browseProfile, librarySnapshot.catalogRevision, sourcesSnapshot.sources, organization.classifications, s.musicGeminiAnalyzedSongs) {
        browseCategories = withContext(Dispatchers.Default) {
            val job = currentCoroutineContext()
            val categories = com.lumiere.app.music.MusicBrowseCategories.build(librarySnapshot.tracksById.values, sourcesSnapshot.sources, organization.classifications) {
                job.ensureActive()
            }
            val years = categories.filter { it.id.startsWith("year:") }
            val languagesAndGenres = categories.filter { !it.id.startsWith("year:") && it.id != "language:other" }
            val analyzed = organization.classifications.keys.filter { librarySnapshot.tracksById[it]?.isActiveInLibrary == true }
            val analysisCategory = if (analyzed.isEmpty()) emptyList() else listOf(com.lumiere.app.music.MusicBrowseCategory(
                GEMINI_ANALYZED_CATEGORY, s.musicGeminiAnalyzedSongs, analyzed))
            analysisCategory + years.take(2) + languagesAndGenres + years.drop(2) + categories.filter { it.id == "language:other" }
        }
    }
    val contentFocus = remember { FocusRequester() }
    val tvStripFocus = remember { FocusRequester() }
    var playlistPickerTarget by remember { mutableStateOf<MusicPlaylistPickerTarget?>(null) }

    LaunchedEffect(tv, tvHasReturnedToMode) {
        if (tv && !tvHasReturnedToMode) {
            runCatching { tvStripFocus.requestFocus() }
        }
    }

    BackHandler(enabled = nav.canGoBack) {
        nav.popBack()
    }

    val statusTop = with(LocalDensity.current) {
        WindowInsets.statusBarsIgnoringVisibility.getTop(this).toDp()
    }
    val navBarBottom = with(LocalDensity.current) {
        WindowInsets.navigationBars.getBottom(this).toDp()
    }
    val activeOfflineCount = remember(offlineSnapshot) {
        offlineSnapshot.entries.count { it.stage.isActiveTransfer }
    }
    val hasMiniBar = playbackState.activeTrack != null &&
        (playbackState.phase != MusicPlaybackPhase.Idle || playbackState.playWhenReady)
    val showPhoneBottomBar = !tv && !nav.isFullPlayerSurface
    val bottomClearance = when {
        showPhoneBottomBar && hasMiniBar -> navBarBottom + 184.dp
        showPhoneBottomBar -> navBarBottom + 104.dp
        tv && hasMiniBar -> 96.dp
        else -> 24.dp
    }
    val activeMetaTrack = remember(playbackState.activeTrack?.stableId, librarySnapshot) {
        playbackState.activeTrack?.let { librarySnapshot.tracksById[it.stableId] }
    }
    val lyricsTrack = activeMetaTrack ?: playbackState.activeTrack?.toFallbackLibraryTrack()
    val lyricsQuery = lyricsTrack?.let { com.lumiere.app.music.LyricsLookupQuery.fromTrack(it) }
    val playerVisible = nav.currentDestination == MusicDestination.NowPlaying
    var inlineLyrics by remember(browseProfile, lyricsTrack?.stableId, lyricsQuery) {
        mutableStateOf<MusicLyricsDocument?>(null)
    }
    LaunchedEffect(browseProfile, lyricsTrack?.stableId, lyricsQuery, playerVisible, lookupLyrics) {
        if (!playerVisible || lyricsTrack == null || inlineLyrics != null) return@LaunchedEffect
        val outcome = try {
            onLoadLyrics(lyricsTrack, false)
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            TrackLyricsOutcome.NotFound
        }
        inlineLyrics = (outcome as? TrackLyricsOutcome.Available)?.document
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(Tone.background)
            .testTag(MUSIC_ROOT_TAG),
    ) {
        Column(Modifier.fillMaxSize()) {
            val dest = nav.currentDestination
            if (!tv) {
                if (dest == null) {
                    PhoneBrandModeHeader(
                        modifier = Modifier
                            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
                            .padding(start = 16.dp, top = statusTop + BRAND_TOP, bottom = 4.dp),
                        onArt = false,
                        controller = controller,
                    )
                } else if (!nav.isFullPlayerSurface) {
                    val headerTitle = when (dest) {
                        MusicDestination.Sources -> s.musicSourcesTitle
                        MusicDestination.Settings -> s.musicSettingsTitle
                        is MusicDestination.ArtistDetail -> dest.displayName
                        is MusicDestination.AlbumDetail -> dest.displayName
                        is MusicDestination.PlaylistDetail -> librarySnapshot.playlists.firstOrNull { it.id == dest.playlistId }?.name
                            ?: s.musicLibraryPlaylists
                        is MusicDestination.SourceDetail -> dest.displayName
                        is MusicDestination.ManualAddInChat -> dest.chatTitle
                        MusicDestination.NowPlaying -> s.musicNowPlayingTitle
                        MusicDestination.Lyrics -> s.musicLyricsTitle
                        MusicDestination.Queue -> s.musicQueueTitle
                    }
                    MusicBackHeader(
                        title = headerTitle,
                        onBack = { nav.popBack() },
                        modifier = Modifier
                            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
                            .padding(
                                start = 16.dp,
                                end = PHONE_ACCOUNT_CLEARANCE,
                                top = statusTop + 10.dp,
                                bottom = 6.dp,
                            ),
                    )
                }
            } else if (!nav.isFullPlayerSurface) {
                if (dest == null) {
                    TvMusicStrip(
                        currentTab = nav.tab,
                        isSourcesOpen = false,
                        activeOfflineCount = activeOfflineCount,
                        firstFocus = tvStripFocus,
                        onSelectTab = { nav.selectTab(it) },
                        onOpenSources = { nav.openSources() },
                    )
                } else {
                    val title = when (dest) {
                        MusicDestination.Sources -> s.musicSourcesTitle
                        MusicDestination.Settings -> s.musicSettingsTitle
                        is MusicDestination.ArtistDetail -> dest.displayName
                        is MusicDestination.AlbumDetail -> dest.displayName
                        is MusicDestination.PlaylistDetail -> librarySnapshot.playlists.firstOrNull { it.id == dest.playlistId }?.name
                            ?: s.musicLibraryPlaylists
                        is MusicDestination.SourceDetail -> dest.displayName
                        is MusicDestination.ManualAddInChat -> dest.chatTitle
                        MusicDestination.NowPlaying -> s.musicNowPlayingTitle
                        MusicDestination.Lyrics -> s.musicLyricsTitle
                        MusicDestination.Queue -> s.musicQueueTitle
                    }
                    MusicBackHeader(
                        title = title,
                        onBack = { nav.popBack() },
                        modifier = Modifier.padding(horizontal = Tv.SafeH, vertical = 8.dp),
                    )
                }
            }

            if (isOffline && !nav.isFullPlayerSurface && (nav.currentDestination != null || (nav.tab != MusicTab.Home && nav.tab != MusicTab.Downloads))) {
                MusicOfflineStrip(
                    isRetrying = isRetryingConnection,
                    retryFeedback = offlineRetryFeedback,
                    showDownloadsButton = nav.tab != MusicTab.Downloads || nav.currentDestination != null,
                    onOpenDownloads = { nav.selectTab(MusicTab.Downloads) },
                    onRetry = onRetryConnection,
                    modifier = Modifier
                        .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
                        .padding(horizontal = if (tv) Tv.SafeH else 16.dp, vertical = 4.dp),
                )
            }

            Box(Modifier.weight(1f).fillMaxWidth()) {
                when (val activeOverlay = nav.currentDestination) {
                    null -> when (nav.tab) {
                        MusicTab.Home -> MusicHomeScreen(
                            geminiPicks = geminiPicks,
                            librarySnapshot = librarySnapshot,
                            recentlyPlayed = recentlyPlayed,
                            recentlyAdded = recentlyAdded,
                            sources = sourcesSnapshot.sources,
                            offlineSnapshot = offlineSnapshot,
                            artworkCache = artworkCache,
                            activeTrackId = playbackState.activeTrack?.stableId,
                            isScanning = isScanning,
                            scanStatusLabel = scanStatusLabel,
                            bottomClearance = bottomClearance,
                            tv = tv,
                            firstFocus = contentFocus,
                            onPlayTracks = onPlayTracks,
                            onShuffleTracks = onShuffleTracks,
                            onPlayNext = onPlayNext,
                            onAddToQueue = onAddToQueue,
                            onAddToPlaylist = { track -> playlistPickerTarget = MusicPlaylistPickerTarget(track.stableId, track.title) },
                            onToggleOffline = onToggleOffline,
                            onOpenLibrarySection = { section -> nav.openLibrary(section) },
                            onOpenArtist = { artist -> nav.openArtist(artist.key, artist.displayName) },
                            onOpenAlbum = { album -> nav.openAlbum(album.key, album.displayName) },
                            onOpenPlaylist = { playlist -> nav.openPlaylist(playlist.id) },
                            onOpenSources = { nav.openSources() },
                            onScanSourcesNow = onScanSourcesNow,
                            onOpenSearch = { nav.selectTab(MusicTab.Search) },
                            onOpenDownloads = { nav.selectTab(MusicTab.Downloads) },
                            onRequestArtworkEnrich = onRequestArtworkEnrich,
                            onCancelScan = onCancelScan,
                            onCancelOffline = { track -> onCancelOffline(track.stableId) },
                            isOffline = isOffline,
                            isRetryingConnection = isRetryingConnection,
                            offlineRetryFeedback = offlineRetryFeedback,
                            onlineEpoch = onlineEpoch,
                            onRetryConnection = onRetryConnection,
                            onPlayOfflineEntries = onPlayOfflineTracks,
                        )
                        MusicTab.Downloads -> MusicOfflineScreen(
                            offlineSnapshot = offlineSnapshot,
                            libraryTracksById = librarySnapshot.tracksById,
                            artworkCache = artworkCache,
                            activeTrackId = playbackState.activeTrack?.stableId,
                            storageLabel = storageLabel,
                            freeBytes = freeBytes,
                            bottomClearance = bottomClearance,
                            tv = tv,
                            firstFocus = contentFocus,
                            onPlayOfflineTracks = onPlayOfflineTracks,
                            onPause = onPauseOffline,
                            onResumeOrRetry = onResumeOrRetryOffline,
                            onCancel = onCancelOffline,
                            onRemoveOffline = onRemoveOffline,
                            onExploreLibrary = { nav.openLibrary(MusicLibrarySection.AllSongs) },
                            onCancelAll = onCancelAllOffline,
                            isOffline = isOffline,
                            isRetryingConnection = isRetryingConnection,
                            offlineRetryFeedback = offlineRetryFeedback,
                            onRetryConnection = onRetryConnection,
                        )
                        MusicTab.Library -> MusicLibraryScreen(
                            categories = browseCategories,
                            onBrowseCategory = nav::openCategory,
                            onBrowseAllCategories = {
                                nav.searchQuery = ""
                                nav.searchCategoryId = null
                                nav.selectTab(MusicTab.Search)
                            },
                            section = nav.librarySection,
                            filterQuery = nav.libraryQuery,
                            librarySnapshot = librarySnapshot,
                            recentlyAdded = recentlyAdded,
                            recentlyPlayed = recentlyPlayed,
                            offlineSnapshot = offlineSnapshot,
                            artworkCache = artworkCache,
                            activeTrackId = playbackState.activeTrack?.stableId,
                            bottomClearance = bottomClearance,
                            tv = tv,
                            firstFocus = contentFocus,
                            queryTracks = queryTracks,
                            queryArtists = queryArtists,
                            queryAlbums = queryAlbums,
                            onSelectSection = { nav.openLibrary(it) },
                            onFilterQueryChange = { nav.libraryQuery = it },
                            onPlayTracks = onPlayTracks,
                            onShuffleTracks = onShuffleTracks,
                            onPlayNext = onPlayNext,
                            onAddToQueue = onAddToQueue,
                            onAddToPlaylist = { track -> playlistPickerTarget = MusicPlaylistPickerTarget(track.stableId, track.title) },
                            onToggleOffline = onToggleOffline,
                            onOpenArtist = { artist -> nav.openArtist(artist.key, artist.displayName) },
                            onOpenAlbum = { album -> nav.openAlbum(album.key, album.displayName) },
                            onOpenPlaylist = { playlist -> nav.openPlaylist(playlist.id) },
                            onCreatePlaylist = onCreatePlaylist,
                            onRenamePlaylist = onRenamePlaylist,
                            onDeletePlaylist = onDeletePlaylist,
                            onOpenSources = { nav.openSources() },
                            onRequestArtworkEnrich = onRequestArtworkEnrich,
                            onCancelOffline = { track -> onCancelOffline(track.stableId) },
                            isOffline = isOffline,
                            onlineEpoch = onlineEpoch,
                        )
                        MusicTab.Search -> MusicSearchScreen(
                            geminiPicks = geminiPicks,
                            classifications = organization.classifications,
                            categories = browseCategories,
                            selectedCategoryId = nav.searchCategoryId,
                            onCategoryChange = { nav.searchCategoryId = it },
                            query = nav.searchQuery,
                            librarySnapshot = librarySnapshot,
                            offlineSnapshot = offlineSnapshot,
                            artworkCache = artworkCache,
                            activeTrackId = playbackState.activeTrack?.stableId,
                            bottomClearance = bottomClearance,
                            tv = tv,
                            firstFocus = contentFocus,
                            queryTracks = queryTracks,
                            queryArtists = queryArtists,
                            queryAlbums = queryAlbums,
                            onQueryChange = { nav.searchQuery = it },
                            onPlayTracks = onPlayTracks,
                            onPlayNext = onPlayNext,
                            onAddToQueue = onAddToQueue,
                            onAddToPlaylist = { track -> playlistPickerTarget = MusicPlaylistPickerTarget(track.stableId, track.title) },
                            onToggleOffline = onToggleOffline,
                            onOpenArtist = { artist -> nav.openArtist(artist.key, artist.displayName) },
                            onOpenAlbum = { album -> nav.openAlbum(album.key, album.displayName) },
                            onOpenLibrarySection = { section -> nav.openLibrary(section) },
                            onOpenSources = { nav.openSources() },
                            onRequestArtworkEnrich = onRequestArtworkEnrich,
                            sources = sourcesSnapshot.sources,
                            onOpenSource = { source -> nav.openSource(source.chatId, source.topicId, source.title) },
                            onCancelOffline = { track -> onCancelOffline(track.stableId) },
                            isOffline = isOffline,
                            onlineEpoch = onlineEpoch,
                        )
                    }
                    MusicDestination.Sources -> MusicSourcesScreen(
                        sourcesSnapshot = sourcesSnapshot,
                        chatSync = chatSync,
                        folders = folders,
                        folderMembership = folderMembership,
                        isLoadingChats = isLoadingChats,
                        isScanning = isScanning,
                        scanStatusLabel = scanStatusLabel,
                        bottomClearance = bottomClearance,
                        tv = tv,
                        firstFocus = contentFocus,
                        onRefreshChats = onRefreshChats,
                        onScanAll = onScanSourcesNow,
                        onScanSource = onScanSource,
                        onSetSourceEnabled = onSetSourceEnabled,
                        onRemoveSource = onRemoveSource,
                        onSelectChatSource = onSelectChatSource,
                        onLoadTopics = onLoadTopics,
                        onAddManualTrack = onAddManualTrack,
                        onOpenManualChatPicker = { chat, topicId ->
                            nav.openManualChatTracks(chat.id, chat.title, topicId)
                        },
                        onFullRescanSource = onFullRescanSource ?: onScanSource,
                        onCancelScan = onCancelScan,
                        isOffline = isOffline,
                    )
                    is MusicDestination.ArtistDetail -> {
                        val artistAlbums = remember(librarySnapshot, activeOverlay.artistKey) {
                            albumsForArtist(activeOverlay.artistKey)
                        }
                        val artistTracks = remember(librarySnapshot, activeOverlay.artistKey) {
                            tracksForArtist(activeOverlay.artistKey)
                        }
                        MusicArtistDetailScreen(
                            artistKey = activeOverlay.artistKey,
                            displayName = activeOverlay.displayName,
                            albums = artistAlbums,
                            tracks = artistTracks,
                            libraryTracksById = librarySnapshot.tracksById,
                            offlineSnapshot = offlineSnapshot,
                            artworkCache = artworkCache,
                            activeTrackId = playbackState.activeTrack?.stableId,
                            bottomClearance = bottomClearance,
                            tv = tv,
                            onOpenAlbum = { album -> nav.openAlbum(album.key, album.displayName) },
                            onPlayTracks = onPlayTracks,
                            onShuffleTracks = onShuffleTracks,
                            onPlayNext = onPlayNext,
                            onAddToQueue = onAddToQueue,
                            onAddToPlaylist = { track -> playlistPickerTarget = MusicPlaylistPickerTarget(track.stableId, track.title) },
                            onToggleOffline = onToggleOffline,
                            onRequestArtworkEnrich = onRequestArtworkEnrich,
                            onCancelOffline = { track -> onCancelOffline(track.stableId) },
                            isOffline = isOffline,
                            onlineEpoch = onlineEpoch,
                        )
                    }
                    is MusicDestination.AlbumDetail -> {
                        val albumTracks = remember(librarySnapshot, activeOverlay.albumKey) {
                            tracksForAlbum(activeOverlay.albumKey)
                        }
                        MusicAlbumDetailScreen(
                            displayName = activeOverlay.displayName,
                            tracks = albumTracks,
                            offlineSnapshot = offlineSnapshot,
                            artworkCache = artworkCache,
                            activeTrackId = playbackState.activeTrack?.stableId,
                            bottomClearance = bottomClearance,
                            tv = tv,
                            onPlayTracks = onPlayTracks,
                            onShuffleTracks = onShuffleTracks,
                            onPlayNext = onPlayNext,
                            onAddToQueue = onAddToQueue,
                            onAddToPlaylist = { track -> playlistPickerTarget = MusicPlaylistPickerTarget(track.stableId, track.title) },
                            onToggleOffline = onToggleOffline,
                            onRequestArtworkEnrich = onRequestArtworkEnrich,
                            onCancelOffline = { track -> onCancelOffline(track.stableId) },
                            isOffline = isOffline,
                            onlineEpoch = onlineEpoch,
                        )
                    }
                    is MusicDestination.SourceDetail -> {
                        val sourceTracks = remember(librarySnapshot, activeOverlay.chatId, activeOverlay.topicId) {
                            tracksForSource(activeOverlay.chatId, activeOverlay.topicId)
                        }
                        MusicAlbumDetailScreen(
                            displayName = activeOverlay.displayName,
                            tracks = sourceTracks,
                            offlineSnapshot = offlineSnapshot,
                            artworkCache = artworkCache,
                            activeTrackId = playbackState.activeTrack?.stableId,
                            bottomClearance = bottomClearance,
                            tv = tv,
                            onPlayTracks = onPlayTracks,
                            onShuffleTracks = onShuffleTracks,
                            onPlayNext = onPlayNext,
                            onAddToQueue = onAddToQueue,
                            onAddToPlaylist = { track -> playlistPickerTarget = MusicPlaylistPickerTarget(track.stableId, track.title) },
                            onToggleOffline = onToggleOffline,
                            onRequestArtworkEnrich = onRequestArtworkEnrich,
                            onCancelOffline = { track -> onCancelOffline(track.stableId) },
                            isOffline = isOffline,
                            onlineEpoch = onlineEpoch,
                        )
                    }
                    MusicDestination.Settings -> MusicSettingsScreen(
                        activeSourcesCount = sourcesSnapshot.sources.count { it.enabled },
                        offlineCount = offlineSnapshot.completedEntries.size,
                        storageLabel = storageLabel,
                        lookupArtwork = lookupArtwork,
                        lookupLyrics = lookupLyrics,
                        wifiOnlyDownloads = wifiOnlyDownloads,
                        isScanning = isScanning,
                        bottomClearance = bottomClearance,
                        tv = tv,
                        onToggleLookupArtwork = onToggleLookupArtwork,
                        onToggleLookupLyrics = onToggleLookupLyrics,
                        onToggleWifiOnly = onToggleWifiOnly,
                        onOpenSources = { nav.openSources() },
                        onScanSourcesNow = onScanSourcesNow,
                        onOpenDownloads = { nav.selectTab(MusicTab.Downloads) },
                        onClearMetadataCaches = onClearMetadataCaches,
                        autoSync = autoSync,
                        onToggleAutoSync = onToggleAutoSync,
                        organization = organization,
                        onOpenAnalyzed = { nav.openCategory(GEMINI_ANALYZED_CATEGORY) },
                        cloudSyncUi = cloudSyncUi,
                        onOpenGeneralSettings = onOpenGeneralSettings,
                        onSaveLogs = onSaveLogs,
                    )
                    is MusicDestination.PlaylistDetail -> {
                        val playlist = librarySnapshot.playlists.firstOrNull { it.id == activeOverlay.playlistId }
                        val tracksInPlaylist = remember(librarySnapshot, activeOverlay.playlistId) {
                            playlistTracks(activeOverlay.playlistId)
                        }
                        MusicPlaylistDetailScreen(
                            playlist = playlist,
                            tracks = tracksInPlaylist,
                            offlineSnapshot = offlineSnapshot,
                            artworkCache = artworkCache,
                            activeTrackId = playbackState.activeTrack?.stableId,
                            bottomClearance = bottomClearance,
                            tv = tv,
                            onPlayTracks = onPlayTracks,
                            onShuffleTracks = onShuffleTracks,
                            onRenamePlaylist = onRenamePlaylist,
                            onDeletePlaylist = onDeletePlaylist,
                            onMoveTrack = onMovePlaylistTrack,
                            onRemoveTrack = onRemovePlaylistTrack,
                            onBack = { nav.popBack() },
                        )
                    }
                    is MusicDestination.ManualAddInChat -> {
                        val indexedForChat = remember(librarySnapshot, activeOverlay.chatId, activeOverlay.topicId) {
                            librarySnapshot.tracksById.values
                                .asSequence()
                                .filter { track ->
                                    track.isActiveInLibrary &&
                                        track.chatId == activeOverlay.chatId &&
                                        (activeOverlay.topicId == 0 || track.topicId == activeOverlay.topicId ||
                                            MusicSourceKey(activeOverlay.chatId, activeOverlay.topicId) in track.sourceKeys)
                                }
                                .map { track ->
                                    DiscoveredMusicTrack(
                                        chatId = track.chatId,
                                        messageId = track.messageId,
                                        topicId = track.topicId,
                                        albumId = track.albumId,
                                        profileFolder = track.profileFolder,
                                        fileId = track.cachedFileId,
                                        title = track.title,
                                        artist = track.artist,
                                        fileName = track.fileName,
                                        mimeType = track.mimeType,
                                        format = track.format,
                                        durationSec = track.durationSec,
                                        sizeBytes = track.sizeBytes,
                                        date = track.telegramDateSec,
                                        thumbnailFileId = track.thumbnailFileId,
                                        miniThumbnail = track.miniThumbnail,
                                        caption = track.rawCaption,
                                        sourceKind = track.sourceKind,
                                        canBeSaved = track.canBeSaved,
                                        manual = track.manual,
                                        rawTitle = track.rawTitle,
                                        rawPerformer = track.rawPerformer,
                                        rawAlbum = track.rawAlbum,
                                    )
                                }
                                .toList()
                        }
                        val activeLibraryIds = remember(librarySnapshot) {
                            librarySnapshot.tracksById.values
                                .asSequence()
                                .filter { it.isActiveInLibrary }
                                .mapTo(HashSet()) { it.stableId }
                        }
                        MusicChatAudioPickerScreen(
                            chatId = activeOverlay.chatId,
                            topicId = activeOverlay.topicId,
                            manualIds = sourcesSnapshot.manualTracks,
                            libraryTrackIds = activeLibraryIds,
                            bottomClearance = bottomClearance,
                            tv = tv,
                            onLoadPage = { audioCursor, docCursor, pickerQuery ->
                                onPeekChatAudioPage(activeOverlay.chatId, activeOverlay.topicId, audioCursor, docCursor, pickerQuery)
                            },
                            onAddManualTrack = onAddManualTrack,
                            onRemoveManualTrack = onRemoveManualTrack,
                            indexedTracks = indexedForChat,
                        )
                    }
                    MusicDestination.NowPlaying -> MusicNowPlayingScreen(
                        lyricsDocument = inlineLyrics,
                        playbackState = playbackState,
                        positionFlow = lyricsPositionFlow,
                        metaTrack = activeMetaTrack,
                        artworkCache = artworkCache,
                        offlineEntry = playbackState.activeTrack?.let { offlineSnapshot.entriesById[it.stableId] },
                        tv = tv,
                        onBack = { nav.popBack() },
                        onTogglePlayPause = onTogglePlayPause,
                        onPrevious = onSkipPrevious,
                        onNext = onSkipNext,
                        onSeekTo = onSeekTo,
                        onToggleShuffle = onToggleShuffle,
                        onCycleRepeatMode = onCycleRepeatMode,
                        onOpenQueue = { nav.openQueue() },
                        onOpenLyrics = { nav.openLyrics() },
                        onToggleOffline = onToggleOffline,
                        onRetryOffline = {
                            playbackState.activeTrack?.stableId?.let(onResumeOrRetryOffline)
                        },
                        onRetryPlayback = onRetryPlayback,
                        onCancelOffline = {
                            playbackState.activeTrack?.stableId?.let(onCancelOffline)
                        },
                        onOpenDownloads = if (isOffline || playbackState.error != null) {
                            { nav.selectTab(MusicTab.Downloads) }
                        } else null,
                    )
                    MusicDestination.Lyrics -> MusicLyricsScreen(
                        preloadedLyrics = inlineLyrics,
                        playbackState = playbackState,
                        positionFlow = lyricsPositionFlow,
                        metaTrack = activeMetaTrack,
                        tv = tv,
                        onLoadLyrics = onLoadLyrics,
                        onSeekTo = onSeekTo,
                        onTogglePlayPause = onTogglePlayPause,
                        onBack = { nav.popBack() },
                    )
                    MusicDestination.Queue -> MusicQueueScreen(
                        playbackState = playbackState,
                        libraryTracksById = librarySnapshot.tracksById,
                        artworkCache = artworkCache,
                        tv = tv,
                        onJumpToIndex = onJumpQueueIndex,
                        onMoveItem = onMoveQueueItem,
                        onRemoveAt = onRemoveQueueIndex,
                        onToggleShuffle = onToggleShuffle,
                        onCycleRepeatMode = onCycleRepeatMode,
                        onClearQueue = onClearQueue,
                        onBack = { nav.popBack() },
                    )
                }
            }
        }

        if (!nav.isFullPlayerSurface) {
            Column(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                if (hasMiniBar) {
                    MusicMiniBar(
                        playbackState = playbackState,
                        positionFlow = lyricsPositionFlow,
                        artworkCache = artworkCache,
                        onOpenNowPlaying = { nav.openNowPlaying() },
                        onTogglePlayPause = onTogglePlayPause,
                        onPrevious = onSkipPrevious,
                        onNext = onSkipNext,
                        thumbnailFileId = activeMetaTrack?.thumbnailFileId ?: 0,
                        miniThumbnail = activeMetaTrack?.miniThumbnail,
                        overrideArtworkCacheKey = activeMetaTrack?.artworkCacheKey.orEmpty(),
                        tv = tv,
                        modifier = Modifier
                            .padding(horizontal = if (tv) Tv.SafeH else 12.dp)
                            .padding(bottom = if (tv) 14.dp else 8.dp),
                    )
                }
                if (!tv) {
                    MusicBottomPill(
                        currentTab = nav.tab,
                        activeOfflineCount = activeOfflineCount,
                        onSelectTab = { nav.selectTab(it) },
                    )
                }
            }
        }
    }

    playlistPickerTarget?.let { target ->
        MusicAddToPlaylistSheet(
            target = target,
            playlists = librarySnapshot.playlists,
            tv = tv,
            onDismiss = { playlistPickerTarget = null },
            onSelectPlaylist = { playlistId ->
                onAddTrackToPlaylist(playlistId, target.trackId)
                playlistPickerTarget = null
            },
            onCreatePlaylist = { name ->
                onCreatePlaylistWithTrack(name, target.trackId)
                playlistPickerTarget = null
            },
        )
    }
}

@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
internal fun MusicAddToPlaylistSheet(
    target: MusicPlaylistPickerTarget,
    playlists: List<MusicPlaylist>,
    tv: Boolean,
    onDismiss: () -> Unit,
    onSelectPlaylist: (String) -> Unit,
    onCreatePlaylist: (String) -> Unit,
) {
    val s = LocalStrings.current
    var newName by remember { mutableStateOf("") }
    val body: @Composable () -> Unit = {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = s.musicActionAddPlaylist,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                color = Tone.text,
            )
            Text(
                text = target.trackTitle,
                style = MaterialTheme.typography.bodySmall,
                color = Tone.muted,
            )
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedTextField(
                    value = newName,
                    onValueChange = { newName = it },
                    placeholder = { Text(s.musicPlaylistNameHint) },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                )
                TmButton(
                    onClick = { onCreatePlaylist(newName.trim()) },
                    enabled = newName.isNotBlank(),
                ) {
                    Text(s.musicPlaylistCreate)
                }
            }
            LazyColumn(
                modifier = Modifier.height(minOf(240.dp, (playlists.size * 52 + 8).dp)),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                items(playlists, key = { it.id }) { pl ->
                    val interaction = remember { MutableInteractionSource() }
                    val focused by interaction.collectIsFocusedAsState()
                    val shape = RoundedCornerShape(Corner.Medium)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(shape)
                            .background(if (focused) Tone.focusFill else Tone.surfaceHigh)
                            .focusRing(focused = focused, shape = shape, filled = true, rest = Tone.surfaceHigh)
                            .clickable(
                                interactionSource = interaction,
                                indication = null,
                                role = Role.Button,
                                onClick = { onSelectPlaylist(pl.id) },
                            )
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = pl.name,
                            style = MaterialTheme.typography.bodyLarge,
                            color = if (focused) Tone.onFocusFill else Tone.text,
                        )
                        Text(
                            text = s.musicCountSongs(count = pl.trackIds.size),
                            style = MaterialTheme.typography.bodySmall,
                            color = if (focused) Tone.onFocusFill.copy(alpha = 0.8f) else Tone.muted,
                        )
                    }
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
            ) {
                TmSecondaryButton(onClick = onDismiss) {
                    Text(s.commonCancel)
                }
            }
        }
    }

    if (!tv) {
        PhoneSheet(onDismissRequest = onDismiss) {
            body()
        }
    } else {
        Dialog(onDismissRequest = onDismiss) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .clip(Floating.DialogShape)
                    .background(FloatingTone.dialog)
                    .border(floatingBorder(), Floating.DialogShape),
            ) {
                body()
            }
        }
    }
}

private fun snapshotTracksByQuery(
    snapshot: MusicLibraryStore.Snapshot,
    query: MusicLibraryQuery,
): List<MusicLibraryTrack> {
    val needle = MusicMetadataNormalizer.normalizeSearchKey(query.query)
    val base = snapshot.tracksById.values.filter { track ->
        (query.includeUnavailable || track.availability == MusicTrackAvailability.Available) &&
            (query.sourceKey == null || query.sourceKey in track.sourceKeys) &&
            (query.chatId == null || track.chatId == query.chatId) &&
            (query.artistKey == null || track.artistKey == query.artistKey) &&
            (query.albumKey == null || track.albumKey == query.albumKey) &&
            (
                needle.isEmpty() ||
                    when (query.searchScope) {
                        MusicSearchScope.Title ->
                            MusicMetadataNormalizer.matchesSearchQuery(needle, track.title, track.rawTitle, track.fileName)
                        MusicSearchScope.Artist ->
                            MusicMetadataNormalizer.matchesSearchQuery(needle, track.artist, track.performer, track.albumArtist)
                        MusicSearchScope.Album ->
                            MusicMetadataNormalizer.matchesSearchQuery(needle, track.album)
                        MusicSearchScope.Source -> false
                        MusicSearchScope.All -> MusicMetadataNormalizer.matchesSearchQuery(
                            needle,
                            track.title,
                            track.rawTitle,
                            track.artist,
                            track.performer,
                            track.albumArtist,
                            track.album,
                            track.fileName,
                            track.rawCaption,
                        )
                    }
                )
    }
    return when (query.sort) {
        MusicLibrarySort.RecentlyAdded -> base.sortedByDescending { it.addedAtMs }
        MusicLibrarySort.RecentlyPlayed -> base.sortedByDescending { it.lastPlayedAtMs }
        MusicLibrarySort.TitleAsc -> base.sortedBy { it.title.lowercase() }
        MusicLibrarySort.ArtistAsc -> base.sortedBy { it.artist.lowercase() }
        MusicLibrarySort.AlbumAsc -> base.sortedBy { it.album.lowercase() }
        MusicLibrarySort.DurationDesc -> base.sortedByDescending { it.durationSec }
    }
}

private fun snapshotArtistsByQuery(
    snapshot: MusicLibraryStore.Snapshot,
    query: String,
): List<MusicArtistGroup> {
    val needle = MusicMetadataNormalizer.normalizeComparisonKey(query)
    if (needle.isEmpty()) return snapshot.artists
    return snapshot.artists.filter {
        MusicMetadataNormalizer.normalizeComparisonKey(it.displayName).contains(needle)
    }
}

private fun snapshotAlbumsByQuery(
    snapshot: MusicLibraryStore.Snapshot,
    query: String,
): List<MusicAlbumGroup> {
    val needle = MusicMetadataNormalizer.normalizeComparisonKey(query)
    if (needle.isEmpty()) return snapshot.albums
    return snapshot.albums.filter {
        MusicMetadataNormalizer.normalizeComparisonKey(it.displayName).contains(needle) ||
            MusicMetadataNormalizer.normalizeComparisonKey(it.artistDisplayName).contains(needle)
    }
}
