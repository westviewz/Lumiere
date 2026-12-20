package com.lumiere.app.music

import androidx.compose.runtime.Immutable
import com.lumiere.app.platform.sha256

/**
 * Artwork resolution priority order required by Lumiere Music:
 * Embedded file artwork -> valid Telegram hints -> remote MusicBrainz/CAA -> Placeholder.
 */
enum class ArtworkSourcePriority {
    Embedded,
    TelegramHint,
    RemoteProvider,
    Placeholder,
}

/**
 * Privacy-safe external lookup input containing ONLY musical metadata and public MBIDs.
 * Telegram account identifiers, chat IDs, message IDs, file IDs, and raw captions are omitted.
 */
@Immutable
data class ArtworkLookupQuery(
    val title: String,
    val artist: String = "",
    val album: String = "",
    val durationSec: Int = 0,
    val existingRecordingId: String = "",
    val existingReleaseId: String = "",
    val existingReleaseGroupId: String = "",
) {
    /** Deterministic normalized signature used for cache keying and rematch invalidation. */
    fun cacheKey(): String {
        val normTitle = MusicMetadataNormalizer.normalizeComparisonKey(title)
        val normArtist = MusicMetadataNormalizer.normalizeComparisonKey(artist)
        val normAlbum = MusicMetadataNormalizer.normalizeComparisonKey(album)
        val durationBucket = if (durationSec > 0) (durationSec / 2) * 2 else 0
        val parts = listOf(
            "t=$normTitle",
            "a=$normArtist",
            "al=$normAlbum",
            "d=$durationBucket",
            "r=${existingRecordingId.trim()}",
            "rel=${existingReleaseId.trim()}",
            "rg=${existingReleaseGroupId.trim()}",
        )
        return parts.joinToString("|")
    }

    /** Compact SHA-256 hex digest of [cacheKey] stored on library tracks to detect metadata edits. */
    fun metadataHash(): String = sha256(cacheKey().encodeToByteArray()).toHexLower()

    companion object {
        fun fromTrack(track: MusicLibraryTrack): ArtworkLookupQuery = ArtworkLookupQuery(
            title = track.title,
            artist = track.artist.ifBlank { track.performer },
            album = track.album,
            durationSec = track.durationSec,
            existingRecordingId = track.recordingMbid,
            existingReleaseId = track.albumMbid,
            existingReleaseGroupId = track.releaseGroupMbid,
        )
    }
}

/** Matched MusicBrainz identifiers and release metadata produced by a provider search. */
@Immutable
data class MusicBrainzIds(
    val recordingId: String = "",
    val releaseId: String = "",
    val releaseGroupId: String = "",
    val year: Int = 0,
    val matchedTitle: String = "",
    val matchedArtist: String = "",
    val matchedAlbum: String = "",
    val isVariousArtists: Boolean = false,
    val confidence: Double = 0.0,
)

/** Outcome of querying an external artwork metadata provider. */
sealed interface MusicArtworkMatchResult {
    data class Matched(
        val providerId: String,
        val primaryArtworkUrl: String?,
        val fallbackArtworkUrls: List<String> = emptyList(),
        val mbids: MusicBrainzIds = MusicBrainzIds(),
    ) : MusicArtworkMatchResult

    /** Confident no-match or ambiguous result below confidence threshold. */
    data object NoMatch : MusicArtworkMatchResult

    /** HTTP 503, 429, or network I/O error; must never be persisted as a permanent NoMatch. */
    data class TransientFailure(
        val code: Int = 0,
        val reason: String = "",
    ) : MusicArtworkMatchResult
}

/** Result of downloading and validating raw artwork image bytes from an image endpoint. */
sealed interface ArtworkImageFetchResult {
    data class ValidImage(
        val bytes: ByteArray,
        val mimeType: String,
    ) : ArtworkImageFetchResult {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is ValidImage) return false
            return mimeType == other.mimeType && bytes.contentEquals(other.bytes)
        }

        override fun hashCode(): Int = 31 * mimeType.hashCode() + bytes.contentHashCode()
    }

    data object NotFound : ArtworkImageFetchResult
    data class InvalidImage(val reason: String) : ArtworkImageFetchResult
    data class TransientFailure(val code: Int = 0, val reason: String = "") : ArtworkImageFetchResult
}

/**
 * Provider-agnostic contract for music artwork & release lookup.
 * Future providers (such as iTunes) can implement this interface without changing callers.
 */
interface MusicArtworkProvider {
    val providerId: String
    suspend fun lookup(query: ArtworkLookupQuery): MusicArtworkMatchResult
    suspend fun fetchArtwork(url: String): ArtworkImageFetchResult
}

/** Resolved display artwork according to [ArtworkSourcePriority]. */
sealed interface ResolvedMusicArtwork {
    val priority: ArtworkSourcePriority

    data class Embedded(val localAudioPath: String) : ResolvedMusicArtwork {
        override val priority: ArtworkSourcePriority get() = ArtworkSourcePriority.Embedded
    }

    data class TelegramHint(
        val thumbnailFileId: Int,
        val miniThumbnail: ByteArray? = null,
    ) : ResolvedMusicArtwork {
        override val priority: ArtworkSourcePriority get() = ArtworkSourcePriority.TelegramHint

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is TelegramHint) return false
            return thumbnailFileId == other.thumbnailFileId && miniThumbnail.contentEquals(other.miniThumbnail)
        }

        override fun hashCode(): Int = 31 * thumbnailFileId + (miniThumbnail?.contentHashCode() ?: 0)
    }

    data class RemoteCached(
        val cacheKey: String,
        val cachedFilePath: String,
        val sourceUrl: String,
    ) : ResolvedMusicArtwork {
        override val priority: ArtworkSourcePriority get() = ArtworkSourcePriority.RemoteProvider
    }

    data object Placeholder : ResolvedMusicArtwork {
        override val priority: ArtworkSourcePriority get() = ArtworkSourcePriority.Placeholder
    }
}

internal fun ByteArray.toHexLower(): String = joinToString("") { b ->
    val v = b.toInt() and 0xFF
    val hi = HEX_CHARS[v ushr 4]
    val lo = HEX_CHARS[v and 0x0F]
    "$hi$lo"
}

private const val HEX_CHARS = "0123456789abcdef"
