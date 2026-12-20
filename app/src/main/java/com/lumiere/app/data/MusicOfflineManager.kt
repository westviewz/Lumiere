package com.lumiere.app.data

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import com.lumiere.app.i18n.L
import com.lumiere.app.music.MusicCacheProtection
import com.lumiere.app.music.MusicDiscoveryRepository
import com.lumiere.app.music.MusicDownloadFailureKind
import com.lumiere.app.music.MusicDownloadPolicy
import com.lumiere.app.music.MusicDownloadStage
import com.lumiere.app.music.MusicFileResolution
import com.lumiere.app.music.MusicLibraryTrack
import com.lumiere.app.music.MusicMessageId
import com.lumiere.app.music.MusicOfflineEntry
import com.lumiere.app.music.MusicOfflineStore
import com.lumiere.app.platform.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/** Telegram file transfer operations used by [MusicOfflineManager], decoupled for unit tests. */
interface MusicDownloadBackend {
    suspend fun resolveMedia(id: MusicMessageId, owner: AccountStamp): MusicFileResolution
    suspend fun maySave(chatId: Long, messageId: Long, owner: AccountStamp): Boolean
    suspend fun localAvailability(fileId: Int, owner: AccountStamp): LocalFileAvailability
    suspend fun localDownloadedBytes(fileId: Int, owner: AccountStamp): Long
    suspend fun completedLocalPath(fileId: Int, owner: AccountStamp): String?
    suspend fun downloadWholeFile(fileId: Int, priority: Int, owner: AccountStamp): Result<Unit>
    fun cancelDownload(fileId: Int, owner: AccountStamp)
    suspend fun deleteCacheFile(fileId: Int, owner: AccountStamp)
}

/** Live TDLib implementation delegating strictly to profile-bound [Td.sessionFor] and Phase 2's [MusicDiscoveryRepository]. */
class TdMusicDownloadBackend(
    private val discovery: MusicDiscoveryRepository,
    private val cancelScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
) : MusicDownloadBackend {
    override suspend fun resolveMedia(id: MusicMessageId, owner: AccountStamp): MusicFileResolution =
        discovery.resolveCurrentFileId(id, owner = owner)

    override suspend fun maySave(chatId: Long, messageId: Long, owner: AccountStamp): Boolean {
        if (owner != Accounts.stamp) return false
        return when (val check = discovery.resolveCurrentFileId(MusicMessageId(chatId, messageId), owner = owner)) {
            is MusicFileResolution.Ready -> check.track.canBeSaved
            is MusicFileResolution.Gone,
            MusicFileResolution.NotMusic -> false
            is MusicFileResolution.Unreachable -> true
        }
    }

    override suspend fun localAvailability(fileId: Int, owner: AccountStamp): LocalFileAvailability =
        tdLocalFileAvailability(fileId, owner, LOCAL_CHECK_TIMEOUT_MS)

    override suspend fun localDownloadedBytes(fileId: Int, owner: AccountStamp): Long {
        if (fileId <= 0) return 0L
        val client = Td.sessionFor(owner, LOCAL_CHECK_TIMEOUT_MS)?.client ?: return 0L
        return client.getFile(fileId).valueOrNull?.local?.downloadedSize ?: 0L
    }

    override suspend fun completedLocalPath(fileId: Int, owner: AccountStamp): String? {
        if (tdLocalFileAvailability(fileId, owner, LOCAL_CHECK_TIMEOUT_MS) != LocalFileAvailability.Complete) return null
        val client = Td.sessionFor(owner, LOCAL_CHECK_TIMEOUT_MS)?.client ?: return null
        return client.getFile(fileId).valueOrNull?.local?.path?.takeIf { it.isNotBlank() }
    }

    override suspend fun downloadWholeFile(fileId: Int, priority: Int, owner: AccountStamp): Result<Unit> {
        val session = Td.sessionFor(owner, CONNECT_WAIT_MS)
            ?: return Result.failure(IOException(Failures.OFFLINE))
        val res = runCatching {
            session.client.downloadFile(
                fileId = fileId,
                priority = priority,
                offset = 0L,
                limit = 0L,
                synchronous = true,
            )
        }
        (res.exceptionOrNull() as? CancellationException)?.let { throw it }
        val tdErr = res.getOrNull()?.errorMessage
        if (tdErr != null) return Result.failure(IOException(tdErr))
        return res.exceptionOrNull()?.let { Result.failure(it) } ?: Result.success(Unit)
    }

    override fun cancelDownload(fileId: Int, owner: AccountStamp) {
        if (fileId <= 0) return
        cancelScope.launch {
            val client = Td.sessionFor(owner, LOCAL_CHECK_TIMEOUT_MS)?.client ?: return@launch
            runCatching { client.cancelDownloadFile(fileId, onlyIfPending = false) }
        }
    }

    override suspend fun deleteCacheFile(fileId: Int, owner: AccountStamp) {
        if (fileId <= 0) return
        val client = Td.sessionFor(owner, LOCAL_CHECK_TIMEOUT_MS)?.client ?: return
        runCatching { client.deleteFile(fileId) }
    }

    private companion object {
        const val CONNECT_WAIT_MS = 120_000L
        const val LOCAL_CHECK_TIMEOUT_MS = 2_000L
    }
}

/** Profile-scoped local cache completeness check through [Td.sessionFor]. */
internal suspend fun tdLocalFileAvailability(
    fileId: Int,
    owner: AccountStamp,
    timeoutMs: Long = 250L,
): LocalFileAvailability {
    if (fileId <= 0) return LocalFileAvailability.Missing
    val client = Td.sessionFor(owner, timeoutMs)?.client ?: return LocalFileAvailability.Missing
    val file = client.getFile(fileId).valueOrNull ?: return LocalFileAvailability.Missing
    val local = file.local
    val diskFile = local.path.takeIf { it.isNotBlank() }?.let(::File)
    return LocalFilePolicy.evaluate(
        downloadCompleted = local.isDownloadingCompleted,
        pathPresent = diskFile != null,
        regularFile = diskFile?.isFile == true,
        length = diskFile?.length() ?: 0L,
        size = file.size,
        expectedSize = file.expectedSize,
    )
}

/** Storage abstraction supporting profile directories, removable volumes, and SAF picked folders. */
interface MusicStorageDestination {
    fun destinationLabel(): String?
    fun freeBytes(): Long?
    suspend fun commitFile(
        source: File,
        safeName: String,
        onProgress: (done: Long, total: Long) -> Unit,
    ): String

    /** Non-destructive copy commit used when [source] is actively open by a streaming player. */
    suspend fun commitFileKeepingSource(
        source: File,
        safeName: String,
        onProgress: (done: Long, total: Long) -> Unit,
    ): String = commitFile(source, safeName, onProgress)

    fun lengthOf(localPath: String): Long?
    fun deleteOfflineFile(localPath: String): Boolean
}

/** Lumiere storage target respecting [AndroidStorage] volumes AND [DownloadTree] SAF selections. */
class AndroidMusicStorageDestination(context: Context) : MusicStorageDestination {
    private val app = context.applicationContext

    private fun musicDir(): File = File(AndroidStorage.profileDownloadsDir(app), MUSIC_FOLDER)

    override fun destinationLabel(): String? {
        val tree = AndroidStorage.currentTree()
        return if (tree != null && DownloadTree.usable(app, tree)) {
            DownloadTree.label(app, tree)
        } else {
            AndroidStorage.downloadsDir(app).name
        }
    }

    override fun freeBytes(): Long? {
        val tree = AndroidStorage.currentTree()
        if (tree != null && DownloadTree.usable(app, tree)) {
            return DownloadTree.freeBytes(tree)
        }
        return runCatching { DiskSpace.read(app, musicDir()).freeBytes }.getOrNull()
    }

    override suspend fun commitFile(
        source: File,
        safeName: String,
        onProgress: (done: Long, total: Long) -> Unit,
    ): String = commitInternal(source, safeName, deleteSource = true, onProgress = onProgress)

    override suspend fun commitFileKeepingSource(
        source: File,
        safeName: String,
        onProgress: (done: Long, total: Long) -> Unit,
    ): String = commitInternal(source, safeName, deleteSource = false, onProgress = onProgress)

    private suspend fun commitInternal(
        source: File,
        safeName: String,
        deleteSource: Boolean,
        onProgress: (done: Long, total: Long) -> Unit,
    ): String {
        val tree = AndroidStorage.currentTree()
        if (tree != null && DownloadTree.usable(app, tree)) {
            return DownloadTree.putFile(app, tree, source, safeName, onProgress).toString()
        }
        val moved = DownloadFiles.moveIntoDownloads(
            src = source,
            downloadsDir = musicDir(),
            name = safeName,
            deleteSource = deleteSource,
            onProgress = onProgress,
        )
        return moved.absolutePath
    }

    override fun lengthOf(localPath: String): Long? =
        LocalVideo.of(app, localPath)?.length()

    override fun deleteOfflineFile(localPath: String): Boolean {
        val media = LocalVideo.of(app, localPath) ?: return true
        return when (media) {
            is LocalVideo.OnDisk -> !media.file.exists() || media.file.delete() || !media.file.exists()
            is LocalVideo.InTree -> !media.exists() || media.delete()
        }
    }

    companion object {
        const val MUSIC_FOLDER = "Music"
    }
}

/** Notifies Android's foreground [DownloadService] to stay active for background Music downloads. */
fun interface MusicForegroundDownloadHook {
    fun requestForegroundPump(): Boolean
}

/** Default hook launching [DownloadService] via compat foreground start. */
class AndroidMusicForegroundDownloadHook(private val context: Context) : MusicForegroundDownloadHook {
    private val app = context.applicationContext
    override fun requestForegroundPump(): Boolean = runCatching {
        app.startForegroundServiceCompat(
            Intent(app, DownloadService::class.java).apply {
                action = DownloadService.ACTION_MUSIC_TICK
            },
        )
        true
    }.getOrElse { failure ->
        Logger.w(TAG, "Foreground service refused for music download: ${failure.message}")
        false
    }

    private companion object {
        const val TAG = "MusicOfflineManager"
    }
}

/**
 * Serial hybrid offline downloader for Lumiere Music (Phase 7).
 *
 * Keeps streaming as default (never downloads automatically), honors [MusicLibraryTrack.canBeSaved],
 * tracks per-track progress/cancellation/retry/offline paths in [MusicOfflineStore], checks storage
 * budgets + SAF destinations cleanly, coordinates [MusicCacheProtection] against [WatchCacheRules],
 * and prevents cross-profile leaks across Telegram profile switches.
 */
class MusicOfflineManager(
    private val context: Context,
    private val store: MusicOfflineStore,
    private val settings: SettingsStore,
    private val backend: MusicDownloadBackend,
    private val scope: CoroutineScope,
    private val destination: MusicStorageDestination = AndroidMusicStorageDestination(context),
    private val foregroundHook: MusicForegroundDownloadHook = AndroidMusicForegroundDownloadHook(context),
    private val networkHoldFlow: Flow<MusicDownloadStage?> = defaultNetworkHoldFlow(context, settings),
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    private val app = context.applicationContext
    private val lock = Any()
    private val activeJobs = LinkedHashMap<MusicMessageId, Job>()
    private val activeStamps = HashMap<MusicMessageId, AccountStamp>()
    private val activeFileIds = HashMap<MusicMessageId, Int>()
    private val cancelledIds = ConcurrentHashMap.newKeySet<MusicMessageId>()
    private var currentHoldStage: MusicDownloadStage? = null

    val snapshot: StateFlow<MusicOfflineStore.Snapshot> = store.state

    init {
        store.currentSnapshot()
        scope.launch {
            Accounts.activeFolder.drop(1).collect {
                stopAllForSwitchOrExit(pauseActive = false)
            }
        }
        scope.launch {
            networkHoldFlow.distinctUntilChanged().collect { hold ->
                onNetworkHoldChanged(hold)
            }
        }
    }

    /** Returns an offline `file://` or SAF `content://` URI when the downloaded file is intact on disk. */
    fun resolvedOfflineUri(
        id: MusicMessageId,
        owner: AccountStamp = Accounts.stamp,
    ): String? {
        if (owner != Accounts.stamp) return null
        val entry = store.entryOf(id, owner) ?: return null
        if (entry.stage != MusicDownloadStage.Completed || entry.localPath.isNullOrBlank()) return null
        val path = entry.localPath!!
        val length = runCatching { destination.lengthOf(path) }.getOrNull()
        if (!MusicDownloadPolicy.isPresentFile(path, length, entry.sizeBytes)) {
            store.updateStage(
                id = id,
                stage = MusicDownloadStage.FileMissing,
                failureKind = MusicDownloadFailureKind.DestinationUnavailable,
                owner = owner,
            )
            return null
        }
        return if (path.startsWith("content://", ignoreCase = true) || path.startsWith("file://", ignoreCase = true)) {
            path
        } else {
            Uri.fromFile(File(path)).toString()
        }
    }

    fun hasActiveForegroundWork(): Boolean = synchronized(lock) {
        activeJobs.isNotEmpty() || store.currentSnapshot().entriesById.values.any { entry ->
            entry.stage == MusicDownloadStage.Queued ||
                entry.stage == MusicDownloadStage.Running ||
                entry.stage == MusicDownloadStage.Moving ||
                entry.stage == MusicDownloadStage.WaitingForNetwork ||
                entry.stage == MusicDownloadStage.WaitingForWifi
        }
    }

    fun activeNotificationTrack(): MusicOfflineEntry? =
        store.currentSnapshot().entriesById.values.firstOrNull {
            it.stage == MusicDownloadStage.Running || it.stage == MusicDownloadStage.Moving
        } ?: store.currentSnapshot().activeOrWaitingEntries.firstOrNull()

    /** Explicitly queues or resumes downloading [track] for offline listening. */
    suspend fun enqueueDownload(
        track: MusicLibraryTrack,
        owner: AccountStamp = Accounts.stamp,
    ): MusicOfflineEntry? {
        if (owner != Accounts.stamp) return null
        if (!track.canBeSaved) {
            store.upsertEntry(
                MusicOfflineEntry(
                    stableId = track.stableId,
                    cachedFileId = track.cachedFileId,
                    title = track.title,
                    artist = track.artist,
                    album = track.album,
                    fileName = track.fileName,
                    mimeType = track.mimeType,
                    durationSec = track.durationSec,
                    sizeBytes = track.sizeBytes,
                    stage = MusicDownloadStage.Failed,
                    failureKind = MusicDownloadFailureKind.NotSavable,
                    failureMessage = ERROR_NOT_SAVABLE,
                    updatedAtMs = clockMs(),
                ),
                owner = owner,
            )
            return store.entryOf(track.stableId, owner)
        }

        // Skip re-downloading if already completed and valid on disk or SAF destination.
        if (resolvedOfflineUri(track.stableId, owner) != null) {
            return store.entryOf(track.stableId, owner)
        }

        // Idempotent when already queued or actively downloading with a live job.
        val existingEntry = store.entryOf(track.stableId, owner)
        val alreadyRunning = synchronized(lock) { activeJobs.containsKey(track.stableId) }
        if (existingEntry != null && existingEntry.stage.isActiveTransfer && alreadyRunning && track.stableId !in cancelledIds) {
            foregroundHook.requestForegroundPump()
            return existingEntry
        }

        cancelledIds.remove(track.stableId)
        val initialHold = currentHoldStage
        val initialStage = initialHold ?: MusicDownloadStage.Queued
        val entry = store.enqueueOrResume(track, initialStage = initialStage, owner = owner) ?: return null

        val free = destination.freeBytes()
        if (free != null && !MusicDownloadPolicy.hasEnoughRoom(entry.sizeBytes, entry.downloadedBytes, free)) {
            val short = MusicDownloadPolicy.missingBytes(entry.sizeBytes, entry.downloadedBytes, free)
            store.updateStage(
                id = entry.stableId,
                stage = MusicDownloadStage.Failed,
                failureKind = MusicDownloadFailureKind.InsufficientStorage,
                failureMessage = L.downloadsNotEnoughSpace(short = com.lumiere.app.i18n.Translator.messages.formatter.bytes(short)),
                owner = owner,
            )
            return store.entryOf(entry.stableId, owner)
        }

        if (initialHold == null) {
            foregroundHook.requestForegroundPump()
            pump(owner)
        }
        return store.entryOf(entry.stableId, owner)
    }

    /** Retries or resumes an existing offline entry (`Paused`, `Failed`, `FileMissing`). */
    suspend fun retryOrResume(
        id: MusicMessageId,
        owner: AccountStamp = Accounts.stamp,
    ): MusicOfflineEntry? {
        if (owner != Accounts.stamp) return null
        val existing = store.entryOf(id, owner) ?: return null
        if (existing.stage == MusicDownloadStage.Completed && resolvedOfflineUri(id, owner) != null) {
            return existing
        }
        val free = destination.freeBytes()
        val landed = if (existing.stage == MusicDownloadStage.FileMissing) 0L else existing.downloadedBytes
        if (free != null && !MusicDownloadPolicy.hasEnoughRoom(existing.sizeBytes, landed, free)) {
            val short = MusicDownloadPolicy.missingBytes(existing.sizeBytes, landed, free)
            store.updateStage(
                id = id,
                stage = MusicDownloadStage.Failed,
                failureKind = MusicDownloadFailureKind.InsufficientStorage,
                failureMessage = L.downloadsNotEnoughSpace(short = com.lumiere.app.i18n.Translator.messages.formatter.bytes(short)),
                owner = owner,
            )
            return store.entryOf(id, owner)
        }
        cancelledIds.remove(id)
        val nextStage = currentHoldStage ?: MusicDownloadStage.Queued
        store.updateStage(
            id = id,
            stage = nextStage,
            downloadedBytes = landed,
            failureKind = null,
            failureMessage = null,
            owner = owner,
        )
        if (nextStage == MusicDownloadStage.Queued) {
            foregroundHook.requestForegroundPump()
            pump(owner)
        }
        return store.entryOf(id, owner)
    }

    suspend fun pause(id: MusicMessageId, owner: AccountStamp = Accounts.stamp) {
        if (owner != Accounts.stamp) return
        val job: Job?
        val existing = store.entryOf(id, owner)
        val trackedFid: Int?
        synchronized(lock) {
            job = activeJobs.remove(id)
            activeStamps.remove(id)
            trackedFid = activeFileIds.remove(id)
        }
        job?.cancel()
        val fid = existing?.cachedFileId?.takeIf { it > 0 } ?: (trackedFid ?: 0)
        if (fid > 0) {
            backend.cancelDownload(fid, owner)
            MusicCacheProtection.endDownload(owner, fid)
        }
        val bytes = if (fid > 0) {
            backend.localDownloadedBytes(fid, owner).coerceAtLeast(existing?.downloadedBytes ?: 0L)
        } else {
            existing?.downloadedBytes ?: 0L
        }
        store.updateStage(id, MusicDownloadStage.Paused, downloadedBytes = bytes, owner = owner)
    }

    suspend fun cancel(id: MusicMessageId, owner: AccountStamp = Accounts.stamp) {
        if (owner != Accounts.stamp) return
        cancelledIds.add(id)
        val existing = store.entryOf(id, owner)
        val job: Job?
        val trackedFid: Int?
        synchronized(lock) {
            job = activeJobs.remove(id)
            activeStamps.remove(id)
            trackedFid = activeFileIds.remove(id)
        }
        job?.cancel()
        val fid = existing?.cachedFileId?.takeIf { it > 0 } ?: (trackedFid ?: 0)
        if (fid > 0) {
            backend.cancelDownload(fid, owner)
            MusicCacheProtection.endDownload(owner, fid)
            if (job == null && !MusicCacheProtection.isStreaming(fid, owner)) {
                withContext(Dispatchers.IO) {
                    runCatching { backend.deleteCacheFile(fid, owner) }
                }
            }
        }
        store.remove(id, owner = owner)
        pump(owner)
    }

    /** Cancels every active, queued, paused, or failed offline download for the active profile. */
    suspend fun cancelAll(owner: AccountStamp = Accounts.stamp) {
        if (owner != Accounts.stamp) return
        val targets = store.currentSnapshot().entriesById.values
            .filter {
                it.stage.isActiveTransfer ||
                    it.stage == MusicDownloadStage.Paused ||
                    it.stage == MusicDownloadStage.Failed ||
                    it.stage == MusicDownloadStage.FileMissing
            }
            .map { it.stableId }
        for (id in targets) {
            cancel(id, owner = owner)
        }
    }

    /** Deletes an offline-saved audio file (disk or SAF) and removes its record so playback uses streaming again. */
    suspend fun removeOffline(id: MusicMessageId, owner: AccountStamp = Accounts.stamp): Boolean =
        withContext(Dispatchers.IO) {
            if (owner != Accounts.stamp) return@withContext false
            val existing = store.entryOf(id, owner) ?: return@withContext false
            val job: Job?
            synchronized(lock) {
                job = activeJobs.remove(id)
                activeStamps.remove(id)
                activeFileIds.remove(id)
            }
            job?.cancel()
            val path = existing.localPath
            if (!path.isNullOrBlank()) {
                val deleted = runCatching { destination.deleteOfflineFile(path) }.getOrDefault(false)
                if (!deleted) return@withContext false
            }
            store.remove(id, owner = owner)
        }

    fun refreshCompletedFiles(owner: AccountStamp = Accounts.stamp): Int =
        store.verifyCompletedFiles(lengthOf = { path -> destination.lengthOf(path) }, owner = owner)

    /** Pauses all running/queued work on service destruction, timeout, or profile transition. */
    fun pauseAllForStop() {
        stopAllForSwitchOrExit(pauseActive = true)
    }

    private fun stopAllForSwitchOrExit(pauseActive: Boolean) {
        val jobs: List<Pair<MusicMessageId, Job>>
        val stampsSnapshot: Map<MusicMessageId, AccountStamp>
        val fileIdsSnapshot: Map<MusicMessageId, Int>
        synchronized(lock) {
            jobs = activeJobs.entries.map { it.key to it.value }
            stampsSnapshot = HashMap(activeStamps)
            fileIdsSnapshot = HashMap(activeFileIds)
            activeJobs.clear()
            activeStamps.clear()
            activeFileIds.clear()
        }
        for ((id, job) in jobs) {
            job.cancel()
            val owner = stampsSnapshot[id]
            val trackedFid = fileIdsSnapshot[id] ?: 0
            val fid = trackedFid.takeIf { it > 0 }
                ?: (if (owner != null && owner == Accounts.stamp) store.entryOf(id, owner)?.cachedFileId else null)
                ?: 0
            if (fid > 0 && owner != null) {
                backend.cancelDownload(fid, owner)
                MusicCacheProtection.endDownload(owner, fid)
            }
            if (pauseActive && owner != null && owner == Accounts.stamp) {
                store.updateStage(id, MusicDownloadStage.Paused, owner = owner)
            }
        }
        if (pauseActive) {
            val active = Accounts.stamp
            for (entry in store.currentSnapshot().entriesById.values) {
                if (entry.stage.isActiveTransfer) {
                    store.updateStage(entry.stableId, MusicDownloadStage.Paused, owner = active)
                }
            }
        }
    }

    private fun onNetworkHoldChanged(hold: MusicDownloadStage?) {
        currentHoldStage = hold
        val owner = Accounts.stamp
        if (hold != null) {
            val toHold = store.currentSnapshot().entriesById.values.filter {
                it.stage == MusicDownloadStage.Running ||
                    it.stage == MusicDownloadStage.Queued ||
                    (it.stage.isActiveTransfer && it.stage != MusicDownloadStage.Moving && it.stage != hold)
            }
            for (entry in toHold) {
                val job: Job?
                synchronized(lock) {
                    job = activeJobs.remove(entry.stableId)
                    activeStamps.remove(entry.stableId)
                    activeFileIds.remove(entry.stableId)
                }
                job?.cancel()
                if (entry.cachedFileId > 0) {
                    backend.cancelDownload(entry.cachedFileId, owner)
                    MusicCacheProtection.endDownload(owner, entry.cachedFileId)
                }
                store.updateStage(entry.stableId, hold, owner = owner)
            }
        } else {
            val toResume = store.currentSnapshot().entriesById.values
                .filter { it.stage == MusicDownloadStage.WaitingForNetwork || it.stage == MusicDownloadStage.WaitingForWifi }
                .sortedBy { it.updatedAtMs }
            if (toResume.isNotEmpty()) {
                toResume.forEach { entry ->
                    store.updateStage(entry.stableId, MusicDownloadStage.Queued, owner = owner)
                }
                foregroundHook.requestForegroundPump()
                pump(owner)
            }
        }
    }

    private fun pump(expectedOwner: AccountStamp = Accounts.stamp) {
        if (expectedOwner != Accounts.stamp || currentHoldStage != null) return
        val next = synchronized(lock) {
            if (activeJobs.size >= MAX_PARALLEL) return
            val queued = store.snapshotIfCurrent(expectedOwner)?.entriesById?.values
                ?.filter { it.stage == MusicDownloadStage.Queued }
                ?.sortedBy { it.updatedAtMs }
                ?: emptyList()
            val candidate = queued.firstOrNull { !activeJobs.containsKey(it.stableId) } ?: return
            val job = scope.launch(Dispatchers.IO) {
                runTransfer(candidate.stableId, expectedOwner)
            }
            activeJobs[candidate.stableId] = job
            activeStamps[candidate.stableId] = expectedOwner
            activeFileIds[candidate.stableId] = candidate.cachedFileId
            candidate
        }
        Log.d(TAG, "Started music download ${next.title}")
    }

    private suspend fun runTransfer(id: MusicMessageId, owner: AccountStamp) {
        val transferJob = currentCoroutineContext()[Job]
        var protectedFileId = 0
        var activeFileId = 0
        try {
            if (isTransferCancelled(id, transferJob)) return
            val initial = store.snapshotIfCurrent(owner)?.entriesById?.get(id) ?: return
            if (initial.stage != MusicDownloadStage.Queued) return

            // Resolve fresh fileId from permanent (chatId, messageId) before requesting bytes.
            val resolution = resolveAndProtect(id, initial, owner, forceRefresh = initial.cachedFileId <= 0)
            when (resolution) {
                is ResolveOutcome.Gone -> {
                    withContext(NonCancellable) {
                        store.updateStage(
                            id = id,
                            stage = MusicDownloadStage.Failed,
                            failureKind = MusicDownloadFailureKind.DeletedOrGone,
                            failureMessage = resolution.message,
                            owner = owner,
                        )
                    }
                    return
                }
                is ResolveOutcome.NotSavable -> {
                    withContext(NonCancellable) {
                        store.updateStage(
                            id = id,
                            stage = MusicDownloadStage.Failed,
                            failureKind = MusicDownloadFailureKind.NotSavable,
                            failureMessage = ERROR_NOT_SAVABLE,
                            owner = owner,
                        )
                    }
                    return
                }
                is ResolveOutcome.Error -> {
                    withContext(NonCancellable) {
                        val hold = currentHoldStage
                        store.updateStage(
                            id = id,
                            stage = hold ?: MusicDownloadStage.Failed,
                            failureKind = if (hold != null) null else MusicDownloadFailureKind.Offline,
                            failureMessage = if (hold != null) null else resolution.message,
                            owner = owner,
                        )
                    }
                    return
                }
                is ResolveOutcome.Ready -> {
                    if (isTransferCancelled(id, transferJob)) return
                    protectedFileId = resolution.fileId
                    var fileId = resolution.fileId
                    activeFileId = fileId
                    var totalBytes = resolution.sizeBytes
                    synchronized(lock) {
                        if (activeJobs[id] === transferJob) activeFileIds[id] = fileId
                    }

                    store.updateStage(
                        id = id,
                        stage = MusicDownloadStage.Running,
                        cachedFileId = fileId,
                        sizeBytes = totalBytes,
                        owner = owner,
                    )

                    // Download with retry on expired fileId or stream takeover (without blowing error budget on active streams).
                    var downloadSucceeded = false
                    var lastError: String? = null
                    var refreshedOnError = false
                    var realFailures = 0
                    var streamYieldRetries = 0

                    while (realFailures < MAX_TRANSFER_ATTEMPTS) {
                        if (owner != Accounts.stamp || isTransferCancelled(id, transferJob)) return

                        if (backend.localAvailability(fileId, owner) == LocalFileAvailability.Complete) {
                            downloadSucceeded = true
                            break
                        }

                        val ticker = scope.launch(Dispatchers.IO) {
                            while (isActive && owner == Accounts.stamp && !isTransferCancelled(id, transferJob)) {
                                delay(PROGRESS_POLL_MS)
                                if (isTransferCancelled(id, transferJob)) break
                                val entry = store.entryOf(id, owner)
                                if (entry?.stage != MusicDownloadStage.Running) break
                                val done = backend.localDownloadedBytes(fileId, owner)
                                if (isTransferCancelled(id, transferJob)) break
                                val latest = store.entryOf(id, owner)
                                if (latest?.stage != MusicDownloadStage.Running) break
                                store.updateStage(
                                    id = id,
                                    stage = MusicDownloadStage.Running,
                                    downloadedBytes = done,
                                    sizeBytes = totalBytes,
                                    owner = owner,
                                )
                            }
                        }

                        val result = try {
                            backend.downloadWholeFile(fileId, MUSIC_DOWNLOAD_PRIORITY, owner)
                        } finally {
                            ticker.cancel()
                        }

                        if (isTransferCancelled(id, transferJob)) return

                        if (result.isSuccess && backend.localAvailability(fileId, owner) == LocalFileAvailability.Complete) {
                            downloadSucceeded = true
                            break
                        }

                        val msg = result.exceptionOrNull()?.message
                        lastError = msg

                        if (msg != null && Failures.needsFreshFileReference(msg) && !refreshedOnError) {
                            refreshedOnError = true
                            val fresh = resolveAndProtect(id, initial.copy(cachedFileId = fileId), owner, forceRefresh = true)
                            if (fresh is ResolveOutcome.Ready && fresh.fileId != fileId) {
                                MusicCacheProtection.endDownload(owner, protectedFileId)
                                protectedFileId = fresh.fileId
                                fileId = fresh.fileId
                                activeFileId = fileId
                                synchronized(lock) {
                                    if (activeJobs[id] === transferJob) activeFileIds[id] = fileId
                                }
                                totalBytes = fresh.sizeBytes.takeIf { it > 0L } ?: totalBytes
                                store.updateStage(
                                    id = id,
                                    stage = MusicDownloadStage.Running,
                                    cachedFileId = fileId,
                                    sizeBytes = totalBytes,
                                    owner = owner,
                                )
                                realFailures++
                                continue
                            } else if (fresh is ResolveOutcome.Gone || fresh is ResolveOutcome.NotSavable) {
                                lastError = if (fresh is ResolveOutcome.Gone) fresh.message else ERROR_NOT_SAVABLE
                                break
                            }
                        }

                        if (msg != null && msg.contains(TAKEN_OVER, ignoreCase = true) && streamYieldRetries < MAX_STREAM_YIELD_POLLS) {
                            streamYieldRetries++
                            delay(STREAM_YIELD_POLL_MS)
                            continue
                        }
                        realFailures++
                        if (realFailures >= MAX_TRANSFER_ATTEMPTS || currentHoldStage != null) {
                            break
                        }
                        delay(PROGRESS_POLL_MS)
                    }

                    if (!downloadSucceeded) {
                        if (isTransferCancelled(id, transferJob)) return
                        val landed = backend.localDownloadedBytes(fileId, owner)
                        withContext(NonCancellable) {
                            if (isTransferCancelled(id, transferJob)) return@withContext
                            val currentEntry = store.entryOf(id, owner)
                            if (currentEntry?.stage == MusicDownloadStage.Running) {
                                val hold = currentHoldStage
                                store.updateStage(
                                    id = id,
                                    stage = hold ?: MusicDownloadStage.Failed,
                                    downloadedBytes = landed,
                                    failureKind = if (hold != null) null else classifyFailure(lastError),
                                    failureMessage = if (hold != null) null else (lastError?.let(Failures::humanise) ?: L.downloadsFailed),
                                    owner = owner,
                                )
                            }
                        }
                        return
                    }

                    // Re-check content protection and export cleanly without blocking forever on an active stream.
                    withContext(NonCancellable) {
                        if (owner != Accounts.stamp || isTransferCancelled(id, transferJob)) return@withContext
                        store.updateStage(id = id, stage = MusicDownloadStage.Moving, movedBytes = 0L, owner = owner)
                        val streamingNow = MusicCacheProtection.isStreaming(fileId, owner)
                        if (!backend.maySave(id.chatId, id.messageId, owner)) {
                            if (!isTransferCancelled(id, transferJob)) {
                                store.updateStage(
                                    id = id,
                                    stage = MusicDownloadStage.Failed,
                                    failureKind = MusicDownloadFailureKind.NotSavable,
                                    failureMessage = ERROR_NOT_SAVABLE,
                                    owner = owner,
                                )
                            }
                            return@withContext
                        }
                        val cachePath = backend.completedLocalPath(fileId, owner)
                        val srcFile = cachePath?.let(::File)?.takeIf { it.isFile }
                        if (srcFile == null) {
                            if (!isTransferCancelled(id, transferJob)) {
                                store.updateStage(
                                    id = id,
                                    stage = MusicDownloadStage.Failed,
                                    failureKind = MusicDownloadFailureKind.Unknown,
                                    failureMessage = L.downloadsFinishedFileMissing,
                                    owner = owner,
                                )
                            }
                            return@withContext
                        }
                        if (isTransferCancelled(id, transferJob)) return@withContext
                        val currentEntry = store.entryOf(id, owner) ?: initial
                        val safeName = MusicDownloadPolicy.safeTrackFileName(
                            artist = currentEntry.artist,
                            title = currentEntry.title,
                            originalFileName = currentEntry.fileName.ifBlank { srcFile.name },
                            mimeType = currentEntry.mimeType,
                        )
                        val commitResult = runCatching {
                            if (streamingNow) {
                                destination.commitFileKeepingSource(srcFile, safeName) { done, _ ->
                                    if (isTransferCancelled(id, transferJob)) {
                                        throw CancellationException("Music offline download cancelled")
                                    }
                                    store.updateStage(id = id, stage = MusicDownloadStage.Moving, movedBytes = done, owner = owner)
                                }
                            } else {
                                destination.commitFile(srcFile, safeName) { done, _ ->
                                    if (isTransferCancelled(id, transferJob)) {
                                        throw CancellationException("Music offline download cancelled")
                                    }
                                    store.updateStage(id = id, stage = MusicDownloadStage.Moving, movedBytes = done, owner = owner)
                                }
                            }
                        }
                        val committedUri = commitResult.getOrNull()
                        if (isTransferCancelled(id, transferJob)) {
                            if (committedUri != null && committedUri != srcFile.absolutePath) {
                                runCatching { destination.deleteOfflineFile(committedUri) }
                            }
                            return@withContext
                        }
                        if (committedUri == null) {
                            val err = commitResult.exceptionOrNull()
                            val kind = when {
                                err is SecurityException -> MusicDownloadFailureKind.PermissionDenied
                                err is IOException && DownloadRelocation.isNoSpace(err) -> MusicDownloadFailureKind.InsufficientStorage
                                else -> MusicDownloadFailureKind.DestinationUnavailable
                            }
                            store.updateStage(
                                id = id,
                                stage = MusicDownloadStage.Failed,
                                failureKind = kind,
                                failureMessage = err?.message ?: L.downloadsMoveFailed,
                                owner = owner,
                            )
                            return@withContext
                        }
                        val finalLength = destination.lengthOf(committedUri) ?: srcFile.length()
                        if (protectedFileId > 0) {
                            MusicCacheProtection.endDownload(owner, protectedFileId)
                            protectedFileId = 0
                        }
                        val recorded = store.markCompleted(
                            id = id,
                            cachedFileId = fileId,
                            localPath = committedUri,
                            sizeBytes = finalLength,
                            owner = owner,
                        )
                        if (recorded && owner == Accounts.stamp && !MusicCacheProtection.isStreaming(fileId, owner)) {
                            runCatching { backend.deleteCacheFile(fileId, owner) }
                            if (srcFile.exists() && committedUri != srcFile.absolutePath) {
                                runCatching { srcFile.delete() }
                            }
                        }
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (t: Throwable) {
            Logger.w(TAG, "Music offline download failed for $id", t)
            withContext(NonCancellable) {
                if (!isTransferCancelled(id, transferJob) &&
                    store.entryOf(id, owner)?.stage == MusicDownloadStage.Running
                ) {
                    store.updateStage(
                        id = id,
                        stage = MusicDownloadStage.Failed,
                        failureKind = MusicDownloadFailureKind.Unknown,
                        failureMessage = Failures.humanise(t),
                        owner = owner,
                    )
                }
            }
        } finally {
            if (protectedFileId > 0) {
                MusicCacheProtection.endDownload(owner, protectedFileId)
            }
            if (isTransferCancelled(id, transferJob) && activeFileId > 0 && owner == Accounts.stamp &&
                !MusicCacheProtection.isStreaming(activeFileId, owner)
            ) {
                withContext(NonCancellable) {
                    runCatching { backend.deleteCacheFile(activeFileId, owner) }
                }
            }
            synchronized(lock) {
                if (activeJobs[id] === transferJob) {
                    activeJobs.remove(id)
                    activeStamps.remove(id)
                    activeFileIds.remove(id)
                }
            }
            if (owner == Accounts.stamp) {
                pump(owner)
            }
        }
    }

    private fun isTransferCancelled(id: MusicMessageId, job: Job?): Boolean =
        id in cancelledIds || job?.isCancelled == true

    private sealed interface ResolveOutcome {
        data class Ready(val fileId: Int, val sizeBytes: Long) : ResolveOutcome
        data class Gone(val message: String) : ResolveOutcome
        data object NotSavable : ResolveOutcome
        data class Error(val message: String) : ResolveOutcome
    }

    private suspend fun resolveAndProtect(
        id: MusicMessageId,
        entry: MusicOfflineEntry,
        owner: AccountStamp,
        forceRefresh: Boolean,
    ): ResolveOutcome {
        val currentHint = entry.cachedFileId
        if (!forceRefresh && currentHint > 0 && backend.localDownloadedBytes(currentHint, owner) > 0L) {
            MusicCacheProtection.beginDownload(owner, currentHint)
            return ResolveOutcome.Ready(currentHint, entry.sizeBytes)
        }
        return when (val res = backend.resolveMedia(id, owner)) {
            is MusicFileResolution.Ready -> {
                if (!res.track.canBeSaved) return ResolveOutcome.NotSavable
                MusicCacheProtection.beginDownload(owner, res.fileId)
                ResolveOutcome.Ready(res.fileId, res.sizeBytes.takeIf { it > 0L } ?: entry.sizeBytes)
            }
            is MusicFileResolution.Gone -> ResolveOutcome.Gone(L.errorsFileMoved)
            MusicFileResolution.NotMusic -> ResolveOutcome.Gone("Message no longer contains audio")
            is MusicFileResolution.Unreachable -> {
                if (currentHint > 0 && !forceRefresh) {
                    MusicCacheProtection.beginDownload(owner, currentHint)
                    ResolveOutcome.Ready(currentHint, entry.sizeBytes)
                } else {
                    ResolveOutcome.Error(res.message.orEmpty().ifBlank { Failures.OFFLINE })
                }
            }
        }
    }

    private fun classifyFailure(raw: String?): MusicDownloadFailureKind {
        val text = raw.orEmpty()
        return when {
            Failures.needsFreshFileReference(text) -> MusicDownloadFailureKind.ExpiredReference
            text.contains("No space", ignoreCase = true) || text.contains("ENOSPC", ignoreCase = true) ->
                MusicDownloadFailureKind.InsufficientStorage
            Failures.isNetwork(text) -> MusicDownloadFailureKind.Offline
            else -> MusicDownloadFailureKind.Unknown
        }
    }

    companion object {
        private const val TAG = "MusicOfflineManager"
        private const val MAX_PARALLEL = 1
        private const val MUSIC_DOWNLOAD_PRIORITY = 24
        private const val PROGRESS_POLL_MS = 500L
        private const val STREAM_YIELD_POLL_MS = 1_000L
        private const val MAX_TRANSFER_ATTEMPTS = 8
        private const val MAX_STREAM_YIELD_POLLS = 180
        private const val TAKEN_OVER = "Canceled by another downloadFile"
        private const val ERROR_NOT_SAVABLE = "This chat does not allow saving audio"

        private fun defaultNetworkHoldFlow(
            context: Context,
            settings: SettingsStore,
        ): Flow<MusicDownloadStage?> {
            val television = FormFactor.isTv(context)
            val wifiOnly = runCatching {
                settings.wifiOnlyDownloads.map { MeteredPolicy.wifiOnlyInForce(it, television) }
            }.getOrElse { flowOf(false) }
            return combine(
                NetworkMonitor.status,
                NetworkMonitor.metered,
                wifiOnly,
            ) { status, metered, onlyWifi ->
                when {
                    status == NetworkStatus.Offline -> MusicDownloadStage.WaitingForNetwork
                    onlyWifi && metered -> MusicDownloadStage.WaitingForWifi
                    else -> null
                }
            }
        }
    }
}
