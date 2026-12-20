package com.lumiere.app.data

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.lumiere.app.music.DiscoveredMusicTrack
import com.lumiere.app.music.MusicCacheProtection
import com.lumiere.app.music.MusicDownloadFailureKind
import com.lumiere.app.music.MusicDownloadPolicy
import com.lumiere.app.music.MusicDownloadStage
import com.lumiere.app.music.MusicFileResolution
import com.lumiere.app.music.MusicLibraryTrack
import com.lumiere.app.music.MusicMessageId
import com.lumiere.app.music.MusicMetadataNormalizer
import com.lumiere.app.music.MusicOfflineStore
import com.lumiere.app.music.MusicQueueItem
import com.lumiere.app.player.HybridMusicMediaSourceResolver
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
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
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.nio.file.Files

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MusicOfflineManagerTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var tempDir: File
    private lateinit var managerScope: CoroutineScope

    private class FakeBackend(private val cacheRoot: File) : MusicDownloadBackend {
        val resolutions = mutableMapOf<MusicMessageId, MusicFileResolution>()
        val cacheFiles = mutableMapOf<Int, File>()
        val partialBytes = mutableMapOf<Int, Long>()
        val maySaveAnswers = mutableMapOf<MusicMessageId, Boolean>()
        val downloadResults = mutableMapOf<Int, Result<Unit>>()
        val completedFileIds = mutableSetOf<Int>()
        val downloadGates = mutableMapOf<Int, CompletableDeferred<Unit>>()
        val deletedCacheIds = mutableListOf<Int>()
        val cancelledIds = mutableListOf<Int>()

        override suspend fun resolveMedia(id: MusicMessageId, owner: AccountStamp): MusicFileResolution =
            resolutions[id] ?: MusicFileResolution.Gone(GoneReason.Deleted)

        override suspend fun maySave(chatId: Long, messageId: Long, owner: AccountStamp): Boolean =
            maySaveAnswers[MusicMessageId(chatId, messageId)] ?: true

        override suspend fun localAvailability(fileId: Int, owner: AccountStamp): LocalFileAvailability {
            val file = cacheFiles[fileId]
            return if (file != null && file.isFile && (fileId in completedFileIds || downloadResults[fileId]?.isSuccess == true)) {
                LocalFileAvailability.Complete
            } else {
                LocalFileAvailability.Missing
            }
        }

        override suspend fun localDownloadedBytes(fileId: Int, owner: AccountStamp): Long =
            partialBytes[fileId] ?: cacheFiles[fileId]?.takeIf { it.isFile }?.length() ?: 0L

        override suspend fun completedLocalPath(fileId: Int, owner: AccountStamp): String? =
            cacheFiles[fileId]?.takeIf { it.isFile }?.absolutePath

        override suspend fun downloadWholeFile(fileId: Int, priority: Int, owner: AccountStamp): Result<Unit> {
            downloadGates[fileId]?.await()
            val outcome = downloadResults[fileId] ?: Result.success(Unit)
            if (outcome.isSuccess) {
                val target = cacheFiles.getOrPut(fileId) { File(cacheRoot, "td-$fileId.flac") }
                target.parentFile?.mkdirs()
                target.writeBytes(ByteArray(4_096) { 0x42 })
                partialBytes[fileId] = target.length()
                completedFileIds += fileId
            }
            return outcome
        }

        override fun cancelDownload(fileId: Int, owner: AccountStamp) {
            cancelledIds += fileId
        }

        override suspend fun deleteCacheFile(fileId: Int, owner: AccountStamp) {
            deletedCacheIds += fileId
            cacheFiles.remove(fileId)?.delete()
            partialBytes.remove(fileId)
        }
    }

    private class FakeDestination(private val offlineDir: File) : MusicStorageDestination {
        var freeBytesValue: Long? = 500_000_000L
        var safModeUri: String? = null
        val storedFiles = mutableMapOf<String, Long>()
        var failCommitWith: Exception? = null

        override fun destinationLabel(): String? = if (safModeUri != null) "SD Music SAF" else "Internal"

        override fun freeBytes(): Long? = freeBytesValue

        override suspend fun commitFile(
            source: File,
            safeName: String,
            onProgress: (done: Long, total: Long) -> Unit,
        ): String {
            failCommitWith?.let { throw it }
            safModeUri?.let { uri ->
                storedFiles[uri] = source.length()
                onProgress(source.length(), source.length())
                return uri
            }
            offlineDir.mkdirs()
            val target = File(offlineDir, safeName)
            source.copyTo(target, overwrite = true)
            onProgress(target.length(), target.length())
            storedFiles[target.absolutePath] = target.length()
            return target.absolutePath
        }

        override fun lengthOf(localPath: String): Long? = storedFiles[localPath]
            ?: File(localPath).takeIf { it.isFile }?.length()

        override fun deleteOfflineFile(localPath: String): Boolean {
            storedFiles.remove(localPath)
            if (!localPath.startsWith("content://")) {
                File(localPath).delete()
            }
            return true
        }
    }

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("lumiere-music-offline-mgr").toFile()
        managerScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        MusicCacheProtection.clearAll()
        switchProfile(null)
    }

    @After
    fun tearDown() {
        MusicCacheProtection.clearAll()
        switchProfile(null)
        managerScope.cancel()
        tempDir.deleteRecursively()
    }

    private fun switchProfile(folder: String?) {
        val book: AccountBook = Accounts.open(File(context.filesDir, "music-offline-mgr-accounts").apply { mkdirs() })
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

    private fun track(
        idx: Int,
        fileId: Int = 600 + idx,
        sizeBytes: Long = 4_096L,
        canBeSaved: Boolean = true,
    ): MusicLibraryTrack = MusicMetadataNormalizer.refreshGroupingKeys(
        MusicLibraryTrack(
            chatId = -88L,
            messageId = idx.toLong(),
            cachedFileId = fileId,
            title = "Song $idx",
            artist = "Artist $idx",
            album = "Album $idx",
            fileName = "track_$idx.flac",
            mimeType = "audio/flac",
            durationSec = 210,
            sizeBytes = sizeBytes,
            canBeSaved = canBeSaved,
        ),
    )

    private fun discoveredFrom(t: MusicLibraryTrack, fileId: Int = t.cachedFileId): DiscoveredMusicTrack =
        DiscoveredMusicTrack(
            chatId = t.chatId,
            messageId = t.messageId,
            fileId = fileId,
            title = t.title,
            artist = t.artist,
            fileName = t.rawFileName,
            mimeType = t.mimeType,
            format = t.format,
            durationSec = t.durationSec,
            sizeBytes = t.sizeBytes,
            canBeSaved = t.canBeSaved,
            rawTitle = t.rawTitle,
            rawPerformer = t.rawPerformer,
            rawAlbum = t.rawAlbum,
        )

    private suspend fun waitUntil(timeoutMs: Long = 1_500L, predicate: () -> Boolean) {
        val steps = (timeoutMs / 25L).toInt().coerceAtLeast(1)
        repeat(steps) {
            if (predicate()) return
            delay(25)
        }
        assertTrue("Condition timed out", predicate())
    }

    @Test
    fun `explicit downloads respect storage protection complete offline files and allow clean removal back to stream`() = runBlocking {
        val settings = SettingsStore(SettingsStore.openDataStore(tempDir.resolve("settings.preferences_pb")))
        val store = MusicOfflineStore(File(tempDir, "offline-store"))
        val backend = FakeBackend(File(tempDir, "td-cache"))
        val dest = FakeDestination(File(tempDir, "offline-files"))
        val networkHold = MutableStateFlow<MusicDownloadStage?>(null)
        var fgRequests = 0

        val mgr = MusicOfflineManager(
            context = context,
            store = store,
            settings = settings,
            backend = backend,
            scope = managerScope,
            destination = dest,
            foregroundHook = { fgRequests++; true },
            networkHoldFlow = networkHold,
        )

        // Restricted track is never downloaded
        val lockedTrack = track(1, canBeSaved = false)
        val lockedRes = mgr.enqueueDownload(lockedTrack)
        assertEquals(MusicDownloadStage.Failed, lockedRes?.stage)
        assertEquals(MusicDownloadFailureKind.NotSavable, lockedRes?.failureKind)

        // Low disk storage rejected cleanly before invoking backend download
        val bigTrack = track(2, fileId = 602, sizeBytes = 4_096L)
        dest.freeBytesValue = MusicDownloadPolicy.DEFAULT_HEADROOM_BYTES - 1L
        val noSpace = mgr.enqueueDownload(bigTrack)
        assertEquals(MusicDownloadStage.Failed, noSpace?.stage)
        assertEquals(MusicDownloadFailureKind.InsufficientStorage, noSpace?.failureKind)
        mgr.cancel(bigTrack.stableId)

        // Valid track completes cleanly, deletes cache copy, exposes offline URI, and removes back to streaming
        dest.freeBytesValue = 500_000_000L
        val valid = track(3, fileId = 603, sizeBytes = 4_096L)
        backend.resolutions[valid.stableId] = MusicFileResolution.Ready(
            track = discoveredFrom(valid, 603),
            fileId = 603,
            sizeBytes = 4_096L,
            localPath = null,
            isDownloadingCompleted = false,
        )
        mgr.enqueueDownload(valid)
        waitUntil {
            store.entryOf(valid.stableId)?.stage == MusicDownloadStage.Completed &&
                backend.deletedCacheIds.contains(603)
        }

        assertEquals(1, fgRequests)
        assertTrue(backend.deletedCacheIds.contains(603))
        assertFalse(MusicCacheProtection.isProtected(603))
        val offlineUri = mgr.resolvedOfflineUri(valid.stableId)
        assertNotNull(offlineUri)
        assertTrue(offlineUri!!.startsWith("file://"))

        // Remove offline deletes disk file & entry; track cleanly resolves as streaming again
        assertTrue(mgr.removeOffline(valid.stableId))
        assertNull(mgr.resolvedOfflineUri(valid.stableId))
        assertNull(store.entryOf(valid.stableId))
    }

    @Test
    fun `interrupted downloads pause hold for network refresh expired fileIds hold move while streaming and work with SAF`() = runBlocking {
        val settings = SettingsStore(SettingsStore.openDataStore(tempDir.resolve("settings2.preferences_pb")))
        val store = MusicOfflineStore(File(tempDir, "offline-store-2"))
        val backend = FakeBackend(File(tempDir, "td-cache-2"))
        val dest = FakeDestination(File(tempDir, "offline-files-2"))
        val networkHold = MutableStateFlow<MusicDownloadStage?>(null)

        val mgr = MusicOfflineManager(
            context = context,
            store = store,
            settings = settings,
            backend = backend,
            scope = managerScope,
            destination = dest,
            foregroundHook = { true },
            networkHoldFlow = networkHold,
        )

        val t = track(10, fileId = 801, sizeBytes = 4_096L)
        // Simulate partial download interrupted by expired fileId, network loss, SAF commit, and active streaming lock
        val gate = CompletableDeferred<Unit>()
        backend.resolutions[t.stableId] = MusicFileResolution.Ready(
            track = discoveredFrom(t, 801),
            fileId = 801,
            sizeBytes = 4_096L,
            localPath = null,
            isDownloadingCompleted = false,
        )
        backend.downloadGates[801] = gate
        backend.partialBytes[801] = 1_500L

        mgr.enqueueDownload(t)
        waitUntil { store.entryOf(t.stableId)?.stage == MusicDownloadStage.Running }
        assertTrue(MusicCacheProtection.isProtected(801))

        // Pause preserves partial bytes and releases protection
        mgr.pause(t.stableId)
        val paused = store.entryOf(t.stableId)
        assertEquals(MusicDownloadStage.Paused, paused?.stage)
        assertEquals(1_500L, paused?.downloadedBytes)
        assertFalse(MusicCacheProtection.isProtected(801))

        // Losing network holds queued/running tasks in WaitingForNetwork and auto-resumes on reconnect
        networkHold.value = MusicDownloadStage.WaitingForNetwork
        mgr.retryOrResume(t.stableId)
        assertEquals(MusicDownloadStage.WaitingForNetwork, store.entryOf(t.stableId)?.stage)

        // Before reconnecting: set file 801 to fail with FILE_REFERENCE_EXPIRED and refresh to 802!
        backend.downloadGates.remove(801)
        backend.downloadResults[801] = Result.failure(IOException("FILE_REFERENCE_EXPIRED"))
        backend.resolutions[t.stableId] = MusicFileResolution.Ready(
            track = discoveredFrom(t, 802),
            fileId = 802,
            sizeBytes = 4_096L,
            localPath = null,
            isDownloadingCompleted = false,
        )

        // SAF destination commits cleanly even while an active stream reads file 802, leaving cache intact.
        val safDoc = "content://com.android.externalstorage.documents/tree/primary%3AMusic/document/802.flac"
        dest.safModeUri = safDoc
        MusicCacheProtection.beginStreaming(Accounts.stamp, 802)

        networkHold.value = null
        waitUntil { store.entryOf(t.stableId)?.stage == MusicDownloadStage.Completed }
        assertTrue(backend.cacheFiles[802]?.exists() == true)
        assertFalse(802 in backend.deletedCacheIds)
        MusicCacheProtection.endStreaming(Accounts.stamp, 802)
        assertEquals(safDoc, mgr.resolvedOfflineUri(t.stableId))

        // Resolver surfaces SAF URI directly as local
        val resolver = HybridMusicMediaSourceResolver(
            offlineManager = mgr,
            refResolver = { id, owner -> backend.resolveMedia(id, owner) },
        )
        val resolved = resolver.resolve(MusicQueueItem.fromLibraryTrack(t), Accounts.stamp)!!
        assertTrue(resolved.isLocal)
        assertEquals(safDoc, resolved.uri)

        // Revoked/deleted SAF file updates store to FileMissing cleanly and falls back to streaming!
        dest.storedFiles.remove(safDoc)
        assertNull(mgr.resolvedOfflineUri(t.stableId))
        assertEquals(MusicDownloadStage.FileMissing, store.entryOf(t.stableId)?.stage)

        val fallback = resolver.resolve(MusicQueueItem.fromLibraryTrack(t), Accounts.stamp)!!
        assertFalse(fallback.isLocal)
        assertTrue(fallback.uri.startsWith("musicstream://"))
    }

    @Test
    fun `profile switches cancel in-flight downloads and isolate offline entries cleanly`() = runBlocking {
        val settings = SettingsStore(SettingsStore.openDataStore(tempDir.resolve("settings3.preferences_pb")))
        val store = MusicOfflineStore(File(tempDir, "offline-store-3"))
        val backend = FakeBackend(File(tempDir, "td-cache-3"))
        val dest = FakeDestination(File(tempDir, "offline-files-3"))
        val networkHold = MutableStateFlow<MusicDownloadStage?>(null)

        val mgr = MusicOfflineManager(
            context = context,
            store = store,
            settings = settings,
            backend = backend,
            scope = managerScope,
            destination = dest,
            foregroundHook = { true },
            networkHoldFlow = networkHold,
        )

        val t = track(20, fileId = 901, sizeBytes = 4_096L)
        val gate = CompletableDeferred<Unit>()
        backend.resolutions[t.stableId] = MusicFileResolution.Ready(
            track = discoveredFrom(t, 901),
            fileId = 901,
            sizeBytes = 4_096L,
            localPath = null,
            isDownloadingCompleted = false,
        )
        backend.downloadGates[901] = gate

        mgr.enqueueDownload(t)
        waitUntil { store.entryOf(t.stableId)?.stage == MusicDownloadStage.Running }
        val profileA = Accounts.stamp

        val profileB = "p-offline-${System.nanoTime()}"
        switchProfile(profileB)
        waitUntil { backend.cancelledIds.contains(901) }

        assertTrue(store.currentSnapshot().entries.isEmpty())
        assertNull(mgr.resolvedOfflineUri(t.stableId))
        assertFalse(MusicCacheProtection.isProtected(901, profileA))
    }

    @Test
    fun `duplicate enqueue is idempotent and stream takeover retries exceed failure budget cleanly`() = runBlocking {
        val settings = SettingsStore(SettingsStore.openDataStore(tempDir.resolve("settings4.preferences_pb")))
        val store = MusicOfflineStore(File(tempDir, "offline-store-4"))
        var calls = 0
        val backend = object : MusicDownloadBackend {
            val inner = FakeBackend(File(tempDir, "td-cache-4"))
            override suspend fun resolveMedia(id: MusicMessageId, owner: AccountStamp) = inner.resolveMedia(id, owner)
            override suspend fun maySave(chatId: Long, messageId: Long, owner: AccountStamp) = inner.maySave(chatId, messageId, owner)
            override suspend fun localAvailability(fileId: Int, owner: AccountStamp) = inner.localAvailability(fileId, owner)
            override suspend fun localDownloadedBytes(fileId: Int, owner: AccountStamp) = inner.localDownloadedBytes(fileId, owner)
            override suspend fun completedLocalPath(fileId: Int, owner: AccountStamp) = inner.completedLocalPath(fileId, owner)
            override fun cancelDownload(fileId: Int, owner: AccountStamp) = inner.cancelDownload(fileId, owner)
            override suspend fun deleteCacheFile(fileId: Int, owner: AccountStamp) = inner.deleteCacheFile(fileId, owner)
            override suspend fun downloadWholeFile(fileId: Int, priority: Int, owner: AccountStamp): Result<Unit> {
                calls++
                return if (calls <= 10) {
                    Result.failure(IOException("Canceled by another downloadFile"))
                } else {
                    inner.downloadWholeFile(fileId, priority, owner)
                }
            }
        }
        val dest = FakeDestination(File(tempDir, "offline-files-4"))
        val mgr = MusicOfflineManager(
            context = context,
            store = store,
            settings = settings,
            backend = backend,
            scope = managerScope,
            destination = dest,
            foregroundHook = { true },
            networkHoldFlow = MutableStateFlow(null),
        )
        val t = track(30, fileId = 950, sizeBytes = 4_096L)
        backend.inner.resolutions[t.stableId] = MusicFileResolution.Ready(
            track = discoveredFrom(t, 950),
            fileId = 950,
            sizeBytes = 4_096L,
            localPath = null,
            isDownloadingCompleted = false,
        )

        mgr.enqueueDownload(t)
        mgr.enqueueDownload(t)
        waitUntil(timeoutMs = 20_000L) { store.entryOf(t.stableId)?.stage == MusicDownloadStage.Completed }
        assertTrue(calls > 8)
    }

    @Test
    fun `cancelling mid-move aborts commit cleanly and cancelAll removes active and failed entries only`() = runBlocking {
        val settings = SettingsStore(SettingsStore.openDataStore(tempDir.resolve("settings5.preferences_pb")))
        val store = MusicOfflineStore(File(tempDir, "offline-store-5"))
        val backend = FakeBackend(File(tempDir, "td-cache-5"))
        val moveEntered = CompletableDeferred<Unit>()
        val releaseMove = CompletableDeferred<Unit>()
        val innerDest = FakeDestination(File(tempDir, "offline-files-5"))
        val gatedDest = object : MusicStorageDestination {
            var deleteCalls = 0
            override fun destinationLabel(): String? = innerDest.destinationLabel()
            override fun freeBytes(): Long? = innerDest.freeBytes()
            override suspend fun commitFile(
                source: File,
                safeName: String,
                onProgress: (done: Long, total: Long) -> Unit,
            ): String {
                moveEntered.complete(Unit)
                releaseMove.await()
                return innerDest.commitFile(source, safeName, onProgress)
            }
            override fun lengthOf(localPath: String): Long? = innerDest.lengthOf(localPath)
            override fun deleteOfflineFile(localPath: String): Boolean {
                deleteCalls++
                return innerDest.deleteOfflineFile(localPath)
            }
        }
        val mgr = MusicOfflineManager(
            context = context,
            store = store,
            settings = settings,
            backend = backend,
            scope = managerScope,
            destination = gatedDest,
            foregroundHook = { true },
            networkHoldFlow = MutableStateFlow(null),
        )

        val movingTrack = track(40, fileId = 960, sizeBytes = 4_096L)
        backend.resolutions[movingTrack.stableId] = MusicFileResolution.Ready(
            track = discoveredFrom(movingTrack, 960),
            fileId = 960,
            sizeBytes = 4_096L,
            localPath = null,
            isDownloadingCompleted = false,
        )
        mgr.enqueueDownload(movingTrack)
        moveEntered.await()

        mgr.cancel(movingTrack.stableId)
        releaseMove.complete(Unit)
        delay(100)

        assertNull(store.entryOf(movingTrack.stableId))
        assertTrue(innerDest.storedFiles.isEmpty())

        // Completed track stays while queued + failed entries are removed by cancelAll
        val fastDest = FakeDestination(File(tempDir, "offline-files-5b"))
        val store2 = MusicOfflineStore(File(tempDir, "offline-store-5b"))
        val backend2 = FakeBackend(File(tempDir, "td-cache-5b"))
        val mgr2 = MusicOfflineManager(
            context = context,
            store = store2,
            settings = settings,
            backend = backend2,
            scope = managerScope,
            destination = fastDest,
            foregroundHook = { true },
            networkHoldFlow = MutableStateFlow(null),
        )
        val completed = track(41, fileId = 961, sizeBytes = 4_096L)
        val failed = track(42, fileId = 962, sizeBytes = 4_096L)
        val paused = track(43, fileId = 963, sizeBytes = 4_096L)
        backend2.resolutions[completed.stableId] = MusicFileResolution.Ready(
            discoveredFrom(completed, 961), 961, 4_096L, null, false,
        )
        backend2.resolutions[paused.stableId] = MusicFileResolution.Ready(
            discoveredFrom(paused, 963), 963, 4_096L, null, false,
        )
        backend2.downloadGates[963] = CompletableDeferred()

        mgr2.enqueueDownload(completed)
        waitUntil { store2.entryOf(completed.stableId)?.stage == MusicDownloadStage.Completed }

        mgr2.enqueueDownload(failed) // gone -> Failed
        waitUntil { store2.entryOf(failed.stableId)?.stage == MusicDownloadStage.Failed }

        mgr2.enqueueDownload(paused)
        waitUntil { store2.entryOf(paused.stableId)?.stage == MusicDownloadStage.Running }
        mgr2.pause(paused.stableId)
        waitUntil { store2.entryOf(paused.stableId)?.stage == MusicDownloadStage.Paused }

        mgr2.cancelAll()
        assertNull(store2.entryOf(failed.stableId))
        assertNull(store2.entryOf(paused.stableId))
        assertEquals(MusicDownloadStage.Completed, store2.entryOf(completed.stableId)?.stage)
    }
}
