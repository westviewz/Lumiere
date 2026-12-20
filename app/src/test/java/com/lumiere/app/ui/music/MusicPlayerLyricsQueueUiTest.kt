package com.lumiere.app.ui.music

import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertRangeInfoEquals
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import com.lumiere.app.data.AppMode
import com.lumiere.app.data.FormFactor
import com.lumiere.app.i18n.L
import com.lumiere.app.music.LyricsKind
import com.lumiere.app.music.MusicDownloadStage
import com.lumiere.app.music.MusicLibraryStore
import com.lumiere.app.music.MusicLibraryTrack
import com.lumiere.app.music.MusicLyricsDocument
import com.lumiere.app.music.MusicMessageId
import com.lumiere.app.music.MusicMetadataNormalizer
import com.lumiere.app.music.MusicOfflineEntry
import com.lumiere.app.music.MusicOfflineStore
import com.lumiere.app.music.MusicPlaybackError
import com.lumiere.app.music.MusicPlaybackPhase
import com.lumiere.app.music.MusicQueueItem
import com.lumiere.app.music.MusicQueueState
import com.lumiere.app.music.MusicRepeatMode
import com.lumiere.app.music.MusicSourceKey
import com.lumiere.app.music.MusicSourcesStore
import com.lumiere.app.music.SyncedLyricLine
import com.lumiere.app.music.TrackLyricsOutcome
import com.lumiere.app.ui.DrainMainLooperRule
import com.lumiere.app.ui.browse.AppModeController
import com.lumiere.app.ui.theme.LumiereTheme
import com.lumiere.app.ui.theme.Motion
import kotlinx.coroutines.flow.MutableStateFlow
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
class MusicPlayerLyricsQueueUiTest {

    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    @get:Rule
    val drain = DrainMainLooperRule()

    @After
    fun tearDown() {
        FormFactor.override(false)
        Motion.reduced = false
    }

    private fun sampleTrack(id: Long, title: String, artist: String): MusicLibraryTrack =
        MusicMetadataNormalizer.refreshGroupingKeys(
            MusicLibraryTrack(
                chatId = -1002L,
                messageId = id,
                sourceKeys = setOf(MusicSourceKey(-1002L, 0)),
                cachedFileId = id.toInt(),
                title = title,
                artist = artist,
                album = "Midnight LP",
                durationSec = 240,
                mimeType = "audio/mpeg",
                format = "MP3",
            ),
            fallbackTitle = L.musicUntitledTrack,
        )

    @Test
    @Config(sdk = [35], qualifiers = "w411dp-h891dp-port-night-xhdpi")
    fun `mini bar opens now playing renders buffering error retry shuffle repeat and lyrics`() {
        FormFactor.override(false)
        Motion.reduced = true

        val t1 = sampleTrack(1L, "Silver Line", "Kaitlyn")
        val t2 = sampleTrack(2L, "Harbor Glow", "Vesper")
        val q1 = MusicQueueItem.fromLibraryTrack(t1)
        val q2 = MusicQueueItem.fromLibraryTrack(t2)
        val snapshot = MusicLibraryStore.Snapshot(tracksById = mapOf(t1.stableId to t1, t2.stableId to t2))

        val positionFlow = MutableStateFlow(1_000L)
        var queueState by mutableStateOf(
            MusicQueueState(
                items = listOf(q1, q2),
                currentIndex = 0,
                phase = MusicPlaybackPhase.Buffering,
                playWhenReady = true,
                positionMs = 1_000L,
                trackDurationMs = 240_000L,
                error = MusicPlaybackError("Stream timed out", recoverable = true),
            ),
        )
        var retried = 0
        var shuffleToggles = 0
        var repeatCycles = 0

        val syncedDoc = MusicLyricsDocument(
            providerId = "lrclib",
            kind = LyricsKind.Synced,
            syncedLines = listOf(
                SyncedLyricLine(4_000L, "First verse line", endTimeMs = 7_000L),
                SyncedLyricLine(10_000L, "Second verse line"),
            ),
        )
        var lyricsCalls = 0
        var seekTarget = -1L

        val nav = MusicNavState(initialTab = MusicTab.Home)

        rule.setContent {
            val controller = AppModeController(mode = AppMode.Music, onSelect = {})
            LumiereTheme {
                MusicRootContent(
                    controller = controller,
                    tv = false,
                    tvHasReturnedToMode = false,
                    nav = nav,
                    librarySnapshot = snapshot,
                    recentlyPlayed = listOf(t1),
                    recentlyAdded = listOf(t1, t2),
                    sourcesSnapshot = MusicSourcesStore.Snapshot(),
                    offlineSnapshot = MusicOfflineStore.Snapshot(),
                    playbackState = queueState,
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
                    lyricsPositionFlow = positionFlow,
                    onSeekTo = { seekTarget = it },
                    onToggleShuffle = {
                        shuffleToggles++
                        queueState = queueState.copy(shuffleEnabled = !queueState.shuffleEnabled)
                    },
                    onCycleRepeatMode = {
                        repeatCycles++
                        queueState = queueState.copy(repeatMode = queueState.repeatMode.next())
                    },
                    onRetryPlayback = { retried++ },
                    onLoadLyrics = { _, _ ->
                        lyricsCalls++
                        TrackLyricsOutcome.Available(syncedDoc, fromCache = true)
                    },
                )
            }
        }

        // Open Now Playing from mini bar
        rule.onNodeWithTag(MUSIC_MINI_BAR_TAG).performClick()
        rule.waitForIdle()
        rule.onNodeWithTag(MUSIC_NOW_PLAYING_TAG).assertIsDisplayed()
        assertEquals(0, rule.onAllNodesWithTag(MUSIC_MINI_BAR_TAG).fetchSemanticsNodes().size)
        assertEquals(1, lyricsCalls)

        // Buffering & recoverable playback error + Retry
        rule.onNodeWithText(L.musicNowBuffering).assertIsDisplayed()
        rule.onNodeWithText("Stream timed out").assertIsDisplayed()
        rule.onNodeWithText(L.musicActionRetry).performClick()
        assertEquals(1, retried)

        // Shuffle + Repeat cycle (Off -> All -> One shows "1" badge)
        rule.onNodeWithTag(MUSIC_NOW_SHUFFLE_TAG).performClick()
        rule.onNodeWithTag(MUSIC_NOW_REPEAT_TAG).performClick()
        rule.onNodeWithTag(MUSIC_NOW_REPEAT_TAG).performClick()
        rule.waitForIdle()
        assertEquals(1, shuffleToggles)
        assertEquals(2, repeatCycles)
        assertEquals(MusicRepeatMode.One, queueState.repeatMode)
        rule.onNodeWithText("1").assertIsDisplayed()

        // Transition to Playing + Open Synced Lyrics -> sees instrumental gap at 1_000ms
        queueState = queueState.copy(phase = MusicPlaybackPhase.Playing, error = null)
        positionFlow.value = 5_000L
        rule.waitForIdle()
        rule.onNodeWithTag(MUSIC_NOW_LYRIC_LINE_TAG).performScrollTo().assertIsDisplayed().assertTextEquals("First verse line")
        positionFlow.value = 8_000L
        rule.waitForIdle()
        assertEquals(0, rule.onAllNodesWithTag(MUSIC_NOW_LYRIC_LINE_TAG).fetchSemanticsNodes().size)
        rule.onNodeWithTag(MUSIC_NOW_LYRICS_CARD_TAG).performScrollTo()
        rule.onNodeWithText("Second verse line").assertIsDisplayed()
        assertEquals(0, rule.onAllNodes(hasText("First verse line")).fetchSemanticsNodes().size)
        positionFlow.value = 11_000L
        rule.waitForIdle()
        rule.onNodeWithTag(MUSIC_NOW_LYRIC_LINE_TAG).performScrollTo().assertIsDisplayed().assertTextEquals("Second verse line")
        positionFlow.value = 1_000L
        rule.onNodeWithTag(MUSIC_NOW_LYRICS_BTN_TAG).performScrollTo().performClick()
        rule.waitForIdle()
        rule.onNodeWithTag(MUSIC_LYRICS_SCREEN_TAG).assertIsDisplayed()
        assertEquals(1, lyricsCalls)
        rule.onNodeWithTag(MUSIC_LYRICS_INSTRUMENTAL_TAG).assertIsDisplayed()

        // Tapping a lyric line seeks to its timestamp
        rule.onNodeWithText("Second verse line").performClick()
        assertEquals(10_000L, seekTarget)

        // While paused, background emissions to positionFlow do not re-trigger lyric gap state
        queueState = queueState.copy(phase = MusicPlaybackPhase.Paused, positionMs = 5_000L)
        rule.waitForIdle()
        assertEquals(0, rule.onAllNodesWithTag(MUSIC_LYRICS_INSTRUMENTAL_TAG).fetchSemanticsNodes().size)
        positionFlow.value = 1_000L
        rule.waitForIdle()
        assertEquals(0, rule.onAllNodesWithTag(MUSIC_LYRICS_INSTRUMENTAL_TAG).fetchSemanticsNodes().size)
    }

    @Test
    @Config(sdk = [35], qualifiers = "w411dp-h891dp-port-night-xhdpi")
    fun `queue reorders removes confirms clear and lyrics handles plain and transient failure retry`() {
        FormFactor.override(false)
        Motion.reduced = true

        val t1 = sampleTrack(1L, "Track Alpha", "Artist 1")
        val t2 = sampleTrack(2L, "Track Beta", "Artist 2")
        val t3 = sampleTrack(3L, "Track Gamma", "Artist 3")
        val qItems = listOf(
            MusicQueueItem.fromLibraryTrack(t1),
            MusicQueueItem.fromLibraryTrack(t2),
            MusicQueueItem.fromLibraryTrack(t3),
        )
        var state by mutableStateOf(
            MusicQueueState(
                items = qItems,
                currentIndex = 0,
                phase = MusicPlaybackPhase.Ready,
                positionMs = 0L,
            ),
        )
        var lyricsAttempt = 0
        var cleared = 0
        val moved = mutableListOf<Pair<Int, Int>>()
        var removedIndex = -1

        val nav = MusicNavState(initialTab = MusicTab.Home)
        nav.openNowPlaying()
        nav.openLyrics()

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
                    sourcesSnapshot = MusicSourcesStore.Snapshot(),
                    offlineSnapshot = MusicOfflineStore.Snapshot(),
                    playbackState = state,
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
                    onMoveQueueItem = { from, to -> moved += from to to },
                    onRemoveQueueIndex = { idx -> removedIndex = idx },
                    onClearQueue = {
                        cleared++
                        state = state.copy(items = emptyList(), currentIndex = -1)
                    },
                    onLoadLyrics = { _, _ ->
                        lyricsAttempt++
                        if (lyricsAttempt == 1) {
                            TrackLyricsOutcome.TransientFailure("LRCLIB unavailable")
                        } else {
                            TrackLyricsOutcome.Available(
                                MusicLyricsDocument(
                                    providerId = "lrclib",
                                    kind = LyricsKind.Plain,
                                    plainLines = listOf("Plain verse one", "Plain verse two"),
                                ),
                                fromCache = false,
                            )
                        }
                    },
                )
            }
        }

        // First lyrics attempt failed -> retry recovers into plain lyrics mode
        rule.onNodeWithText("LRCLIB unavailable").assertIsDisplayed()
        rule.onNodeWithText(L.musicLyricsRetry).performClick()
        rule.waitForIdle()
        rule.onNodeWithText(L.musicLyricsPlainBadge).assertIsDisplayed()
        rule.onNodeWithText("Plain verse one").assertIsDisplayed()

        // Navigate back to Now Playing -> open Queue -> reorder, remove, confirm clear
        nav.openQueue()
        rule.waitForIdle()
        rule.onNodeWithTag(MUSIC_QUEUE_SCREEN_TAG).assertIsDisplayed()
        rule.onNodeWithText("Track Alpha").assertIsDisplayed()
        rule.onNodeWithText("Track Gamma").assertIsDisplayed()

        // Remove Track Gamma (last item) and Move Track Beta up
        val moveUpNodes = rule.onAllNodes(hasContentDescription(L.musicQueueMoveUp))
        moveUpNodes[1].performClick()
        assertEquals(listOf(1 to 0), moved)

        val removeNodes = rule.onAllNodes(hasContentDescription(L.musicQueueRemove))
        removeNodes[2].performClick()
        assertEquals(2, removedIndex)

        // Clear Queue asks for confirmation first: Cancel preserves, Clear executes
        rule.onNodeWithTag(MUSIC_QUEUE_CLEAR_BTN_TAG).performClick()
        rule.waitForIdle()
        rule.onNodeWithText(L.musicQueueClearTitle).assertIsDisplayed()
        rule.onNodeWithText(L.commonCancel).performClick()
        rule.waitForIdle()
        assertEquals(0, cleared)

        rule.onNodeWithTag(MUSIC_QUEUE_CLEAR_BTN_TAG).performClick()
        rule.waitForIdle()
        rule.onNodeWithText(L.musicQueueClearMessage).assertIsDisplayed()
        val clearButtons = rule.onAllNodes(hasText(L.musicQueueClear))
        clearButtons[clearButtons.fetchSemanticsNodes().lastIndex].performClick()
        rule.waitForIdle()
        assertEquals(1, cleared)
        assertTrue(state.items.isEmpty())
    }

    @Test
    @Config(sdk = [35], qualifiers = "w960dp-h540dp-land-television-night-xhdpi")
    fun `tv wide layout renders now playing controls cleanly and back unwinds stack`() {
        FormFactor.override(true)
        Motion.reduced = true

        val t1 = sampleTrack(10L, "Wide Screen Ballad", "TV Artist")
        val state = MusicQueueState(
            items = listOf(MusicQueueItem.fromLibraryTrack(t1)),
            currentIndex = 0,
            phase = MusicPlaybackPhase.Playing,
            playWhenReady = true,
            positionMs = 15_000L,
            trackDurationMs = 240_000L,
        )
        val nav = MusicNavState(initialTab = MusicTab.Library)
        nav.openNowPlaying()
        nav.openQueue()

        rule.setContent {
            val controller = AppModeController(mode = AppMode.Music, onSelect = {})
            LumiereTheme {
                MusicRootContent(
                    controller = controller,
                    tv = true,
                    tvHasReturnedToMode = false,
                    nav = nav,
                    librarySnapshot = MusicLibraryStore.Snapshot(tracksById = mapOf(t1.stableId to t1)),
                    recentlyPlayed = listOf(t1),
                    recentlyAdded = listOf(t1),
                    sourcesSnapshot = MusicSourcesStore.Snapshot(),
                    offlineSnapshot = MusicOfflineStore.Snapshot(),
                    playbackState = state,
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

        // Queue -> Back -> Now Playing -> Back -> Library -> Back -> Home
        rule.onNodeWithTag(MUSIC_QUEUE_SCREEN_TAG).assertIsDisplayed()
        rule.activity.onBackPressedDispatcher.onBackPressed()
        rule.waitForIdle()

        rule.onNodeWithTag(MUSIC_NOW_PLAYING_TAG).assertIsDisplayed()
        rule.onNodeWithText("Wide Screen Ballad").assertIsDisplayed()
        rule.onNodeWithTag(MUSIC_NOW_PLAY_PAUSE_TAG).assertIsDisplayed()

        rule.activity.onBackPressedDispatcher.onBackPressed()
        rule.waitForIdle()
        rule.onNodeWithTag(MUSIC_LIBRARY_SCREEN_TAG).assertIsDisplayed()

        rule.activity.onBackPressedDispatcher.onBackPressed()
        rule.waitForIdle()
        rule.onNodeWithTag(MUSIC_HOME_TAG).assertIsDisplayed()
    }

    @Test
    @Config(sdk = [35], qualifiers = "w411dp-h891dp-port-night-xhdpi")
    fun `now playing exposes cancel pill while offline download is running`() {
        FormFactor.override(false)
        Motion.reduced = true

        val t1 = sampleTrack(55L, "Long Track", "Band")
        val state = MusicQueueState(
            items = listOf(MusicQueueItem.fromLibraryTrack(t1)),
            currentIndex = 0,
            phase = MusicPlaybackPhase.Playing,
            playWhenReady = true,
            positionMs = 10_000L,
            trackDurationMs = 240_000L,
        )
        val offlineRunning = MusicOfflineEntry(
            stableId = t1.stableId,
            title = t1.title,
            artist = t1.artist,
            sizeBytes = 10_000_000L,
            downloadedBytes = 2_500_000L,
            stage = MusicDownloadStage.Running,
        )
        val nav = MusicNavState(initialTab = MusicTab.Home)
        nav.openNowPlaying()
        var cancelledId: MusicMessageId? = null

        rule.setContent {
            val controller = AppModeController(mode = AppMode.Music, onSelect = {})
            LumiereTheme {
                MusicRootContent(
                    controller = controller,
                    tv = false,
                    tvHasReturnedToMode = false,
                    nav = nav,
                    librarySnapshot = MusicLibraryStore.Snapshot(tracksById = mapOf(t1.stableId to t1)),
                    recentlyPlayed = emptyList(),
                    recentlyAdded = emptyList(),
                    sourcesSnapshot = MusicSourcesStore.Snapshot(),
                    offlineSnapshot = MusicOfflineStore.Snapshot(entriesById = mapOf(t1.stableId to offlineRunning)),
                    playbackState = state,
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
                    onCancelOffline = { cancelledId = it },
                    onRemoveOffline = {},
                    onTogglePlayPause = {},
                    onSkipNext = {},
                    onScanSourcesNow = {},
                    onRequestArtworkEnrich = {},
                )
            }
        }
        rule.waitForIdle()

        rule.onNodeWithTag(MUSIC_NOW_CANCEL_OFFLINE_BTN_TAG)
            .performScrollTo()
            .assertIsDisplayed()
            .performClick()
        assertEquals(t1.stableId, cancelledId)
    }

    @Test
    @Config(sdk = [35], qualifiers = "w411dp-h891dp-port-night-xhdpi")
    fun `artwork ring slider and waveform main slider sync with playback position and seek on touch`() {
        FormFactor.override(false)
        Motion.reduced = true

        val t1 = sampleTrack(77L, "Lift me up", "Rihanna")
        val state = MusicQueueState(
            items = listOf(MusicQueueItem.fromLibraryTrack(t1)),
            currentIndex = 0,
            phase = MusicPlaybackPhase.Playing,
            playWhenReady = true,
            positionMs = 0L,
            trackDurationMs = 240_000L,
        )
        val positionFlow = MutableStateFlow(60_000L)
        val nav = MusicNavState(initialTab = MusicTab.Home).apply { openNowPlaying() }
        val seeks = mutableListOf<Long>()

        rule.setContent {
            val controller = AppModeController(mode = AppMode.Music, onSelect = {})
            LumiereTheme {
                MusicRootContent(
                    controller = controller,
                    tv = false,
                    tvHasReturnedToMode = false,
                    nav = nav,
                    librarySnapshot = MusicLibraryStore.Snapshot(tracksById = mapOf(t1.stableId to t1)),
                    recentlyPlayed = listOf(t1),
                    recentlyAdded = listOf(t1),
                    sourcesSnapshot = MusicSourcesStore.Snapshot(),
                    offlineSnapshot = MusicOfflineStore.Snapshot(),
                    playbackState = state,
                    artworkCache = null,
                    storageLabel = null,
                    freeBytes = null,
                    isScanning = false,
                    scanStatusLabel = null,
                    lyricsPositionFlow = positionFlow,
                    onSeekTo = { seeks += it },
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

        // 60s / 240s == 0.25 synced across both sliders
        rule.onNodeWithTag(MUSIC_NOW_ARTWORK_SLIDER_TAG)
            .assertIsDisplayed()
            .assertRangeInfoEquals(ProgressBarRangeInfo(0.25f, 0f..1f))
        rule.onNodeWithTag(MUSIC_NOW_WAVEFORM_SLIDER_TAG)
            .assertIsDisplayed()
            .assertRangeInfoEquals(ProgressBarRangeInfo(0.25f, 0f..1f))

        // Live music tick moves both sliders to 50%
        positionFlow.value = 120_000L
        rule.waitForIdle()
        rule.onNodeWithTag(MUSIC_NOW_ARTWORK_SLIDER_TAG)
            .assertRangeInfoEquals(ProgressBarRangeInfo(0.50f, 0f..1f))
        rule.onNodeWithTag(MUSIC_NOW_WAVEFORM_SLIDER_TAG)
            .assertRangeInfoEquals(ProgressBarRangeInfo(0.50f, 0f..1f))

        // Tapping 75% along waveform bar seeks to ~180_000ms
        rule.onNodeWithTag(MUSIC_NOW_WAVEFORM_SLIDER_TAG).performTouchInput {
            click(Offset(width * 0.75f, centerY))
        }
        rule.waitForIdle()
        assertEquals(1, seeks.size)
        assertTrue("Expected waveform seek ~180000ms, got ${seeks.last()}", seeks.last() in 175_000L..185_000L)

        // Tapping outer bottom-center perimeter of artwork ring seeks to ~50% (120_000ms)
        rule.onNodeWithTag(MUSIC_NOW_ARTWORK_SLIDER_TAG).performTouchInput {
            click(Offset(centerX, bottom - 6f))
        }
        rule.waitForIdle()
        assertEquals(2, seeks.size)
        assertTrue("Expected artwork ring bottom seek ~120000ms, got ${seeks.last()}", seeks.last() in 115_000L..125_000L)
    }
}
