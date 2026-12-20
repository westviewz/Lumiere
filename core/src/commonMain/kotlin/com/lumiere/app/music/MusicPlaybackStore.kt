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
 * Per-profile atomic JSON persistence for Music playback queue and position restoration.
 *
 * Scoped through [Accounts.scopedFile] so switching Telegram accounts swaps queue state cleanly,
 * deleting a profile purges its saved queue via [Accounts.onPurge], and background writes verify
 * [AccountStamp] before overwriting disk state. Restored sessions always start paused with no
 * unsolicited playback until the user resumes.
 */
class MusicPlaybackStore(private val baseDir: File) {

    private val baseFile = File(baseDir, FILE_NAME)
    private val lock = Any()
    private var loadedStamp: AccountStamp? = null
    private var cachedState: MusicQueueState = MusicQueueState()
    private val _state = MutableStateFlow(MusicQueueState())

    /** Live persisted queue state for the active Telegram profile. */
    val state: StateFlow<MusicQueueState>
        get() {
            currentState()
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

    /** Loads or returns the cached queue state belonging to the currently active profile. */
    fun currentState(): MusicQueueState = synchronized(lock) {
        refreshLocked(Accounts.stamp)
    }

    /** Returns persisted state if [owner] still owns the active profile, else null. */
    fun stateIfCurrent(owner: AccountStamp): MusicQueueState? = synchronized(lock) {
        if (owner != Accounts.stamp) return null
        refreshLocked(owner)
    }

    /**
     * Atomically persists [queueState] for [owner] (defaults to [Accounts.stamp]).
     * Refuses stale background writes from an inactive profile.
     */
    fun save(
        queueState: MusicQueueState,
        owner: AccountStamp = Accounts.stamp,
    ): Boolean = synchronized(lock) {
        if (owner != Accounts.stamp) return@synchronized false
        val sanitized = MusicQueueMachine.sanitized(queueState).copy(
            audioFocusHeld = false,
        )
        val file = profileFile(owner)
        val ok = writeAtomically(file, sanitized)
        if (ok && owner == Accounts.stamp) {
            cachedState = sanitized
            loadedStamp = owner
            _state.value = sanitized
        }
        ok
    }

    /** Clears persisted queue state for the active profile (or [owner] if still current). */
    fun clear(owner: AccountStamp = Accounts.stamp): Boolean =
        save(
            MusicQueueMachine.clear(
                currentState().copy(
                    shuffleEnabled = queuePreferenceStateLocked(owner).shuffleEnabled,
                    repeatMode = queuePreferenceStateLocked(owner).repeatMode,
                ),
            ),
            owner = owner,
        )

    /** Removes persisted playback state when a Telegram profile is removed. */
    fun purgeProfile(folder: String) = synchronized(lock) {
        val primary = Accounts.scopedFile(baseFile, folder)
        val backup = File(primary.parentFile, primary.name + ".bak")
        runCatching { primary.delete() }
        runCatching { backup.delete() }
        if (loadedStamp?.folder == folder) {
            loadedStamp = null
            cachedState = MusicQueueState()
            _state.value = cachedState
        }
    }

    private fun queuePreferenceStateLocked(owner: AccountStamp): MusicQueueState =
        if (owner == loadedStamp) cachedState else refreshLocked(owner)

    private fun refreshLocked(stamp: AccountStamp): MusicQueueState {
        if (loadedStamp == stamp) return cachedState
        val loaded = readProfileState(profileFile(stamp))
        cachedState = loaded
        loadedStamp = stamp
        _state.value = loaded
        return loaded
    }

    private fun profileFile(stamp: AccountStamp): File =
        Accounts.scopedFile(baseFile, stamp.folder)

    private fun readProfileState(file: File): MusicQueueState {
        val backup = File(file.parentFile, file.name + ".bak")
        for (candidate in listOf(file, backup)) {
            if (!candidate.isFile) continue
            val parsed = runCatching {
                decode(JSONObject(candidate.readText(Charsets.UTF_8)))
            }.onFailure {
                Logger.w(TAG, "Music playback store read failed on ${candidate.name}: ${it.message}")
            }.getOrNull()
            if (parsed != null) return parsed
        }
        return MusicQueueState()
    }

    private fun writeAtomically(file: File, queueState: MusicQueueState): Boolean {
        file.parentFile?.let { parent ->
            if (!parent.exists()) Files.createDirectories(parent.toPath())
        }
        if (file.isFile) {
            val backup = File(file.parentFile, file.name + ".bak")
            runCatching { file.copyTo(backup, overwrite = true) }
        }
        val encoded = encode(queueState).toString()
        return runCatching {
            SecretFiles.writeAtomic(file, encoded)
            true
        }.getOrElse {
            Logger.w(TAG, "Music playback store write failed: ${it.message}")
            false
        }
    }

    private fun encode(state: MusicQueueState): JSONObject {
        val root = JSONObject()
        root.put("schemaVersion", SCHEMA_VERSION)
        root.put("currentIndex", state.currentIndex)
        root.put("shuffleEnabled", state.shuffleEnabled)
        root.put("repeatMode", state.repeatMode.name)
        root.put("positionMs", state.positionMs.coerceAtLeast(0L))
        root.put("trackDurationMs", state.trackDurationMs.coerceAtLeast(0L))
        root.put("pausedForVideo", state.pausedForVideo)

        val shuffleArr = JSONArray()
        for (idx in state.shuffleOrder) {
            shuffleArr.put(idx)
        }
        root.put("shuffleOrder", shuffleArr)

        val itemsArr = JSONArray()
        for (item in state.items) {
            itemsArr.put(
                JSONObject()
                    .put("chatId", item.chatId)
                    .put("messageId", item.messageId)
                    .put("title", item.title)
                    .put("artist", item.artist)
                    .put("album", item.album)
                    .put("durationSec", item.durationSec)
                    .put("mimeType", item.mimeType)
                    .put("format", item.format)
                    .put("artworkCacheKey", item.artworkCacheKey)
                    .put("cachedFileId", item.cachedFileId)
                    .put("canBeSaved", item.canBeSaved)
                    .put("mediaUri", item.mediaUri ?: JSONObject.NULL),
            )
        }
        root.put("items", itemsArr)
        return root
    }

    private fun decode(root: JSONObject): MusicQueueState {
        val rawItems = root.optJSONArray("items")
        val items = ArrayList<MusicQueueItem>()
        if (rawItems != null) {
            for (i in 0 until rawItems.length()) {
                val obj = rawItems.optJSONObject(i) ?: continue
                val chatId = obj.optLong("chatId", 0L)
                val messageId = obj.optLong("messageId", 0L)
                if (chatId == 0L || messageId == 0L) continue
                val mediaUri = if (obj.has("mediaUri") && !obj.isNull("mediaUri")) {
                    obj.optString("mediaUri").ifBlank { null }
                } else {
                    null
                }
                items += MusicQueueItem(
                    stableId = MusicMessageId(chatId, messageId),
                    title = obj.optString("title"),
                    artist = obj.optString("artist"),
                    album = obj.optString("album"),
                    durationSec = obj.optInt("durationSec", 0).coerceAtLeast(0),
                    mimeType = obj.optString("mimeType"),
                    format = obj.optString("format"),
                    artworkCacheKey = obj.optString("artworkCacheKey"),
                    cachedFileId = obj.optInt("cachedFileId", 0),
                    canBeSaved = obj.optBoolean("canBeSaved", true),
                    mediaUri = mediaUri,
                )
            }
        }
        val shuffleOrder = ArrayList<Int>()
        val rawOrder = root.optJSONArray("shuffleOrder")
        if (rawOrder != null) {
            for (i in 0 until rawOrder.length()) {
                shuffleOrder += rawOrder.optInt(i, -1)
            }
        }
        val repeatName = root.optString("repeatMode")
        val repeatMode = MusicRepeatMode.entries.firstOrNull { it.name == repeatName } ?: MusicRepeatMode.Off
        val restoredPhase = if (items.isNotEmpty()) MusicPlaybackPhase.Paused else MusicPlaybackPhase.Idle
        return MusicQueueMachine.sanitized(
            MusicQueueState(
                items = items,
                currentIndex = root.optInt("currentIndex", MusicQueueMachine.NO_INDEX),
                shuffleEnabled = root.optBoolean("shuffleEnabled", false),
                shuffleOrder = shuffleOrder,
                repeatMode = repeatMode,
                positionMs = root.optLong("positionMs", 0L).coerceAtLeast(0L),
                trackDurationMs = root.optLong("trackDurationMs", 0L).coerceAtLeast(0L),
                phase = restoredPhase,
                // Never auto-play loudly after process restart.
                playWhenReady = false,
                audioFocusHeld = false,
                pausedForVideo = root.optBoolean("pausedForVideo", false),
            ),
        )
    }

    private companion object {
        const val TAG = "MusicPlaybackStore"
        const val FILE_NAME = "music_playback.json"
        const val SCHEMA_VERSION = 1
    }
}
