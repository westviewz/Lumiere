package com.lumiere.app.music

import androidx.compose.runtime.Immutable

/** Reachability lifecycle of a track stored in the persistent Music library. */
enum class MusicTrackAvailability {
    /** Message and audio attachment verified and ready for playback/streaming. */
    Available,

    /** Transient network, timeout, or FloodWait error; indexed metadata remains visible and intact. */
    TemporarilyUnreachable,

    /** Telegram confirmed the message or file was deleted (`404` / `MESSAGE_ID_INVALID`). */
    GoneDeleted,

    /** Source chat or channel is closed/inaccessible to this Telegram account. */
    GoneChatClosed,

    /** Message still exists on Telegram but was edited into non-music content. */
    GoneNotMusic,

    /** Hidden temporarily because every non-manual Telegram source owning this track is disabled. */
    DisabledBySource,
}

/** Field scope for library text queries. */
enum class MusicSearchScope {
    All,
    Title,
    Artist,
    Album,
    Source,
}

/** Supported ordering modes for library queries. */
enum class MusicLibrarySort {
    RecentlyAdded,
    RecentlyPlayed,
    TitleAsc,
    ArtistAsc,
    AlbumAsc,
    DurationDesc,
}

/** Structured search and filter query against [MusicLibraryRepository]. */
@Immutable
data class MusicLibraryQuery(
    val query: String = "",
    val searchScope: MusicSearchScope = MusicSearchScope.All,
    val sourceKey: MusicSourceKey? = null,
    val chatId: Long? = null,
    val artistKey: String? = null,
    val albumKey: String? = null,
    val manualOnly: Boolean = false,
    val includeUnavailable: Boolean = false,
    val sort: MusicLibrarySort = MusicLibrarySort.RecentlyAdded,
    val rankByRelevance: Boolean = false,
)

/**
 * Persistent Music library entry keyed canonically by `(profileFolder, chatId, messageId)`.
 *
 * Original Telegram fields (`raw*`) are kept alongside normalized display fields and grouping
 * keys (`artistKey`, `albumKey`) so metadata cleanup never destroys source information and
 * artist/album groupings stay free of casing or whitespace duplicates.
 */
@Immutable
data class MusicLibraryTrack(
    val chatId: Long,
    val messageId: Long,
    val profileFolder: String? = null,
    val topicId: Int = 0,
    val albumId: Long = 0L,
    val sourceKeys: Set<MusicSourceKey> = emptySet(),
    val sourceKind: MusicSourceKind = MusicSourceKind.TelegramAudio,
    val manual: Boolean = false,
    /** Ephemeral TDLib handle hint only; refresh through `td.getMessage` before streaming. */
    val cachedFileId: Int = 0,
    val rawTitle: String = "",
    val rawPerformer: String = "",
    val rawAlbum: String = "",
    val rawFileName: String = "",
    val rawCaption: String = "",
    val title: String,
    val artist: String = "",
    val performer: String = "",
    val album: String = "",
    val albumArtist: String = "",
    val trackNumber: Int = 0,
    val discNumber: Int = 0,
    val year: Int = 0,
    val genre: String = "",
    val artistKey: String = MusicMetadataNormalizer.UNKNOWN_ARTIST_KEY,
    val albumKey: String = MusicMetadataNormalizer.UNKNOWN_ALBUM_KEY,
    val fileName: String = "",
    val mimeType: String = "",
    val format: String = "",
    val durationSec: Int = 0,
    val sizeBytes: Long = 0L,
    val thumbnailFileId: Int = 0,
    val miniThumbnail: ByteArray? = null,
    val hasEmbeddedArtwork: Boolean = false,
    val canBeSaved: Boolean = true,
    val availability: MusicTrackAvailability = MusicTrackAvailability.Available,
    val unavailableReason: MusicSourceUnavailableReason? = null,
    val telegramDateSec: Int = 0,
    val addedAtMs: Long = 0L,
    val updatedAtMs: Long = 0L,
    val lastVerifiedAtMs: Long = 0L,
    val lastPlayedAtMs: Long = 0L,
    val playCount: Int = 0,
    val recordingMbid: String = "",
    val albumMbid: String = "",
    val releaseGroupMbid: String = "",
    val artworkPriority: ArtworkSourcePriority = ArtworkSourcePriority.Placeholder,
    val artworkUrl: String = "",
    val artworkCacheKey: String = "",
    val artworkMetadataHash: String = "",
    val artworkCheckedAtMs: Long = 0L,
) {
    val stableId: MusicMessageId get() = MusicMessageId(chatId, messageId)

    /** True when the track remains visible and playable/retryable in ordinary library views. */
    val isActiveInLibrary: Boolean
        get() = availability == MusicTrackAvailability.Available ||
            availability == MusicTrackAvailability.TemporarilyUnreachable

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is MusicLibraryTrack) return false
        return chatId == other.chatId &&
            messageId == other.messageId &&
            profileFolder == other.profileFolder &&
            topicId == other.topicId &&
            albumId == other.albumId &&
            sourceKeys == other.sourceKeys &&
            sourceKind == other.sourceKind &&
            manual == other.manual &&
            cachedFileId == other.cachedFileId &&
            rawTitle == other.rawTitle &&
            rawPerformer == other.rawPerformer &&
            rawAlbum == other.rawAlbum &&
            rawFileName == other.rawFileName &&
            rawCaption == other.rawCaption &&
            title == other.title &&
            artist == other.artist &&
            performer == other.performer &&
            album == other.album &&
            albumArtist == other.albumArtist &&
            trackNumber == other.trackNumber &&
            discNumber == other.discNumber &&
            year == other.year &&
            genre == other.genre &&
            artistKey == other.artistKey &&
            albumKey == other.albumKey &&
            fileName == other.fileName &&
            mimeType == other.mimeType &&
            format == other.format &&
            durationSec == other.durationSec &&
            sizeBytes == other.sizeBytes &&
            thumbnailFileId == other.thumbnailFileId &&
            miniThumbnail.contentEquals(other.miniThumbnail) &&
            hasEmbeddedArtwork == other.hasEmbeddedArtwork &&
            canBeSaved == other.canBeSaved &&
            availability == other.availability &&
            unavailableReason == other.unavailableReason &&
            telegramDateSec == other.telegramDateSec &&
            addedAtMs == other.addedAtMs &&
            updatedAtMs == other.updatedAtMs &&
            lastVerifiedAtMs == other.lastVerifiedAtMs &&
            lastPlayedAtMs == other.lastPlayedAtMs &&
            playCount == other.playCount &&
            recordingMbid == other.recordingMbid &&
            albumMbid == other.albumMbid &&
            releaseGroupMbid == other.releaseGroupMbid &&
            artworkPriority == other.artworkPriority &&
            artworkUrl == other.artworkUrl &&
            artworkCacheKey == other.artworkCacheKey &&
            artworkMetadataHash == other.artworkMetadataHash &&
            artworkCheckedAtMs == other.artworkCheckedAtMs
    }

    override fun hashCode(): Int {
        var result = chatId.hashCode()
        result = 31 * result + messageId.hashCode()
        result = 31 * result + (profileFolder?.hashCode() ?: 0)
        result = 31 * result + topicId
        result = 31 * result + albumId.hashCode()
        result = 31 * result + sourceKeys.hashCode()
        result = 31 * result + sourceKind.hashCode()
        result = 31 * result + manual.hashCode()
        result = 31 * result + cachedFileId
        result = 31 * result + rawTitle.hashCode()
        result = 31 * result + rawPerformer.hashCode()
        result = 31 * result + rawAlbum.hashCode()
        result = 31 * result + rawFileName.hashCode()
        result = 31 * result + rawCaption.hashCode()
        result = 31 * result + title.hashCode()
        result = 31 * result + artist.hashCode()
        result = 31 * result + performer.hashCode()
        result = 31 * result + album.hashCode()
        result = 31 * result + albumArtist.hashCode()
        result = 31 * result + trackNumber
        result = 31 * result + discNumber
        result = 31 * result + year
        result = 31 * result + genre.hashCode()
        result = 31 * result + artistKey.hashCode()
        result = 31 * result + albumKey.hashCode()
        result = 31 * result + fileName.hashCode()
        result = 31 * result + mimeType.hashCode()
        result = 31 * result + format.hashCode()
        result = 31 * result + durationSec
        result = 31 * result + sizeBytes.hashCode()
        result = 31 * result + thumbnailFileId
        result = 31 * result + (miniThumbnail?.contentHashCode() ?: 0)
        result = 31 * result + hasEmbeddedArtwork.hashCode()
        result = 31 * result + canBeSaved.hashCode()
        result = 31 * result + availability.hashCode()
        result = 31 * result + (unavailableReason?.hashCode() ?: 0)
        result = 31 * result + telegramDateSec
        result = 31 * result + addedAtMs.hashCode()
        result = 31 * result + updatedAtMs.hashCode()
        result = 31 * result + lastVerifiedAtMs.hashCode()
        result = 31 * result + lastPlayedAtMs.hashCode()
        result = 31 * result + playCount
        result = 31 * result + recordingMbid.hashCode()
        result = 31 * result + albumMbid.hashCode()
        result = 31 * result + releaseGroupMbid.hashCode()
        result = 31 * result + artworkPriority.hashCode()
        result = 31 * result + artworkUrl.hashCode()
        result = 31 * result + artworkCacheKey.hashCode()
        result = 31 * result + artworkMetadataHash.hashCode()
        result = 31 * result + artworkCheckedAtMs.hashCode()
        return result
    }
}

/** Artist summary derived from normalized active library tracks. */
@Immutable
data class MusicArtistGroup(
    val key: String,
    val displayName: String,
    val isUnknown: Boolean,
    val trackCount: Int,
    val albumCount: Int,
    val totalDurationSec: Int,
    val trackIds: List<MusicMessageId>,
    val representativeTrackId: MusicMessageId? = null,
)

/** Album summary derived from normalized active library tracks. */
@Immutable
data class MusicAlbumGroup(
    val key: String,
    val displayName: String,
    val artistKey: String,
    val artistDisplayName: String,
    val isUnknown: Boolean,
    val year: Int = 0,
    val trackCount: Int,
    val totalDurationSec: Int,
    val trackIds: List<MusicMessageId>,
    val representativeTrackId: MusicMessageId? = null,
)

/** User playlist holding ordered canonical `(chatId, messageId)` track references. */
@Immutable
data class MusicPlaylist(
    val id: String,
    val name: String,
    val trackIds: List<MusicMessageId> = emptyList(),
    val createdAtMs: Long = 0L,
    val updatedAtMs: Long = 0L,
)

/** Summary returned after synchronising a Telegram source or full library into [MusicLibraryStore]. */
data class MusicLibrarySyncResult(
    val upsertedCount: Int = 0,
    val removedOrGoneCount: Int = 0,
    val sourceResults: List<MusicSourceScanResult> = emptyList(),
    val unavailableReason: MusicSourceUnavailableReason? = null,
    val abortedByProfileSwitch: Boolean = false,
)
