package com.lumiere.app.ui.music

import androidx.activity.ComponentActivity
import androidx.compose.runtime.saveable.SaverScope
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.unit.dp
import com.lumiere.app.data.AppMode
import com.lumiere.app.data.ChatFolderSummary
import com.lumiere.app.data.ChatKind
import com.lumiere.app.data.ChatSummary
import com.lumiere.app.data.ChatSync
import com.lumiere.app.data.FolderMembership
import com.lumiere.app.data.FormFactor
import com.lumiere.app.i18n.L
import com.lumiere.app.music.DiscoveredMusicTrack
import com.lumiere.app.music.MusicAlbumGroup
import com.lumiere.app.music.MusicArtistGroup
import com.lumiere.app.music.MusicChatAudioPage
import com.lumiere.app.music.MusicDownloadStage
import com.lumiere.app.music.MusicLibraryStore
import com.lumiere.app.music.MusicLibraryTrack
import com.lumiere.app.music.MusicMessageId
import com.lumiere.app.music.MusicMessageResolution
import com.lumiere.app.music.MusicMetadataNormalizer
import com.lumiere.app.music.MusicOfflineEntry
import com.lumiere.app.music.MusicOfflineStore
import com.lumiere.app.music.MusicPlaylist
import com.lumiere.app.music.MusicQueueState
import com.lumiere.app.music.MusicSourceKey
import com.lumiere.app.music.MusicSourceSpec
import com.lumiere.app.music.MusicSourcesStore
import com.lumiere.app.music.MusicTopicSummary
import com.lumiere.app.ui.DrainMainLooperRule
import com.lumiere.app.ui.browse.AppModeController
import com.lumiere.app.ui.theme.LumiereTheme
import com.lumiere.app.ui.theme.Motion
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class MusicLibraryAndSourcesUiTest {

    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    @get:Rule
    val drain = DrainMainLooperRule()

    @After
    fun tearDown() {
        FormFactor.override(false)
        Motion.reduced = false
    }

    private fun track(
        msgId: Long,
        title: String,
        artist: String,
        album: String,
        durationSec: Int = 210,
        trackNum: Int = 1,
    ): MusicLibraryTrack = MusicMetadataNormalizer.refreshGroupingKeys(
        MusicLibraryTrack(
            chatId = -1001L,
            messageId = msgId,
            sourceKeys = setOf(MusicSourceKey(-1001L, 0)),
            cachedFileId = msgId.toInt(),
            title = title,
            artist = artist,
            album = album,
            trackNumber = trackNum,
            fileName = "${title.lowercase().replace(' ', '_')}.mp3",
            mimeType = "audio/mpeg",
            format = "MP3",
            durationSec = durationSec,
            sizeBytes = 5_000_000L,
            addedAtMs = 1_000L + msgId,
        ),
        fallbackTitle = L.musicUntitledTrack,
    )

    @Test
    @Config(sdk = [35], qualifiers = "w411dp-h891dp-port-night-xhdpi")
    fun `library drills into album artist playlist and local search filters cleanly`() {
        FormFactor.override(false)
        Motion.reduced = true

        val t1 = track(1L, "Midnight Signal", "Kaitlyn", "Harbor Echoes", durationSec = 240, trackNum = 1)
        val t2 = track(2L, "Salt Air", "Kaitlyn", "Harbor Echoes", durationSec = 180, trackNum = 2)
        val t3 = track(3L, "Cedar Rain", "Vesper", "Forest Tape", durationSec = 300, trackNum = 1)
        val all = listOf(t1, t2, t3)
        val albums = listOf(
            MusicAlbumGroup(
                key = t1.albumKey,
                displayName = "Harbor Echoes",
                artistKey = t1.artistKey,
                artistDisplayName = "Kaitlyn",
                isUnknown = false,
                year = 2024,
                trackCount = 2,
                totalDurationSec = 420,
                trackIds = listOf(t1.stableId, t2.stableId),
                representativeTrackId = t1.stableId,
            ),
            MusicAlbumGroup(
                key = t3.albumKey,
                displayName = "Forest Tape",
                artistKey = t3.artistKey,
                artistDisplayName = "Vesper",
                isUnknown = false,
                trackCount = 1,
                totalDurationSec = 300,
                trackIds = listOf(t3.stableId),
                representativeTrackId = t3.stableId,
            ),
        )
        val artists = listOf(
            MusicArtistGroup(t1.artistKey, "Kaitlyn", false, 2, 1, 420, listOf(t1.stableId, t2.stableId), t1.stableId),
            MusicArtistGroup(t3.artistKey, "Vesper", false, 1, 1, 300, listOf(t3.stableId), t3.stableId),
        )
        val playlist = MusicPlaylist("pl-1", "Night Drive", listOf(t1.stableId, t3.stableId))
        val snapshot = MusicLibraryStore.Snapshot(
            tracksById = all.associateBy { it.stableId },
            artists = artists,
            albums = albums,
            playlists = listOf(playlist),
        )
        val nav = MusicNavState(initialTab = MusicTab.Library, initialLibrarySection = MusicLibrarySection.Albums)
        var createdPlaylistName = ""
        var deletedPlaylistId = ""

        rule.setContent {
            val controller = AppModeController(mode = AppMode.Music, onSelect = {})
            LumiereTheme {
                MusicRootContent(
                    controller = controller,
                    tv = false,
                    tvHasReturnedToMode = false,
                    nav = nav,
                    librarySnapshot = snapshot,
                    recentlyPlayed = listOf(t2),
                    recentlyAdded = all.reversed(),
                    sourcesSnapshot = MusicSourcesStore.Snapshot(),
                    offlineSnapshot = MusicOfflineStore.Snapshot(),
                    playbackState = MusicQueueState(),
                    artworkCache = null,
                    storageLabel = null,
                    freeBytes = null,
                    isScanning = false,
                    scanStatusLabel = null,
                    onPlayTracks = { _, _ -> },
                    onShuffleTracks = {},
                    onPlayOfflineTracks = { _, _ -> },
                    onPlayNext = {},
                    onAddToQueue = {},
                    onAddTrackToPlaylist = { _, _ -> },
                    onCreatePlaylistWithTrack = { _, _ -> },
                    onToggleOffline = {},
                    onPauseOffline = {},
                    onResumeOrRetryOffline = {},
                    onCancelOffline = {},
                    onRemoveOffline = {},
                    onTogglePlayPause = {},
                    onSkipNext = {},
                    onScanSourcesNow = {},
                    onRequestArtworkEnrich = {},
                    onCreatePlaylist = { createdPlaylistName = it },
                    onDeletePlaylist = { deletedPlaylistId = it },
                )
            }
        }

        // 1. Albums -> Harbor Echoes detail -> Salt Air
        rule.onNodeWithTag(MUSIC_LIBRARY_SCREEN_TAG).assertIsDisplayed()
        rule.onNodeWithText("Harbor Echoes").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag(MUSIC_ALBUM_DETAIL_TAG).assertIsDisplayed()
        rule.onNodeWithText("Salt Air").assertIsDisplayed()
        rule.onNodeWithContentDescription(L.commonBack).performClick()
        rule.waitForIdle()

        // 2. Scroll chips -> Artists -> Vesper detail -> Cedar Rain -> Back -> Playlists
        rule.onNodeWithTag(MUSIC_LIBRARY_CHIPS_TAG).performScrollToNode(hasText(L.musicLibraryArtists))
        rule.onNodeWithText(L.musicLibraryArtists).performClick()
        rule.waitForIdle()
        rule.onNodeWithText("Vesper").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag(MUSIC_ARTIST_DETAIL_TAG).assertIsDisplayed()
        rule.onNodeWithText("Cedar Rain").assertIsDisplayed()
        rule.onNodeWithContentDescription(L.commonBack).performClick()
        rule.waitForIdle()

        rule.onNodeWithTag(MUSIC_LIBRARY_CHIPS_TAG).performScrollToNode(hasText(L.musicLibraryPlaylists))
        rule.onNodeWithText(L.musicLibraryPlaylists).performClick()
        rule.waitForIdle()
        rule.onNodeWithTag(MUSIC_CREATE_PLAYLIST_BTN_TAG).performClick()
        rule.waitForIdle()
        rule.onNodeWithTag(MUSIC_PLAYLIST_NAME_INPUT_TAG).performTextInput("Workout")
        rule.onNodeWithText(L.listsSave).performClick()
        rule.waitForIdle()
        assertEquals("Workout", createdPlaylistName)

        rule.onNodeWithText("Night Drive").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag(MUSIC_PLAYLIST_DETAIL_TAG).assertIsDisplayed()
        rule.onNodeWithText(L.musicPlaylistDeleteTitle).performClick()
        rule.waitForIdle()
        rule.onNodeWithText(L.commonDelete).performClick()
        rule.waitForIdle()
        assertEquals("pl-1", deletedPlaylistId)

        // 3. Dedicated Search tab filters across songs and artists cleanly
        rule.onNodeWithTag("music-tab-search").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag(MUSIC_SEARCH_SCREEN_TAG).assertIsDisplayed()
        rule.onNodeWithTag(MUSIC_SEARCH_INPUT_TAG).performTextInput("Cedar")
        rule.waitForIdle()
        assertTrue(rule.onAllNodesWithText("Cedar Rain").fetchSemanticsNodes().isNotEmpty())
        assertTrue(rule.onAllNodesWithText("Vesper", substring = true).fetchSemanticsNodes().isNotEmpty())
        assertEquals(0, rule.onAllNodesWithText("Midnight Signal").fetchSemanticsNodes().size)

        rule.onNodeWithContentDescription(L.browseClearSearch).performClick()
        rule.waitForIdle()
        rule.onNodeWithTag(MUSIC_SEARCH_INPUT_TAG).performTextInput("Vesper")
        rule.waitForIdle()
        assertTrue(rule.onAllNodesWithText("Vesper").fetchSemanticsNodes().isNotEmpty())
        assertTrue(rule.onAllNodesWithText("Cedar Rain").fetchSemanticsNodes().isNotEmpty())
    }

    @Test
    @Config(sdk = [35], qualifiers = "w411dp-h891dp-port-night-xhdpi")
    fun `sources screen selects sources browses topics triggers scan and adds manual link without auto scanning`() {
        FormFactor.override(false)
        Motion.reduced = true

        val channel = ChatSummary(
            id = -100777L,
            title = "Lossless Archive",
            miniThumbnail = null,
            photoFileId = 0,
            kind = ChatKind.Channel,
            folderIds = listOf(5),
        )
        val forum = ChatSummary(
            id = -100888L,
            title = "Forum Lounge",
            miniThumbnail = null,
            photoFileId = 0,
            kind = ChatKind.Group,
        )
        val pickedCandidate = DiscoveredMusicTrack(
            chatId = forum.id,
            messageId = 900L,
            topicId = 12,
            fileId = 55,
            title = "Crate Gem",
            artist = "Collector",
            fileName = "crate.flac",
            mimeType = "audio/flac",
            format = "FLAC",
            durationSec = 215,
            sizeBytes = 10_000_000L,
        )

        val nav = MusicNavState(initialTab = MusicTab.Home)
        nav.openSources()

        var selectedSources = listOf<MusicSourceSpec>()
        val manualAdds = mutableListOf<MusicMessageId>()
        var scanAllClicks = 0

        rule.setContent {
            val controller = AppModeController(mode = AppMode.Music, onSelect = {})
            LumiereTheme {
                MusicRootContent(
                    controller = controller,
                    tv = false,
                    tvHasReturnedToMode = false,
                    nav = nav,
                    librarySnapshot = MusicLibraryStore.Snapshot(),
                    recentlyPlayed = emptyList(),
                    recentlyAdded = emptyList(),
                    sourcesSnapshot = MusicSourcesStore.Snapshot(sources = selectedSources),
                    offlineSnapshot = MusicOfflineStore.Snapshot(),
                    playbackState = MusicQueueState(),
                    artworkCache = null,
                    storageLabel = null,
                    freeBytes = null,
                    isScanning = false,
                    scanStatusLabel = null,
                    onPlayTracks = { _, _ -> },
                    onShuffleTracks = {},
                    onPlayOfflineTracks = { _, _ -> },
                    onPlayNext = {},
                    onAddToQueue = {},
                    onAddTrackToPlaylist = { _, _ -> },
                    onCreatePlaylistWithTrack = { _, _ -> },
                    onToggleOffline = {},
                    onPauseOffline = {},
                    onResumeOrRetryOffline = {},
                    onCancelOffline = {},
                    onRemoveOffline = {},
                    onTogglePlayPause = {},
                    onSkipNext = {},
                    onScanSourcesNow = { scanAllClicks++ },
                    onRequestArtworkEnrich = {},
                    chatSync = ChatSync(listOf(channel, forum)),
                    folders = listOf(ChatFolderSummary(5, "Music")),
                    folderMembership = FolderMembership(byChat = mapOf(channel.id to listOf(5))),
                    onSelectChatSource = { chat, topic ->
                        selectedSources = selectedSources + MusicSourceSpec(
                            chatId = chat.id,
                            title = chat.title,
                            kind = chat.kind,
                            topicId = topic?.id ?: 0,
                            topicName = topic?.name,
                            enabled = true,
                        )
                    },
                    onLoadTopics = { id ->
                        if (id == forum.id) listOf(MusicTopicSummary(12, "FLAC Uploads")) else emptyList()
                    },
                    onAddManualTrack = { chatId, msgId ->
                        manualAdds += MusicMessageId(chatId, msgId)
                        MusicMessageResolution.Available(pickedCandidate.copy(chatId = chatId, messageId = msgId))
                    },
                    onPeekChatAudioPage = { _, _, _, _, query ->
                        val list = if (query.isBlank()) listOf(pickedCandidate) else listOf(pickedCandidate).filter {
                            MusicMetadataNormalizer.matchesSearchQuery(query, it.title, it.artist, it.fileName)
                        }
                        MusicChatAudioPage(tracks = list)
                    },
                )
            }
        }

        // Initially zero selected sources -> Scan All is disabled, no manual ID input card shown
        rule.onNodeWithTag(MUSIC_SOURCES_SCREEN_TAG).assertIsDisplayed()
        rule.onNodeWithTag(MUSIC_SCAN_ALL_BTN_TAG).assertIsNotEnabled()
        assertEquals(0, scanAllClicks)
        assertEquals(0, rule.onAllNodesWithText(L.musicSourcesManualAdd).fetchSemanticsNodes().size)

        // Search chats works with accurate chat placeholder without squeezing row titles
        rule.onNodeWithTag(MUSIC_SEARCH_INPUT_TAG).performTextInput("Forum")
        rule.waitForIdle()
        rule.onNodeWithText("Forum Lounge").assertIsDisplayed()
        assertEquals(0, rule.onAllNodesWithText("Lossless Archive").fetchSemanticsNodes().size)
        rule.onNodeWithContentDescription(L.browseClearSearch).performClick()
        rule.waitForIdle()

        // Open topics on Forum Lounge and pick files with working in-chat search
        rule.onNodeWithText(L.gridTopicsLabel).performClick()
        rule.waitForIdle()
        rule.onNodeWithText("FLAC Uploads").assertIsDisplayed()
        rule.onAllNodesWithText(L.musicSourcesPickFiles)[0].performClick()
        rule.waitForIdle()

        // Manual single-chat audio picker filters cleanly via its search field and adds Crate Gem
        rule.onNodeWithTag(MUSIC_CHAT_PICKER_SCREEN_TAG).assertIsDisplayed()
        rule.onNodeWithText("Crate Gem").assertIsDisplayed()
        rule.onNodeWithTag(MUSIC_SEARCH_INPUT_TAG).performTextReplacement("Nonexistent")
        rule.waitForIdle()
        assertEquals(0, rule.onAllNodesWithText("Crate Gem").fetchSemanticsNodes().size)
        rule.onNodeWithTag(MUSIC_SEARCH_INPUT_TAG).performTextReplacement("Crate")
        rule.waitForIdle()
        rule.onNodeWithText("Crate Gem").assertIsDisplayed()
        rule.onNodeWithContentDescription(L.musicSourcesAddButton).performClick()
        rule.waitForIdle()
        assertTrue(MusicMessageId(forum.id, 900L) in manualAdds)
        assertTrue(selectedSources.isEmpty())
    }

    @Test
    @Config(sdk = [35], qualifiers = "w411dp-h891dp-port-night-xhdpi")
    fun `minimal sources overflow opens pick files and picker keeps indexed tracks and load more visible when empty page`() {
        FormFactor.override(false)
        Motion.reduced = true

        val channel = ChatSummary(
            id = -100777L,
            title = "NEW MP3 SONGS",
            miniThumbnail = null,
            photoFileId = 0,
            kind = ChatKind.Channel,
        )
        val selected = listOf(
            MusicSourceSpec(
                chatId = channel.id,
                title = channel.title,
                kind = ChatKind.Channel,
                topicId = 0,
                enabled = true,
            ),
        )
        var openedPicker = false
        var showPicker by mutableStateOf(false)
        var loadMoreClicked = false
        val indexedTrack = DiscoveredMusicTrack(
            chatId = channel.id,
            messageId = 101L,
            fileId = 11,
            title = "Indexed Gem",
            artist = "Local Artist",
            fileName = "gem.mp3",
            mimeType = "audio/mpeg",
            format = "MP3",
            durationSec = 200,
        )

        rule.setContent {
            LumiereTheme {
                if (!showPicker) {
                    MusicSourcesScreen(
                        sourcesSnapshot = MusicSourcesStore.Snapshot(sources = selected),
                        chatSync = ChatSync(listOf(channel)),
                        folders = emptyList(),
                        folderMembership = FolderMembership(),
                        isLoadingChats = false,
                        isScanning = false,
                        scanStatusLabel = null,
                        bottomClearance = 24.dp,
                        tv = false,
                        firstFocus = null,
                        onRefreshChats = {},
                        onScanAll = {},
                        onScanSource = {},
                        onSetSourceEnabled = { _, _ -> },
                        onRemoveSource = {},
                        onSelectChatSource = { _, _ -> },
                        onLoadTopics = { emptyList() },
                        onAddManualTrack = { _, _ -> MusicMessageResolution.NotMusic },
                        onOpenManualChatPicker = { _, _ ->
                            openedPicker = true
                            showPicker = true
                        },
                    )
                } else {
                    MusicChatAudioPickerScreen(
                        chatId = channel.id,
                        topicId = 0,
                        manualIds = emptySet(),
                        libraryTrackIds = setOf(indexedTrack.stableId),
                        bottomClearance = 24.dp,
                        tv = false,
                        indexedTracks = listOf(indexedTrack),
                        onLoadPage = { audioCursor, _, _ ->
                            if (audioCursor > 0L) {
                                loadMoreClicked = true
                                MusicChatAudioPage(tracks = emptyList())
                            } else {
                                MusicChatAudioPage(tracks = emptyList(), nextAudioMessageId = 55L)
                            }
                        },
                        onAddManualTrack = { _, _ -> MusicMessageResolution.NotMusic },
                        onRemoveManualTrack = {},
                    )
                }
            }
        }

        // Slim SelectedSourceRow shows overflow menu holding Scan, Full rescan, Pick files, Remove
        rule.onNodeWithContentDescription(channel.title).performClick()
        rule.waitForIdle()
        rule.onNodeWithText(L.musicSourcesFullRescan).assertIsDisplayed()
        rule.onNodeWithText(L.commonRemove).assertIsDisplayed()
        rule.onNodeWithText(L.musicSourcesPickFiles).performClick()
        rule.waitForIdle()
        assertTrue(openedPicker)

        // Picker keeps indexed tracks visible AND renders Load more even if remote page returned empty with hasMore
        rule.onNodeWithText("Indexed Gem").assertIsDisplayed()
        rule.onNodeWithText(L.musicSourcesLoadMore).performClick()
        rule.waitForIdle()
        assertTrue(loadMoreClicked)
    }

    @Test
    @Config(sdk = [35], qualifiers = "w411dp-h891dp-port-night-xhdpi")
    fun `library offline filter shows saved songs and onlineEpoch re-triggers artwork enrichment`() {
        FormFactor.override(false)
        Motion.reduced = true

        val chatId = -444L
        val saved = MusicMetadataNormalizer.refreshGroupingKeys(
            MusicLibraryTrack(
                chatId = chatId,
                messageId = 1L,
                sourceKeys = setOf(MusicSourceKey(chatId, 0)),
                title = "Local Breeze",
                artist = "Local Artist",
                mimeType = "audio/mpeg",
                format = "MP3",
                durationSec = 180,
            ),
        )
        val cloudOnly = MusicMetadataNormalizer.refreshGroupingKeys(
            MusicLibraryTrack(
                chatId = chatId,
                messageId = 2L,
                sourceKeys = setOf(MusicSourceKey(chatId, 0)),
                title = "Stream Horizon",
                artist = "Stream Artist",
                mimeType = "audio/mpeg",
                format = "MP3",
                durationSec = 200,
            ),
        )
        val offlineEntry = MusicOfflineEntry(
            stableId = saved.stableId,
            title = saved.title,
            artist = saved.artist,
            sizeBytes = 4_000_000L,
            downloadedBytes = 4_000_000L,
            stage = MusicDownloadStage.Completed,
            localPath = "/offline/local.mp3",
            durationSec = 180,
        )

        var epoch by mutableIntStateOf(0)
        val enrichCalls = mutableListOf<MusicMessageId>()
        val nav = MusicNavState(initialTab = MusicTab.Library, initialLibrarySection = MusicLibrarySection.AllSongs)

        rule.setContent {
            val controller = AppModeController(mode = AppMode.Music, onSelect = {})
            LumiereTheme {
                MusicRootContent(
                    controller = controller,
                    tv = false,
                    tvHasReturnedToMode = false,
                    nav = nav,
                    librarySnapshot = MusicLibraryStore.Snapshot(
                        tracksById = mapOf(saved.stableId to saved, cloudOnly.stableId to cloudOnly),
                    ),
                    recentlyPlayed = emptyList(),
                    recentlyAdded = listOf(cloudOnly, saved),
                    sourcesSnapshot = MusicSourcesStore.Snapshot(),
                    offlineSnapshot = MusicOfflineStore.Snapshot(entriesById = mapOf(saved.stableId to offlineEntry)),
                    playbackState = MusicQueueState(),
                    artworkCache = null,
                    storageLabel = null,
                    freeBytes = null,
                    isScanning = false,
                    scanStatusLabel = null,
                    isOffline = true,
                    onlineEpoch = epoch,
                    onPlayTracks = { _, _ -> },
                    onShuffleTracks = {},
                    onPlayOfflineTracks = { _, _ -> },
                    onPlayNext = {},
                    onAddToQueue = {},
                    onAddTrackToPlaylist = { _, _ -> },
                    onCreatePlaylistWithTrack = { _, _ -> },
                    onToggleOffline = {},
                    onPauseOffline = {},
                    onResumeOrRetryOffline = {},
                    onCancelOffline = {},
                    onRemoveOffline = {},
                    onTogglePlayPause = {},
                    onSkipNext = {},
                    onScanSourcesNow = {},
                    onRequestArtworkEnrich = { enrichCalls += it.stableId },
                )
            }
        }
        rule.waitForIdle()

        val initialCalls = enrichCalls.size
        assertTrue("Expected initial artwork lookup request", initialCalls >= 2)

        // Incrementing onlineEpoch (when device comes back online) re-triggers visible track artwork lookups!
        epoch = 1
        rule.waitForIdle()
        assertTrue("Expected onlineEpoch increment to re-trigger artwork lookup", enrichCalls.size > initialCalls)

        // Toggling "Offline only (1)" hides cloud-only songs and retains Local Breeze
        rule.onNodeWithText("Stream Horizon").assertIsDisplayed()
        rule.onNodeWithText(L.musicOfflineOnlyFilter(count = 1)).performClick()
        rule.waitForIdle()
        rule.onNodeWithText("Local Breeze").assertIsDisplayed()
        assertEquals(0, rule.onAllNodesWithText("Stream Horizon").fetchSemanticsNodes().size)
    }

    @Test
    @Config(sdk = [35], qualifiers = "w411dp-h891dp-port-night-xhdpi")
    fun `thousand song album opens cleanly in AlbumDetail and nav saver preserves pipe keys`() {
        FormFactor.override(false)
        Motion.reduced = true

        val chatId = -777L
        val albumName = "Mega | Anthology"
        val artistName = "Various Artists"
        val tracks = (1..1_000).map { idx ->
            MusicMetadataNormalizer.refreshGroupingKeys(
                MusicLibraryTrack(
                    chatId = chatId,
                    messageId = idx.toLong(),
                    sourceKeys = setOf(MusicSourceKey(chatId, 0)),
                    title = "Track $idx",
                    artist = artistName,
                    album = albumName,
                    albumArtist = artistName,
                    trackNumber = idx,
                    mimeType = "audio/mpeg",
                    format = "MP3",
                    durationSec = 180,
                ),
            )
        }
        val albumKey = tracks.first().albumKey
        assertTrue(albumKey.contains('|'))

        val nav = MusicNavState(initialTab = MusicTab.Library, initialLibrarySection = MusicLibrarySection.Albums)
        nav.openAlbum(albumKey, albumName)
        val saved = with(MusicNavState.Saver) { SaverScope { true }.save(nav) }!!
        val restored = MusicNavState.Saver.restore(saved)!!
        assertEquals(MusicDestination.AlbumDetail(albumKey, albumName), restored.currentDestination)

        val tracksById = tracks.associateBy { it.stableId }
        val albums = MusicMetadataNormalizer.buildAlbumGroups(tracks)
        val snapshot = MusicLibraryStore.Snapshot(
            tracksById = tracksById,
            albums = albums,
            cachedActiveCount = tracks.size,
        )

        rule.setContent {
            val controller = AppModeController(mode = AppMode.Music, onSelect = {})
            LumiereTheme {
                MusicRootContent(
                    controller = controller,
                    tv = false,
                    tvHasReturnedToMode = false,
                    nav = nav,
                    librarySnapshot = snapshot,
                    recentlyPlayed = emptyList(),
                    recentlyAdded = tracks.take(20),
                    sourcesSnapshot = MusicSourcesStore.Snapshot(),
                    offlineSnapshot = MusicOfflineStore.Snapshot(),
                    playbackState = MusicQueueState(),
                    artworkCache = null,
                    storageLabel = null,
                    freeBytes = null,
                    isScanning = false,
                    scanStatusLabel = null,
                    onPlayTracks = { _, _ -> },
                    onShuffleTracks = {},
                    onPlayOfflineTracks = { _, _ -> },
                    onPlayNext = {},
                    onAddToQueue = {},
                    onAddTrackToPlaylist = { _, _ -> },
                    onCreatePlaylistWithTrack = { _, _ -> },
                    onToggleOffline = {},
                    onPauseOffline = {},
                    onResumeOrRetryOffline = {},
                    onCancelOffline = {},
                    onRemoveOffline = {},
                    onTogglePlayPause = {},
                    onSkipNext = {},
                    onScanSourcesNow = {},
                    onRequestArtworkEnrich = {},
                )
            }
        }
        rule.waitForIdle()

        rule.onNodeWithTag(MUSIC_ALBUM_DETAIL_TAG).assertIsDisplayed()
        rule.onAllNodesWithText(albumName).onFirst().assertIsDisplayed()
        rule.onNodeWithText(L.musicCountSongs(count = 1_000), substring = true).assertIsDisplayed()
        rule.onNodeWithText("Track 1").assertIsDisplayed()
    }

    @Test
    @Config(sdk = [35], qualifiers = "w411dp-h891dp-port-night-xhdpi")
    fun `large all songs filter runs asynchronously above 300 tracks and sources scan cancels cleanly on back`() {
        FormFactor.override(false)
        Motion.reduced = true

        val chatId = -888L
        val largeCatalog = (1..449).map { idx ->
            MusicMetadataNormalizer.refreshGroupingKeys(
                MusicLibraryTrack(
                    chatId = chatId,
                    messageId = idx.toLong(),
                    sourceKeys = setOf(MusicSourceKey(chatId, 0)),
                    title = "Catalog Song $idx",
                    artist = "Ensemble $idx",
                    album = "Archive $idx",
                    mimeType = "audio/flac",
                    format = "FLAC",
                    durationSec = 190,
                ),
            )
        } + MusicMetadataNormalizer.refreshGroupingKeys(
            MusicLibraryTrack(
                chatId = chatId,
                messageId = 450L,
                sourceKeys = setOf(MusicSourceKey(chatId, 0)),
                title = "Starlight Symphony",
                artist = "Vanguard",
                album = "Beacon",
                mimeType = "audio/flac",
                format = "FLAC",
                durationSec = 260,
            ),
        )
        val snapshot = MusicLibraryStore.Snapshot(
            tracksById = largeCatalog.associateBy { it.stableId },
            cachedActiveCount = largeCatalog.size,
        )
        val nav = MusicNavState(initialTab = MusicTab.Library, initialLibrarySection = MusicLibrarySection.AllSongs)
        var scanCancelled = 0

        rule.setContent {
            val controller = AppModeController(mode = AppMode.Music, onSelect = {})
            LumiereTheme {
                MusicRootContent(
                    controller = controller,
                    tv = false,
                    tvHasReturnedToMode = false,
                    nav = nav,
                    librarySnapshot = snapshot,
                    recentlyPlayed = emptyList(),
                    recentlyAdded = largeCatalog.takeLast(10).reversed(),
                    sourcesSnapshot = MusicSourcesStore.Snapshot(
                        sources = listOf(MusicSourceSpec(chatId, "FLAC Vault")),
                    ),
                    offlineSnapshot = MusicOfflineStore.Snapshot(),
                    playbackState = MusicQueueState(),
                    artworkCache = null,
                    storageLabel = null,
                    freeBytes = null,
                    isScanning = true,
                    scanStatusLabel = "Scanning FLAC Vault · page 40 (2000)",
                    onPlayTracks = { _, _ -> },
                    onShuffleTracks = {},
                    onPlayOfflineTracks = { _, _ -> },
                    onPlayNext = {},
                    onAddToQueue = {},
                    onAddTrackToPlaylist = { _, _ -> },
                    onCreatePlaylistWithTrack = { _, _ -> },
                    onToggleOffline = {},
                    onPauseOffline = {},
                    onResumeOrRetryOffline = {},
                    onCancelOffline = {},
                    onRemoveOffline = {},
                    onTogglePlayPause = {},
                    onSkipNext = {},
                    onScanSourcesNow = {},
                    onCancelScan = { scanCancelled++ },
                    onRequestArtworkEnrich = {},
                )
            }
        }
        rule.waitForIdle()

        rule.onNodeWithTag(MUSIC_SEARCH_INPUT_TAG).performTextInput("Starlight")
        rule.waitUntil(timeoutMillis = 5_000L) {
            rule.onAllNodesWithText("Starlight Symphony").fetchSemanticsNodes().isNotEmpty()
        }
        rule.onNodeWithText("Starlight Symphony").assertIsDisplayed()
        assertEquals(0, rule.onAllNodesWithText("Catalog Song 1").fetchSemanticsNodes().size)

        // Open Sources mid-scan -> Scan All is disabled while Cancel Scan triggers cancellation and Back returns cleanly.
        nav.openSources()
        rule.waitForIdle()
        rule.onNodeWithTag(MUSIC_SOURCES_SCREEN_TAG).assertIsDisplayed()
        rule.onNodeWithText("Scanning FLAC Vault · page 40 (2000)").assertIsDisplayed()
        rule.onNodeWithTag(MUSIC_SCAN_ALL_BTN_TAG).assertIsNotEnabled()
        rule.onNodeWithTag(MUSIC_CANCEL_SCAN_BTN_TAG).performClick()
        assertEquals(1, scanCancelled)

        rule.activity.onBackPressedDispatcher.onBackPressed()
        rule.waitForIdle()
        rule.onNodeWithTag(MUSIC_LIBRARY_SCREEN_TAG).assertIsDisplayed()
    }
}
