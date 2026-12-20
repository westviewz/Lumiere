package com.lumiere.app.music

import com.lumiere.app.data.*
import com.lumiere.app.platform.SecretFiles
import dev.g000sha256.tdl.TdlClient
import dev.g000sha256.tdl.TdlResult
import dev.g000sha256.tdl.dto.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.io.File
import java.util.UUID

private data class MusicCloudLocal(val document: MusicCloudDocument, val device: String,
    val observed: Map<MusicMessageId, Int> = emptyMap(), val knownMessage: Long = 0L, val sentAt: Long = 0L)

/** Music has its own Saved Messages document so older video-sync clients cannot overwrite it. */
class MusicCloudSync(private val baseDir: File, private val sources: MusicSourcesStore, private val library: MusicLibraryStore) {
    private val base = File(baseDir, "music-cloud-sync.json")
    private val gate = Mutex()
    init { Accounts.onPurge { folder ->
        val file = Accounts.scopedFile(base, folder)
        listOf(file, File(file.path + ".tmp"), File(file.path + ".bak")).forEach { it.delete() }
    } }

    private fun read(owner: AccountStamp, account: Long): MusicCloudLocal {
        val file = Accounts.scopedFile(base, owner)
        if (!file.isFile) return MusicCloudLocal(MusicCloudDocument(account), UUID.randomUUID().toString())
        val json = JSONObject(file.readText())
        val doc = MusicCloudDocuments.fromJson(json.getJSONObject("document"), account)
        val seen = json.getJSONObject("observed")
        val observed = seen.keys().asSequence().mapNotNull { key ->
            MusicMessageReferenceParser.parse(key)?.let { it to seen.getInt(key) }
        }.toMap()
        return MusicCloudLocal(doc, json.getString("device"), observed, json.optLong("message"), json.optLong("sentAt"))
    }

    private fun save(owner: AccountStamp, state: MusicCloudLocal) {
        check(OwnedSessions.mayAct(owner))
        val observed = JSONObject()
        state.observed.forEach { (id, count) -> observed.put(id.storageKey, count) }
        SecretFiles.writeAtomic(Accounts.scopedFile(base, owner), JSONObject().put("document", MusicCloudDocuments.toJson(state.document))
            .put("device", state.device).put("observed", observed).put("message", state.knownMessage).put("sentAt", state.sentAt).toString())
    }

    suspend fun sync(owner: AccountStamp): Boolean = withContext(Dispatchers.IO + AccountOwner(owner)) {
        gate.withLock {
            OwnedSessions.ensure()
            val td = Td.sessionFor(owner, 5000L)?.client ?: return@withLock false
            val me = td.getMe().valueOrNull?.id ?: return@withLock false
            val saved = td.createPrivateChat(me, false).valueOrNull?.id ?: return@withLock false
            var state = read(owner, me)
            val files = find(td, saved, state.knownMessage)
            var remote = MusicCloudDocument(me)
            for (message in files) {
                val bytes = (ResumeSync.download(td, message) as? ResumeSync.Download.Bytes)?.bytes ?: return@withLock false
                remote = MusicCloudDocuments.merge(remote, MusicCloudDocuments.decode(bytes, me))
            }
            OwnedSessions.ensure()
            val selection = sources.snapshotIfCurrent(owner) ?: return@withLock false
            val selected = selection.sources
            val localLibrary = library.snapshotIfCurrent(owner) ?: return@withLock false
            val now = System.currentTimeMillis()
            val local = MusicCloudDocuments.capture(state.document, selected, localLibrary, state.observed, state.device, now, selection.manualTracks)
            val merged = MusicCloudDocuments.merge(local, remote)
            val desired = merged.sources.values.mapNotNull { it.source }.sortedBy { it.addedAtMs }
            val playlists = merged.playlists.values.mapNotNull { it.playlist }.sortedBy { it.createdAtMs }
            val manual = merged.manual.values.filter { it.present }.mapTo(HashSet()) { it.id }
            if (!sources.replaceForMusicSync(selected, desired, owner, selection.manualTracks, manual)) return@withLock false
            if (!library.applyMusicSync(localLibrary, playlists, merged.history, merged.sources.values.filter { it.source == null }.mapTo(HashSet()) { it.key }, desired, owner, merged.manual.values.filterNot { it.present }.mapTo(HashSet()) { it.id })) return@withLock false
            val after = library.snapshotIfCurrent(owner) ?: return@withLock false
            state = state.copy(document = merged, observed = after.tracksById.values.mapNotNull { track ->
                    val count = minOf(track.playCount, merged.history[track.stableId]?.total ?: 0)
                    if (count > 0) track.stableId to count else null
                }.toMap(),
                knownMessage = files.firstOrNull()?.id ?: state.knownMessage)
            save(owner, state)
            if (merged == remote && files.size == 1) return@withLock true
            if (files.isEmpty() && now - state.sentAt in 0 until 5 * 60_000L) return@withLock false
            val bytes = MusicCloudDocuments.encode(merged)
            val dir = ResumeSync.uploadDir() ?: return@withLock false
            ResumeSync.sweep(dir)
            if (!ResumeSync.hasRoomFor(dir, bytes.size.toLong())) return@withLock false
            val folder = File(dir, (System.currentTimeMillis() + 1).toString()).apply { mkdirs() }
            val file = File(folder, "$STEM.json.gz").apply { writeBytes(bytes) }
            val content = InputMessageDocument(InputDocument(InputFileLocal(file.absolutePath), null, true),
                FormattedText("$TAG\nLumiere Music sources, playlists and listening history. Updated in place by Music sync.", emptyArray()))
            OwnedSessions.ensure()
            val target = files.firstOrNull()
            val sent = if (target != null) {
                ResumeSync.waited { td.editMessageMedia(saved, target.id, null, content) }
            } else {
                state = state.copy(sentAt = now); save(owner, state)
                val options = MessageSendOptions(null, true, false, false, false, 0L, false, null, 0L, 0, false)
                ResumeSync.waited { td.sendMessage(saved, null, null, options, null, content) }
            }
            if (sent !is TdlResult.Success) return@withLock false
            if (sent.result.sendingState == null) {
                save(owner, state.copy(knownMessage = sent.result.id))
                val duplicates = files.drop(1).map { it.id }
                if (duplicates.isNotEmpty()) ResumeSync.waited { td.deleteMessages(saved, duplicates.toLongArray(), true) }
            }
            sent.result.sendingState == null
        }
    }

    private suspend fun find(td: TdlClient, chat: Long, known: Long): List<Message> {
        val found = linkedMapOf<Long, Message>()
        fun keep(message: Message?) {
            val content = message?.content as? MessageDocument ?: return
            if (message.sendingState == null && content.caption.text.trimStart().startsWith(TAG) && content.document.fileName.startsWith(STEM)) found[message.id] = message
        }
        if (known != 0L) keep(ResumeSync.waited { td.getMessage(chat, known) }.valueOrNull)
        val search = ResumeSync.waited { td.searchChatMessages(chat, null, TAG, null, 0, 0, 20, SearchMessagesFilterDocument()) }
        check(search is TdlResult.Success) { "Cannot find music sync file" }
        search.result.messages.forEach(::keep)
        if (found.isEmpty()) {
            val history = ResumeSync.waited { td.getChatHistory(chat, 0, 0, 50, false) }
            check(history is TdlResult.Success) { "Cannot read Saved Messages" }
            history.result.messages.forEach(::keep)
        }
        return found.values.sortedWith(compareByDescending<Message> { it.date }.thenByDescending { it.id })
    }

    companion object {
        private const val TAG = "#LumiereMusicSyncFile"
        private const val STEM = "lumiere-music-sync"
    }
}
