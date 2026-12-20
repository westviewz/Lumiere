package com.lumiere.app.music

import com.lumiere.app.data.ContentProtection
import com.lumiere.app.data.GoneReason
import com.lumiere.app.data.MediaText
import com.lumiere.app.data.MessageLookup
import com.lumiere.app.data.StaleEntries
import com.lumiere.app.i18n.L
import dev.g000sha256.tdl.dto.Message
import dev.g000sha256.tdl.dto.MessageAudio
import dev.g000sha256.tdl.dto.MessageContent
import dev.g000sha256.tdl.dto.MessageDocument
import dev.g000sha256.tdl.dto.MessageTopicForum

/** Result of screening one page of Telegram messages for valid music items. */
data class MusicScreenResult(
    val tracks: List<DiscoveredMusicTrack>,
    val dropped: Int,
)

/**
 * Turns Telegram messages into [DiscoveredMusicTrack] entries while enforcing strict music-only
 * filtering. Keeps Video Mode's [com.lumiere.app.data.MediaMapper] completely separate and untouched.
 */
object MusicMapper {

    /** Timed or "view once" media that Telegram means to expire after opening. */
    fun selfDestructs(message: Message): Boolean = message.selfDestructType != null

    /** Quick content-level check without full message wrapper fields. */
    fun isMusicContent(content: MessageContent): Boolean = when (content) {
        is MessageAudio -> {
            val audio = content.audio
            val size = MediaText.fileSize(audio.audio.size, audio.audio.expectedSize)
            audio.audio.id > 0 && AudioClassification.isMusicAudio(
                fileName = audio.fileName,
                mimeType = audio.mimeType,
                title = audio.title,
                performer = audio.performer,
                durationSec = audio.duration,
                sizeBytes = size,
            )
        }
        is MessageDocument -> {
            val doc = content.document
            val size = MediaText.fileSize(doc.document.size, doc.document.expectedSize)
            doc.document.id > 0 && AudioClassification.isMusicDocument(
                fileName = doc.fileName,
                mimeType = doc.mimeType,
                sizeBytes = size,
            )
        }
        else -> false
    }

    /**
     * Maps [message] into a [DiscoveredMusicTrack], or returns null when it is not music
     * (voice notes, videos, video notes, animations, paid previews, self-destructing, unsent,
     * restricted, or unrelated documents).
     */
    fun fromMessage(
        message: Message,
        chatProtected: Boolean = false,
        profileFolder: String? = null,
        manual: Boolean = false,
    ): DiscoveredMusicTrack? {
        if (selfDestructs(message)) return null
        if (message.schedulingState != null || message.sendingState != null) return null
        if (!message.restrictionInfo?.restrictionReason.isNullOrEmpty()) return null

        val topicId = (message.topicId as? MessageTopicForum)?.forumTopicId ?: 0
        val track = mapContent(
            message = message,
            topicId = topicId,
            profileFolder = profileFolder,
            manual = manual,
        ) ?: return null

        return when (ContentProtection.verdict(message.canBeSaved, chatProtected, selfDestructs = false)) {
            ContentProtection.Verdict.Full -> track
            else -> track.copy(canBeSaved = false)
        }
    }

    /** Screens a page of messages, preserving valid music tracks and counting dropped items. */
    fun screen(
        messages: List<Message>,
        chatProtected: Boolean,
        profileFolder: String? = null,
        manual: Boolean = false,
    ): MusicScreenResult {
        if (messages.isEmpty()) return MusicScreenResult(emptyList(), dropped = 0)
        val accepted = ArrayList<DiscoveredMusicTrack>(messages.size)
        var dropped = 0
        for (message in messages) {
            val mapped = fromMessage(
                message = message,
                chatProtected = chatProtected,
                profileFolder = profileFolder,
                manual = manual,
            )
            if (mapped != null) {
                accepted += mapped
            } else {
                dropped++
            }
        }
        return MusicScreenResult(tracks = accepted, dropped = dropped)
    }

    /** Classifies a failed `td.getMessage(chatId, messageId)` call into gone vs unreachable. */
    fun classifyLookupFailure(code: Int, message: String?): MusicMessageResolution =
        when (val lookup = StaleEntries.classify(code, message)) {
            is MessageLookup.Gone -> MusicMessageResolution.Gone(lookup.reason)
            MessageLookup.Unreachable -> MusicMessageResolution.Unreachable(code, message)
            is MessageLookup.Found -> MusicMessageResolution.Unreachable(code, message)
        }

    /** Classifies a TDLib source scan error for UI status & recovery handling. */
    fun classifySourceError(code: Int, message: String?): MusicSourceUnavailableReason {
        val text = message.orEmpty()
        if (code == 420 || code == 429 || text.contains("FLOOD_WAIT", ignoreCase = true) || text.contains("Retry after", ignoreCase = true)) {
            return MusicSourceUnavailableReason.FloodWait
        }
        if (
            text.contains("TOPIC_ID_INVALID", ignoreCase = true) ||
            text.contains("TOPIC_DELETED", ignoreCase = true) ||
            text.contains("TOPIC_NOT_FOUND", ignoreCase = true) ||
            text.contains("THREAD_NOT_FOUND", ignoreCase = true)
        ) {
            return MusicSourceUnavailableReason.TopicGone
        }
        if (
            text.contains("CHAT_ID_INVALID", ignoreCase = true) ||
            text.contains("CHAT_INVALID", ignoreCase = true) ||
            text.contains("PEER_ID_INVALID", ignoreCase = true)
        ) {
            return MusicSourceUnavailableReason.ChatGone
        }
        return when (val lookup = StaleEntries.classify(code, message)) {
            is MessageLookup.Gone -> when (lookup.reason) {
                GoneReason.ChatClosed -> MusicSourceUnavailableReason.ChatClosed
                GoneReason.Deleted, GoneReason.NotVideo -> MusicSourceUnavailableReason.ChatGone
            }
            MessageLookup.Unreachable, is MessageLookup.Found -> MusicSourceUnavailableReason.OfflineOrTimeout
        }
    }

    private fun mapContent(
        message: Message,
        topicId: Int,
        profileFolder: String?,
        manual: Boolean,
    ): DiscoveredMusicTrack? = when (val content = message.content) {
        is MessageAudio -> mapAudio(message, content, topicId, profileFolder, manual)
        is MessageDocument -> mapDocument(message, content, topicId, profileFolder, manual)
        else -> null
    }

    private fun mapAudio(
        message: Message,
        content: MessageAudio,
        topicId: Int,
        profileFolder: String?,
        manual: Boolean,
    ): DiscoveredMusicTrack? {
        val audio = content.audio
        val file = audio.audio
        if (file.id <= 0) return null
        val size = MediaText.fileSize(file.size, file.expectedSize)
        val fileName = audio.fileName
        val mime = audio.mimeType
        if (!AudioClassification.isMusicAudio(
                fileName = fileName,
                mimeType = mime,
                title = audio.title,
                performer = audio.performer,
                durationSec = audio.duration,
                sizeBytes = size,
                manual = manual,
            )
        ) {
            return null
        }

        val (title, artist) = AudioClassification.extractTitleAndArtist(
            tagTitle = audio.title,
            tagPerformer = audio.performer,
            fileName = fileName,
            caption = content.caption.text,
            fallbackTitle = L.musicUntitledTrack,
        )
        val thumbId = audio.albumCoverThumbnail?.file?.id?.takeIf { it > 0 }
            ?: audio.externalAlbumCovers.firstOrNull { it.file.id > 0 }?.file?.id
            ?: 0

        return DiscoveredMusicTrack(
            chatId = message.chatId,
            messageId = message.id,
            topicId = topicId,
            albumId = message.mediaAlbumId,
            profileFolder = profileFolder,
            fileId = file.id,
            title = title,
            artist = artist,
            fileName = fileName,
            mimeType = mime,
            format = AudioClassification.formatOf(fileName, mime),
            durationSec = audio.duration.coerceAtLeast(0),
            sizeBytes = size,
            date = message.date,
            thumbnailFileId = thumbId,
            miniThumbnail = audio.albumCoverMinithumbnail?.data,
            caption = MediaText.captionOf(content.caption.text),
            sourceKind = MusicSourceKind.TelegramAudio,
            canBeSaved = message.canBeSaved,
            manual = manual,
            rawTitle = audio.title,
            rawPerformer = audio.performer,
        )
    }

    private fun mapDocument(
        message: Message,
        content: MessageDocument,
        topicId: Int,
        profileFolder: String?,
        manual: Boolean,
    ): DiscoveredMusicTrack? {
        val doc = content.document
        val file = doc.document
        if (file.id <= 0) return null
        val size = MediaText.fileSize(file.size, file.expectedSize)
        val fileName = doc.fileName
        val mime = doc.mimeType
        if (!AudioClassification.isMusicDocument(
                fileName = fileName,
                mimeType = mime,
                sizeBytes = size,
                manual = manual,
            )
        ) {
            return null
        }

        val (title, artist) = AudioClassification.extractTitleAndArtist(
            tagTitle = null,
            tagPerformer = null,
            fileName = fileName,
            caption = content.caption.text,
            fallbackTitle = L.musicUntitledTrack,
        )
        val thumbId = doc.thumbnail?.file?.id?.takeIf { it > 0 } ?: 0

        return DiscoveredMusicTrack(
            chatId = message.chatId,
            messageId = message.id,
            topicId = topicId,
            albumId = message.mediaAlbumId,
            profileFolder = profileFolder,
            fileId = file.id,
            title = title,
            artist = artist,
            fileName = fileName,
            mimeType = mime,
            format = AudioClassification.formatOf(fileName, mime),
            durationSec = 0,
            sizeBytes = size,
            date = message.date,
            thumbnailFileId = thumbId,
            miniThumbnail = doc.minithumbnail?.data,
            caption = MediaText.captionOf(content.caption.text),
            sourceKind = MusicSourceKind.AudioDocument,
            canBeSaved = message.canBeSaved,
            manual = manual,
        )
    }
}
