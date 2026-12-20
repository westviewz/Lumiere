package com.lumiere.app.music

import com.lumiere.app.data.AccountOwner
import com.lumiere.app.data.AccountStamp
import com.lumiere.app.data.Accounts
import com.lumiere.app.i18n.L
import com.lumiere.app.json.JSONArray
import com.lumiere.app.json.JSONObject
import com.lumiere.app.platform.Logger
import com.lumiere.app.platform.SecretFiles
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.util.Base64

/**
 * Per-profile persistent Music library backed by a compacted atomic JSON snapshot
 * (`music_library.json` + `.bak`) and an append-only NDJSON journal (`music_library.journal`).
 *
 * Single-track updates (play counts, availability updates, manual toggles, individual track edits,
 * single additions, playlist updates) append one line to the journal instead of rewriting the
 * entire library file. Compaction writes a new atomic snapshot with a monotonic `seq` watermark so
 * crash recovery replays only journal entries newer than the snapshot.
 */
class MusicLibraryStore(private val baseDir: File) {

    data class Snapshot(
        val seq: Long = 0L,
        val tracksById: Map<MusicMessageId, MusicLibraryTrack> = emptyMap(),
        val artists: List<MusicArtistGroup> = emptyList(),
        val albums: List<MusicAlbumGroup> = emptyList(),
        val playlists: List<MusicPlaylist> = emptyList(),
        val cachedActiveCount: Int = -1,
        val cachedRecentlyAdded: List<MusicLibraryTrack>? = null,
        val cachedRecentlyPlayed: List<MusicLibraryTrack>? = null,
        /** Changes only when searchable metadata or library membership changes. */
        val catalogRevision: Long = seq,
    ) {
        val activeTrackCount: Int
            get() = if (cachedActiveCount >= 0) cachedActiveCount else tracksById.values.count { it.isActiveInLibrary }
    }

    private val baseSnapshotFile = File(baseDir, SNAPSHOT_FILE_NAME)
    private val baseJournalFile = File(baseDir, JOURNAL_FILE_NAME)
    private val lock = Any()

    @Volatile
    private var loadedStamp: AccountStamp? = null
    @Volatile
    private var cachedSnapshot: Snapshot = Snapshot()
    private var pendingJournalOps: Int = 0
    private val _state = MutableStateFlow(Snapshot())

    @Volatile
    var snapshotWriteCount: Long = 0L
        private set

    @Volatile
    var journalAppendCount: Long = 0L
        private set

    /** Observe already published snapshots without making the calling thread read the disk. */
    val observedState: StateFlow<Snapshot> get() = _state.asStateFlow()

    /** Live library snapshot for the currently open Telegram profile. */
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

    /** Returns the snapshot belonging to the currently active Telegram profile without locking when already loaded. */
    fun currentSnapshot(): Snapshot {
        val active = Accounts.stamp
        if (loadedStamp == active) {
            val snap = cachedSnapshot
            if (loadedStamp == active) return snap
        }
        return synchronized(lock) { refreshLocked(Accounts.stamp) }
    }

    /** Returns the snapshot for [owner] lock-free when active and already loaded, or null if profile switched. */
    fun snapshotIfCurrent(owner: AccountStamp): Snapshot? {
        if (owner != Accounts.stamp) return null
        if (loadedStamp == owner) {
            val snap = cachedSnapshot
            if (loadedStamp == owner && Accounts.stamp == owner) return snap
        }
        return synchronized(lock) {
            if (owner != Accounts.stamp) return null
            refreshLocked(owner)
        }
    }

    /** Inserts or updates a single track via journal append without rewriting the full snapshot. */
    suspend fun upsertTrack(
        track: MusicLibraryTrack,
        owner: AccountStamp? = null,
    ): Boolean {
        val stamp = resolveOwner(owner)
        synchronized(lock) {
            if (stamp != Accounts.stamp) return false
            val current = refreshLocked(stamp)
            val prev = current.tracksById[track.stableId]
            if (prev == track) return true

            val nextSeq = current.seq + 1L
            val nextTracks = LinkedHashMap(current.tracksById)
            nextTracks[track.stableId] = track
            val groupsChanged = prev == null || groupingSignature(prev) != groupingSignature(track)
            val nextSnapshot = if (groupsChanged) {
                buildDerivedSnapshot(nextSeq, nextTracks, current.playlists)
            } else {
                current.copy(
                    seq = nextSeq,
                    tracksById = nextTracks,
                    catalogRevision = if (prev == null || searchMetadataChanged(prev, track)) nextSeq else current.catalogRevision,
                    cachedRecentlyAdded = current.cachedRecentlyAdded?.map { if (it.stableId == track.stableId) track else it },
                    cachedRecentlyPlayed = current.cachedRecentlyPlayed?.map { if (it.stableId == track.stableId) track else it },
                )
            }

            appendOrCompactLocked(
                stamp = stamp,
                nextSnapshot = nextSnapshot,
                journalEntry = JSONObject()
                    .put("version", SCHEMA_VERSION)
                    .put("seq", nextSeq)
                    .put("op", OP_UPSERT_TRACK)
                    .put("track", encodeTrack(track)),
            )
            return true
        }
    }

    /** Applies a batch of discovered/synchronized tracks cleanly (journal if small, atomic snapshot if larger). */
    suspend fun upsertBatch(
        tracks: List<MusicLibraryTrack>,
        unavailableIds: Map<MusicMessageId, Pair<MusicTrackAvailability, MusicSourceUnavailableReason?>> = emptyMap(),
        removeIds: Set<MusicMessageId> = emptySet(),
        owner: AccountStamp? = null,
    ): Boolean {
        if (tracks.isEmpty() && unavailableIds.isEmpty() && removeIds.isEmpty()) return true
        val stamp = resolveOwner(owner)
        synchronized(lock) {
            if (stamp != Accounts.stamp) return false
            val current = refreshLocked(stamp)
            val nextTracks = LinkedHashMap(current.tracksById)
            var changed = false

            for (id in removeIds) {
                if (nextTracks.remove(id) != null) changed = true
            }
            for ((id, status) in unavailableIds) {
                val existing = nextTracks[id] ?: continue
                if (existing.availability != status.first || existing.unavailableReason != status.second) {
                    nextTracks[id] = existing.copy(
                        availability = status.first,
                        unavailableReason = status.second,
                    )
                    changed = true
                }
            }
            for (track in tracks) {
                if (nextTracks[track.stableId] != track) {
                    nextTracks[track.stableId] = track
                    changed = true
                }
            }
            if (!changed) return true

            val totalChanges = tracks.size + unavailableIds.size + removeIds.size
            if (totalChanges == 1 && pendingJournalOps + 1 < COMPACT_THRESHOLD) {
                val nextSeq = current.seq + 1L
                val nextSnapshot = buildDerivedSnapshot(nextSeq, nextTracks, current.playlists)
                val entry = when {
                    tracks.size == 1 -> JSONObject()
                        .put("version", SCHEMA_VERSION)
                        .put("seq", nextSeq)
                        .put("op", OP_UPSERT_TRACK)
                        .put("track", encodeTrack(tracks.first()))
                    unavailableIds.size == 1 -> {
                        val (id, status) = unavailableIds.entries.first()
                        encodeAvailabilityOp(nextSeq, id, status.first, status.second)
                    }
                    else -> {
                        val id = removeIds.first()
                        encodeRemoveOp(nextSeq, id)
                    }
                }
                appendOrCompactLocked(stamp, nextSnapshot, entry)
            } else {
                val nextSeq = current.seq + 1L
                val nextSnapshot = buildDerivedSnapshot(nextSeq, nextTracks, current.playlists)
                writeCompactedLocked(stamp, nextSnapshot)
            }
            return true
        }
    }

    /** Records a playback event on one track via a minimal delta journal append. */
    suspend fun recordPlay(
        id: MusicMessageId,
        playedAtMs: Long,
        owner: AccountStamp? = null,
    ): Boolean {
        val stamp = resolveOwner(owner)
        synchronized(lock) {
            if (stamp != Accounts.stamp) return false
            val current = refreshLocked(stamp)
            val existing = current.tracksById[id] ?: return false
            val nextCount = existing.playCount + 1
            val nextSeq = current.seq + 1L
            val nextTrack = existing.copy(
                lastPlayedAtMs = maxOf(existing.lastPlayedAtMs, playedAtMs),
                playCount = nextCount,
            )
            val nextTracks = LinkedHashMap(current.tracksById)
            nextTracks[id] = nextTrack
            val nextRecentlyPlayed = if (nextTrack.isActiveInLibrary) {
                val base = current.cachedRecentlyPlayed.orEmpty().filterNot { it.stableId == id }
                (listOf(nextTrack) + base)
                    .sortedWith(compareByDescending<MusicLibraryTrack> { it.lastPlayedAtMs }.thenByDescending { it.addedAtMs })
                    .take(MusicLibraryRepository.DEFAULT_SECTION_LIMIT)
            } else {
                current.cachedRecentlyPlayed
            }
            val nextRecentlyAdded = current.cachedRecentlyAdded?.map { if (it.stableId == id) nextTrack else it }
            val nextSnapshot = current.copy(
                seq = nextSeq,
                tracksById = nextTracks,
                cachedRecentlyAdded = nextRecentlyAdded,
                cachedRecentlyPlayed = nextRecentlyPlayed,
            )
            appendOrCompactLocked(
                stamp = stamp,
                nextSnapshot = nextSnapshot,
                journalEntry = JSONObject()
                    .put("version", SCHEMA_VERSION)
                    .put("seq", nextSeq)
                    .put("op", OP_RECORD_PLAY)
                    .put("chatId", id.chatId)
                    .put("messageId", id.messageId)
                    .put("lastPlayedAtMs", nextTrack.lastPlayedAtMs)
                    .put("playCount", nextCount),
            )
            return true
        }
    }

    /** Updates a single track's availability state without rewriting the whole snapshot. */
    suspend fun updateAvailability(
        id: MusicMessageId,
        availability: MusicTrackAvailability,
        reason: MusicSourceUnavailableReason?,
        verifiedAtMs: Long? = null,
        owner: AccountStamp? = null,
    ): Boolean {
        val stamp = resolveOwner(owner)
        synchronized(lock) {
            if (stamp != Accounts.stamp) return false
            val current = refreshLocked(stamp)
            val existing = current.tracksById[id] ?: return false
            val nextVerified = verifiedAtMs ?: existing.lastVerifiedAtMs
            if (
                existing.availability == availability &&
                existing.unavailableReason == reason &&
                existing.lastVerifiedAtMs == nextVerified
            ) {
                return true
            }
            val nextSeq = current.seq + 1L
            val nextTrack = existing.copy(
                availability = availability,
                unavailableReason = reason,
                lastVerifiedAtMs = nextVerified,
            )
            val nextTracks = LinkedHashMap(current.tracksById)
            nextTracks[id] = nextTrack
            val groupsChanged = existing.isActiveInLibrary != nextTrack.isActiveInLibrary
            val nextSnapshot = if (groupsChanged) {
                buildDerivedSnapshot(nextSeq, nextTracks, current.playlists)
            } else {
                current.copy(
                    seq = nextSeq,
                    tracksById = nextTracks,
                    cachedRecentlyAdded = current.cachedRecentlyAdded?.map { if (it.stableId == id) nextTrack else it },
                    cachedRecentlyPlayed = current.cachedRecentlyPlayed?.map { if (it.stableId == id) nextTrack else it },
                )
            }
            appendOrCompactLocked(
                stamp = stamp,
                nextSnapshot = nextSnapshot,
                journalEntry = encodeAvailabilityOp(nextSeq, id, availability, reason, nextVerified),
            )
            return true
        }
    }

    /** Removes a single track via journal append. */
    suspend fun removeTrack(
        id: MusicMessageId,
        owner: AccountStamp? = null,
    ): Boolean {
        val stamp = resolveOwner(owner)
        synchronized(lock) {
            if (stamp != Accounts.stamp) return false
            val current = refreshLocked(stamp)
            if (id !in current.tracksById) return true
            val nextSeq = current.seq + 1L
            val nextTracks = LinkedHashMap(current.tracksById)
            nextTracks.remove(id)
            val nextSnapshot = buildDerivedSnapshot(nextSeq, nextTracks, current.playlists)
            appendOrCompactLocked(
                stamp = stamp,
                nextSnapshot = nextSnapshot,
                journalEntry = encodeRemoveOp(nextSeq, id),
            )
            return true
        }
    }

    /** Creates or updates a user playlist via journal append. */
    suspend fun upsertPlaylist(
        playlist: MusicPlaylist,
        owner: AccountStamp? = null,
    ): Boolean {
        val stamp = resolveOwner(owner)
        synchronized(lock) {
            if (stamp != Accounts.stamp) return false
            val current = refreshLocked(stamp)
            val nextSeq = current.seq + 1L
            val nextPlaylists = current.playlists.filterNot { it.id == playlist.id } + playlist
            val nextSnapshot = current.copy(seq = nextSeq, playlists = nextPlaylists)
            appendOrCompactLocked(
                stamp = stamp,
                nextSnapshot = nextSnapshot,
                journalEntry = JSONObject()
                    .put("version", SCHEMA_VERSION)
                    .put("seq", nextSeq)
                    .put("op", OP_UPSERT_PLAYLIST)
                    .put("playlist", encodePlaylist(playlist)),
            )
            return true
        }
    }

    /** Deletes a playlist by [playlistId] via journal append. */
    suspend fun deletePlaylist(
        playlistId: String,
        owner: AccountStamp? = null,
    ): Boolean {
        val stamp = resolveOwner(owner)
        synchronized(lock) {
            if (stamp != Accounts.stamp) return false
            val current = refreshLocked(stamp)
            if (current.playlists.none { it.id == playlistId }) return true
            val nextSeq = current.seq + 1L
            val nextPlaylists = current.playlists.filterNot { it.id == playlistId }
            val nextSnapshot = current.copy(seq = nextSeq, playlists = nextPlaylists)
            appendOrCompactLocked(
                stamp = stamp,
                nextSnapshot = nextSnapshot,
                journalEntry = JSONObject()
                    .put("version", SCHEMA_VERSION)
                    .put("seq", nextSeq)
                    .put("op", OP_DELETE_PLAYLIST)
                    .put("playlistId", playlistId),
            )
            return true
        }
    }

    /** Invalidates disk artwork references after the user clears the profile's artwork cache. */
    fun clearArtworkReferences(owner: AccountStamp) = synchronized(lock) {
        if (owner != Accounts.stamp) return@synchronized
        val current = refreshLocked(owner)
        var changed = false
        val tracks = current.tracksById.mapValues { (_, track) ->
            if (track.artworkCacheKey.isBlank() && track.artworkCheckedAtMs == 0L) track else {
                changed = true
                track.copy(artworkCacheKey = "", artworkUrl = "", artworkMetadataHash = "", artworkCheckedAtMs = 0L,
                    artworkPriority = if (track.thumbnailFileId > 0) ArtworkSourcePriority.TelegramHint else ArtworkSourcePriority.Placeholder)
            }
        }
        if (changed) {
            val next = buildDerivedSnapshot(current.seq + 1, tracks, current.playlists).copy(catalogRevision = current.catalogRevision)
            writeCompactedLocked(owner, next)
        }
    }

    /** Apply music cloud data without overwriting a play or playlist edit made during the sync. */
    fun applyMusicSync(expected: Snapshot, playlists: List<MusicPlaylist>, history: Map<MusicMessageId, MusicCloudHistory>,
        removed: Set<MusicSourceKey>, sources: List<MusicSourceSpec>, owner: AccountStamp, removedManual: Set<MusicMessageId> = emptySet()): Boolean = synchronized(lock) {
        if (owner != Accounts.stamp) return@synchronized false
        val current = refreshLocked(owner)
        if (current.playlists != expected.playlists) return@synchronized false
        for ((id, track) in current.tracksById) {
            val before = expected.tracksById[id]
            if (before == null) {
                if (track.playCount > 0) return@synchronized false
                continue
            }
            if (track.playCount != before.playCount || track.lastPlayedAtMs != before.lastPlayedAtMs) return@synchronized false
        }
        val enabled = sources.filter { it.enabled }.mapTo(HashSet()) { it.key }
        val disabled = sources.filterNot { it.enabled }.mapTo(HashSet()) { it.key }
        val next = LinkedHashMap<MusicMessageId, MusicLibraryTrack>()
        var catalogChanged = false
        current.tracksById.forEach { (id, original) ->
            var track = original
            if (track.manual && id in removedManual) {
                catalogChanged = true
                if (track.sourceKeys.isEmpty()) return@forEach
                track = track.copy(manual = false)
            }
            val keys = track.sourceKeys - removed
            if (keys != track.sourceKeys) {
                catalogChanged = true
                if (keys.isEmpty() && !track.manual) return@forEach
                track = track.copy(sourceKeys = keys)
            }
            if (!track.manual && keys.isNotEmpty()) {
                val hasEnabled = keys.any { it in enabled }
                val onlyDisabled = !hasEnabled && keys.any { it in disabled }
                if (track.isActiveInLibrary && onlyDisabled) track = track.copy(availability = MusicTrackAvailability.DisabledBySource)
                else if (track.availability == MusicTrackAvailability.DisabledBySource && hasEnabled) track = track.copy(availability = MusicTrackAvailability.Available)
                if (track.availability != original.availability) catalogChanged = true
            }
            history[id]?.let { record ->
                track = track.copy(playCount = maxOf(track.playCount, record.total), lastPlayedAtMs = maxOf(track.lastPlayedAtMs, record.lastPlayedAt))
            }
            next[id] = track
        }
        if (next == current.tracksById && playlists == current.playlists) return@synchronized true
        val rebuilt = buildDerivedSnapshot(current.seq + 1, next, playlists)
        writeCompactedLocked(owner, if (catalogChanged) rebuilt else rebuilt.copy(catalogRevision = current.catalogRevision))
        true
    }

    /** Forces compaction of pending journal entries into an atomic snapshot on disk. */
    suspend fun compact(owner: AccountStamp? = null): Boolean {
        val stamp = resolveOwner(owner)
        synchronized(lock) {
            if (stamp != Accounts.stamp) return false
            val current = refreshLocked(stamp)
            if (pendingJournalOps == 0 && Accounts.scopedFile(baseSnapshotFile, stamp.folder).isFile) {
                return true
            }
            writeCompactedLocked(stamp, current)
            return true
        }
    }

    /** Deletes persisted snapshot, backup, and journal files for a removed profile [folder]. */
    fun purgeProfile(folder: String) {
        synchronized(lock) {
            val snap = Accounts.scopedFile(baseSnapshotFile, folder)
            val journal = Accounts.scopedFile(baseJournalFile, folder)
            listOf(
                snap,
                File(snap.path + ".tmp"),
                File(snap.path + ".bak"),
                journal,
                File(journal.path + ".tmp"),
            ).forEach { target ->
                runCatching { Files.deleteIfExists(target.toPath()) }
            }
            if (loadedStamp?.folder == folder) {
                loadedStamp = null
                cachedSnapshot = Snapshot()
                pendingJournalOps = 0
                _state.value = cachedSnapshot
            }
        }
    }

    private suspend fun resolveOwner(explicit: AccountStamp?): AccountStamp =
        explicit ?: currentCoroutineContext()[AccountOwner]?.stamp ?: Accounts.stamp

    private fun appendOrCompactLocked(
        stamp: AccountStamp,
        nextSnapshot: Snapshot,
        journalEntry: JSONObject,
    ) {
        val journalFile = Accounts.scopedFile(baseJournalFile, stamp.folder)
        if (pendingJournalOps + 1 >= COMPACT_THRESHOLD) {
            writeCompactedLocked(stamp, nextSnapshot)
            return
        }
        val parent = journalFile.parentFile
        if (parent != null && !parent.isDirectory) parent.mkdirs()
        val line = (journalEntry.toString() + "\n").toByteArray(Charsets.UTF_8)
        FileOutputStream(journalFile, true).use { stream ->
            stream.write(line)
            stream.flush()
            runCatching { stream.fd.sync() }
        }
        journalAppendCount++
        pendingJournalOps++
        cachedSnapshot = nextSnapshot
        loadedStamp = stamp
        _state.value = nextSnapshot
    }

    private fun writeCompactedLocked(stamp: AccountStamp, snapshot: Snapshot) {
        val snapFile = Accounts.scopedFile(baseSnapshotFile, stamp.folder)
        val journalFile = Accounts.scopedFile(baseJournalFile, stamp.folder)
        if (snapshot.tracksById.size > LARGE_SNAPSHOT_STREAM_THRESHOLD) {
            writeSnapshotStreamingLocked(snapFile, snapshot)
        } else {
            SecretFiles.writeAtomic(snapFile, encodeSnapshot(snapshot).toString())
        }
        runCatching { Files.deleteIfExists(journalFile.toPath()) }
        snapshotWriteCount++
        pendingJournalOps = 0
        cachedSnapshot = snapshot
        loadedStamp = stamp
        _state.value = snapshot
    }

    private fun writeSnapshotStreamingLocked(file: File, snapshot: Snapshot) {
        val parent = file.parentFile
        if (parent != null && !parent.isDirectory) {
            parent.mkdirs()
            SecretFiles.setOwnerOnlyDir(parent)
        }
        val temp = File(parent, file.name + ".tmp")
        val backup = File(parent, file.name + ".bak")
        runCatching { Files.deleteIfExists(temp.toPath()) }
        val inlineMiniThumbs = snapshot.tracksById.size <= MAX_INLINE_MINI_THUMBS
        val preserveMiniIds = if (inlineMiniThumbs) {
            emptySet()
        } else {
            HashSet<MusicMessageId>(PRECOMPUTED_SECTION_LIMIT + 64).apply {
                snapshot.cachedRecentlyAdded?.forEach { add(it.stableId) }
                snapshot.cachedRecentlyPlayed?.forEach { add(it.stableId) }
            }
        }
        try {
            FileOutputStream(temp, false).use { fos ->
                java.io.BufferedWriter(java.io.OutputStreamWriter(fos, Charsets.UTF_8), 32 * 1024).use { writer ->
                    writer.write("{\"version\":")
                    writer.write(SCHEMA_VERSION.toString())
                    writer.write(",\"seq\":")
                    writer.write(snapshot.seq.toString())
                    writer.write(",\"tracks\":[")
                    var firstTrack = true
                    for (track in snapshot.tracksById.values) {
                        if (!firstTrack) writer.append(',')
                        firstTrack = false
                        val keepMini = inlineMiniThumbs || track.thumbnailFileId <= 0 || track.stableId in preserveMiniIds
                        writer.write(encodeTrack(track, includeMiniThumbnail = keepMini).toString())
                    }
                    writer.write("],\"playlists\":[")
                    var firstPlaylist = true
                    for (playlist in snapshot.playlists) {
                        if (!firstPlaylist) writer.append(',')
                        firstPlaylist = false
                        writer.write(encodePlaylist(playlist).toString())
                    }
                    writer.write("]}")
                    writer.flush()
                    runCatching { fos.fd.sync() }
                }
            }
            SecretFiles.setOwnerOnly(temp)
            if (file.isFile) {
                runCatching {
                    Files.copy(file.toPath(), backup.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
                }
                SecretFiles.setOwnerOnly(backup)
            }
            if (!runCatching {
                    Files.move(
                        temp.toPath(),
                        file.toPath(),
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                        java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                    )
                }.isSuccess
            ) {
                Files.move(temp.toPath(), file.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            }
            SecretFiles.setOwnerOnly(file)
        } catch (t: Throwable) {
            runCatching { Files.deleteIfExists(temp.toPath()) }
            throw t
        }
    }

    private fun refreshLocked(stamp: AccountStamp): Snapshot {
        if (loadedStamp == stamp) return cachedSnapshot
        val snapFile = Accounts.scopedFile(baseSnapshotFile, stamp.folder)
        val journalFile = Accounts.scopedFile(baseJournalFile, stamp.folder)
        val (baseSeq, baseTracks, basePlaylists) = readSnapshotOrBackup(snapFile)
        val replayed = replayJournal(
            journalFile = journalFile,
            afterSeq = baseSeq,
            tracks = LinkedHashMap(baseTracks),
            playlists = basePlaylists.toMutableList(),
        )
        val finalSeq = maxOf(baseSeq, replayed.highestSeq)
        val full = buildDerivedSnapshot(finalSeq, replayed.tracks, replayed.playlists)
        pendingJournalOps = replayed.appliedCount
        cachedSnapshot = full
        loadedStamp = stamp
        _state.value = full
        return full
    }

    private data class DecodedBase(
        val seq: Long = 0L,
        val tracks: Map<MusicMessageId, MusicLibraryTrack> = emptyMap(),
        val playlists: List<MusicPlaylist> = emptyList(),
    )

    private data class ReplayedJournal(
        val highestSeq: Long,
        val tracks: LinkedHashMap<MusicMessageId, MusicLibraryTrack>,
        val playlists: MutableList<MusicPlaylist>,
        val appliedCount: Int,
    )

    private fun readSnapshotOrBackup(primary: File): DecodedBase {
        val candidates = listOf(primary, File(primary.path + ".bak"))
        for (candidate in candidates) {
            if (!candidate.isFile) continue
            val parsed = runCatching {
                val root = JSONObject(candidate.readText(Charsets.UTF_8))
                decodeSnapshot(migrateSnapshotJson(root))
            }.onFailure {
                Logger.w(TAG, "Failed reading ${candidate.name}: ${it.message}")
            }.getOrNull()
            if (parsed != null) return parsed
        }
        return DecodedBase()
    }

    private fun replayJournal(
        journalFile: File,
        afterSeq: Long,
        tracks: LinkedHashMap<MusicMessageId, MusicLibraryTrack>,
        playlists: MutableList<MusicPlaylist>,
    ): ReplayedJournal {
        if (!journalFile.isFile) {
            return ReplayedJournal(afterSeq, tracks, playlists, appliedCount = 0)
        }
        var highestSeq = afterSeq
        var applied = 0
        val lines = runCatching { journalFile.readLines(Charsets.UTF_8) }.getOrNull().orEmpty()
        for (rawLine in lines) {
            val trimmed = rawLine.trim()
            if (trimmed.isEmpty()) continue
            val obj = runCatching { JSONObject(trimmed) }
                .onFailure { Logger.w(TAG, "Ignoring corrupt journal entry in ${journalFile.name}: ${it.message}") }
                .getOrNull() ?: continue
            val seq = obj.optLong("seq", 0L)
            if (seq <= afterSeq) continue
            if (seq > highestSeq) highestSeq = seq

            when (obj.optString("op")) {
                OP_UPSERT_TRACK -> {
                    val trackObj = obj.optJSONObject("track") ?: continue
                    val decoded = decodeTrack(trackObj) ?: continue
                    tracks[decoded.stableId] = MusicMetadataNormalizer.refreshGroupingKeys(decoded)
                    applied++
                }
                OP_RECORD_PLAY -> {
                    val id = MusicMessageId(obj.optLong("chatId", 0L), obj.optLong("messageId", 0L))
                    val current = tracks[id] ?: continue
                    val playedAt = obj.optLong("lastPlayedAtMs", current.lastPlayedAtMs)
                    val count = obj.optInt("playCount", current.playCount)
                    tracks[id] = current.copy(
                        lastPlayedAtMs = maxOf(current.lastPlayedAtMs, playedAt),
                        playCount = maxOf(current.playCount, count),
                    )
                    applied++
                }
                OP_SET_AVAILABILITY -> {
                    val id = MusicMessageId(obj.optLong("chatId", 0L), obj.optLong("messageId", 0L))
                    val current = tracks[id] ?: continue
                    val availName = obj.optString("availability")
                    val avail = MusicTrackAvailability.entries.firstOrNull { it.name == availName }
                        ?: current.availability
                    val reasonName = obj.optString("unavailableReason")
                    val reason = if (reasonName.isBlank()) {
                        null
                    } else {
                        MusicSourceUnavailableReason.entries.firstOrNull { it.name == reasonName }
                    }
                    val verified = if (obj.has("lastVerifiedAtMs")) obj.optLong("lastVerifiedAtMs", current.lastVerifiedAtMs) else current.lastVerifiedAtMs
                    tracks[id] = current.copy(
                        availability = avail,
                        unavailableReason = reason,
                        lastVerifiedAtMs = verified,
                    )
                    applied++
                }
                OP_REMOVE_TRACK -> {
                    val id = MusicMessageId(obj.optLong("chatId", 0L), obj.optLong("messageId", 0L))
                    tracks.remove(id)
                    applied++
                }
                OP_UPSERT_PLAYLIST -> {
                    val pObj = obj.optJSONObject("playlist") ?: continue
                    val decoded = decodePlaylist(pObj) ?: continue
                    playlists.removeAll { it.id == decoded.id }
                    playlists += decoded
                    applied++
                }
                OP_DELETE_PLAYLIST -> {
                    val playlistId = obj.optString("playlistId")
                    if (playlistId.isNotEmpty()) {
                        playlists.removeAll { it.id == playlistId }
                        applied++
                    }
                }
            }
        }
        return ReplayedJournal(highestSeq, tracks, playlists, applied)
    }

    private fun buildDerivedSnapshot(
        seq: Long,
        tracksById: Map<MusicMessageId, MusicLibraryTrack>,
        playlists: List<MusicPlaylist>,
    ): Snapshot {
        val activeTracks = tracksById.values.filter { it.isActiveInLibrary }
        val artists = MusicMetadataNormalizer.buildArtistGroups(activeTracks, L.musicUnknownArtist)
        val albums = MusicMetadataNormalizer.buildAlbumGroups(
            tracks = activeTracks,
            unknownArtistLabel = L.musicUnknownArtist,
            unknownAlbumLabel = L.musicUnknownAlbum,
        )
        val recentAdded = activeTracks.sortedWith(
            compareByDescending<MusicLibraryTrack> { it.addedAtMs }
                .thenByDescending { it.telegramDateSec }
                .thenByDescending { it.messageId },
        ).take(PRECOMPUTED_SECTION_LIMIT)
        val recentPlayed = activeTracks
            .filter { it.lastPlayedAtMs > 0L }
            .sortedWith(compareByDescending<MusicLibraryTrack> { it.lastPlayedAtMs }.thenByDescending { it.addedAtMs })
            .take(MusicLibraryRepository.DEFAULT_SECTION_LIMIT)
        return Snapshot(
            seq = seq,
            tracksById = tracksById,
            artists = artists,
            albums = albums,
            playlists = playlists,
            cachedActiveCount = activeTracks.size,
            cachedRecentlyAdded = recentAdded,
            cachedRecentlyPlayed = recentPlayed,
        )
    }

    private fun searchMetadataChanged(before: MusicLibraryTrack, after: MusicLibraryTrack): Boolean =
        before.title != after.title || before.rawTitle != after.rawTitle ||
            before.rawPerformer != after.rawPerformer || before.rawAlbum != after.rawAlbum ||
            before.fileName != after.fileName || before.rawFileName != after.rawFileName ||
            before.performer != after.performer || before.rawCaption != after.rawCaption ||
            before.genre != after.genre || before.sourceKeys != after.sourceKeys ||
            before.manual != after.manual || before.durationSec != after.durationSec ||
            before.addedAtMs != after.addedAtMs || before.telegramDateSec != after.telegramDateSec

    private fun groupingSignature(track: MusicLibraryTrack): String =
        "${track.artistKey}|${track.albumKey}|${track.artist}|${track.album}|${track.albumArtist}|${track.isActiveInLibrary}|${track.year}"

    private fun migrateSnapshotJson(root: JSONObject): JSONObject {
        val version = root.optInt("version", SCHEMA_VERSION)
        if (version >= SCHEMA_VERSION) return root
        // Future migrations from earlier schema versions live here in place without discarding records.
        return root.put("version", SCHEMA_VERSION)
    }

    private fun encodeSnapshot(snapshot: Snapshot): JSONObject {
        val root = JSONObject()
            .put("version", SCHEMA_VERSION)
            .put("seq", snapshot.seq)

        val inlineMiniThumbs = snapshot.tracksById.size <= MAX_INLINE_MINI_THUMBS
        val preserveMiniIds = if (inlineMiniThumbs) {
            emptySet()
        } else {
            HashSet<MusicMessageId>(PRECOMPUTED_SECTION_LIMIT + 64).apply {
                snapshot.cachedRecentlyAdded?.forEach { add(it.stableId) }
                snapshot.cachedRecentlyPlayed?.forEach { add(it.stableId) }
            }
        }
        val tracksArray = JSONArray()
        for (track in snapshot.tracksById.values) {
            val keepMini = inlineMiniThumbs || track.thumbnailFileId <= 0 || track.stableId in preserveMiniIds
            tracksArray.put(encodeTrack(track, includeMiniThumbnail = keepMini))
        }
        root.put("tracks", tracksArray)

        val playlistsArray = JSONArray()
        for (playlist in snapshot.playlists) {
            playlistsArray.put(encodePlaylist(playlist))
        }
        root.put("playlists", playlistsArray)
        return root
    }

    private fun decodeSnapshot(root: JSONObject): DecodedBase {
        val seq = root.optLong("seq", 0L)
        val tracks = LinkedHashMap<MusicMessageId, MusicLibraryTrack>()
        val rawTracks = root.optJSONArray("tracks")
        if (rawTracks != null) {
            for (i in 0 until rawTracks.length()) {
                val obj = rawTracks.optJSONObject(i) ?: continue
                val decoded = decodeTrack(obj) ?: continue
                tracks[decoded.stableId] = MusicMetadataNormalizer.refreshGroupingKeys(decoded)
            }
        }
        val playlists = ArrayList<MusicPlaylist>()
        val rawPlaylists = root.optJSONArray("playlists")
        if (rawPlaylists != null) {
            for (i in 0 until rawPlaylists.length()) {
                val obj = rawPlaylists.optJSONObject(i) ?: continue
                val decoded = decodePlaylist(obj) ?: continue
                playlists += decoded
            }
        }
        return DecodedBase(seq = seq, tracks = tracks, playlists = playlists)
    }

    private fun encodeTrack(track: MusicLibraryTrack, includeMiniThumbnail: Boolean = true): JSONObject {
        val obj = JSONObject()
            .put("chatId", track.chatId)
            .put("messageId", track.messageId)
            .put("sourceKind", track.sourceKind.name)
            .put("cachedFileId", track.cachedFileId)
            .put("title", track.title)
            .put("artistKey", track.artistKey)
            .put("albumKey", track.albumKey)
            .put("canBeSaved", track.canBeSaved)
            .put("availability", track.availability.name)
            .put("addedAtMs", track.addedAtMs)
            .put("updatedAtMs", track.updatedAtMs)
        if (track.topicId != 0) obj.put("topicId", track.topicId)
        if (track.albumId != 0L) obj.put("albumId", track.albumId)
        if (track.manual) obj.put("manual", true)
        if (track.rawTitle.isNotEmpty()) obj.put("rawTitle", track.rawTitle)
        if (track.rawPerformer.isNotEmpty()) obj.put("rawPerformer", track.rawPerformer)
        if (track.rawAlbum.isNotEmpty()) obj.put("rawAlbum", track.rawAlbum)
        if (track.rawFileName.isNotEmpty()) obj.put("rawFileName", track.rawFileName)
        if (track.rawCaption.isNotEmpty()) obj.put("rawCaption", track.rawCaption)
        if (track.artist.isNotEmpty()) obj.put("artist", track.artist)
        if (track.performer.isNotEmpty()) obj.put("performer", track.performer)
        if (track.album.isNotEmpty()) obj.put("album", track.album)
        if (track.albumArtist.isNotEmpty()) obj.put("albumArtist", track.albumArtist)
        if (track.trackNumber != 0) obj.put("trackNumber", track.trackNumber)
        if (track.discNumber != 0) obj.put("discNumber", track.discNumber)
        if (track.year != 0) obj.put("year", track.year)
        if (track.genre.isNotEmpty()) obj.put("genre", track.genre)
        if (track.fileName.isNotEmpty()) obj.put("fileName", track.fileName)
        if (track.mimeType.isNotEmpty()) obj.put("mimeType", track.mimeType)
        if (track.format.isNotEmpty()) obj.put("format", track.format)
        if (track.durationSec != 0) obj.put("durationSec", track.durationSec)
        if (track.sizeBytes != 0L) obj.put("sizeBytes", track.sizeBytes)
        if (track.thumbnailFileId != 0) obj.put("thumbnailFileId", track.thumbnailFileId)
        if (track.hasEmbeddedArtwork) obj.put("hasEmbeddedArtwork", true)
        if (track.telegramDateSec != 0) obj.put("telegramDateSec", track.telegramDateSec)
        if (track.lastVerifiedAtMs != 0L) obj.put("lastVerifiedAtMs", track.lastVerifiedAtMs)
        if (track.lastPlayedAtMs != 0L) obj.put("lastPlayedAtMs", track.lastPlayedAtMs)
        if (track.playCount != 0) obj.put("playCount", track.playCount)
        if (track.recordingMbid.isNotEmpty()) obj.put("recordingMbid", track.recordingMbid)
        if (track.albumMbid.isNotEmpty()) obj.put("albumMbid", track.albumMbid)
        if (track.releaseGroupMbid.isNotEmpty()) obj.put("releaseGroupMbid", track.releaseGroupMbid)
        if (track.artworkPriority != ArtworkSourcePriority.Placeholder) obj.put("artworkPriority", track.artworkPriority.name)
        if (track.artworkUrl.isNotEmpty()) obj.put("artworkUrl", track.artworkUrl)
        if (track.artworkCacheKey.isNotEmpty()) obj.put("artworkCacheKey", track.artworkCacheKey)
        if (track.artworkMetadataHash.isNotEmpty()) obj.put("artworkMetadataHash", track.artworkMetadataHash)
        if (track.artworkCheckedAtMs != 0L) obj.put("artworkCheckedAtMs", track.artworkCheckedAtMs)
        if (track.profileFolder != null) obj.put("profileFolder", track.profileFolder)
        if (includeMiniThumbnail && track.miniThumbnail != null) {
            obj.put("miniThumbnail", Base64.getEncoder().encodeToString(track.miniThumbnail))
        }
        if (track.unavailableReason != null) {
            obj.put("unavailableReason", track.unavailableReason.name)
        }
        val sourcesArray = JSONArray()
        for (sourceKey in track.sourceKeys) {
            sourcesArray.put(
                JSONObject()
                    .put("chatId", sourceKey.chatId)
                    .put("topicId", sourceKey.topicId),
            )
        }
        obj.put("sourceKeys", sourcesArray)
        return obj
    }

    private fun decodeTrack(obj: JSONObject): MusicLibraryTrack? {
        val chatId = obj.optLong("chatId", 0L)
        val messageId = obj.optLong("messageId", 0L)
        if (chatId == 0L || messageId == 0L) return null

        val sourceKeys = LinkedHashSet<MusicSourceKey>()
        val rawSourceKeys = obj.optJSONArray("sourceKeys")
        if (rawSourceKeys != null) {
            for (i in 0 until rawSourceKeys.length()) {
                val sk = rawSourceKeys.optJSONObject(i) ?: continue
                val sChat = sk.optLong("chatId", 0L)
                if (sChat != 0L) sourceKeys += MusicSourceKey(sChat, sk.optInt("topicId", 0))
            }
        }
        val kindName = obj.optString("sourceKind")
        val sourceKind = MusicSourceKind.entries.firstOrNull { it.name == kindName } ?: MusicSourceKind.TelegramAudio
        val availName = obj.optString("availability")
        val availability = MusicTrackAvailability.entries.firstOrNull { it.name == availName } ?: MusicTrackAvailability.Available
        val reasonName = obj.optString("unavailableReason")
        val unavailableReason = if (reasonName.isBlank()) {
            null
        } else {
            MusicSourceUnavailableReason.entries.firstOrNull { it.name == reasonName }
        }
        val mini = obj.optString("miniThumbnail").takeIf { it.isNotEmpty() }?.let { raw ->
            runCatching { Base64.getDecoder().decode(raw) }.getOrNull()
        }
        val profileFolder = if (obj.has("profileFolder") && !obj.isNull("profileFolder")) {
            obj.optString("profileFolder")
        } else {
            null
        }

        val priorityName = obj.optString("artworkPriority")
        val artworkPriority = ArtworkSourcePriority.entries.firstOrNull { it.name == priorityName }
            ?: ArtworkSourcePriority.Placeholder

        return MusicLibraryTrack(
            chatId = chatId,
            messageId = messageId,
            profileFolder = profileFolder,
            topicId = obj.optInt("topicId", 0),
            albumId = obj.optLong("albumId", 0L),
            sourceKeys = sourceKeys,
            sourceKind = sourceKind,
            manual = obj.optBoolean("manual", false),
            cachedFileId = obj.optInt("cachedFileId", 0),
            rawTitle = obj.optString("rawTitle"),
            rawPerformer = obj.optString("rawPerformer"),
            rawAlbum = obj.optString("rawAlbum"),
            rawFileName = obj.optString("rawFileName"),
            rawCaption = obj.optString("rawCaption"),
            title = obj.optString("title", L.musicUntitledTrack).ifBlank { L.musicUntitledTrack },
            artist = obj.optString("artist"),
            performer = obj.optString("performer"),
            album = obj.optString("album"),
            albumArtist = obj.optString("albumArtist"),
            trackNumber = obj.optInt("trackNumber", 0),
            discNumber = obj.optInt("discNumber", 0),
            year = obj.optInt("year", 0),
            genre = obj.optString("genre"),
            artistKey = obj.optString("artistKey", MusicMetadataNormalizer.UNKNOWN_ARTIST_KEY),
            albumKey = obj.optString("albumKey", MusicMetadataNormalizer.UNKNOWN_ALBUM_KEY),
            fileName = obj.optString("fileName"),
            mimeType = obj.optString("mimeType"),
            format = obj.optString("format"),
            durationSec = obj.optInt("durationSec", 0),
            sizeBytes = obj.optLong("sizeBytes", 0L),
            thumbnailFileId = obj.optInt("thumbnailFileId", 0),
            miniThumbnail = mini,
            hasEmbeddedArtwork = obj.optBoolean("hasEmbeddedArtwork", false),
            canBeSaved = obj.optBoolean("canBeSaved", true),
            availability = availability,
            unavailableReason = unavailableReason,
            telegramDateSec = obj.optInt("telegramDateSec", 0),
            addedAtMs = obj.optLong("addedAtMs", 0L),
            updatedAtMs = obj.optLong("updatedAtMs", 0L),
            lastVerifiedAtMs = obj.optLong("lastVerifiedAtMs", 0L),
            lastPlayedAtMs = obj.optLong("lastPlayedAtMs", 0L),
            playCount = obj.optInt("playCount", 0),
            recordingMbid = obj.optString("recordingMbid"),
            albumMbid = obj.optString("albumMbid"),
            releaseGroupMbid = obj.optString("releaseGroupMbid"),
            artworkPriority = artworkPriority,
            artworkUrl = obj.optString("artworkUrl"),
            artworkCacheKey = obj.optString("artworkCacheKey"),
            artworkMetadataHash = obj.optString("artworkMetadataHash"),
            artworkCheckedAtMs = obj.optLong("artworkCheckedAtMs", 0L),
        )
    }

    private fun encodeAvailabilityOp(
        seq: Long,
        id: MusicMessageId,
        availability: MusicTrackAvailability,
        reason: MusicSourceUnavailableReason?,
        verifiedAtMs: Long? = null,
    ): JSONObject {
        val obj = JSONObject()
            .put("version", SCHEMA_VERSION)
            .put("seq", seq)
            .put("op", OP_SET_AVAILABILITY)
            .put("chatId", id.chatId)
            .put("messageId", id.messageId)
            .put("availability", availability.name)
        if (reason != null) obj.put("unavailableReason", reason.name)
        if (verifiedAtMs != null) obj.put("lastVerifiedAtMs", verifiedAtMs)
        return obj
    }

    private fun encodeRemoveOp(seq: Long, id: MusicMessageId): JSONObject = JSONObject()
        .put("version", SCHEMA_VERSION)
        .put("seq", seq)
        .put("op", OP_REMOVE_TRACK)
        .put("chatId", id.chatId)
        .put("messageId", id.messageId)

    private fun encodePlaylist(playlist: MusicPlaylist): JSONObject {
        val ids = JSONArray()
        for (id in playlist.trackIds) {
            ids.put(JSONObject().put("chatId", id.chatId).put("messageId", id.messageId))
        }
        return JSONObject()
            .put("id", playlist.id)
            .put("name", playlist.name)
            .put("trackIds", ids)
            .put("createdAtMs", playlist.createdAtMs)
            .put("updatedAtMs", playlist.updatedAtMs)
    }

    private fun decodePlaylist(obj: JSONObject): MusicPlaylist? {
        val id = obj.optString("id")
        val name = obj.optString("name")
        if (id.isBlank() || name.isBlank()) return null
        val trackIds = ArrayList<MusicMessageId>()
        val rawIds = obj.optJSONArray("trackIds")
        if (rawIds != null) {
            for (i in 0 until rawIds.length()) {
                val entry = rawIds.optJSONObject(i) ?: continue
                val c = entry.optLong("chatId", 0L)
                val m = entry.optLong("messageId", 0L)
                if (c != 0L && m != 0L) trackIds += MusicMessageId(c, m)
            }
        }
        return MusicPlaylist(
            id = id,
            name = name,
            trackIds = trackIds,
            createdAtMs = obj.optLong("createdAtMs", 0L),
            updatedAtMs = obj.optLong("updatedAtMs", 0L),
        )
    }

    companion object {
        private const val TAG = "MusicLibraryStore"
        const val SNAPSHOT_FILE_NAME = "music_library.json"
        const val JOURNAL_FILE_NAME = "music_library.journal"
        const val SCHEMA_VERSION = 2
        const val COMPACT_THRESHOLD = 64
        const val PRECOMPUTED_SECTION_LIMIT = 200
        private const val LARGE_SNAPSHOT_STREAM_THRESHOLD = 400
        private const val MAX_INLINE_MINI_THUMBS = 500

        private const val OP_UPSERT_TRACK = "upsert_track"
        private const val OP_RECORD_PLAY = "record_play"
        private const val OP_SET_AVAILABILITY = "set_availability"
        private const val OP_REMOVE_TRACK = "remove_track"
        private const val OP_UPSERT_PLAYLIST = "upsert_playlist"
        private const val OP_DELETE_PLAYLIST = "delete_playlist"
    }
}
