package com.lumiere.app.music

import com.lumiere.app.data.AccountOwner
import com.lumiere.app.data.AccountStamp
import com.lumiere.app.data.Accounts
import com.lumiere.app.data.ChatKind
import com.lumiere.app.json.JSONArray
import com.lumiere.app.json.JSONObject
import com.lumiere.app.platform.Logger
import com.lumiere.app.platform.SecretFiles
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.nio.file.Files

/**
 * Per-profile persistence for selected Telegram music sources, resumable/incremental scan cursors,
 * and manually added single-track message anchors `(chatId, messageId)`.
 *
 * Scopes storage cleanly through [Accounts.scopedFile] and validates [AccountStamp] before every
 * read or write so background work from one Telegram profile never leaks into another profile.
 */
class MusicSourcesStore(private val baseDir: File) {

    data class Snapshot(
        val sources: List<MusicSourceSpec> = emptyList(),
        val cursors: Map<MusicSourceKey, MusicSourceScanCursor> = emptyMap(),
        val manualTracks: Set<MusicMessageId> = emptySet(),
    )

    private val baseFile = File(baseDir, FILE_NAME)
    private val lock = Any()
    private var loadedStamp: AccountStamp? = null
    private var cachedSnapshot: Snapshot = Snapshot()
    private val _state = MutableStateFlow(Snapshot())

    /** Live snapshot for the currently open Telegram profile. */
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

    /** Returns the snapshot belonging to the active profile, reloading if the profile switched. */
    fun currentSnapshot(): Snapshot = synchronized(lock) {
        refreshLocked(Accounts.stamp)
    }

    /**
     * Returns the snapshot for [owner], or null when [owner] is no longer the active profile.
     * Prevents background scans from reading a different profile's sources mid-switch.
     */
    fun snapshotIfCurrent(owner: AccountStamp): Snapshot? = synchronized(lock) {
        if (owner != Accounts.stamp) return null
        refreshLocked(owner)
    }

    /** Adds or updates a Telegram chat/channel/topic as a music source for the owning profile. */
    suspend fun addOrUpdateSource(spec: MusicSourceSpec, owner: AccountStamp? = null): Boolean =
        mutate(owner) { snap ->
            val updated = snap.sources.filterNot { it.key == spec.key } + spec
            snap.copy(sources = updated)
        }

    /** Enables or disables a previously selected music source without discarding its cursor. */
    suspend fun setSourceEnabled(
        key: MusicSourceKey,
        enabled: Boolean,
        owner: AccountStamp? = null,
    ): Boolean = mutate(owner) { snap ->
        if (snap.sources.none { it.key == key }) return@mutate snap
        snap.copy(
            sources = snap.sources.map { if (it.key == key) it.copy(enabled = enabled) else it },
        )
    }

    /** Removes a music source and its stored scan cursor from the owning profile. */
    suspend fun removeSource(key: MusicSourceKey, owner: AccountStamp? = null): Boolean =
        mutate(owner) { snap ->
            snap.copy(
                sources = snap.sources.filterNot { it.key == key },
                cursors = snap.cursors - key,
            )
        }

    /** Apply the merged source selection atomically, retaining local scan cursors. */
    suspend fun replaceForMusicSync(expected: List<MusicSourceSpec>, desired: List<MusicSourceSpec>, owner: AccountStamp, expectedManual: Set<MusicMessageId>, desiredManual: Set<MusicMessageId>): Boolean {
        var accepted = false
        val result = mutate(owner) { current ->
            if (current.sources != expected || current.manualTracks != expectedManual) current else {
                accepted = true
                val keys = desired.mapTo(HashSet()) { it.key }
                current.copy(sources = desired, cursors = current.cursors.filterKeys { it in keys }, manualTracks = desiredManual)
            }
        }
        return result && accepted
    }

    /** Persists updated pagination & incremental cursor state for one source. */
    suspend fun updateCursor(
        key: MusicSourceKey,
        cursor: MusicSourceScanCursor,
        owner: AccountStamp? = null,
    ): Boolean = mutate(owner) { snap ->
        if (snap.sources.none { it.key == key }) return@mutate snap
        snap.copy(cursors = snap.cursors + (key to cursor))
    }

    /** Resets a source's scan cursor so the next scan walks its full history again. */
    suspend fun resetCursor(key: MusicSourceKey, owner: AccountStamp? = null): Boolean =
        mutate(owner) { snap ->
            if (snap.sources.none { it.key == key }) return@mutate snap
            snap.copy(cursors = snap.cursors - key)
        }

    /** Records an individual manually added Telegram music message `(chatId, messageId)`. */
    suspend fun addManualTrack(id: MusicMessageId, owner: AccountStamp? = null): Boolean =
        mutate(owner) { snap ->
            snap.copy(manualTracks = snap.manualTracks + id)
        }

    /** Removes a manually added Telegram music message anchor. */
    suspend fun removeManualTrack(id: MusicMessageId, owner: AccountStamp? = null): Boolean =
        mutate(owner) { snap ->
            snap.copy(manualTracks = snap.manualTracks - id)
        }

    /** Deletes persisted music source files for a removed profile [folder]. */
    fun purgeProfile(folder: String) {
        synchronized(lock) {
            val file = Accounts.scopedFile(baseFile, folder)
            runCatching { Files.deleteIfExists(file.toPath()) }
            runCatching { Files.deleteIfExists(File(file.path + ".tmp").toPath()) }
            runCatching { Files.deleteIfExists(File(file.path + ".bak").toPath()) }
            if (loadedStamp?.folder == folder) {
                loadedStamp = null
                cachedSnapshot = Snapshot()
                _state.value = cachedSnapshot
            }
        }
    }

    private suspend fun resolveOwner(explicit: AccountStamp?): AccountStamp =
        explicit ?: currentCoroutineContext()[AccountOwner]?.stamp ?: Accounts.stamp

    private suspend fun mutate(
        explicitOwner: AccountStamp?,
        transform: (Snapshot) -> Snapshot,
    ): Boolean {
        val stamp = resolveOwner(explicitOwner)
        synchronized(lock) {
            if (stamp != Accounts.stamp) return false
            val current = refreshLocked(stamp)
            val next = transform(current)
            if (next == current) return true
            val file = Accounts.scopedFile(baseFile, stamp.folder)
            SecretFiles.writeAtomic(file, encode(next).toString())
            if (stamp != Accounts.stamp) return false
            loadedStamp = stamp
            cachedSnapshot = next
            _state.value = next
            return true
        }
    }

    private fun refreshLocked(stamp: AccountStamp): Snapshot {
        if (loadedStamp == stamp) return cachedSnapshot
        val file = Accounts.scopedFile(baseFile, stamp.folder)
        val loaded = readFileOrBackup(file)
        loadedStamp = stamp
        cachedSnapshot = loaded
        _state.value = loaded
        return loaded
    }

    private fun readFileOrBackup(primary: File): Snapshot {
        val candidates = listOf(primary, File(primary.path + ".bak"))
        for (candidate in candidates) {
            if (!candidate.isFile) continue
            val parsed = runCatching { decode(JSONObject(candidate.readText(Charsets.UTF_8))) }
                .onFailure { Logger.w(TAG, "Failed reading ${candidate.name}: ${it.message}") }
                .getOrNull()
            if (parsed != null) return parsed
        }
        return Snapshot()
    }

    private fun encode(snapshot: Snapshot): JSONObject {
        val root = JSONObject()
        root.put("version", SCHEMA_VERSION)

        val sourcesArray = JSONArray()
        for (source in snapshot.sources) {
            val obj = JSONObject()
                .put("chatId", source.chatId)
                .put("title", source.title)
                .put("kind", source.kind.name)
                .put("topicId", source.topicId)
                .put("enabled", source.enabled)
                .put("addedAtMs", source.addedAtMs)
            if (source.topicName != null) obj.put("topicName", source.topicName)
            sourcesArray.put(obj)
        }
        root.put("sources", sourcesArray)

        val cursorsArray = JSONArray()
        for ((key, cursor) in snapshot.cursors) {
            val obj = JSONObject()
                .put("chatId", key.chatId)
                .put("topicId", key.topicId)
                .put("audioCursor", cursor.audioCursor)
                .put("documentCursor", cursor.documentCursor)
                .put("audioDone", cursor.audioDone)
                .put("documentDone", cursor.documentDone)
                .put("newestSeenMessageId", cursor.newestSeenMessageId)
                .put("oldestScannedMessageId", cursor.oldestScannedMessageId)
                .put("discoveredCount", cursor.discoveredCount)
                .put("lastScannedAtMs", cursor.lastScannedAtMs)
            if (cursor.unavailableReason != null) {
                obj.put("unavailableReason", cursor.unavailableReason.name)
            }
            cursorsArray.put(obj)
        }
        root.put("cursors", cursorsArray)

        val manualArray = JSONArray()
        for (id in snapshot.manualTracks) {
            manualArray.put(
                JSONObject()
                    .put("chatId", id.chatId)
                    .put("messageId", id.messageId),
            )
        }
        root.put("manualTracks", manualArray)
        return root
    }

    private fun decode(root: JSONObject): Snapshot {
        val sources = ArrayList<MusicSourceSpec>()
        val rawSources = root.optJSONArray("sources")
        if (rawSources != null) {
            for (i in 0 until rawSources.length()) {
                val obj = rawSources.optJSONObject(i) ?: continue
                val chatId = obj.optLong("chatId", 0L)
                if (chatId == 0L) continue
                val kindName = obj.optString("kind")
                val kind = ChatKind.entries.firstOrNull { it.name == kindName } ?: ChatKind.Channel
                sources += MusicSourceSpec(
                    chatId = chatId,
                    title = obj.optString("title"),
                    kind = kind,
                    topicId = obj.optInt("topicId", 0),
                    topicName = if (obj.has("topicName") && !obj.isNull("topicName")) obj.optString("topicName") else null,
                    enabled = obj.optBoolean("enabled", true),
                    addedAtMs = obj.optLong("addedAtMs", 0L),
                )
            }
        }

        val cursors = LinkedHashMap<MusicSourceKey, MusicSourceScanCursor>()
        val rawCursors = root.optJSONArray("cursors")
        if (rawCursors != null) {
            for (i in 0 until rawCursors.length()) {
                val obj = rawCursors.optJSONObject(i) ?: continue
                val chatId = obj.optLong("chatId", 0L)
                if (chatId == 0L) continue
                val topicId = obj.optInt("topicId", 0)
                val reasonName = obj.optString("unavailableReason")
                val reason = if (reasonName.isBlank()) {
                    null
                } else {
                    MusicSourceUnavailableReason.entries.firstOrNull { it.name == reasonName }
                }
                val key = MusicSourceKey(chatId, topicId)
                cursors[key] = MusicSourceScanCursor(
                    audioCursor = obj.optLong("audioCursor", 0L),
                    documentCursor = obj.optLong("documentCursor", 0L),
                    audioDone = obj.optBoolean("audioDone", false),
                    documentDone = obj.optBoolean("documentDone", false),
                    newestSeenMessageId = obj.optLong("newestSeenMessageId", 0L),
                    oldestScannedMessageId = obj.optLong("oldestScannedMessageId", 0L),
                    discoveredCount = obj.optInt("discoveredCount", 0),
                    lastScannedAtMs = obj.optLong("lastScannedAtMs", 0L),
                    unavailableReason = reason,
                )
            }
        }

        val manualTracks = LinkedHashSet<MusicMessageId>()
        val rawManual = root.optJSONArray("manualTracks")
        if (rawManual != null) {
            for (i in 0 until rawManual.length()) {
                val obj = rawManual.optJSONObject(i) ?: continue
                val chatId = obj.optLong("chatId", 0L)
                val messageId = obj.optLong("messageId", 0L)
                if (chatId != 0L && messageId != 0L) {
                    manualTracks += MusicMessageId(chatId, messageId)
                }
            }
        }

        return Snapshot(
            sources = sources,
            cursors = cursors,
            manualTracks = manualTracks,
        )
    }

    private companion object {
        const val TAG = "MusicSourcesStore"
        const val FILE_NAME = "music_sources.json"
        const val SCHEMA_VERSION = 1
    }
}
