package com.lumiere.app.music

import androidx.compose.runtime.Immutable
import com.lumiere.app.data.ChatKind
import com.lumiere.app.data.GoneReason

/**
 * Stable identity for a Telegram music message across sessions and TDLib database rebuilds.
 * TDLib `fileId`s are session-local and ephemeral; `(chatId, messageId)` is canonical.
 */
@Immutable
data class MusicMessageId(
    val chatId: Long,
    val messageId: Long,
) {
    val storageKey: String get() = "$chatId:$messageId"
}

/** Unique selector key for a selected Telegram source chat (or specific forum topic). */
@Immutable
data class MusicSourceKey(
    val chatId: Long,
    val topicId: Int = 0,
) {
    val storageKey: String get() = "$chatId:$topicId"
}

/** How the audio item was attached to the Telegram message. */
enum class MusicSourceKind {
    /** Native Telegram `MessageAudio` attachment carrying duration and optional music tags. */
    TelegramAudio,

    /** Plain `MessageDocument` carrying a verified music audio container/MIME. */
    AudioDocument,
}

/**
 * A Telegram chat, channel, group, or forum topic explicitly chosen by the user as a Music source.
 * Sources are stored independently per Telegram profile (`AccountStamp.folder`).
 */
@Immutable
data class MusicSourceSpec(
    val chatId: Long,
    val title: String,
    val kind: ChatKind = ChatKind.Channel,
    val topicId: Int = 0,
    val topicName: String? = null,
    val enabled: Boolean = true,
    val addedAtMs: Long = 0L,
) {
    val key: MusicSourceKey get() = MusicSourceKey(chatId, topicId)
}

/** Lightweight forum topic summary specifically checked for music/audio availability. */
@Immutable
data class MusicTopicSummary(
    val id: Int,
    val name: String,
    val isPinned: Boolean = false,
    val isClosed: Boolean = false,
    val hasAudioOrFiles: Boolean = true,
)

/** Why a source chat or topic could not be scanned on the last pass. */
enum class MusicSourceUnavailableReason {
    /** Chat no longer exists or was deleted. */
    ChatGone,

    /** Account was removed, left, or lacks access (`CHANNEL_PRIVATE`, `CHAT_FORBIDDEN`). */
    ChatClosed,

    /** Forum topic was deleted or is invalid. */
    TopicGone,

    /** Offline, timeout, or transient server/TDLib error. */
    OfflineOrTimeout,

    /** Telegram asked the client to wait (`FLOOD_WAIT`). */
    FloodWait,
}

/**
 * Resumable and incremental pagination state for one selected [MusicSourceKey].
 *
 * `audioCursor` and `documentCursor` paginate backward (`fromMessageId`) during initial backfill;
 * `newestSeenMessageId` stops incremental rescans early once caught up to previously seen posts.
 */
@Immutable
data class MusicSourceScanCursor(
    val audioCursor: Long = 0L,
    val documentCursor: Long = 0L,
    val audioDone: Boolean = false,
    val documentDone: Boolean = false,
    val newestSeenMessageId: Long = 0L,
    val oldestScannedMessageId: Long = 0L,
    val discoveredCount: Int = 0,
    val lastScannedAtMs: Long = 0L,
    val unavailableReason: MusicSourceUnavailableReason? = null,
) {
    val allDone: Boolean get() = audioDone && documentDone
}

/** Progress emitted while scanning one selected Telegram music source. */
@Immutable
data class MusicScanProgress(
    val sourceKey: MusicSourceKey,
    val pagesScanned: Int,
    val discoveredInRun: Int,
    val totalDiscovered: Int,
    val done: Boolean,
    val unavailableReason: MusicSourceUnavailableReason? = null,
)

/** One page result produced by scanning a single [MusicSourceSpec]. */
data class MusicScanPageResult(
    val tracks: List<DiscoveredMusicTrack>,
    val nextCursor: MusicSourceScanCursor,
    val done: Boolean,
    val dropped: Int = 0,
    val unavailableReason: MusicSourceUnavailableReason? = null,
)

/**
 * A discovered Telegram music message ready for future Phase 3 library indexing, Phase 4/5
 * artwork/lyrics enrichment, and Phase 7 fileId resolution & streaming.
 *
 * Equality covers all fields including [miniThumbnail] content bytes.
 */
@Immutable
data class DiscoveredMusicTrack(
    val chatId: Long,
    val messageId: Long,
    val topicId: Int = 0,
    val albumId: Long = 0L,
    val profileFolder: String? = null,
    /** Ephemeral session fileId; refresh via [MusicDiscoveryRepository.resolveCurrentFileId]. */
    val fileId: Int,
    val title: String,
    val artist: String = "",
    val fileName: String = "",
    val mimeType: String = "",
    val format: String = "",
    val durationSec: Int = 0,
    val sizeBytes: Long = 0L,
    val date: Int = 0,
    val thumbnailFileId: Int = 0,
    val miniThumbnail: ByteArray? = null,
    val caption: String = "",
    val sourceKind: MusicSourceKind = MusicSourceKind.TelegramAudio,
    val canBeSaved: Boolean = true,
    val manual: Boolean = false,
    val rawTitle: String = "",
    val rawPerformer: String = "",
    val rawAlbum: String = "",
) {
    val stableId: MusicMessageId get() = MusicMessageId(chatId, messageId)

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is DiscoveredMusicTrack) return false
        return chatId == other.chatId &&
            messageId == other.messageId &&
            topicId == other.topicId &&
            albumId == other.albumId &&
            profileFolder == other.profileFolder &&
            fileId == other.fileId &&
            title == other.title &&
            artist == other.artist &&
            fileName == other.fileName &&
            mimeType == other.mimeType &&
            format == other.format &&
            durationSec == other.durationSec &&
            sizeBytes == other.sizeBytes &&
            date == other.date &&
            thumbnailFileId == other.thumbnailFileId &&
            miniThumbnail.contentEquals(other.miniThumbnail) &&
            caption == other.caption &&
            sourceKind == other.sourceKind &&
            canBeSaved == other.canBeSaved &&
            manual == other.manual &&
            rawTitle == other.rawTitle &&
            rawPerformer == other.rawPerformer &&
            rawAlbum == other.rawAlbum
    }

    override fun hashCode(): Int {
        var result = chatId.hashCode()
        result = 31 * result + messageId.hashCode()
        result = 31 * result + topicId
        result = 31 * result + albumId.hashCode()
        result = 31 * result + (profileFolder?.hashCode() ?: 0)
        result = 31 * result + fileId
        result = 31 * result + title.hashCode()
        result = 31 * result + artist.hashCode()
        result = 31 * result + fileName.hashCode()
        result = 31 * result + mimeType.hashCode()
        result = 31 * result + format.hashCode()
        result = 31 * result + durationSec
        result = 31 * result + sizeBytes.hashCode()
        result = 31 * result + date
        result = 31 * result + thumbnailFileId
        result = 31 * result + (miniThumbnail?.contentHashCode() ?: 0)
        result = 31 * result + caption.hashCode()
        result = 31 * result + sourceKind.hashCode()
        result = 31 * result + canBeSaved.hashCode()
        result = 31 * result + manual.hashCode()
        result = 31 * result + rawTitle.hashCode()
        result = 31 * result + rawPerformer.hashCode()
        result = 31 * result + rawAlbum.hashCode()
        return result
    }
}

/** Result of inspecting a single `(chatId, messageId)` via `td.getMessage`. */
sealed interface MusicMessageResolution {
    data class Available(val track: DiscoveredMusicTrack) : MusicMessageResolution
    data object NotMusic : MusicMessageResolution
    data class Gone(val reason: GoneReason) : MusicMessageResolution
    data class Unreachable(val code: Int = 0, val message: String? = null) : MusicMessageResolution
}

/** Result of resolving the live TDLib `fileId` and local status for a stored track identity. */
sealed interface MusicFileResolution {
    data class Ready(
        val track: DiscoveredMusicTrack,
        val fileId: Int,
        val sizeBytes: Long,
        val localPath: String?,
        val isDownloadingCompleted: Boolean,
    ) : MusicFileResolution

    data object NotMusic : MusicFileResolution
    data class Gone(val reason: GoneReason) : MusicFileResolution
    data class Unreachable(val code: Int = 0, val message: String? = null) : MusicFileResolution
}

/** Aggregate result for scanning one selected music source. */
data class MusicSourceScanResult(
    val source: MusicSourceSpec,
    val tracks: List<DiscoveredMusicTrack>,
    val cursor: MusicSourceScanCursor,
    val dropped: Int = 0,
    val completed: Boolean = cursor.allDone,
    val unavailableReason: MusicSourceUnavailableReason? = cursor.unavailableReason,
)

/** Aggregate result across all enabled music sources for the active profile. */
data class MusicBatchScanResult(
    val tracks: List<DiscoveredMusicTrack>,
    val sourceResults: List<MusicSourceScanResult>,
    val abortedByProfileSwitch: Boolean = false,
)

/**
 * Single read-only page of audio/music candidates fetched from a Telegram chat for manual picking.
 * Never mutates [MusicSourcesStore] or [MusicSourceScanCursor].
 */
data class MusicChatAudioPage(
    val tracks: List<DiscoveredMusicTrack>,
    val nextAudioMessageId: Long = -1L,
    val nextDocumentMessageId: Long = -1L,
    val unavailableReason: MusicSourceUnavailableReason? = null,
) {
    val hasMore: Boolean get() = nextAudioMessageId > 0L || nextDocumentMessageId > 0L
}

/** Parses manual Telegram message references (`chatId:messageId` or `t.me/c/<channelId>/<msgId>`). */
object MusicMessageReferenceParser {
    private val COLON_OR_SLASH_IDS = Regex("""^\s*(-?\d+)\s*[:/]\s*(\d+)\s*$""")
    private val PRIVATE_CHANNEL_LINK = Regex(
        """^(?:https?://)?(?:t\.me|telegram\.me)/c/(\d+)(?:/\d+)*/(\d+)(?:[?#].*)?$""",
        RegexOption.IGNORE_CASE,
    )

    fun parse(raw: String): MusicMessageId? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        COLON_OR_SLASH_IDS.matchEntire(trimmed)?.let { match ->
            val chatId = match.groupValues[1].toLongOrNull() ?: return null
            val msgId = match.groupValues[2].toLongOrNull()?.takeIf { it > 0L } ?: return null
            return if (chatId != 0L) MusicMessageId(chatId, msgId) else null
        }
        PRIVATE_CHANNEL_LINK.matchEntire(trimmed)?.let { match ->
            val rawChannel = match.groupValues[1]
            val chatId = "-100$rawChannel".toLongOrNull() ?: return null
            val msgId = match.groupValues[2].toLongOrNull()?.takeIf { it > 0L } ?: return null
            return MusicMessageId(chatId, msgId)
        }
        return null
    }
}
