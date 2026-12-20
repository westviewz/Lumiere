package com.lumiere.app.player

import android.content.Context
import android.net.Uri
import android.os.Looper
import androidx.media3.common.C
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.test.core.app.ApplicationProvider
import com.lumiere.app.data.AccountBook
import com.lumiere.app.data.AccountRules
import com.lumiere.app.data.AccountStamp
import com.lumiere.app.data.Accounts
import com.lumiere.app.data.GoneReason
import com.lumiere.app.data.LocalFileAvailability
import com.lumiere.app.data.Profile
import com.lumiere.app.music.DiscoveredMusicTrack
import com.lumiere.app.music.MusicCacheProtection
import com.lumiere.app.music.MusicFileResolution
import com.lumiere.app.music.MusicLibraryTrack
import com.lumiere.app.music.MusicMessageId
import com.lumiere.app.music.MusicMetadataNormalizer
import com.lumiere.app.music.MusicPlaybackPhase
import com.lumiere.app.music.MusicPlaybackStore
import com.lumiere.app.music.MusicQueueItem
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MusicPhase7StreamTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var tempDir: File
    private lateinit var testScope: CoroutineScope

    private class FakeByteWindow(
        private val fullBytesByFileId: Map<Int, ByteArray>,
        private val failOpenOnFileIds: MutableMap<Int, IOException> = mutableMapOf(),
        private val failReadAtOffsetByFileId: MutableMap<Pair<Int, Long>, IOException> = mutableMapOf(),
        private val completeUpFront: Boolean = false,
    ) : MusicByteWindow {

        override var fileId: Int = -1
        override var size: Long = 0L
        override var completed: Boolean = completeUpFront

        val requestedOffsets = mutableListOf<Long>()
        val awaitedOffsets = mutableListOf<Long>()
        val readRanges = mutableListOf<LongRange>()
        var closedCount = 0

        override fun watch(fileId: Int) {
            this.fileId = fileId
        }

        override suspend fun lookUp(): Long {
            failOpenOnFileIds.remove(fileId)?.let { throw it }
            val data = fullBytesByFileId[fileId] ?: throw IOException("Telegram lost track of file $fileId")
            size = data.size.toLong()
            return size
        }

        override suspend fun requestUnlessOnDisk(offset: Long) {
            requestedOffsets += offset
        }

        override fun cachedAvailable(target: Long): Long? {
            if (!completed) return null
            val data = fullBytesByFileId[fileId] ?: return null
            val avail = (data.size.toLong() - target).coerceAtLeast(0L)
            return if (avail > 0L) avail else null
        }

        override suspend fun awaitBytesAt(target: Long): Long {
            awaitedOffsets += target
            val data = fullBytesByFileId[fileId] ?: throw IOException("File $fileId disappeared")
            return minOf(16_384L, (data.size.toLong() - target).coerceAtLeast(0L))
        }

        override fun read(position: Long, buffer: ByteArray, offset: Int, length: Int): Int {
            failReadAtOffsetByFileId.remove(fileId to position)?.let { throw it }
            val data = fullBytesByFileId[fileId] ?: throw IOException("File $fileId disappeared")
            if (position >= data.size) return -1
            val count = minOf(length.toLong(), data.size.toLong() - position).toInt()
            System.arraycopy(data, position.toInt(), buffer, offset, count)
            readRanges += position until (position + count)
            return count
        }

        override fun close() {
            closedCount++
        }
    }

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("lumiere-music-p7-stream").toFile()
        testScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        SharedPlaybackCoordinator.resetForTest()
        MusicCacheProtection.clearAll()
        switchProfile(null)
    }

    @After
    fun tearDown() {
        MusicCacheProtection.clearAll()
        SharedPlaybackCoordinator.resetForTest()
        switchProfile(null)
        testScope.cancel()
        tempDir.deleteRecursively()
    }

    private fun switchProfile(folder: String?) {
        val book: AccountBook = Accounts.open(File(context.filesDir, "music-p7-accounts").apply { mkdirs() })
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

    private fun deterministicBytes(length: Int): ByteArray =
        ByteArray(length) { idx -> ((idx * 31 + 7) and 0xFF).toByte() }

    private fun discoveredFrom(track: MusicLibraryTrack, fileId: Int = track.cachedFileId): DiscoveredMusicTrack =
        DiscoveredMusicTrack(
            chatId = track.chatId,
            messageId = track.messageId,
            fileId = fileId,
            title = track.title,
            artist = track.artist,
            fileName = track.rawFileName,
            mimeType = track.mimeType,
            format = track.format,
            durationSec = track.durationSec,
            sizeBytes = track.sizeBytes,
            canBeSaved = track.canBeSaved,
            rawTitle = track.rawTitle,
            rawPerformer = track.rawPerformer,
            rawAlbum = track.rawAlbum,
        )

    private fun readFully(ds: androidx.media3.datasource.DataSource, totalWanted: Int): ByteArray {
        val out = ByteArray(totalWanted)
        var readTotal = 0
        while (readTotal < totalWanted) {
            val n = ds.read(out, readTotal, minOf(4_096, totalWanted - readTotal))
            if (n == C.RESULT_END_OF_INPUT) break
            readTotal += n
        }
        return out.copyOf(readTotal)
    }

    @Test
    fun `TdMusicDataSource supports bounded partial reads random seeking cache protection and profile isolation`() {
        val fullPayload = deterministicBytes(120_000)
        val windows = mutableListOf<FakeByteWindow>()
        val source = TdMusicDataSource(
            windowFactory = { _ -> FakeByteWindow(mapOf(101 to fullPayload)).also { windows += it } },
            refResolver = { _, _ -> fail("Should not need refresh when valid hintFileId works"); error("unreachable") },
        )

        val streamUri = TdMusicDataSource.buildStreamUri(
            chatId = -90L,
            messageId = 10L,
            hintFileId = 101,
            profileFolder = Accounts.stamp.folder,
            mimeType = "",
            fileName = "lossless_track.flac",
        )
        assertEquals("musicstream", streamUri.scheme)
        assertEquals("audio/flac", streamUri.getQueryParameter("type"))

        // Partial ranged open at arbitrary middle offset without fetching 0..50000
        val remaining = source.open(DataSpec.Builder().setUri(streamUri).setPosition(50_000L).setLength(6_000L).build())
        assertEquals(6_000L, remaining)
        assertEquals("audio/flac", source.responseHeaders["Content-Type"]?.singleOrNull())
        assertTrue(MusicCacheProtection.isStreaming(101))
        assertEquals(listOf(50_000L), windows.last().requestedOffsets)

        val chunk1 = readFully(source, 6_000)
        assertArrayEquals(fullPayload.copyOfRange(50_000, 56_000), chunk1)
        assertEquals(C.RESULT_END_OF_INPUT, source.read(ByteArray(16), 0, 16))
        source.close()
        assertFalse(MusicCacheProtection.isStreaming(101))

        // Random seek forward then backward reads exact offsets and triggers seek requests cleanly
        val seekForward = source.open(DataSpec.Builder().setUri(streamUri).setPosition(90_000L).setLength(256L).build())
        assertEquals(256L, seekForward)
        assertArrayEquals(fullPayload.copyOfRange(90_000, 90_256), readFully(source, 256))
        source.close()

        val seekBack = source.open(DataSpec.Builder().setUri(streamUri).setPosition(1_024L).setLength(1_024L).build())
        assertEquals(1_024L, seekBack)
        assertArrayEquals(fullPayload.copyOfRange(1_024, 1_536), readFully(source, 512))

        // Switching Telegram profiles mid-stream fails cleanly and close() releases protection
        switchProfile("p-switch-${System.nanoTime()}")
        try {
            source.read(ByteArray(64), 0, 64)
            fail("Expected read to fail after profile switch")
        } catch (_: IOException) {
            // Expected profile isolation guard
        } finally {
            source.close()
        }
        assertFalse(MusicCacheProtection.isProtected(101))
    }

    @Test
    fun `TdMusicDataSource automatically refreshes expired fileId on open and mid-stream seeks and rejects deleted messages`() {
        val payload = deterministicBytes(32_768)
        val failOpen = mutableMapOf(100 to IOException("FILE_REFERENCE_EXPIRED"))
        val failMidRead = mutableMapOf((200 to 8_192L) to IOException("FILE_ID_INVALID"))
        val windows = mutableListOf<FakeByteWindow>()

        var refreshedIds = 0
        var resolvedCalls = 0
        val track = MusicMetadataNormalizer.refreshGroupingKeys(
            MusicLibraryTrack(
                chatId = -77L,
                messageId = 25L,
                cachedFileId = 100,
                title = "Refreshed Track",
                artist = "Tester",
                mimeType = "audio/mpeg",
                fileName = "song.mp3",
                durationSec = 180,
                sizeBytes = payload.size.toLong(),
            ),
        )

        val resolver = MusicFileRefResolver { _, _ ->
            resolvedCalls++
            val nextId = if (resolvedCalls == 1) 200 else 300
            MusicFileResolution.Ready(
                track = discoveredFrom(track, fileId = nextId),
                fileId = nextId,
                sizeBytes = payload.size.toLong(),
                localPath = null,
                isDownloadingCompleted = false,
            )
        }

        val source = TdMusicDataSource(
            windowFactory = { _ ->
                FakeByteWindow(
                    fullBytesByFileId = mapOf(200 to payload, 300 to payload),
                    failOpenOnFileIds = failOpen,
                    failReadAtOffsetByFileId = failMidRead,
                ).also { windows += it }
            },
            refResolver = resolver,
            onResolvedFileId = { _, _, _ -> refreshedIds++ },
        )

        val uri = TdMusicDataSource.buildStreamUri(-77L, 25L, hintFileId = 100, profileFolder = Accounts.stamp.folder)
        val total = source.open(DataSpec(uri))
        assertEquals(payload.size.toLong(), total)
        assertTrue(MusicCacheProtection.isStreaming(200))
        assertFalse(MusicCacheProtection.isStreaming(100))

        // Read first 8192 bytes cleanly, then trigger FILE_ID_INVALID at 8192 -> seamlessly recovers on file 300!
        val firstPart = readFully(source, 8_192)
        val restPart = readFully(source, payload.size - 8_192)
        assertArrayEquals(payload, firstPart + restPart)
        assertEquals(2, resolvedCalls)
        assertEquals(2, refreshedIds)
        assertTrue(MusicCacheProtection.isStreaming(300))
        source.close()
        assertFalse(MusicCacheProtection.isStreaming(300))

        // Deleted Telegram message throws MusicStreamUnavailableException cleanly without lingering holds
        val goneSource = TdMusicDataSource(
            windowFactory = { _ -> FakeByteWindow(emptyMap()) },
            refResolver = { _, _ -> MusicFileResolution.Gone(GoneReason.Deleted) },
        )
        try {
            goneSource.open(DataSpec(TdMusicDataSource.buildStreamUri(-77L, 26L, hintFileId = 0)))
            fail("Expected MusicStreamUnavailableException")
        } catch (expected: MusicStreamUnavailableException) {
            assertTrue(expected.message!!.contains("unavailable", ignoreCase = true))
        } finally {
            goneSource.close()
        }
    }

    @Test
    fun `HybridMusicMediaSourceResolver prefers verified offline files falls back to stream on missing file and routes URIs cleanly`() = runBlocking {
        val offlineFile = File(tempDir, "offline-song.mp3").apply { writeBytes(ByteArray(4_096) { 0x5A }) }
        var offlineUri: String? = Uri.fromFile(offlineFile).toString()
        val refreshed = mutableListOf<DiscoveredMusicTrack>()

        val queueTrack = MusicQueueItem(
            stableId = MusicMessageId(-300L, 44L),
            title = "Hybrid Song",
            artist = "Hybrid Artist",
            durationSec = 100,
            mimeType = "audio/mpeg",
            format = "MP3",
            cachedFileId = 0,
        )
        val telegramUpdatedTrack = MusicMetadataNormalizer.refreshGroupingKeys(
            MusicLibraryTrack(
                chatId = -300L,
                messageId = 44L,
                cachedFileId = 909,
                title = "Hybrid Song",
                artist = "Hybrid Artist",
                durationSec = 215,
                fileName = "hybrid.flac",
                mimeType = "audio/flac",
                sizeBytes = 20_000_000L,
            ),
        )

        val resolver = HybridMusicMediaSourceResolver(
            offlineUriProvider = { _, _ -> offlineUri },
            refResolver = { _, _ ->
                MusicFileResolution.Ready(
                    track = discoveredFrom(telegramUpdatedTrack, fileId = 909),
                    fileId = 909,
                    sizeBytes = 20_000_000L,
                    localPath = null,
                    isDownloadingCompleted = false,
                )
            },
            localAvailability = { _, _ -> LocalFileAvailability.Missing },
            onTrackRefreshed = { t, _ -> refreshed += t },
        )

        // 1. Offline file present -> plays local offline copy directly without calling Telegram
        val localSource = resolver.resolve(queueTrack, Accounts.stamp)!!
        assertTrue(localSource.isLocal)
        assertEquals(Uri.fromFile(offlineFile).toString(), localSource.uri)
        assertTrue(refreshed.isEmpty())

        // Verify routing DataSource reads real file:// bytes cleanly
        val routingFactory = MusicRoutingDataSourceFactory(
            defaultFactory = DefaultDataSource.Factory(context),
            streamFactory = TdMusicDataSource.Factory(
                windowFactory = { _ -> FakeByteWindow(mapOf(909 to deterministicBytes(1_024))) },
                refResolver = { _, _ ->
                    MusicFileResolution.Ready(
                        track = discoveredFrom(telegramUpdatedTrack, fileId = 909),
                        fileId = 909,
                        sizeBytes = 1_024L,
                        localPath = null,
                        isDownloadingCompleted = false,
                    )
                },
            ),
        )
        val routed = routingFactory.createDataSource()
        routed.open(DataSpec(Uri.parse(localSource.uri)))
        val readBack = readFully(routed, 4_096)
        assertEquals(4_096, readBack.size)
        routed.close()

        // 2. Offline file disappears -> seamlessly falls back to Telegram streaming with refreshed metadata/duration!
        offlineUri = null
        val streamedSource = resolver.resolve(queueTrack, Accounts.stamp)!!
        assertFalse(streamedSource.isLocal)
        assertTrue(streamedSource.uri.startsWith("musicstream://-300/44"))
        assertEquals(909, streamedSource.resolvedFileId)
        assertEquals(215, streamedSource.updatedDurationSec)
        assertEquals("audio/flac", streamedSource.mimeType)
        assertEquals(1, refreshed.size)

        // 3. Deleted Telegram message surfaces non-recoverable playback error cleanly via MusicPlaybackController
        val deletedController = MusicPlaybackController(
            context = context,
            store = MusicPlaybackStore(File(tempDir, "ctrl-store")),
            sourceResolver = HybridMusicMediaSourceResolver(
                offlineUriProvider = { _, _ -> null },
                refResolver = { _, _ -> MusicFileResolution.Gone(GoneReason.Deleted) },
            ),
            playerFactory = { SharedPlaybackCoordinator.buildSharedMusicPlayer(it) },
            serviceBridge = object : MusicPlaybackServiceBridge {
                override fun start(context: Context, session: androidx.media3.session.MediaSession, playWhenReady: Boolean, onStop: () -> Unit, onCannotContinue: () -> Unit) = true
                override fun stop(context: Context) = Unit
                override fun setPlayWhenReady(playWhenReady: Boolean) = Unit
                override fun notifyStopped(context: Context) = Unit
                override fun clearStopped(context: Context) = Unit
            },
            scope = testScope,
        )
        deletedController.playTracks(listOf(queueTrack), playWhenReady = true)
        repeat(5) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(20)) }
        assertEquals(MusicPlaybackPhase.Error, deletedController.state.value.phase)
        assertFalse(deletedController.state.value.error!!.recoverable)
        assertTrue(deletedController.state.value.error!!.message.contains("deleted", ignoreCase = true))
        deletedController.release()
    }
}
