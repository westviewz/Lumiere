package com.lumiere.app.ui.music

import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.lumiere.app.data.AccountStamp
import com.lumiere.app.data.Accounts
import com.lumiere.app.music.MusicClassification
import com.lumiere.app.music.MusicGemini
import com.lumiere.app.music.MusicGeminiHttpException
import com.lumiere.app.music.MusicLibraryStore
import com.lumiere.app.music.MusicMessageId
import com.lumiere.app.music.MusicMessageReferenceParser
import com.lumiere.app.platform.SecretFiles
import com.lumiere.app.player.MusicRuntime
import kotlinx.coroutines.*
import org.json.JSONObject
import java.io.File

internal const val GEMINI_ANALYZED_CATEGORY = "gemini:analyzed"

internal data class GeminiAnalysisEntry(val fingerprint: String, val classification: MusicClassification)

/** Each completed batch is durable and profile-scoped. Incomplete file lines are ignored on restart. */
internal class MusicGeminiOrganizationStore(baseDir: File) {
    private val base = File(baseDir, "gemini-organization.jsonl")
    private val enabledBase = File(baseDir, "gemini-organization.enabled")
    private val lock = Any()

    fun read(owner: AccountStamp): Map<MusicMessageId, GeminiAnalysisEntry> = synchronized(lock) {
        if (owner != Accounts.stamp) return@synchronized emptyMap()
        val file = Accounts.scopedFile(base, owner)
        if (!file.isFile) return@synchronized emptyMap()
        val result = linkedMapOf<MusicMessageId, GeminiAnalysisEntry>()
        file.useLines { lines -> lines.forEach { line ->
            runCatching {
                val row = JSONObject(line)
                val id = MusicMessageReferenceParser.parse(row.getString("id")) ?: return@runCatching
                val fingerprint = row.getString("signature")
                val value = MusicClassification(row.optString("language"), row.optString("genre"), row.optString("mood"),
                    row.optInt("year"), row.optString("artist"), row.optString("album"))
                result[id] = GeminiAnalysisEntry(fingerprint, value)
            }
        } }
        if (owner == Accounts.stamp) result else emptyMap()
    }

    fun append(owner: AccountStamp, entries: Map<MusicMessageId, GeminiAnalysisEntry>) = synchronized(lock) {
        check(owner == Accounts.stamp)
        val file = Accounts.scopedFile(base, owner)
        file.parentFile?.mkdirs()
        val text = entries.entries.joinToString(separator = "\n", prefix = "\n", postfix = "\n") { (id, entry) ->
            val value = entry.classification
            JSONObject().put("id", id.storageKey).put("signature", entry.fingerprint)
                .put("language", value.language).put("genre", value.genre).put("mood", value.mood)
                .put("year", value.year).put("artist", value.artist).put("album", value.album).toString()
        }
        file.appendText(text, Charsets.UTF_8)
    }

    fun enabled(owner: AccountStamp): Boolean = synchronized(lock) {
        owner == Accounts.stamp && Accounts.scopedFile(enabledBase, owner).isFile
    }

    fun setEnabled(owner: AccountStamp, enabled: Boolean) = synchronized(lock) {
        check(owner == Accounts.stamp)
        val file = Accounts.scopedFile(enabledBase, owner)
        if (enabled) SecretFiles.writeAtomic(file, "enabled") else check(!file.exists() || file.delete())
    }

    fun purge(folder: String?) = synchronized(lock) {
        for (path in listOf(base, enabledBase)) {
            val file = Accounts.scopedFile(path, folder)
            listOf(file, File(file.path + ".tmp"), File(file.path + ".bak")).forEach { it.delete() }
        }
    }
}

internal data class MusicOrganizationUi(
    val classifications: Map<MusicMessageId, MusicClassification> = emptyMap(),
    val analyzed: Int = 0,
    val total: Int = 0,
    val enabled: Boolean = false,
    val running: Boolean = false,
    val failed: Boolean = false,
    val errorStatus: Int? = null,
    val setEnabled: (Boolean) -> Unit = {},
)

/** Runs only with explicit opt-in, a configured key and connectivity. Each new library revision
 * is checked for new or changed tags, and successful batches survive leaving Music or restarting. */
@Composable
internal fun rememberMusicOrganization(snapshot: MusicLibraryStore.Snapshot, online: Boolean): MusicOrganizationUi {
    val context = LocalContext.current.applicationContext
    val folder by Accounts.activeFolder.collectAsStateWithLifecycle()
    val owner = remember(folder) { Accounts.stamp }
    val store = remember(context) { MusicRuntime.geminiOrganizationStore(context) }
    val keyStore = remember(context) { MusicRuntime.geminiKeyStore(context) }
    val scope = rememberCoroutineScope()
    val latestSnapshot by rememberUpdatedState(snapshot)
    var loaded by remember(owner) { mutableStateOf(false) }
    var enabled by remember(owner) { mutableStateOf(false) }
    var running by remember(owner) { mutableStateOf(false) }
    var failed by remember(owner) { mutableStateOf(false) }
    var errorStatus by remember(owner) { mutableStateOf<Int?>(null) }
    var generation by remember(owner) { mutableIntStateOf(0) }
    var entries by remember(owner) { mutableStateOf<Map<MusicMessageId, GeminiAnalysisEntry>>(emptyMap()) }
    var visible by remember(owner) { mutableStateOf<Map<MusicMessageId, MusicClassification>>(emptyMap()) }
    var total by remember(owner) { mutableIntStateOf(0) }

    LaunchedEffect(owner) {
        val saved = withContext(Dispatchers.IO) { store.read(owner) to store.enabled(owner) }
        if (owner == Accounts.stamp) {
            val current = latestSnapshot
            val valid = withContext(Dispatchers.Default) { saved.first.mapNotNull { (id, record) ->
                val track = current.tracksById[id]
                if (track != null && track.isActiveInLibrary && track.canBeSaved && record.fingerprint == MusicGemini.fingerprint(track)) id to record.classification else null
            }.toMap() }
            entries = saved.first
            visible = valid
            enabled = saved.second
            loaded = true
        }
    }

    // Keep cached categories usable while offline or after pausing analysis.
    LaunchedEffect(owner, loaded, snapshot.catalogRevision) {
        if (!loaded) return@LaunchedEffect
        val current = snapshot
        total = current.tracksById.values.count { it.isActiveInLibrary && it.canBeSaved && it.title.isNotBlank() }
        val saved = entries
        val valid = withContext(Dispatchers.Default) {
            saved.mapNotNull { (id, record) ->
                ensureActive()
                val track = current.tracksById[id]
                if (track != null && track.isActiveInLibrary && track.canBeSaved && record.fingerprint == MusicGemini.fingerprint(track)) id to record.classification else null
            }.toMap()
        }
        // A batch can finish while this calculation runs. Preserve the newer entries.
        if (saved === entries) visible = valid
    }

    LaunchedEffect(owner, loaded, enabled, online, generation) {
        if (!loaded || !enabled || !online) return@LaunchedEffect
        var processedRevision = Long.MIN_VALUE
        failed = false
        errorStatus = null
        try {
            while (isActive && owner == Accounts.stamp) {
                val current = latestSnapshot
                val key = withContext(Dispatchers.IO) { keyStore.read(owner) }
                if (key.isNullOrBlank()) break
                if (current.catalogRevision != processedRevision) {
                    val saved = entries
                    val pending = withContext(Dispatchers.Default) {
                        current.tracksById.values.asSequence().filter { it.isActiveInLibrary && it.canBeSaved && it.title.isNotBlank() }
                            .map { ensureActive(); it to MusicGemini.fingerprint(it) }
                            .filter { (track, signature) -> saved[track.stableId]?.fingerprint != signature }.toList()
                    }
                    for (batch in pending.chunked(MusicGemini.CLASSIFICATION_BATCH)) {
                        ensureActive()
                        running = true
                        var remaining = batch
                        repeat(3) {
                            if (remaining.isEmpty()) return@repeat
                            val result = MusicGemini.classify(key, remaining.map { it.first })
                            ensureActive()
                            val updated = remaining.mapNotNull { (track, signature) ->
                                result[track.stableId]?.let { track.stableId to GeminiAnalysisEntry(signature, it) }
                            }.toMap()
                            val permitted = withContext(Dispatchers.IO) {
                                if (owner != Accounts.stamp || !store.enabled(owner) || keyStore.read(owner) != key) false
                                else { if (updated.isNotEmpty()) store.append(owner, updated); true }
                            }
                            if (!permitted) return@LaunchedEffect
                            entries = entries + updated
                            visible = visible + updated.mapValues { it.value.classification }
                            remaining = remaining.filter { (track, _) -> track.stableId !in updated }
                            delay(1_500L)
                        }
                        check(remaining.isEmpty()) { "Gemini did not return all songs" }
                    }
                    processedRevision = current.catalogRevision
                }
                running = false
                delay(10_000L)
            }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: MusicGeminiHttpException) { errorStatus = failure.status; failed = true }
        catch (_: Exception) { failed = true }
        finally { running = false }
    }

    return MusicOrganizationUi(visible, visible.size, total, enabled, running, failed, errorStatus) { value ->
        scope.launch {
            try {
                withContext(Dispatchers.IO) { store.setEnabled(owner, value) }
                if (owner == Accounts.stamp) {
                    enabled = value
                    failed = false
                    errorStatus = null
                    generation++
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { failed = true }
        }
    }
}
