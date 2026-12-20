package com.lumiere.app.music

import com.lumiere.app.data.Accounts
import com.lumiere.app.data.CacheRule
import com.lumiere.app.data.MediaItem
import com.lumiere.app.data.Profile
import com.lumiere.app.data.SettingsStore
import com.lumiere.app.data.TdFiles
import com.lumiere.app.data.WatchCacheRules
import com.lumiere.app.data.testBook
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

class MusicOfflineTest {

    private lateinit var tempDir: File
    private var virtualClockMs: Long = 10_000_000L

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("lumiere-music-offline").toFile()
        virtualClockMs = 10_000_000L
        MusicCacheProtection.clearAll()
        switchProfile(null)
    }

    @After
    fun tearDown() {
        MusicCacheProtection.clearAll()
        Accounts.resetForTest(null)
        tempDir.deleteRecursively()
    }

    private fun switchProfile(folder: String?) {
        val book = testBook(File(tempDir, "book-${folder ?: "main"}").apply { mkdirs() })
        if (folder != null) {
            book.update { it.copy(profiles = it.profiles + Profile(folder, folder), activeId = folder) }
        }
        Accounts.resetForTest(book)
    }

    private fun libraryTrack(
        idx: Int,
        cachedFileId: Int = 500 + idx,
        canBeSaved: Boolean = true,
    ): MusicLibraryTrack = MusicMetadataNormalizer.refreshGroupingKeys(
        MusicLibraryTrack(
            chatId = -200L,
            messageId = idx.toLong(),
            cachedFileId = cachedFileId,
            title = "Song $idx",
            artist = "Artist $idx",
            album = "Album $idx",
            fileName = "song_$idx.flac",
            mimeType = "audio/flac",
            durationSec = 240,
            sizeBytes = 12_000_000L,
            canBeSaved = canBeSaved,
        ),
    )

    @Test
    fun `download policy detects audio stream mimes checks free space builds safe filenames and validates files`() {
        assertEquals("audio/flac", MusicDownloadPolicy.musicStreamType("application/octet-stream", "track.FLAC"))
        assertEquals("audio/mpeg", MusicDownloadPolicy.musicStreamType("audio/mpeg", "unknown"))
        assertEquals("audio/opus", MusicDownloadPolicy.musicStreamType("", "song.opus"))
        assertNull(MusicDownloadPolicy.musicStreamType("video/mp4", "clip.mp4"))

        assertTrue(MusicDownloadPolicy.hasEnoughRoom(10_000_000L, 4_000_000L, 6_000_000L + MusicDownloadPolicy.DEFAULT_HEADROOM_BYTES))
        assertFalse(MusicDownloadPolicy.hasEnoughRoom(10_000_000L, 4_000_000L, 6_000_000L))
        assertEquals(MusicDownloadPolicy.DEFAULT_HEADROOM_BYTES, MusicDownloadPolicy.missingBytes(10_000_000L, 4_000_000L, 6_000_000L))

        val safeName = MusicDownloadPolicy.safeTrackFileName("Artist/One", "Song: Live?", "raw_orig.flac", "audio/flac")
        assertTrue(safeName.endsWith(".flac"))
        assertFalse('/' in safeName || ':' in safeName || '?' in safeName)

        assertTrue(MusicDownloadPolicy.isPresentFile("/tmp/a.flac", 1200L, 1000L))
        assertFalse(MusicDownloadPolicy.isPresentFile("/tmp/a.flac", 900L, 1000L))
        assertFalse(MusicDownloadPolicy.isPresentFile("/tmp/a.flac", null, 1000L))
        assertFalse(MusicDownloadPolicy.isPresentFile(null, 1000L, 1000L))
    }

    @Test
    fun `offline store persists transfers restores active tasks paused recovers backup verifies missing files and isolates profiles`() {
        val storeDir = File(tempDir, "offline-store")
        val store = MusicOfflineStore(storeDir, clockMs = { virtualClockMs })
        val t1 = libraryTrack(1)
        val t2 = libraryTrack(2)

        val enqueued = store.enqueueOrResume(t1)
        assertNotNull(enqueued)
        assertEquals(MusicDownloadStage.Queued, enqueued!!.stage)

        assertTrue(store.updateStage(t1.stableId, MusicDownloadStage.Running, downloadedBytes = 4_000_000L))
        val targetFile = File(tempDir, "downloaded-1.flac").apply { writeBytes(ByteArray(12_000) { 1 }) }
        assertTrue(store.markCompleted(t1.stableId, cachedFileId = 501, localPath = targetFile.absolutePath, sizeBytes = targetFile.length()))
        assertEquals(1, store.currentSnapshot().completedEntries.size)

        // Start active second transfer, then reopen cleanly simulating process restart -> restores Paused
        store.enqueueOrResume(t2)
        store.updateStage(t2.stableId, MusicDownloadStage.Running, downloadedBytes = 3_500_000L)
        val reopened = MusicOfflineStore(storeDir, clockMs = { virtualClockMs })
        assertEquals(MusicDownloadStage.Completed, reopened.entryOf(t1.stableId)?.stage)
        val restoredT2 = reopened.entryOf(t2.stableId)
        assertNotNull(restoredT2)
        assertEquals(MusicDownloadStage.Paused, restoredT2!!.stage)
        assertEquals(3_500_000L, restoredT2.downloadedBytes)

        // Missing file verification marks external deletion cleanly as FileMissing
        assertTrue(targetFile.delete())
        val flagged = reopened.verifyCompletedFiles(lengthOf = { path -> File(path).takeIf { it.isFile }?.length() })
        assertEquals(1, flagged)
        assertEquals(MusicDownloadStage.FileMissing, reopened.entryOf(t1.stableId)?.stage)

        // Corrupt primary JSON falls back cleanly to .bak
        val mainFile = File(storeDir, "music_offline.json")
        mainFile.writeText("{corrupt", Charsets.UTF_8)
        val recovered = MusicOfflineStore(storeDir, clockMs = { virtualClockMs })
        assertNotNull(recovered.entryOf(t1.stableId))

        // Profile isolation & stale owner guard
        val ownerA = Accounts.stamp
        switchProfile("profileB")
        assertTrue(reopened.currentSnapshot().entries.isEmpty())
        assertFalse(reopened.updateStage(t2.stableId, MusicDownloadStage.Paused, owner = ownerA))

        val t3 = libraryTrack(3)
        assertNotNull(reopened.enqueueOrResume(t3))
        assertEquals(1, reopened.currentSnapshot().entries.size)

        reopened.purgeProfile("profileB")
        assertTrue(reopened.currentSnapshot().entries.isEmpty())

        switchProfile(null)
        assertEquals(2, reopened.currentSnapshot().entries.size)
    }

    @Test
    fun `cache protection prevents WatchCache eviction and stray sweeps of streaming or downloading music and releases when finished`() = runBlocking {
        val settings = SettingsStore(SettingsStore.openDataStore(tempDir.resolve(SettingsStore.FILE_NAME)))
        val tdRoot = File(tempDir, "td-files").apply { mkdirs() }
        val musicDir = File(tdRoot, "music").apply { mkdirs() }

        val streamFile = File(musicDir, "track_stream.mp3").apply {
            writeBytes(ByteArray(2048))
            setLastModified(1_000L) // old mtime so stray age rule alone would delete it
        }
        val downloadFile = File(musicDir, "track_dl.flac").apply {
            writeBytes(ByteArray(4096))
            setLastModified(1_000L)
        }
        val orphanFile = File(musicDir, "orphan.bin").apply {
            writeBytes(ByteArray(1024))
            setLastModified(1_000L)
        }

        val videoFile = File(musicDir, "video_900.mp4").apply {
            writeBytes(ByteArray(1000))
        }
        val pathsById = mutableMapOf(
            701 to streamFile.absolutePath,
            702 to downloadFile.absolutePath,
            900 to videoFile.absolutePath,
        )
        val fakeTd = object : TdFiles {
            override suspend fun currentFileId(chatId: Long, messageId: Long, storedFileId: Int) = storedFileId
            override suspend fun deleteFile(fileId: Int) {
                pathsById[fileId]?.let { File(it).delete() }
            }
            override suspend fun localDownloadedBytes(fileId: Int): Long =
                pathsById[fileId]?.let { File(it).takeIf { f -> f.isFile }?.length() } ?: 0L
            override suspend fun localPathAnyway(fileId: Int): String? = pathsById[fileId]
        }

        val cache = WatchCacheRules(
            settings = settings,
            filesRoot = { tdRoot },
            td = fakeTd,
            now = { 100_000_000L },
            rule = { CacheRule.OneVideo },
            sparePlaying = false,
            mayAct = { true },
        )

        val owner = Accounts.stamp
        MusicCacheProtection.beginStreaming(owner, 701)
        MusicCacheProtection.beginDownload(owner, 702)

        // Video claim + WatchCache sweep must spare both active Music stream and download, while removing unowned orphan
        cache.claim(
            MediaItem(
                chatId = -10L,
                messageId = 1L,
                fileId = 900,
                title = "Video",
                sizeBytes = 1000L,
                durationSec = 60,
                mimeType = "video/mp4",
                thumbnailFileId = 0,
                miniThumbnail = null,
                date = 0,
                fileName = "v.mp4",
            ),
            "Chat",
        )
        cache.sweep()
        assertTrue(streamFile.exists())
        assertTrue(downloadFile.exists())
        assertFalse(orphanFile.exists())

        // clearAll must also preserve active Music stream and download
        cache.clearAll()
        assertTrue(streamFile.exists())
        assertTrue(downloadFile.exists())

        // Releasing protection allows subsequent sweep to clean up unkept cache bytes normally
        MusicCacheProtection.endStreaming(owner, 701)
        MusicCacheProtection.endDownload(owner, 702)
        cache.sweep()
        assertFalse(streamFile.exists())
        assertFalse(downloadFile.exists())

        // Switching Telegram profiles clears any lingering in-memory holds immediately
        MusicCacheProtection.beginStreaming(owner, 888)
        assertTrue(MusicCacheProtection.isProtected(888, owner))
        switchProfile("profileC")
        assertTrue(MusicCacheProtection.protectedFileIds(owner).isEmpty())
        assertTrue(MusicCacheProtection.protectedFileIds().isEmpty())
    }
}
