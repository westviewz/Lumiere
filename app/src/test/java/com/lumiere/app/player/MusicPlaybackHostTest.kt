package com.lumiere.app.player

import android.app.Notification
import android.content.Context
import android.os.Looper
import java.time.Duration
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.SimpleBasePlayer
import androidx.media3.session.MediaSession
import androidx.test.core.app.ApplicationProvider
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.lumiere.app.data.AccountBook
import com.lumiere.app.data.AccountRules
import com.lumiere.app.data.AccountStamp
import com.lumiere.app.data.Accounts
import com.lumiere.app.data.Profile
import com.lumiere.app.music.ArtworkSourcePriority
import com.lumiere.app.music.LrcParser
import com.lumiere.app.music.LrclibLyricsProvider
import com.lumiere.app.music.LyricsKind
import com.lumiere.app.music.MusicArtworkCache
import com.lumiere.app.music.MusicBrainzArtworkProvider
import com.lumiere.app.music.MusicDiscoveryRepository
import com.lumiere.app.music.MusicLibraryRepository
import com.lumiere.app.music.MusicLibraryStore
import com.lumiere.app.music.MusicLibraryTrack
import com.lumiere.app.music.MusicLyricsDocument
import com.lumiere.app.music.MusicMessageId
import com.lumiere.app.music.MusicMetadataNormalizer
import com.lumiere.app.music.MusicPlaybackPhase
import com.lumiere.app.music.MusicPlaybackStore
import com.lumiere.app.music.MusicQueueItem
import com.lumiere.app.music.MusicRepeatMode
import com.lumiere.app.music.MusicSourcesStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MusicPlaybackHostTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var tempDir: File
    private lateinit var testScope: CoroutineScope

    private class FakeMusicPlayer(
        private val durationMsValue: Long = 120_000L,
    ) : SimpleBasePlayer(Looper.getMainLooper()) {

        var currentItem: MediaItem? = null
        var overrideMetadata: MediaMetadata? = null
        var playWhenReadyFlag: Boolean = false
        var playbackStateCode: Int = STATE_IDLE
        var suppressionReasonCode: Int = PLAYBACK_SUPPRESSION_REASON_NONE
        var positionMsValue: Long = 0L
        var prepareCalls: Int = 0
        var releaseCalls: Int = 0
        var stopCalls: Int = 0

        override fun getState(): State {
            val item = currentItem
            val effectiveMeta = overrideMetadata ?: item?.mediaMetadata
            val playlist = if (item != null) {
                listOf(
                    MediaItemData.Builder(item.mediaId.ifEmpty { "music-item" })
                        .setMediaItem(item)
                        .setMediaMetadata(effectiveMeta ?: MediaMetadata.EMPTY)
                        .setDurationUs(durationMsValue * 1000L)
                        .setIsSeekable(true)
                        .build(),
                )
            } else {
                emptyList()
            }
            return State.Builder()
                .setAvailableCommands(
                    Player.Commands.Builder().addAll(
                        Player.COMMAND_PLAY_PAUSE,
                        Player.COMMAND_PREPARE,
                        Player.COMMAND_STOP,
                        Player.COMMAND_RELEASE,
                        Player.COMMAND_SET_MEDIA_ITEM,
                        Player.COMMAND_CHANGE_MEDIA_ITEMS,
                        Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM,
                        Player.COMMAND_SEEK_BACK,
                        Player.COMMAND_SEEK_FORWARD,
                        Player.COMMAND_GET_CURRENT_MEDIA_ITEM,
                        Player.COMMAND_GET_METADATA,
                        Player.COMMAND_GET_TIMELINE,
                    ).build(),
                )
                .setPlaylist(playlist)
                .setPlaylistMetadata(effectiveMeta ?: MediaMetadata.EMPTY)
                .setPlaybackState(playbackStateCode)
                .setPlayWhenReady(playWhenReadyFlag, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
                .setPlaybackSuppressionReason(suppressionReasonCode)
                .setContentPositionMs { positionMsValue }
                .build()
        }

        override fun handleSetMediaItems(
            mediaItems: List<MediaItem>,
            startIndex: Int,
            startPositionMs: Long,
        ): ListenableFuture<*> {
            currentItem = mediaItems.getOrNull(startIndex.coerceAtLeast(0))
            if (startPositionMs != C.TIME_UNSET && startPositionMs >= 0L) {
                positionMsValue = startPositionMs
            } else if (mediaItems.isEmpty()) {
                positionMsValue = 0L
            }
            return Futures.immediateVoidFuture()
        }

        override fun handleReplaceMediaItems(
            fromIndex: Int,
            toIndex: Int,
            mediaItems: List<MediaItem>,
        ): ListenableFuture<*> {
            currentItem = mediaItems.firstOrNull()
            return Futures.immediateVoidFuture()
        }

        override fun handleRemoveMediaItems(fromIndex: Int, toIndex: Int): ListenableFuture<*> {
            if (fromIndex <= 0 && toIndex >= 1) {
                currentItem = null
                positionMsValue = 0L
            }
            return Futures.immediateVoidFuture()
        }

        override fun handlePrepare(): ListenableFuture<*> {
            prepareCalls++
            playbackStateCode = STATE_READY
            return Futures.immediateVoidFuture()
        }

        override fun handleSetPlayWhenReady(playWhenReady: Boolean): ListenableFuture<*> {
            playWhenReadyFlag = playWhenReady
            return Futures.immediateVoidFuture()
        }

        override fun handleSeek(mediaItemIndex: Int, positionMs: Long, seekCommand: Int): ListenableFuture<*> {
            positionMsValue = positionMs.coerceAtLeast(0L)
            if (playbackStateCode == STATE_ENDED) {
                playbackStateCode = STATE_READY
            }
            return Futures.immediateVoidFuture()
        }

        override fun handleStop(): ListenableFuture<*> {
            stopCalls++
            playWhenReadyFlag = false
            playbackStateCode = STATE_IDLE
            return Futures.immediateVoidFuture()
        }

        override fun handleRelease(): ListenableFuture<*> {
            releaseCalls++
            return Futures.immediateVoidFuture()
        }

        fun simulateAudioFocusLossTransient() {
            suppressionReasonCode = PLAYBACK_SUPPRESSION_REASON_TRANSIENT_AUDIO_FOCUS_LOSS
            invalidateState()
        }

        fun simulateAudioFocusRegained() {
            suppressionReasonCode = PLAYBACK_SUPPRESSION_REASON_NONE
            invalidateState()
        }

        fun simulateBecomingNoisyPause() {
            playWhenReadyFlag = false
            invalidateState()
        }

        fun simulateTrackEnded() {
            positionMsValue = durationMsValue
            playbackStateCode = STATE_ENDED
            playWhenReadyFlag = false
            invalidateState()
        }

        fun advancePosition(posMs: Long) {
            positionMsValue = posMs.coerceIn(0L, durationMsValue)
            invalidateState()
        }

        fun simulateEmbeddedArtwork(bytes: ByteArray) {
            val baseMeta = overrideMetadata ?: currentItem?.mediaMetadata ?: MediaMetadata.EMPTY
            overrideMetadata = baseMeta.buildUpon()
                .setArtworkData(bytes, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
                .build()
            invalidateState()
        }
    }

    private class RecordingServiceBridge : MusicPlaybackServiceBridge {
        var activeSession: MediaSession? = null
        var lastPlayWhenReady: Boolean = false
        var startCount: Int = 0
        var stopCount: Int = 0
        var notifyStoppedCount: Int = 0
        var lastOnStop: (() -> Unit)? = null
        var lastOnCannotContinue: (() -> Unit)? = null
        var startResult: Boolean = true

        override fun start(
            context: Context,
            session: MediaSession,
            playWhenReady: Boolean,
            onStop: () -> Unit,
            onCannotContinue: () -> Unit,
        ): Boolean {
            startCount++
            activeSession = session
            lastPlayWhenReady = playWhenReady
            lastOnStop = onStop
            lastOnCannotContinue = onCannotContinue
            return if (startResult) true else {
                activeSession = null
                false
            }
        }

        override fun stop(context: Context) {
            stopCount++
            activeSession = null
            lastOnStop = null
            lastOnCannotContinue = null
        }

        override fun setPlayWhenReady(playWhenReady: Boolean) {
            lastPlayWhenReady = playWhenReady
        }

        override fun notifyStopped(context: Context) {
            notifyStoppedCount++
        }

        override fun clearStopped(context: Context) = Unit
    }

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("lumiere-music-host").toFile()
        testScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        SharedPlaybackCoordinator.resetForTest()
        switchProfile(null)
    }

    @After
    fun tearDown() {
        PlaybackService.stop(context)
        SharedPlaybackCoordinator.resetForTest()
        switchProfile(null)
        testScope.cancel()
        tempDir.deleteRecursively()
    }

    private fun switchProfile(folder: String?) {
        val book: AccountBook = Accounts.open(File(context.filesDir, "music-test-accounts").apply { mkdirs() })
        val targetId = folder ?: AccountRules.ADOPTED_ID
        book.update { current ->
            val updatedProfiles = if (folder != null && current.profiles.none { it.id == folder }) {
                current.profiles + Profile(folder, folder)
            } else {
                current.profiles
            }
            current.copy(profiles = updatedProfiles, activeId = targetId)
        }
    }

    private fun idleMain(ms: Long = 500L) {
        repeat(10) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms / 10)) }
    }

    private fun track(idx: Int, artKey: String = ""): MusicQueueItem = MusicQueueItem(
        stableId = MusicMessageId(-50L, idx.toLong()),
        title = "Track $idx",
        artist = "Artist $idx",
        album = "Album $idx",
        durationSec = 120,
        mimeType = "audio/mpeg",
        format = "MP3",
        artworkCacheKey = artKey,
        mediaUri = "file:///music/t$idx.mp3",
    )

    @Test
    fun `shared coordinator enforces single player exclusivity between Music and Video while preserving queue and position`() = runBlocking {
        val store = MusicPlaybackStore(File(tempDir, "store"))
        val fakePlayers = ArrayList<FakeMusicPlayer>()
        val bridge = RecordingServiceBridge()
        val controller = MusicPlaybackController(
            context = context,
            store = store,
            playerFactory = { FakeMusicPlayer().also { fakePlayers += it } },
            serviceBridge = bridge,
            scope = testScope,
        )

        val tracks = listOf(track(1), track(2))
        controller.playTracks(tracks, startIndex = 0, playWhenReady = true)
        idleMain()

        assertEquals(1, fakePlayers.size)
        val firstPlayer = fakePlayers.single()
        assertEquals(SharedPlaybackCoordinator.Owner.Music, SharedPlaybackCoordinator.owner.value)
        assertEquals(MusicPlaybackPhase.Playing, controller.state.value.phase)
        assertNotNull(bridge.activeSession)

        // Advance to 34s in Track 1
        firstPlayer.advancePosition(34_000L)
        idleMain()
        assertEquals(34_000L, controller.currentPositionMs())

        // Video Mode starts: synchronously yields Music and releases its player/session cleanly
        val videoTokenA = Any()
        val videoTokenB = Any()
        val videoAYielded = AtomicBoolean(false)
        SharedPlaybackCoordinator.acquireForVideo(videoTokenA) { videoAYielded.set(true) }
        idleMain()

        assertEquals(SharedPlaybackCoordinator.Owner.Video, SharedPlaybackCoordinator.owner.value)
        assertEquals(1, firstPlayer.releaseCalls)
        assertNull(bridge.activeSession)
        assertTrue(controller.state.value.pausedForVideo)
        assertEquals(MusicPlaybackPhase.Paused, controller.state.value.phase)
        assertEquals(34_000L, controller.state.value.positionMs)
        assertEquals(34_000L, MusicPlaybackStore(File(tempDir, "store")).currentState().positionMs)

        // Releasing wrong token must not clear active Video ownership
        SharedPlaybackCoordinator.releaseVideo(videoTokenB)
        assertEquals(SharedPlaybackCoordinator.Owner.Video, SharedPlaybackCoordinator.owner.value)
        SharedPlaybackCoordinator.releaseVideo(videoTokenA)
        assertEquals(SharedPlaybackCoordinator.Owner.None, SharedPlaybackCoordinator.owner.value)

        // Switching back to Music builds a fresh player at saved 34s position without rebuilding queue
        controller.play()
        idleMain()
        assertEquals(2, fakePlayers.size)
        val resumedPlayer = fakePlayers.last()
        assertEquals(34_000L, resumedPlayer.positionMsValue)
        assertEquals(SharedPlaybackCoordinator.Owner.Music, SharedPlaybackCoordinator.owner.value)

        // Active foreground Video host yields cleanly when Music acquires ownership even mid-async transition
        val rapidVideoToken = Any()
        val rapidVideoYielded = AtomicBoolean(false)
        SharedPlaybackCoordinator.acquireForVideo(rapidVideoToken) { rapidVideoYielded.set(true) }
        assertTrue(SharedPlaybackCoordinator.isVideoOwner(rapidVideoToken))
        idleMain()
        controller.play()
        idleMain()
        assertTrue(rapidVideoYielded.get())
        assertFalse(SharedPlaybackCoordinator.isVideoOwner(rapidVideoToken))
        assertEquals(SharedPlaybackCoordinator.Owner.Music, SharedPlaybackCoordinator.owner.value)
        // Late releaseVideo from the torn-down activity must not clear active Music ownership
        SharedPlaybackCoordinator.releaseVideo(rapidVideoToken)
        assertEquals(SharedPlaybackCoordinator.Owner.Music, SharedPlaybackCoordinator.owner.value)

        controller.release()
    }

    @Test
    fun `background PlaybackService lifecycle session controls audio focus noisy unplug repeat and track end`() = runBlocking {
        val store = MusicPlaybackStore(File(tempDir, "store-svc"))
        val fakePlayer = FakeMusicPlayer(durationMsValue = 60_000L)
        val libraryStore = MusicLibraryStore(File(tempDir, "lib"))
        val sourcesStore = MusicSourcesStore(File(tempDir, "lib"))
        val repo = MusicLibraryRepository(libraryStore, MusicDiscoveryRepository(sourcesStore))
        libraryStore.upsertTrack(
            MusicLibraryTrack(chatId = -50L, messageId = 1L, title = "Song One", artist = "Band", durationSec = 60),
        )
        libraryStore.upsertTrack(
            MusicLibraryTrack(chatId = -50L, messageId = 2L, title = "Song Two", artist = "Band", durationSec = 60),
        )

        val controller = MusicPlaybackController(
            context = context,
            store = store,
            libraryRepository = repo,
            playerFactory = { fakePlayer },
            serviceBridge = AndroidPlaybackServiceBridge,
            scope = testScope,
        )

        // Use real Robolectric PlaybackService lifecycle
        controller.playTracks(listOf(track(1), track(2)), startIndex = 0, playWhenReady = true)
        idleMain()

        assertTrue(PlaybackService.running)
        val svc = Robolectric.buildService(PlaybackService::class.java).create().startCommand(0, 1).get()
        idleMain()
        val notification = shadowOf(svc).lastForegroundNotification
        assertNotNull(notification)
        assertFalse(shadowOf(svc).isForegroundStopped)
        assertEquals(PlaybackService.CHANNEL_ID, notification!!.channelId)
        assertEquals("Track 1", notification.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString())

        val session = svc.sessions.single()
        assertEquals(1, repo.trackById(MusicMessageId(-50L, 1L))?.playCount)

        // Notification / headset MusicSessionPlayer controls drive Next, Previous, Repeat, Shuffle
        val exposed = session.player
        assertTrue(exposed.isCommandAvailable(Player.COMMAND_SEEK_TO_NEXT))
        assertTrue(exposed.isCommandAvailable(Player.COMMAND_SET_REPEAT_MODE))
        assertTrue(exposed.isCommandAvailable(Player.COMMAND_SET_SHUFFLE_MODE))

        exposed.seekToNext()
        idleMain()
        assertEquals(1, controller.state.value.currentIndex)
        assertEquals(MusicMessageId(-50L, 2L), controller.state.value.activeTrack?.stableId)

        // Transient audio focus loss pauses indicator without dropping queue or user intent
        fakePlayer.simulateAudioFocusLossTransient()
        idleMain()
        assertEquals(MusicPlaybackPhase.Paused, controller.state.value.phase)
        assertTrue(controller.state.value.playWhenReady)

        fakePlayer.simulateAudioFocusRegained()
        idleMain()
        assertEquals(MusicPlaybackPhase.Playing, controller.state.value.phase)

        // Becoming noisy (headphone unplug) pauses playback cleanly and drops foreground grace
        fakePlayer.simulateBecomingNoisyPause()
        idleMain()
        assertEquals(MusicPlaybackPhase.Paused, controller.state.value.phase)
        assertFalse(controller.state.value.playWhenReady)

        // Repeat One replays current track on natural completion; Repeat Off finishes cleanly at tail
        exposed.repeatMode = Player.REPEAT_MODE_ONE
        idleMain()
        assertEquals(MusicRepeatMode.One, controller.state.value.repeatMode)
        controller.play()
        idleMain()
        fakePlayer.simulateTrackEnded()
        idleMain()
        assertEquals(1, controller.state.value.currentIndex)
        assertEquals(0L, controller.state.value.positionMs)

        exposed.repeatMode = Player.REPEAT_MODE_OFF
        idleMain()
        fakePlayer.simulateTrackEnded()
        idleMain()
        assertEquals(MusicPlaybackPhase.Ended, controller.state.value.phase)
        assertFalse(controller.state.value.playWhenReady)

        // Notification stop releases player & tears down PlaybackService while preserving queue on disk
        exposed.stop()
        idleMain()
        assertFalse(PlaybackService.running)
        assertEquals(1, fakePlayer.releaseCalls)

        svc.onDestroy()
        controller.release()
    }

    @Test
    fun `lyrics position stream privacy masking and profile isolation behave safely`() = runBlocking {
        val storeDir = File(tempDir, "store-meta")
        val store = MusicPlaybackStore(storeDir)
        val artCache = MusicArtworkCache(File(tempDir, "art"))
        val fakeArt = ByteArray(MusicBrainzArtworkProvider.MIN_IMAGE_BYTES + 16).apply {
            this[0] = 0xFF.toByte()
            this[1] = 0xD8.toByte()
            this[2] = 0xFF.toByte()
        }
        val artKey = artCache.putImage("https://example.test/cover.jpg", fakeArt)!!

        val fakePlayer = FakeMusicPlayer(durationMsValue = 90_000L)
        val bridge = RecordingServiceBridge()
        var isPrivate = false

        val controller = MusicPlaybackController(
            context = context,
            store = store,
            artworkCache = artCache,
            playerFactory = { fakePlayer },
            serviceBridge = bridge,
            sessionPrivateProvider = { isPrivate },
            scope = testScope,
        )

        val t = track(1, artKey = artKey)
        controller.playTracks(listOf(t), playWhenReady = true)
        idleMain()

        assertEquals("Track 1", fakePlayer.currentItem?.mediaMetadata?.title?.toString())
        assertEquals("Artist 1", fakePlayer.currentItem?.mediaMetadata?.artist?.toString())
        assertNotNull(fakePlayer.currentItem?.mediaMetadata?.artworkData)
        val preparesBeforePrivacyToggle = fakePlayer.prepareCalls

        // App Lock activation redacts lock-screen metadata in place without re-preparing ExoPlayer
        isPrivate = true
        controller.refreshSessionMetadata()
        idleMain()
        assertEquals(preparesBeforePrivacyToggle, fakePlayer.prepareCalls)
        assertEquals("", fakePlayer.currentItem?.mediaMetadata?.artist?.toString())
        assertEquals("", fakePlayer.currentItem?.mediaMetadata?.albumTitle?.toString())

        // Millisecond position feeds Phase 5 LRC timeline cleanly
        val lrcRaw = "[00:05.00] Alpha\n[00:10.00] Beta\n[00:20.00] Gamma"
        val doc = MusicLyricsDocument(
            providerId = LrclibLyricsProvider.PROVIDER_ID,
            kind = LyricsKind.Synced,
            rawSyncedLrc = lrcRaw,
            syncedLines = LrcParser.parse(lrcRaw).lines,
        )
        controller.seekTo(12_345L)
        idleMain()
        assertEquals(12_345L, controller.lyricsSyncPositionMs.value)
        assertEquals("Beta", doc.stateAt(controller.currentPositionMs()).activeLine?.text)

        // Switching Telegram profiles saves old profile position and isolates new profile cleanly
        val profileA: AccountStamp = Accounts.stamp
        val profileB = "profileB-${System.nanoTime()}"
        switchProfile(profileB)
        idleMain()
        assertTrue(controller.state.value.isEmpty)
        assertNull(bridge.activeSession)

        switchProfile(profileA.folder)
        idleMain()
        assertEquals(12_345L, controller.state.value.positionMs)

        // Background foreground-start refusal triggers notification notice cleanly without crash
        bridge.startResult = false
        controller.play()
        idleMain()
        assertEquals(1, bridge.notifyStoppedCount)
        assertFalse(controller.state.value.playWhenReady)

        controller.release()
    }

    @Test
    fun `slow resolution on next track and resume after video advance without repeating previous song`() = runBlocking {
        val store = MusicPlaybackStore(File(tempDir, "store-advance"))
        val players = mutableListOf<FakeMusicPlayer>()
        lateinit var currentPlayer: FakeMusicPlayer
        val bridge = RecordingServiceBridge()
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()

        val controller = MusicPlaybackController(
            context = context,
            store = store,
            sourceResolver = MusicMediaSourceResolver { item, _ ->
                if (item.messageId == 2L) gate.await()
                MusicResolvedMediaSource(uri = item.mediaUri ?: "file:///music/${item.messageId}.mp3", mimeType = "audio/mpeg", isLocal = true)
            },
            playerFactory = {
                FakeMusicPlayer(durationMsValue = 45_000L).also {
                    currentPlayer = it
                    players += it
                }
            },
            serviceBridge = bridge,
            scope = testScope,
        )

        val t1 = track(1)
        val t2 = track(2)
        controller.playTracks(listOf(t1, t2), startIndex = 0, playWhenReady = true)
        idleMain()
        assertEquals(t1.stableId.let { "${it.chatId}:${it.messageId}" }, currentPlayer.currentItem?.mediaId)

        // Yield for Video Mode then return and resume Track 1
        val videoToken = Any()
        SharedPlaybackCoordinator.acquireForVideo(videoToken) {}
        idleMain()
        assertEquals(1, currentPlayer.releaseCalls)
        SharedPlaybackCoordinator.releaseVideo(videoToken)
        controller.play()
        idleMain()
        assertEquals(2, players.size)
        assertEquals("${t1.chatId}:${t1.messageId}", currentPlayer.currentItem?.mediaId)

        // Track 1 ends -> Track 2 resolution suspends behind gate; old MediaItem must be cleared so
        // an intermediate play() cannot restart Track 1 while waiting for Track 2!
        currentPlayer.simulateTrackEnded()
        idleMain()
        assertEquals(t2.stableId, controller.state.value.activeTrack?.stableId)
        assertNull(currentPlayer.currentItem)
        controller.play()
        idleMain()
        assertNull(currentPlayer.currentItem)

        gate.complete(Unit)
        idleMain()
        assertEquals("${t2.chatId}:${t2.messageId}", currentPlayer.currentItem?.mediaId)
        assertEquals(t2.stableId, controller.state.value.activeTrack?.stableId)
        controller.release()
    }

    @Test
    fun `shared coordinator builds ExoPlayer with music audio attributes and noisy pause`() {
        val exo = SharedPlaybackCoordinator.buildSharedMusicPlayer(context)
        try {
            assertEquals(C.AUDIO_CONTENT_TYPE_MUSIC, exo.audioAttributes.contentType)
            assertEquals(C.USAGE_MEDIA, exo.audioAttributes.usage)
            assertFalse(exo.isReleased)
        } finally {
            exo.release()
            assertTrue(exo.isReleased)
        }
    }

    @Test
    fun `mediaSession and notification expose artist seek previous threshold and shuffle controls`() = runBlocking {
        val store = MusicPlaybackStore(File(tempDir, "store-controls"))
        val fakePlayer = FakeMusicPlayer(durationMsValue = 90_000L)
        val controller = MusicPlaybackController(
            context = context,
            store = store,
            playerFactory = { fakePlayer },
            serviceBridge = AndroidPlaybackServiceBridge,
            scope = testScope,
        )

        val tracks = listOf(track(1), track(2), track(3))
        controller.playTracks(tracks, startIndex = 0, playWhenReady = true)
        idleMain()

        val svc = Robolectric.buildService(PlaybackService::class.java).create().startCommand(0, 1).get()
        idleMain()
        val notification = shadowOf(svc).lastForegroundNotification
        assertNotNull(notification)
        assertEquals("Track 1", notification!!.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString())
        assertEquals("Artist 1", notification.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString())

        val exposed = svc.sessions.single().player
        // Seeking through MediaSession / lock screen updates controller and lyrics sync position
        exposed.seekTo(25_000L)
        idleMain()
        assertEquals(25_000L, fakePlayer.positionMsValue)
        assertEquals(25_000L, controller.currentPositionMs())

        // Previous beyond 3s restarts current track instead of skipping backward
        exposed.seekToPrevious()
        idleMain()
        assertEquals(0, controller.state.value.currentIndex)
        assertEquals(0L, fakePlayer.positionMsValue)

        // Advance to Track 2, then Previous near 0ms goes back to Track 1
        exposed.seekToNext()
        idleMain()
        assertEquals(1, controller.state.value.currentIndex)
        assertEquals(MusicMessageId(-50L, 2L), controller.state.value.activeTrack?.stableId)
        assertTrue(exposed.isCommandAvailable(Player.COMMAND_SEEK_TO_PREVIOUS))

        exposed.seekToPrevious()
        idleMain()
        assertEquals(0, controller.state.value.currentIndex)
        assertEquals(MusicMessageId(-50L, 1L), controller.state.value.activeTrack?.stableId)

        // Shuffle toggle through MediaSession enables shuffle while keeping current Track 1 pinned first
        exposed.shuffleModeEnabled = true
        idleMain()
        assertTrue(controller.state.value.shuffleEnabled)
        assertEquals(MusicMessageId(-50L, 1L), controller.state.value.activeTrack?.stableId)

        exposed.stop()
        idleMain()
        svc.onDestroy()
        controller.release()
    }

    @Test
    fun `embedded cover art emitted by player metadata updates artwork cache library and active track`() = runBlocking {
        val libStore = MusicLibraryStore(File(tempDir, "lib-art"))
        val srcStore = MusicSourcesStore(File(tempDir, "src-art"))
        val artCache = MusicArtworkCache(File(tempDir, "art-cache"))
        val discRepo = MusicDiscoveryRepository(srcStore)
        val libRepo = MusicLibraryRepository(libStore, discRepo)

        val libTrack = MusicMetadataNormalizer.refreshGroupingKeys(
            MusicLibraryTrack(
                chatId = -90L,
                messageId = 7L,
                title = "Kiliye (From ARM)",
                artist = "Dhibu Ninan Thomas",
                mimeType = "audio/mp4",
                format = "M4A",
                durationSec = 272,
            ),
        )
        assertTrue(libStore.upsertTrack(libTrack))

        val fakePlayer = FakeMusicPlayer(durationMsValue = 272_000L)
        val controller = MusicPlaybackController(
            context = context,
            store = MusicPlaybackStore(File(tempDir, "pb-art")),
            libraryRepository = libRepo,
            artworkCache = artCache,
            playerFactory = { fakePlayer },
            serviceBridge = RecordingServiceBridge(),
            scope = testScope,
        )

        controller.playTracks(
            listOf(MusicQueueItem.fromLibraryTrack(libTrack, mediaUri = "file:///music/kiliye.m4a")),
            startIndex = 0,
            playWhenReady = true,
        )
        idleMain()

        val jpegBytes = ByteArray(128).apply {
            this[0] = 0xFF.toByte()
            this[1] = 0xD8.toByte()
            this[2] = 0xFF.toByte()
            this[3] = 0xE0.toByte()
        }
        fakePlayer.simulateEmbeddedArtwork(jpegBytes)
        val expectedKey = MusicArtworkCache.embeddedCacheKey(libTrack.stableId)
        val deadline = System.currentTimeMillis() + 5_000L
        while (controller.state.value.activeTrack?.artworkCacheKey != expectedKey && System.currentTimeMillis() < deadline) {
            idleMain(50L)
            kotlinx.coroutines.delay(25L)
        }
        assertEquals(expectedKey, controller.state.value.activeTrack?.artworkCacheKey)
        assertNotNull(artCache.imageByKey(expectedKey))
        val updatedLib = libRepo.trackById(libTrack.stableId)!!
        assertTrue(updatedLib.hasEmbeddedArtwork)
        assertEquals(ArtworkSourcePriority.Embedded, updatedLib.artworkPriority)
        assertEquals(expectedKey, updatedLib.artworkCacheKey)
        controller.release()
    }
    @Test fun `pause taps while loading and repeated play pause respect latest intent`() = runBlocking {
        val fake = FakeMusicPlayer()
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val controller = MusicPlaybackController(context = context,
            store = MusicPlaybackStore(File(tempDir, "pause-regression")),
            sourceResolver = MusicMediaSourceResolver { item, _ ->
                gate.await()
                MusicResolvedMediaSource(uri = item.mediaUri.orEmpty(), mimeType = "audio/mpeg", isLocal = true)
            }, playerFactory = { fake }, serviceBridge = RecordingServiceBridge(), scope = testScope)
        try {
            controller.playTracks(listOf(track(1)), playWhenReady = true)
            idleMain()
            assertTrue(controller.state.value.playWhenReady)
            controller.togglePlayPause()
            assertFalse(controller.state.value.playWhenReady)
            gate.complete(Unit)
            idleMain()
            assertFalse(fake.playWhenReady)
            repeat(3) {
                controller.togglePlayPause(); idleMain()
                assertTrue(fake.playWhenReady)
                assertTrue(controller.state.value.playWhenReady)
                controller.togglePlayPause(); idleMain()
                assertFalse(fake.playWhenReady)
                assertFalse(controller.state.value.playWhenReady)
            }
        } finally { controller.release() }
    }

}
