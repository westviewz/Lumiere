package com.lumiere.app.music

import com.lumiere.app.data.AccountStamp
import com.lumiere.app.data.Accounts
import com.lumiere.app.json.JSONArray
import com.lumiere.app.json.JSONObject
import com.lumiere.app.platform.Logger
import com.lumiere.app.platform.SecretFiles
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.nio.file.Files

/**
 * Per-profile atomic JSON persistence for Music offline downloads (`music_offline.json` + `.bak`).
 *
 * Scoped through [Accounts.scopedFile], verified against active [AccountStamp] before mutations,
 * and cleaned up automatically via [Accounts.onPurge]. Process restarts restore non-terminal
 * transfers as [MusicDownloadStage.Paused] so interrupted downloads resume only on explicit trigger.
 */
class MusicOfflineStore(
    private val baseDir: File,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {

    data class Snapshot(
        val entriesById: Map<MusicMessageId, MusicOfflineEntry> = emptyMap(),
    ) {
        val entries: List<MusicOfflineEntry>
            get() = entriesById.values.sortedByDescending { it.updatedAtMs }

        val completedEntries: List<MusicOfflineEntry>
            get() = entriesById.values
                .filter { it.isOfflineReady }
                .sortedByDescending { it.completedAtMs }

        val activeOrWaitingEntries: List<MusicOfflineEntry>
            get() = entriesById.values
                .filter { it.stage.isActiveTransfer }
                .sortedBy { it.updatedAtMs }

        val totalOfflineBytes: Long
            get() = completedEntries.sumOf { it.sizeBytes.coerceAtLeast(0L) }
    }

    private val baseFile = File(baseDir, FILE_NAME)
    private val lock = Any()
    private var loadedStamp: AccountStamp? = null
    private var cachedSnapshot: Snapshot = Snapshot()
    private val _state = MutableStateFlow(Snapshot())

    val state: StateFlow<Snapshot>
        get() {
            currentSnapshot()
            return _state.asStateFlow()
        }

    init {
        Accounts.onSwitch {
            synchronized(lock) {
                loadedStamp = null
                refreshLocked(Accounts.stamp)
            }
        }
        Accounts.onPurge { folder ->
            purgeProfile(folder)
        }
    }

    fun currentSnapshot(): Snapshot = synchronized(lock) {
        refreshLocked(Accounts.stamp)
    }

    fun snapshotIfCurrent(owner: AccountStamp): Snapshot? = synchronized(lock) {
        if (owner != Accounts.stamp) return null
        refreshLocked(owner)
    }

    fun entryOf(id: MusicMessageId, owner: AccountStamp = Accounts.stamp): MusicOfflineEntry? = synchronized(lock) {
        if (owner != Accounts.stamp) return@synchronized null
        refreshLocked(owner).entriesById[id]
    }

    /** Queues or resumes a track download explicitly requested by the user. */
    fun enqueueOrResume(
        track: MusicLibraryTrack,
        initialStage: MusicDownloadStage = MusicDownloadStage.Queued,
        owner: AccountStamp = Accounts.stamp,
    ): MusicOfflineEntry? = mutate(owner) { snap ->
        val existing = snap.entriesById[track.stableId]
        val now = clockMs()
        if (existing != null && existing.stage == MusicDownloadStage.Completed) {
            return@mutate snap
        }
        val fileId = track.cachedFileId.takeIf { it > 0 } ?: (existing?.cachedFileId ?: 0)
        val entry = MusicOfflineEntry(
            stableId = track.stableId,
            cachedFileId = fileId,
            title = track.title,
            artist = track.artist,
            album = track.album,
            fileName = track.fileName.ifBlank { existing?.fileName.orEmpty() },
            mimeType = track.mimeType.ifBlank { existing?.mimeType.orEmpty() },
            durationSec = track.durationSec.takeIf { it > 0 } ?: (existing?.durationSec ?: 0),
            sizeBytes = track.sizeBytes.takeIf { it > 0L } ?: (existing?.sizeBytes ?: 0L),
            downloadedBytes = existing?.downloadedBytes ?: 0L,
            movedBytes = 0L,
            stage = initialStage,
            localPath = null,
            failureKind = null,
            failureMessage = null,
            updatedAtMs = now,
            completedAtMs = 0L,
        )
        snap.copy(entriesById = snap.entriesById + (track.stableId to entry))
    }?.entriesById?.get(track.stableId)

    fun upsertEntry(entry: MusicOfflineEntry, owner: AccountStamp = Accounts.stamp): Boolean =
        mutate(owner) { snap ->
            snap.copy(entriesById = snap.entriesById + (entry.stableId to entry))
        } != null

    fun updateStage(
        id: MusicMessageId,
        stage: MusicDownloadStage,
        downloadedBytes: Long? = null,
        movedBytes: Long? = null,
        sizeBytes: Long? = null,
        cachedFileId: Int? = null,
        failureKind: MusicDownloadFailureKind? = null,
        failureMessage: String? = null,
        owner: AccountStamp = Accounts.stamp,
    ): Boolean = mutate(owner) { snap ->
        val existing = snap.entriesById[id] ?: return@mutate snap
        val resolvedSize = sizeBytes?.takeIf { it > 0L } ?: existing.sizeBytes
        val updated = existing.copy(
            cachedFileId = cachedFileId?.takeIf { it > 0 } ?: existing.cachedFileId,
            sizeBytes = resolvedSize,
            downloadedBytes = downloadedBytes?.coerceAtLeast(0L) ?: existing.downloadedBytes,
            movedBytes = movedBytes?.coerceAtLeast(0L) ?: existing.movedBytes,
            stage = stage,
            failureKind = failureKind,
            failureMessage = failureMessage,
            updatedAtMs = clockMs(),
        )
        snap.copy(entriesById = snap.entriesById + (id to updated))
    } != null

    fun markCompleted(
        id: MusicMessageId,
        cachedFileId: Int,
        localPath: String,
        sizeBytes: Long,
        owner: AccountStamp = Accounts.stamp,
    ): Boolean = mutate(owner) { snap ->
        val existing = snap.entriesById[id] ?: return@mutate snap
        val now = clockMs()
        val finalSize = sizeBytes.coerceAtLeast(0L).takeIf { it > 0L } ?: existing.sizeBytes
        val updated = existing.copy(
            cachedFileId = cachedFileId.takeIf { it > 0 } ?: existing.cachedFileId,
            sizeBytes = finalSize,
            downloadedBytes = finalSize,
            movedBytes = finalSize,
            stage = MusicDownloadStage.Completed,
            localPath = localPath,
            failureKind = null,
            failureMessage = null,
            updatedAtMs = now,
            completedAtMs = now,
        )
        snap.copy(entriesById = snap.entriesById + (id to updated))
    } != null

    fun remove(id: MusicMessageId, owner: AccountStamp = Accounts.stamp): Boolean =
        mutate(owner) { snap ->
            if (id !in snap.entriesById) snap else snap.copy(entriesById = snap.entriesById - id)
        } != null

    /**
     * Checks completed entries against actual disk/SAF lengths; missing or truncated files transition
     * transparently to [MusicDownloadStage.FileMissing] rather than disappearing silently.
     */
    fun verifyCompletedFiles(
        lengthOf: (String) -> Long?,
        owner: AccountStamp = Accounts.stamp,
    ): Int {
        var flagged = 0
        mutate(owner) { snap ->
            val updated = LinkedHashMap(snap.entriesById)
            val now = clockMs()
            for ((id, entry) in snap.entriesById) {
                if (entry.stage != MusicDownloadStage.Completed) continue
                val actual = entry.localPath?.let { runCatching { lengthOf(it) }.getOrNull() }
                if (!MusicDownloadPolicy.isPresentFile(entry.localPath, actual, entry.sizeBytes)) {
                    updated[id] = entry.copy(
                        stage = MusicDownloadStage.FileMissing,
                        failureKind = MusicDownloadFailureKind.DestinationUnavailable,
                        updatedAtMs = now,
                    )
                    flagged++
                }
            }
            if (flagged == 0) snap else snap.copy(entriesById = updated)
        }
        return flagged
    }

    fun purgeProfile(folder: String) = synchronized(lock) {
        val primary = Accounts.scopedFile(baseFile, folder)
        val backup = File(primary.parentFile, primary.name + ".bak")
        runCatching { primary.delete() }
        runCatching { backup.delete() }
        if (loadedStamp?.folder == folder) {
            loadedStamp = null
            cachedSnapshot = Snapshot()
            _state.value = cachedSnapshot
        }
    }

    private fun mutate(owner: AccountStamp, transform: (Snapshot) -> Snapshot): Snapshot? = synchronized(lock) {
        if (owner != Accounts.stamp) return@synchronized null
        val current = refreshLocked(owner)
        val next = transform(current)
        if (next == current) return@synchronized next
        val file = Accounts.scopedFile(baseFile, owner.folder)
        if (!writeAtomically(file, next)) return@synchronized null
        if (owner != Accounts.stamp) return@synchronized null
        cachedSnapshot = next
        loadedStamp = owner
        _state.value = next
        next
    }

    private fun refreshLocked(stamp: AccountStamp): Snapshot {
        if (loadedStamp == stamp) return cachedSnapshot
        val loaded = readSnapshot(Accounts.scopedFile(baseFile, stamp.folder))
        cachedSnapshot = loaded
        loadedStamp = stamp
        _state.value = loaded
        return loaded
    }

    private fun readSnapshot(file: File): Snapshot {
        val backup = File(file.parentFile, file.name + ".bak")
        for (candidate in listOf(file, backup)) {
            if (!candidate.isFile) continue
            val parsed = runCatching {
                decode(JSONObject(candidate.readText(Charsets.UTF_8)))
            }.onFailure {
                Logger.w(TAG, "Offline music store read failed on ${candidate.name}: ${it.message}")
            }.getOrNull()
            if (parsed != null) return parsed
        }
        return Snapshot()
    }

    private fun writeAtomically(file: File, snapshot: Snapshot): Boolean {
        file.parentFile?.let { parent ->
            if (!parent.exists()) Files.createDirectories(parent.toPath())
        }
        if (file.isFile) {
            val backup = File(file.parentFile, file.name + ".bak")
            runCatching { file.copyTo(backup, overwrite = true) }
        }
        return runCatching {
            SecretFiles.writeAtomic(file, encode(snapshot).toString())
            true
        }.getOrElse {
            Logger.w(TAG, "Offline music store write failed: ${it.message}")
            false
        }
    }

    private fun encode(snapshot: Snapshot): JSONObject {
        val root = JSONObject().put("schemaVersion", SCHEMA_VERSION)
        val arr = JSONArray()
        for (entry in snapshot.entriesById.values) {
            arr.put(
                JSONObject()
                    .put("chatId", entry.chatId)
                    .put("messageId", entry.messageId)
                    .put("cachedFileId", entry.cachedFileId)
                    .put("title", entry.title)
                    .put("artist", entry.artist)
                    .put("album", entry.album)
                    .put("fileName", entry.fileName)
                    .put("mimeType", entry.mimeType)
                    .put("durationSec", entry.durationSec)
                    .put("sizeBytes", entry.sizeBytes)
                    .put("downloadedBytes", entry.downloadedBytes)
                    .put("movedBytes", entry.movedBytes)
                    .put("stage", entry.stage.name)
                    .put("localPath", entry.localPath ?: JSONObject.NULL)
                    .put("failureKind", entry.failureKind?.name ?: JSONObject.NULL)
                    .put("failureMessage", entry.failureMessage ?: JSONObject.NULL)
                    .put("updatedAtMs", entry.updatedAtMs)
                    .put("completedAtMs", entry.completedAtMs),
            )
        }
        return root.put("entries", arr)
    }

    private fun decode(root: JSONObject): Snapshot {
        val raw = root.optJSONArray("entries") ?: return Snapshot()
        val entries = LinkedHashMap<MusicMessageId, MusicOfflineEntry>()
        for (i in 0 until raw.length()) {
            val obj = raw.optJSONObject(i) ?: continue
            val chatId = obj.optLong("chatId", 0L)
            val messageId = obj.optLong("messageId", 0L)
            if (chatId == 0L || messageId == 0L) continue
            val id = MusicMessageId(chatId, messageId)
            val parsedStage = MusicDownloadStage.entries.firstOrNull { it.name == obj.optString("stage") }
                ?: MusicDownloadStage.Paused
            // Never claim active transfer after a process kill/restart; resume explicitly or on demand.
            val restoredStage = when (parsedStage) {
                MusicDownloadStage.Running,
                MusicDownloadStage.Queued,
                MusicDownloadStage.Moving,
                MusicDownloadStage.WaitingForNetwork,
                MusicDownloadStage.WaitingForWifi -> MusicDownloadStage.Paused
                else -> parsedStage
            }
            val kindName = if (obj.has("failureKind") && !obj.isNull("failureKind")) obj.optString("failureKind") else ""
            val failureKind = MusicDownloadFailureKind.entries.firstOrNull { it.name == kindName }
            val localPath = if (obj.has("localPath") && !obj.isNull("localPath")) {
                obj.optString("localPath").ifBlank { null }
            } else {
                null
            }
            val failureMsg = if (obj.has("failureMessage") && !obj.isNull("failureMessage")) {
                obj.optString("failureMessage").ifBlank { null }
            } else {
                null
            }
            entries[id] = MusicOfflineEntry(
                stableId = id,
                cachedFileId = obj.optInt("cachedFileId", 0),
                title = obj.optString("title"),
                artist = obj.optString("artist"),
                album = obj.optString("album"),
                fileName = obj.optString("fileName"),
                mimeType = obj.optString("mimeType"),
                durationSec = obj.optInt("durationSec", 0).coerceAtLeast(0),
                sizeBytes = obj.optLong("sizeBytes", 0L).coerceAtLeast(0L),
                downloadedBytes = obj.optLong("downloadedBytes", 0L).coerceAtLeast(0L),
                movedBytes = obj.optLong("movedBytes", 0L).coerceAtLeast(0L),
                stage = restoredStage,
                localPath = localPath,
                failureKind = failureKind,
                failureMessage = failureMsg,
                updatedAtMs = obj.optLong("updatedAtMs", 0L).coerceAtLeast(0L),
                completedAtMs = obj.optLong("completedAtMs", 0L).coerceAtLeast(0L),
            )
        }
        return Snapshot(entries)
    }

    private companion object {
        const val TAG = "MusicOfflineStore"
        const val FILE_NAME = "music_offline.json"
        const val SCHEMA_VERSION = 1
    }
}
