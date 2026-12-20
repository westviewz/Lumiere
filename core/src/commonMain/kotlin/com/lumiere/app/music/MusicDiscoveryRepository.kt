package com.lumiere.app.music

import com.lumiere.app.data.AccountOwner
import com.lumiere.app.data.AccountStamp
import com.lumiere.app.data.Accounts
import com.lumiere.app.data.ChatRepository
import com.lumiere.app.data.ChatSummary
import com.lumiere.app.data.ChatSync
import com.lumiere.app.data.FolderMembership
import com.lumiere.app.data.GoneReason
import com.lumiere.app.data.MediaText
import com.lumiere.app.data.Td
import com.lumiere.app.data.errorMessage
import com.lumiere.app.data.valueOrNull
import dev.g000sha256.tdl.TdlResult
import dev.g000sha256.tdl.dto.File
import dev.g000sha256.tdl.dto.Message
import dev.g000sha256.tdl.dto.MessageTopicForum
import dev.g000sha256.tdl.dto.SearchMessagesFilterAudio
import dev.g000sha256.tdl.dto.SearchMessagesFilterDocument
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap

/** TDLib message search filters used for music discovery. */
enum class MusicSearchFilter {
    Audio,
    Document,
}

/** Result of checking chat accessibility and protection before scanning. */
sealed interface MusicChatAccess {
    data class Accessible(val hasProtectedContent: Boolean) : MusicChatAccess
    data class Failed(val code: Int, val message: String) : MusicChatAccess
}

/** One raw TDLib message search batch for [MusicDiscoveryRepository]. */
sealed interface MusicSearchBatch {
    data class Ok(val messages: List<Message>, val nextFromMessageId: Long) : MusicSearchBatch
    data class Failed(val code: Int, val message: String) : MusicSearchBatch
}

/** Result of resolving a single `(chatId, messageId)` through TDLib. */
sealed interface MusicMessageFetch {
    data class Found(val message: Message, val chatProtected: Boolean) : MusicMessageFetch
    data class Failed(val code: Int, val message: String) : MusicMessageFetch
}

/** Result of inspecting a TDLib file handle without starting a download. */
sealed interface MusicFileFetch {
    data class Ok(val file: File) : MusicFileFetch
    data class Failed(val code: Int, val message: String) : MusicFileFetch
}

/**
 * Narrow read-only Telegram gateway used by [MusicDiscoveryRepository].
 *
 * Production uses [TdMusicGateway] via [Td.sessionFor]; tests can supply a deterministic fake
 * without starting native TDLib or touching `downloadFile` / `WatchCache`.
 */
interface MusicTdGateway {
    suspend fun listChats(owner: AccountStamp, refreshFromNetwork: Boolean): ChatSync
    suspend fun folderMembership(owner: AccountStamp): FolderMembership
    suspend fun listTopics(owner: AccountStamp, chatId: Long): List<MusicTopicSummary>
    suspend fun inspectChat(owner: AccountStamp, chatId: Long): MusicChatAccess
    suspend fun searchMessages(
        owner: AccountStamp,
        chatId: Long,
        topicId: Int,
        filter: MusicSearchFilter,
        fromMessageId: Long,
        limit: Int,
    ): MusicSearchBatch

    suspend fun searchMessagesWithQuery(
        owner: AccountStamp,
        chatId: Long,
        topicId: Int,
        filter: MusicSearchFilter,
        query: String,
        fromMessageId: Long,
        limit: Int,
    ): MusicSearchBatch = searchMessages(owner, chatId, topicId, filter, fromMessageId, limit)

    suspend fun getMessage(owner: AccountStamp, chatId: Long, messageId: Long): MusicMessageFetch
    suspend fun getFile(owner: AccountStamp, fileId: Int): MusicFileFetch
}

/** Live read-only gateway backed by [Td.sessionFor] and [ChatRepository]. */
object TdMusicGateway : MusicTdGateway {

    override suspend fun listChats(owner: AccountStamp, refreshFromNetwork: Boolean): ChatSync =
        withContext(Dispatchers.IO) {
            val session = acquireSession(owner)
                ?: return@withContext ChatSync(emptyList(), failure = ERROR_NO_SESSION)
            val chats = ChatRepository(session.client)
            if (refreshFromNetwork) chats.syncChats() else chats.cachedChats()
        }

    override suspend fun folderMembership(owner: AccountStamp): FolderMembership =
        withContext(Dispatchers.IO) {
            val session = acquireSession(owner) ?: return@withContext FolderMembership()
            ChatRepository(session.client).folderMembership()
        }

    override suspend fun listTopics(owner: AccountStamp, chatId: Long): List<MusicTopicSummary> =
        withContext(Dispatchers.IO) {
            val session = acquireSession(owner) ?: return@withContext emptyList()
            val td = session.client
            val topics = ChatRepository(td).forumTopics(chatId, countVideos = false)
            if (topics.isEmpty()) return@withContext emptyList()
            coroutineScope {
                topics.chunked(TOPIC_COUNT_CHUNK).flatMap { chunk ->
                    chunk.map { topic ->
                        async {
                            if (owner != Accounts.stamp || !session.isCurrent()) {
                                return@async MusicTopicSummary(
                                    id = topic.infoId(),
                                    name = topic.name,
                                    isPinned = topic.isPinned,
                                    isClosed = topic.isClosed,
                                    hasAudioOrFiles = true,
                                )
                            }
                            suspend fun count(filter: dev.g000sha256.tdl.dto.SearchMessagesFilter): Int? {
                                val topicRef = MessageTopicForum(topic.id)
                                val local = td.getChatMessageCount(chatId, topicRef, filter, true).valueOrNull?.count
                                if (local != null && local >= 0) return local
                                return td.getChatMessageCount(chatId, topicRef, filter, false).valueOrNull?.count
                            }

                            val audioCount = count(SearchMessagesFilterAudio())
                            val docCount = if (audioCount != null && audioCount > 0) {
                                audioCount
                            } else {
                                count(SearchMessagesFilterDocument())
                            }
                            val hasAudioOrFiles = audioCount == null || docCount == null || audioCount > 0 || docCount > 0
                            MusicTopicSummary(
                                id = topic.id,
                                name = topic.name,
                                isPinned = topic.isPinned,
                                isClosed = topic.isClosed,
                                hasAudioOrFiles = hasAudioOrFiles,
                            )
                        }
                    }.awaitAll()
                }
            }
        }

    override suspend fun inspectChat(owner: AccountStamp, chatId: Long): MusicChatAccess =
        withContext(Dispatchers.IO) {
            val session = acquireSession(owner)
                ?: return@withContext MusicChatAccess.Failed(0, ERROR_NO_SESSION)
            when (val res = session.client.getChat(chatId)) {
                is TdlResult.Success -> MusicChatAccess.Accessible(res.result.hasProtectedContent)
                is TdlResult.Failure -> {
                    res.errorMessage
                    MusicChatAccess.Failed(res.code, res.message)
                }
            }
        }

    override suspend fun searchMessages(
        owner: AccountStamp,
        chatId: Long,
        topicId: Int,
        filter: MusicSearchFilter,
        fromMessageId: Long,
        limit: Int,
    ): MusicSearchBatch = searchMessagesWithQuery(
        owner = owner,
        chatId = chatId,
        topicId = topicId,
        filter = filter,
        query = "",
        fromMessageId = fromMessageId,
        limit = limit,
    )

    override suspend fun searchMessagesWithQuery(
        owner: AccountStamp,
        chatId: Long,
        topicId: Int,
        filter: MusicSearchFilter,
        query: String,
        fromMessageId: Long,
        limit: Int,
    ): MusicSearchBatch = withContext(Dispatchers.IO) {
        val session = acquireSession(owner)
            ?: return@withContext MusicSearchBatch.Failed(0, ERROR_NO_SESSION)
        val tdTopic = if (topicId != 0) MessageTopicForum(topicId) else null
        val tdFilter = when (filter) {
            MusicSearchFilter.Audio -> SearchMessagesFilterAudio()
            MusicSearchFilter.Document -> SearchMessagesFilterDocument()
        }
        when (
            val res = session.client.searchChatMessages(
                chatId = chatId,
                topicId = tdTopic,
                query = query,
                senderId = null,
                fromMessageId = fromMessageId,
                offset = 0,
                limit = limit,
                filter = tdFilter,
            )
        ) {
            is TdlResult.Success -> MusicSearchBatch.Ok(
                messages = res.result.messages.toList(),
                nextFromMessageId = res.result.nextFromMessageId,
            )
            is TdlResult.Failure -> {
                res.errorMessage
                MusicSearchBatch.Failed(res.code, res.message)
            }
        }
    }

    override suspend fun getMessage(
        owner: AccountStamp,
        chatId: Long,
        messageId: Long,
    ): MusicMessageFetch = withContext(Dispatchers.IO) {
        val session = acquireSession(owner)
            ?: return@withContext MusicMessageFetch.Failed(0, ERROR_NO_SESSION)
        val msgResult = session.client.getMessage(chatId, messageId)
        when (msgResult) {
            is TdlResult.Failure -> {
                msgResult.errorMessage
                MusicMessageFetch.Failed(msgResult.code, msgResult.message)
            }
            is TdlResult.Success -> {
                val chatProtected = session.client.getChat(chatId).valueOrNull?.hasProtectedContent ?: false
                MusicMessageFetch.Found(msgResult.result, chatProtected)
            }
        }
    }

    override suspend fun getFile(owner: AccountStamp, fileId: Int): MusicFileFetch =
        withContext(Dispatchers.IO) {
            val session = acquireSession(owner)
                ?: return@withContext MusicFileFetch.Failed(0, ERROR_NO_SESSION)
            when (val res = session.client.getFile(fileId)) {
                is TdlResult.Success -> MusicFileFetch.Ok(res.result)
                is TdlResult.Failure -> {
                    res.errorMessage
                    MusicFileFetch.Failed(res.code, res.message)
                }
            }
        }

    private suspend fun acquireSession(owner: AccountStamp) =
        if (owner != Accounts.stamp) {
            null
        } else {
            Td.sessionFor(owner)?.takeIf { owner == Accounts.stamp && it.isCurrent() }
        }

    private fun com.lumiere.app.data.ForumTopicSummary.infoId(): Int = id

    private const val TOPIC_COUNT_CHUNK = 6
    private const val ERROR_NO_SESSION = "No Telegram session" // i18n-ok: internal status
}

/**
 * Telegram music discovery coordinator for Phase 2.
 *
 * Manages per-profile chat/channel/topic source selection, paginated & incremental discovery using
 * TDLib `SearchMessagesFilterAudio` and `SearchMessagesFilterDocument`, manual single-track
 * inspection, deduplication by `(chatId, messageId)`, and live `fileId` refresh via
 * `td.getMessage`. Never auto-scans unchosen chats, never downloads audio payloads during
 * discovery, and never writes into Video Mode's media grids or `WatchCache`.
 */
class MusicDiscoveryRepository(
    private val store: MusicSourcesStore,
    private val gateway: MusicTdGateway = TdMusicGateway,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {

    private val sourceLocks = ConcurrentHashMap<MusicSourceKey, Mutex>()

    val sourcesState: StateFlow<MusicSourcesStore.Snapshot> get() = store.state

    /** Browses the active profile's chats via existing [ChatRepository] / [ChatListLoad] infrastructure. */
    suspend fun availableChats(
        refreshFromNetwork: Boolean = false,
        owner: AccountStamp? = null,
    ): ChatSync {
        val stamp = resolveOwner(owner)
        if (stamp != Accounts.stamp) return ChatSync(emptyList())
        return gateway.listChats(stamp, refreshFromNetwork)
    }

    /** Folder membership matching Telegram's chat categories for the source picker. */
    suspend fun folderMembership(owner: AccountStamp? = null): FolderMembership {
        val stamp = resolveOwner(owner)
        if (stamp != Accounts.stamp) return FolderMembership()
        return gateway.folderMembership(stamp)
    }

    /** Lists forum topics for [chatId] with audio/document availability metadata. */
    suspend fun chatTopics(chatId: Long, owner: AccountStamp? = null): List<MusicTopicSummary> {
        val stamp = resolveOwner(owner)
        if (stamp != Accounts.stamp) return emptyList()
        return gateway.listTopics(stamp, chatId)
    }

    fun selectedSources(): List<MusicSourceSpec> = store.currentSnapshot().sources

    suspend fun selectSource(
        chat: ChatSummary,
        topic: MusicTopicSummary? = null,
        enabled: Boolean = true,
        owner: AccountStamp? = null,
    ): Boolean = selectSource(
        MusicSourceSpec(
            chatId = chat.id,
            title = chat.title,
            kind = chat.kind,
            topicId = topic?.id ?: 0,
            topicName = topic?.name,
            enabled = enabled,
            addedAtMs = clockMs(),
        ),
        owner = owner,
    )

    suspend fun selectSource(spec: MusicSourceSpec, owner: AccountStamp? = null): Boolean =
        store.addOrUpdateSource(spec, owner)

    suspend fun setSourceEnabled(
        key: MusicSourceKey,
        enabled: Boolean,
        owner: AccountStamp? = null,
    ): Boolean = store.setSourceEnabled(key, enabled, owner)

    suspend fun removeSource(key: MusicSourceKey, owner: AccountStamp? = null): Boolean =
        store.removeSource(key, owner)

    suspend fun resetSourceCursor(key: MusicSourceKey, owner: AccountStamp? = null): Boolean =
        store.resetCursor(key, owner)

    /**
     * Scans one page of a selected source [key], resuming from its persisted cursor.
     * Returns immediately without TDLib work when the source is missing, disabled, or already
     * finished (`cursor.allDone`).
     */
    suspend fun scanNextPage(
        key: MusicSourceKey,
        pageSize: Int = DEFAULT_PAGE_SIZE,
        owner: AccountStamp? = null,
    ): MusicScanPageResult {
        val stamp = resolveOwner(owner)
        val mutex = lockFor(key)
        return mutex.withLock {
            currentCoroutineContext().ensureActive()
            val snap = store.snapshotIfCurrent(stamp)
                ?: return@withLock MusicScanPageResult(emptyList(), MusicSourceScanCursor(), done = true)
            val source = snap.sources.firstOrNull { it.key == key }
                ?: return@withLock MusicScanPageResult(emptyList(), MusicSourceScanCursor(), done = true)
            val savedCursor = snap.cursors[key] ?: MusicSourceScanCursor()
            if (!source.enabled || savedCursor.allDone) {
                return@withLock MusicScanPageResult(emptyList(), savedCursor, done = true)
            }

            stepBackfillPage(
                stamp = stamp,
                source = source,
                cursor = savedCursor,
                pageSize = pageSize.coerceIn(1, MAX_PAGE_SIZE),
                persistCursor = true,
            )
        }
    }

    /**
     * Scans a single selected source [key] cleanly:
     * - If `forceFullRescan` is true, resets its saved cursor and backfills from the newest post.
     * - If an earlier backfill paused or was interrupted (`!cursor.allDone`), resumes from its
     *   persisted `(audioCursor, documentCursor)`.
     * - If initial backfill already completed (`cursor.allDone`), runs an incremental pass from
     *   newest down to `cursor.newestSeenMessageId` so previously scanned history is not re-walked.
     */
    suspend fun scanSource(
        key: MusicSourceKey,
        pageSize: Int = DEFAULT_PAGE_SIZE,
        forceFullRescan: Boolean = false,
        maxPages: Int = MAX_PAGES_PER_RUN,
        waitOnFloodWait: Boolean = false,
        pageDelayMs: Long = 0L,
        chunkPages: Int = 0,
        onChunk: suspend (List<DiscoveredMusicTrack>, MusicSourceScanCursor) -> Unit = { _, _ -> },
        onProgress: (MusicScanProgress) -> Unit = {},
        owner: AccountStamp? = null,
    ): MusicSourceScanResult? = withContext(Dispatchers.IO) {
        val stamp = resolveOwner(owner)
        val mutex = lockFor(key)
        mutex.withLock {
            currentCoroutineContext().ensureActive()
            val snap = store.snapshotIfCurrent(stamp) ?: return@withLock null
            val source = snap.sources.firstOrNull { it.key == key } ?: return@withLock null
            if (!source.enabled) {
                val existingCursor = snap.cursors[key] ?: MusicSourceScanCursor()
                return@withLock MusicSourceScanResult(
                    source = source,
                    tracks = emptyList(),
                    cursor = existingCursor,
                    completed = existingCursor.allDone,
                )
            }

            if (forceFullRescan) {
                if (!store.resetCursor(key, stamp)) return@withLock null
            }

            val latestSnap = store.snapshotIfCurrent(stamp) ?: return@withLock null
            val initialCursor = latestSnap.cursors[key] ?: MusicSourceScanCursor()
            val safePageSize = pageSize.coerceIn(1, MAX_PAGE_SIZE)

            if (!forceFullRescan && initialCursor.allDone) {
                runIncrementalScan(
                    stamp = stamp,
                    source = source,
                    baseline = initialCursor,
                    pageSize = safePageSize,
                    maxPages = maxPages,
                    waitOnFloodWait = waitOnFloodWait,
                    pageDelayMs = pageDelayMs,
                    chunkPages = chunkPages,
                    onChunk = onChunk,
                    onProgress = onProgress,
                )
            } else {
                runBackfillScan(
                    stamp = stamp,
                    source = source,
                    initialCursor = initialCursor,
                    pageSize = safePageSize,
                    maxPages = maxPages,
                    waitOnFloodWait = waitOnFloodWait,
                    pageDelayMs = pageDelayMs,
                    chunkPages = chunkPages,
                    onChunk = onChunk,
                    onProgress = onProgress,
                )
            }
        }
    }

    /**
     * Scans all enabled music sources for the active profile in order, isolating failures per
     * source and stopping cleanly on cancellation or profile switch.
     */
    suspend fun scanEnabledSources(
        pageSize: Int = DEFAULT_PAGE_SIZE,
        forceFullRescan: Boolean = false,
        onProgress: (MusicScanProgress) -> Unit = {},
        owner: AccountStamp? = null,
    ): MusicBatchScanResult {
        val stamp = resolveOwner(owner)
        val snap = store.snapshotIfCurrent(stamp)
            ?: return MusicBatchScanResult(emptyList(), emptyList(), abortedByProfileSwitch = true)
        val enabledSources = snap.sources.filter { it.enabled }
        val results = ArrayList<MusicSourceScanResult>(enabledSources.size)
        var collected = emptyList<DiscoveredMusicTrack>()
        var switched = false

        for (source in enabledSources) {
            currentCoroutineContext().ensureActive()
            if (stamp != Accounts.stamp) {
                switched = true
                break
            }
            val res = scanSource(
                key = source.key,
                pageSize = pageSize,
                forceFullRescan = forceFullRescan,
                onProgress = onProgress,
                owner = stamp,
            )
            if (res == null) {
                switched = true
                break
            }
            results += res
            collected = AudioClassification.deduplicateTracks(collected, res.tracks)
        }

        return MusicBatchScanResult(
            tracks = collected,
            sourceResults = results,
            abortedByProfileSwitch = switched,
        )
    }

    /**
     * Inspects a single manually added Telegram message `(chatId, messageId)`.
     * Only records the anchor in [MusicSourcesStore] when it resolves to valid music.
     */
    suspend fun addManualTrack(
        chatId: Long,
        messageId: Long,
        owner: AccountStamp? = null,
    ): MusicMessageResolution {
        val stamp = resolveOwner(owner)
        if (stamp != Accounts.stamp) {
            return MusicMessageResolution.Unreachable(message = ERROR_PROFILE_SWITCHED)
        }
        return when (val fetched = gateway.getMessage(stamp, chatId, messageId)) {
            is MusicMessageFetch.Failed -> MusicMapper.classifyLookupFailure(fetched.code, fetched.message)
            is MusicMessageFetch.Found -> {
                val track = MusicMapper.fromMessage(
                    message = fetched.message,
                    chatProtected = fetched.chatProtected,
                    profileFolder = stamp.folder,
                    manual = true,
                ) ?: return MusicMessageResolution.NotMusic

                if (stamp != Accounts.stamp) {
                    return MusicMessageResolution.Unreachable(message = ERROR_PROFILE_SWITCHED)
                }
                store.addManualTrack(track.stableId, stamp)
                MusicMessageResolution.Available(track)
            }
        }
    }

    suspend fun removeManualTrack(id: MusicMessageId, owner: AccountStamp? = null): Boolean =
        store.removeManualTrack(id, owner)

    /**
     * Resolves all manually added message anchors for the active profile.
     * Prunes anchors that Telegram reports as permanently gone or edited to non-music, while
     * preserving anchors during transient offline/network errors.
     */
    suspend fun scanManualTracks(owner: AccountStamp? = null): List<DiscoveredMusicTrack> {
        val stamp = resolveOwner(owner)
        val snap = store.snapshotIfCurrent(stamp) ?: return emptyList()
        if (snap.manualTracks.isEmpty()) return emptyList()

        val resolved = ArrayList<DiscoveredMusicTrack>(snap.manualTracks.size)
        for (id in snap.manualTracks) {
            currentCoroutineContext().ensureActive()
            if (stamp != Accounts.stamp) break
            when (val fetched = gateway.getMessage(stamp, id.chatId, id.messageId)) {
                is MusicMessageFetch.Failed -> {
                    val outcome = MusicMapper.classifyLookupFailure(fetched.code, fetched.message)
                    if (outcome is MusicMessageResolution.Gone) {
                        store.removeManualTrack(id, stamp)
                    }
                }
                is MusicMessageFetch.Found -> {
                    val track = MusicMapper.fromMessage(
                        message = fetched.message,
                        chatProtected = fetched.chatProtected,
                        profileFolder = stamp.folder,
                        manual = true,
                    )
                    if (track == null) {
                        store.removeManualTrack(id, stamp)
                    } else {
                        resolved += track
                    }
                }
            }
        }
        return AudioClassification.deduplicateTracks(emptyList(), resolved)
    }

    /** Merges source-discovered tracks and manual tracks deduplicated by stable `(chatId, messageId)`. */
    fun deduplicate(
        existing: List<DiscoveredMusicTrack>,
        incoming: List<DiscoveredMusicTrack>,
    ): List<DiscoveredMusicTrack> = AudioClassification.deduplicateTracks(existing, incoming)

    /**
     * Browses one page of audio/music candidates inside [chatId] (optionally scoped to [topicId])
     * so users can pick individual songs without adding the chat to auto-scan sources.
     */
    suspend fun peekChatAudioPage(
        chatId: Long,
        topicId: Int = 0,
        audioFromMessageId: Long = 0L,
        documentFromMessageId: Long = 0L,
        pageSize: Int = DEFAULT_PAGE_SIZE,
        query: String = "",
        owner: AccountStamp? = null,
    ): MusicChatAudioPage = withContext(Dispatchers.IO) {
        val stamp = resolveOwner(owner)
        if (stamp != Accounts.stamp) {
            return@withContext MusicChatAudioPage(emptyList(), unavailableReason = MusicSourceUnavailableReason.OfflineOrTimeout)
        }
        val chatProtected = when (val access = gateway.inspectChat(stamp, chatId)) {
            is MusicChatAccess.Accessible -> access.hasProtectedContent
            is MusicChatAccess.Failed -> {
                return@withContext MusicChatAudioPage(
                    tracks = emptyList(),
                    unavailableReason = MusicMapper.classifySourceError(access.code, access.message),
                )
            }
        }
        val safePageSize = pageSize.coerceIn(1, MAX_PAGE_SIZE)
        val cleanQuery = query.trim()

        suspend fun fetchSingle(
            filter: MusicSearchFilter,
            cursor: Long,
            searchText: String,
        ): Pair<List<DiscoveredMusicTrack>, Long>? {
            if (cursor < 0L) return emptyList<DiscoveredMusicTrack>() to -1L
            return when (
                val batch = if (searchText.isNotEmpty()) {
                    gateway.searchMessagesWithQuery(stamp, chatId, topicId, filter, searchText, cursor, safePageSize)
                } else {
                    gateway.searchMessages(stamp, chatId, topicId, filter, cursor, safePageSize)
                }
            ) {
                is MusicSearchBatch.Failed -> null
                is MusicSearchBatch.Ok -> {
                    val screened = MusicMapper.screen(
                        messages = batch.messages,
                        chatProtected = chatProtected,
                        profileFolder = stamp.folder,
                        manual = true,
                    )
                    val stuck = batch.nextFromMessageId != 0L && batch.nextFromMessageId == cursor && cursor != 0L
                    val nextCursor = if (batch.nextFromMessageId <= 0L || stuck) -1L else batch.nextFromMessageId
                    screened.tracks to nextCursor
                }
            }
        }

        var nextAudio = audioFromMessageId
        var nextDoc = documentFromMessageId
        var anyAudioSucceeded = false
        var anyDocSucceeded = false
        val collected = ArrayList<DiscoveredMusicTrack>(safePageSize)
        val seenIds = HashSet<MusicMessageId>()

        for (hop in 0 until MAX_PEEK_EMPTY_HOPS) {
            currentCoroutineContext().ensureActive()
            if (stamp != Accounts.stamp) {
                return@withContext MusicChatAudioPage(emptyList(), unavailableReason = MusicSourceUnavailableReason.OfflineOrTimeout)
            }
            val audioRes = if (nextAudio >= 0L) fetchSingle(MusicSearchFilter.Audio, nextAudio, cleanQuery) else null
            val docRes = if (nextDoc >= 0L) fetchSingle(MusicSearchFilter.Document, nextDoc, cleanQuery) else null
            if (audioRes == null && docRes == null && hop == 0) {
                return@withContext MusicChatAudioPage(
                    tracks = emptyList(),
                    unavailableReason = MusicSourceUnavailableReason.OfflineOrTimeout,
                )
            }
            if (audioRes != null) {
                anyAudioSucceeded = true
                nextAudio = audioRes.second
                for (t in audioRes.first) {
                    if (seenIds.add(t.stableId)) collected += t
                }
            } else {
                nextAudio = -1L
            }
            if (docRes != null) {
                anyDocSucceeded = true
                nextDoc = docRes.second
                for (t in docRes.first) {
                    if (seenIds.add(t.stableId)) collected += t
                }
            } else {
                nextDoc = -1L
            }
            if (collected.isNotEmpty() || (nextAudio < 0L && nextDoc < 0L)) break
        }

        // Fallback when Telegram text search misses ID3 performer/title tags on first query page.
        if (cleanQuery.isNotEmpty() && collected.isEmpty() && audioFromMessageId == 0L && documentFromMessageId == 0L) {
            var scanAudioCursor = 0L
            var scanDocCursor = 0L
            for (hop in 0 until MAX_PEEK_QUERY_FALLBACK_PAGES) {
                currentCoroutineContext().ensureActive()
                if (stamp != Accounts.stamp) break
                val rawAudio = if (scanAudioCursor >= 0L) fetchSingle(MusicSearchFilter.Audio, scanAudioCursor, "") else null
                val rawDoc = if (scanDocCursor >= 0L && collected.isEmpty()) {
                    fetchSingle(MusicSearchFilter.Document, scanDocCursor, "")
                } else {
                    null
                }
                scanAudioCursor = rawAudio?.second ?: -1L
                scanDocCursor = rawDoc?.second ?: -1L
                val batchTracks = rawAudio?.first.orEmpty() + rawDoc?.first.orEmpty()
                for (t in batchTracks) {
                    val matches = MusicMetadataNormalizer.matchesSearchQuery(
                        cleanQuery,
                        t.title,
                        t.artist,
                        t.fileName,
                        t.caption,
                    )
                    if (matches && seenIds.add(t.stableId)) collected += t
                }
                if ((scanAudioCursor < 0L && scanDocCursor < 0L) || collected.size >= safePageSize) break
            }
            nextAudio = scanAudioCursor
            nextDoc = scanDocCursor
        }

        if (!anyAudioSucceeded && !anyDocSucceeded && collected.isEmpty()) {
            return@withContext MusicChatAudioPage(
                tracks = emptyList(),
                unavailableReason = MusicSourceUnavailableReason.OfflineOrTimeout,
            )
        }
        MusicChatAudioPage(
            tracks = collected.sortedByDescending { it.messageId },
            nextAudioMessageId = nextAudio,
            nextDocumentMessageId = nextDoc,
        )
    }

    /**
     * Always resolves the current ephemeral TDLib `fileId` from the canonical `(chatId, messageId)`
     * via `td.getMessage`, then verifies file availability via `td.getFile` without starting
     * a download.
     */
    suspend fun resolveCurrentFileId(
        id: MusicMessageId,
        manual: Boolean = false,
        owner: AccountStamp? = null,
    ): MusicFileResolution {
        val stamp = resolveOwner(owner)
        if (stamp != Accounts.stamp) {
            return MusicFileResolution.Unreachable(message = ERROR_PROFILE_SWITCHED)
        }
        val fetched = gateway.getMessage(stamp, id.chatId, id.messageId)
        val found = when (fetched) {
            is MusicMessageFetch.Failed -> return when (val lookup = MusicMapper.classifyLookupFailure(fetched.code, fetched.message)) {
                is MusicMessageResolution.Gone -> MusicFileResolution.Gone(lookup.reason)
                is MusicMessageResolution.Unreachable -> MusicFileResolution.Unreachable(lookup.code, lookup.message)
                MusicMessageResolution.NotMusic -> MusicFileResolution.NotMusic
                is MusicMessageResolution.Available -> MusicFileResolution.NotMusic
            }
            is MusicMessageFetch.Found -> fetched
        }

        val track = MusicMapper.fromMessage(
            message = found.message,
            chatProtected = found.chatProtected,
            profileFolder = stamp.folder,
            manual = manual,
        ) ?: return MusicFileResolution.NotMusic

        if (stamp != Accounts.stamp) {
            return MusicFileResolution.Unreachable(message = ERROR_PROFILE_SWITCHED)
        }

        return when (val fileRes = gateway.getFile(stamp, track.fileId)) {
            is MusicFileFetch.Ok -> {
                val file = fileRes.file
                if (file.id <= 0) {
                    MusicFileResolution.Gone(GoneReason.Deleted)
                } else {
                    MusicFileResolution.Ready(
                        track = track.copy(fileId = file.id),
                        fileId = file.id,
                        sizeBytes = MediaText.fileSize(file.size, file.expectedSize),
                        localPath = file.local.path.takeIf { it.isNotBlank() },
                        isDownloadingCompleted = file.local.isDownloadingCompleted,
                    )
                }
            }
            is MusicFileFetch.Failed -> {
                val msgOutcome = MusicMapper.classifyLookupFailure(fileRes.code, fileRes.message)
                if (msgOutcome is MusicMessageResolution.Gone || fileRes.code == 400 || fileRes.code == 404) {
                    MusicFileResolution.Gone(GoneReason.Deleted)
                } else {
                    MusicFileResolution.Unreachable(fileRes.code, fileRes.message)
                }
            }
        }
    }

    private suspend fun runBackfillScan(
        stamp: AccountStamp,
        source: MusicSourceSpec,
        initialCursor: MusicSourceScanCursor,
        pageSize: Int,
        maxPages: Int,
        waitOnFloodWait: Boolean = false,
        pageDelayMs: Long = 0L,
        chunkPages: Int = 0,
        onChunk: suspend (List<DiscoveredMusicTrack>, MusicSourceScanCursor) -> Unit = { _, _ -> },
        onProgress: (MusicScanProgress) -> Unit,
    ): MusicSourceScanResult? {
        var cursor = initialCursor
        val streamChunks = chunkPages > 0
        val collectedById = LinkedHashMap<MusicMessageId, DiscoveredMusicTrack>()
        val chunkBuffer = LinkedHashMap<MusicMessageId, DiscoveredMusicTrack>()
        var discoveredTotalInRun = 0
        var totalDropped = 0
        var pages = 0
        var emptyHops = 0
        var dirtyCursor = false

        if (cursor.allDone) {
            onProgress(
                MusicScanProgress(
                    sourceKey = source.key,
                    pagesScanned = 0,
                    discoveredInRun = 0,
                    totalDiscovered = cursor.discoveredCount,
                    done = true,
                    unavailableReason = null,
                ),
            )
            return MusicSourceScanResult(source, emptyList(), cursor, dropped = 0, completed = true)
        }

        while (!cursor.allDone && pages < maxPages) {
            currentCoroutineContext().ensureActive()
            if (stamp != Accounts.stamp) return null

            if (pageDelayMs > 0L && pages >= 3) {
                kotlinx.coroutines.delay(pageDelayMs)
            }

            val shouldFlushNow = ((pages + 1) % CURSOR_PERSIST_INTERVAL == 0) || (pages + 1 >= maxPages)
            val page = stepBackfillPage(
                stamp = stamp,
                source = source,
                cursor = cursor,
                pageSize = pageSize,
                persistCursor = shouldFlushNow,
                waitOnFloodWait = waitOnFloodWait,
            )
            if (stamp != Accounts.stamp) return null

            pages++
            cursor = page.nextCursor
            dirtyCursor = !shouldFlushNow && !page.done && page.unavailableReason == null
            totalDropped += page.dropped
            for (track in page.tracks) {
                if (streamChunks) {
                    val prev = chunkBuffer[track.stableId]
                    if (prev == null) discoveredTotalInRun++
                    chunkBuffer[track.stableId] = if (prev == null) track else track.copy(manual = prev.manual || track.manual)
                } else {
                    val prev = collectedById[track.stableId]
                    collectedById[track.stableId] = if (prev == null) track else track.copy(manual = prev.manual || track.manual)
                }
            }

            if (streamChunks && pages % chunkPages == 0 && chunkBuffer.isNotEmpty()) {
                store.updateCursor(source.key, cursor, stamp)
                dirtyCursor = false
                onChunk(chunkBuffer.values.toList(), cursor)
                chunkBuffer.clear()
            } else if ((page.done || page.unavailableReason != null) && !shouldFlushNow) {
                store.updateCursor(source.key, cursor, stamp)
                dirtyCursor = false
            }

            onProgress(
                MusicScanProgress(
                    sourceKey = source.key,
                    pagesScanned = pages,
                    discoveredInRun = if (streamChunks) discoveredTotalInRun else collectedById.size,
                    totalDiscovered = cursor.discoveredCount,
                    done = page.done || page.unavailableReason != null,
                    unavailableReason = page.unavailableReason,
                ),
            )

            if (page.unavailableReason != null) break
            if (page.tracks.isEmpty() && page.dropped == 0) {
                emptyHops++
                if (emptyHops >= MAX_EMPTY_HOPS) break
            } else {
                emptyHops = 0
            }
        }

        if (dirtyCursor && stamp == Accounts.stamp) {
            store.updateCursor(source.key, cursor, stamp)
        }
        if (streamChunks && chunkBuffer.isNotEmpty() && stamp == Accounts.stamp) {
            onChunk(chunkBuffer.values.toList(), cursor)
            chunkBuffer.clear()
        }

        return MusicSourceScanResult(
            source = source,
            tracks = collectedById.values.toList(),
            cursor = cursor,
            dropped = totalDropped,
            completed = cursor.allDone && cursor.unavailableReason == null,
            unavailableReason = cursor.unavailableReason,
        )
    }

    private suspend fun runIncrementalScan(
        stamp: AccountStamp,
        source: MusicSourceSpec,
        baseline: MusicSourceScanCursor,
        pageSize: Int,
        maxPages: Int,
        waitOnFloodWait: Boolean = false,
        pageDelayMs: Long = 0L,
        chunkPages: Int = 0,
        onChunk: suspend (List<DiscoveredMusicTrack>, MusicSourceScanCursor) -> Unit = { _, _ -> },
        onProgress: (MusicScanProgress) -> Unit,
    ): MusicSourceScanResult? {
        val watermarkId = baseline.newestSeenMessageId
        var working = MusicSourceScanCursor(
            audioCursor = 0L,
            documentCursor = 0L,
            audioDone = false,
            documentDone = false,
            newestSeenMessageId = watermarkId,
            oldestScannedMessageId = baseline.oldestScannedMessageId,
            discoveredCount = baseline.discoveredCount,
            lastScannedAtMs = baseline.lastScannedAtMs,
            unavailableReason = null,
        )

        val streamChunks = chunkPages > 0
        val collectedById = LinkedHashMap<MusicMessageId, DiscoveredMusicTrack>()
        val chunkBuffer = LinkedHashMap<MusicMessageId, DiscoveredMusicTrack>()
        var discoveredTotalInRun = 0
        var totalDropped = 0
        var pages = 0
        var emptyHops = 0
        var lastError: MusicSourceUnavailableReason? = null

        while (!working.allDone && pages < maxPages) {
            currentCoroutineContext().ensureActive()
            if (stamp != Accounts.stamp) return null

            if (pageDelayMs > 0L && pages >= 3) {
                kotlinx.coroutines.delay(pageDelayMs)
            }

            val page = stepBackfillPage(
                stamp = stamp,
                source = source,
                cursor = working,
                pageSize = pageSize,
                persistCursor = false,
                watermarkId = watermarkId,
                waitOnFloodWait = waitOnFloodWait,
            )
            if (stamp != Accounts.stamp) return null

            pages++
            working = page.nextCursor
            totalDropped += page.dropped
            for (track in page.tracks) {
                if (streamChunks) {
                    val prev = chunkBuffer[track.stableId]
                    if (prev == null) discoveredTotalInRun++
                    chunkBuffer[track.stableId] = if (prev == null) track else track.copy(manual = prev.manual || track.manual)
                } else {
                    val prev = collectedById[track.stableId]
                    collectedById[track.stableId] = if (prev == null) track else track.copy(manual = prev.manual || track.manual)
                }
            }
            lastError = page.unavailableReason

            if (streamChunks && pages % chunkPages == 0 && chunkBuffer.isNotEmpty()) {
                onChunk(chunkBuffer.values.toList(), working)
                chunkBuffer.clear()
            }

            onProgress(
                MusicScanProgress(
                    sourceKey = source.key,
                    pagesScanned = pages,
                    discoveredInRun = if (streamChunks) discoveredTotalInRun else collectedById.size,
                    totalDiscovered = working.discoveredCount,
                    done = working.allDone || lastError != null,
                    unavailableReason = lastError,
                ),
            )

            if (lastError != null) break
            if (page.tracks.isEmpty() && page.dropped == 0) {
                emptyHops++
                if (emptyHops >= MAX_EMPTY_HOPS) break
            } else {
                emptyHops = 0
            }
        }

        if (streamChunks && chunkBuffer.isNotEmpty() && stamp == Accounts.stamp) {
            onChunk(chunkBuffer.values.toList(), working)
            chunkBuffer.clear()
        }

        // Preserve backfill completion while advancing newestSeenMessageId when caught up.
        val addedCount = if (streamChunks) discoveredTotalInRun else collectedById.size
        val finalized = baseline.copy(
            newestSeenMessageId = maxOf(baseline.newestSeenMessageId, working.newestSeenMessageId),
            discoveredCount = if (lastError == null) baseline.discoveredCount + addedCount else baseline.discoveredCount,
            lastScannedAtMs = clockMs(),
            unavailableReason = lastError,
        )
        if (!store.updateCursor(source.key, finalized, stamp)) return null

        return MusicSourceScanResult(
            source = source,
            tracks = collectedById.values.toList(),
            cursor = finalized,
            dropped = totalDropped,
            completed = lastError == null,
            unavailableReason = lastError,
        )
    }

    private suspend fun stepBackfillPage(
        stamp: AccountStamp,
        source: MusicSourceSpec,
        cursor: MusicSourceScanCursor,
        pageSize: Int,
        persistCursor: Boolean,
        watermarkId: Long = 0L,
        waitOnFloodWait: Boolean = false,
    ): MusicScanPageResult {
        val chatProtected = when (val access = gateway.inspectChat(stamp, source.chatId)) {
            is MusicChatAccess.Accessible -> access.hasProtectedContent
            is MusicChatAccess.Failed -> {
                val reason = MusicMapper.classifySourceError(access.code, access.message)
                val failedCursor = cursor.copy(
                    lastScannedAtMs = clockMs(),
                    unavailableReason = reason,
                )
                if (persistCursor) store.updateCursor(source.key, failedCursor, stamp)
                return MusicScanPageResult(
                    tracks = emptyList(),
                    nextCursor = failedCursor,
                    done = false,
                    unavailableReason = reason,
                )
            }
        }

        val (audioStep, docStep) = coroutineScope {
            val a = if (!cursor.audioDone) {
                async {
                    fetchFilterStepWithFloodRetry(
                        stamp = stamp,
                        chatId = source.chatId,
                        topicId = source.topicId,
                        filter = MusicSearchFilter.Audio,
                        fromMessageId = cursor.audioCursor,
                        limit = pageSize,
                        chatProtected = chatProtected,
                        watermarkId = watermarkId,
                        waitOnFloodWait = waitOnFloodWait,
                    )
                }
            } else {
                null
            }
            val d = if (!cursor.documentDone) {
                async {
                    fetchFilterStepWithFloodRetry(
                        stamp = stamp,
                        chatId = source.chatId,
                        topicId = source.topicId,
                        filter = MusicSearchFilter.Document,
                        fromMessageId = cursor.documentCursor,
                        limit = pageSize,
                        chatProtected = chatProtected,
                        watermarkId = watermarkId,
                        waitOnFloodWait = waitOnFloodWait,
                    )
                }
            } else {
                null
            }
            a?.await() to d?.await()
        }

        if (stamp != Accounts.stamp) {
            return MusicScanPageResult(emptyList(), cursor, done = true)
        }

        val activeSteps = listOfNotNull(audioStep, docStep)
        val errors = activeSteps.mapNotNull { it.errorReason }
        if (activeSteps.isNotEmpty() && errors.size == activeSteps.size) {
            val primaryError = errors.first()
            val failedCursor = cursor.copy(
                lastScannedAtMs = clockMs(),
                unavailableReason = primaryError,
            )
            if (persistCursor) store.updateCursor(source.key, failedCursor, stamp)
            return MusicScanPageResult(
                tracks = emptyList(),
                nextCursor = failedCursor,
                done = false,
                unavailableReason = primaryError,
            )
        }

        val nextAudioCursor = if (audioStep != null && audioStep.errorReason == null) {
            audioStep.nextFromMessageId
        } else {
            cursor.audioCursor
        }
        val nextDocCursor = if (docStep != null && docStep.errorReason == null) {
            docStep.nextFromMessageId
        } else {
            cursor.documentCursor
        }
        val nextAudioDone = cursor.audioDone || (audioStep != null && audioStep.errorReason == null && audioStep.done)
        val nextDocDone = cursor.documentDone || (docStep != null && docStep.errorReason == null && docStep.done)

        val merged = AudioClassification.deduplicateTracks(
            existing = audioStep?.tracks.orEmpty(),
            incoming = docStep?.tracks.orEmpty(),
        ).sortedByDescending { it.messageId }

        val maxSeen = listOfNotNull(
            cursor.newestSeenMessageId.takeIf { it > 0L },
            audioStep?.highestMessageId?.takeIf { it > 0L },
            docStep?.highestMessageId?.takeIf { it > 0L },
        ).maxOrNull() ?: cursor.newestSeenMessageId

        val minScanned = listOfNotNull(
            cursor.oldestScannedMessageId.takeIf { it > 0L },
            audioStep?.lowestMessageId?.takeIf { it > 0L },
            docStep?.lowestMessageId?.takeIf { it > 0L },
        ).minOrNull() ?: cursor.oldestScannedMessageId

        val nextCursor = cursor.copy(
            audioCursor = nextAudioCursor,
            documentCursor = nextDocCursor,
            audioDone = nextAudioDone,
            documentDone = nextDocDone,
            newestSeenMessageId = maxSeen,
            oldestScannedMessageId = minScanned,
            discoveredCount = cursor.discoveredCount + merged.size,
            lastScannedAtMs = clockMs(),
            unavailableReason = errors.firstOrNull(),
        )

        if (persistCursor) {
            store.updateCursor(source.key, nextCursor, stamp)
        }

        val dropped = (audioStep?.dropped ?: 0) + (docStep?.dropped ?: 0)
        return MusicScanPageResult(
            tracks = merged,
            nextCursor = nextCursor,
            done = nextCursor.allDone,
            dropped = dropped,
            unavailableReason = nextCursor.unavailableReason,
        )
    }

    private suspend fun fetchFilterStepWithFloodRetry(
        stamp: AccountStamp,
        chatId: Long,
        topicId: Int,
        filter: MusicSearchFilter,
        fromMessageId: Long,
        limit: Int,
        chatProtected: Boolean,
        watermarkId: Long,
        waitOnFloodWait: Boolean,
    ): FilterStepResult {
        var attempt = 0
        while (true) {
            currentCoroutineContext().ensureActive()
            if (stamp != Accounts.stamp) {
                return FilterStepResult(nextFromMessageId = fromMessageId, done = true)
            }
            when (val batch = gateway.searchMessages(stamp, chatId, topicId, filter, fromMessageId, limit)) {
                is MusicSearchBatch.Failed -> {
                    val reason = MusicMapper.classifySourceError(batch.code, batch.message)
                    if (waitOnFloodWait && reason == MusicSourceUnavailableReason.FloodWait && attempt < MAX_FLOOD_WAIT_RETRIES) {
                        attempt++
                        val waitMs = parseFloodWaitDelayMs(batch.message)
                        kotlinx.coroutines.delay(waitMs)
                        continue
                    }
                    return FilterStepResult(
                        nextFromMessageId = fromMessageId,
                        done = false,
                        errorReason = reason,
                    )
                }
                is MusicSearchBatch.Ok -> {
                    val raw = batch.messages
                    val highestRaw = raw.maxOfOrNull { it.id } ?: 0L
                    val lowestRaw = raw.minOfOrNull { it.id } ?: 0L
                    val reachedWatermark = watermarkId > 0L && raw.any { it.id <= watermarkId }
                    val filteredMessages = if (watermarkId > 0L) raw.filter { it.id > watermarkId } else raw
                    val screened = MusicMapper.screen(
                        messages = filteredMessages,
                        chatProtected = chatProtected,
                        profileFolder = stamp.folder,
                        manual = false,
                    )
                    val stuckCursor = batch.nextFromMessageId != 0L && batch.nextFromMessageId == fromMessageId && fromMessageId != 0L
                    val isDone = batch.nextFromMessageId <= 0L || stuckCursor || reachedWatermark
                    return FilterStepResult(
                        tracks = screened.tracks,
                        dropped = screened.dropped,
                        nextFromMessageId = if (isDone) 0L else batch.nextFromMessageId,
                        done = isDone,
                        highestMessageId = highestRaw,
                        lowestMessageId = lowestRaw,
                    )
                }
            }
        }
    }

    private fun parseFloodWaitDelayMs(message: String?): Long {
        val sec = FLOOD_WAIT_SECONDS.find(message.orEmpty())?.groupValues?.getOrNull(1)?.toLongOrNull()
        val ms = if (sec != null && sec > 0L) (sec + 1L) * 1_000L else DEFAULT_FLOOD_WAIT_DELAY_MS
        return ms.coerceIn(2_000L, MAX_FLOOD_WAIT_DELAY_MS)
    }

    private suspend fun resolveOwner(explicit: AccountStamp?): AccountStamp =
        explicit ?: currentCoroutineContext()[AccountOwner]?.stamp ?: Accounts.stamp

    private fun lockFor(key: MusicSourceKey): Mutex =
        sourceLocks.computeIfAbsent(key) { Mutex() }

    private data class FilterStepResult(
        val tracks: List<DiscoveredMusicTrack> = emptyList(),
        val dropped: Int = 0,
        val nextFromMessageId: Long = 0L,
        val done: Boolean = false,
        val highestMessageId: Long = 0L,
        val lowestMessageId: Long = 0L,
        val errorReason: MusicSourceUnavailableReason? = null,
    )

    companion object {
        const val DEFAULT_PAGE_SIZE = 50
        const val MAX_PAGE_SIZE = 100
        const val MAX_PAGES_PER_RUN = 2_000
        private const val CURSOR_PERSIST_INTERVAL = 10
        private const val MAX_EMPTY_HOPS = 50
        private const val MAX_PEEK_EMPTY_HOPS = 5
        private const val MAX_PEEK_QUERY_FALLBACK_PAGES = 4
        private const val MAX_FLOOD_WAIT_RETRIES = 6
        private const val DEFAULT_FLOOD_WAIT_DELAY_MS = 5_000L
        private const val MAX_FLOOD_WAIT_DELAY_MS = 60_000L
        private val FLOOD_WAIT_SECONDS = Regex("""retry after\s+(\d+)""", RegexOption.IGNORE_CASE)
        private const val ERROR_PROFILE_SWITCHED = "Profile changed" // i18n-ok: internal status
    }
}
