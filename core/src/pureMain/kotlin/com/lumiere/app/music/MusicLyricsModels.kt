package com.lumiere.app.music

import androidx.compose.runtime.Immutable
import com.lumiere.app.platform.sha256

/** Classification of resolved lyrics content. */
enum class LyricsKind {
    None,
    Instrumental,
    Plain,
    Synced,
}

/** Word-level timestamp parsed from Enhanced LRC (`<mm:ss.xx>`) tags when present. */
@Immutable
data class SyncedLyricWord(
    val timeMs: Long,
    val text: String,
)

/** One synchronized lyric line aligned to Media3 millisecond playback positions. */
@Immutable
data class SyncedLyricLine(
    val timeMs: Long,
    val text: String,
    val endTimeMs: Long? = null,
    val words: List<SyncedLyricWord> = emptyList(),
)

/**
 * Snapshot of synchronized lyric state at a specific Media3 playback position (`player.currentPosition`).
 * Ready for Phase 8 auto-scrolling, active-line highlighting, and break handling without model changes.
 */
@Immutable
data class LyricsPlaybackState(
    val activeIndex: Int = -1,
    val activeLine: SyncedLyricLine? = null,
    val nextLine: SyncedLyricLine? = null,
    val progressInLineFraction: Float = 0f,
    val isInInstrumentalGap: Boolean = false,
)

/**
 * Canonical lyrics payload stored locally and exposed directly to Phase 8 UI.
 * Supports synchronized LRC lookup by Media3 position as well as plain-text and instrumental states.
 */
@Immutable
data class MusicLyricsDocument(
    val providerId: String,
    val externalId: String = "",
    val kind: LyricsKind,
    val matchedTitle: String = "",
    val matchedArtist: String = "",
    val matchedAlbum: String = "",
    val durationSec: Int = 0,
    val instrumental: Boolean = false,
    val rawSyncedLrc: String = "",
    val syncedLines: List<SyncedLyricLine> = emptyList(),
    val plainLines: List<String> = emptyList(),
    val rawPlainLyrics: String = "",
    val offsetMs: Long = 0L,
    val confidence: Double = 0.0,
    val fetchedAtMs: Long = 0L,
) {
    val hasSynced: Boolean get() = kind == LyricsKind.Synced && syncedLines.isNotEmpty()
    val hasPlain: Boolean get() = plainLines.isNotEmpty()

    /**
     * Binary-searches [syncedLines] for the active line at Media3 [positionMs] (O(log n)).
     * Returns `-1` when lyrics are not synced, empty, or playback is still before the first line.
     */
    fun activeLineIndex(positionMs: Long): Int {
        if (kind != LyricsKind.Synced || syncedLines.isEmpty()) return -1
        val pos = positionMs.coerceAtLeast(0L)
        if (pos < syncedLines.first().timeMs) return -1

        var low = 0
        var high = syncedLines.lastIndex
        var result = -1
        while (low <= high) {
            val mid = (low + high) ushr 1
            if (syncedLines[mid].timeMs <= pos) {
                result = mid
                low = mid + 1
            } else {
                high = mid - 1
            }
        }
        return result
    }

    fun activeLineAt(positionMs: Long): SyncedLyricLine? {
        val idx = activeLineIndex(positionMs)
        return if (idx >= 0) syncedLines[idx] else null
    }

    fun nextLineAt(positionMs: Long): SyncedLyricLine? {
        val idx = activeLineIndex(positionMs)
        return when {
            idx >= 0 -> syncedLines.getOrNull(idx + 1)
            kind == LyricsKind.Synced -> syncedLines.firstOrNull()
            else -> null
        }
    }

    /** Computes full Media3 playback-position state (active line, next line, progress, instrumental gap). */
    fun stateAt(positionMs: Long): LyricsPlaybackState {
        if (kind != LyricsKind.Synced || syncedLines.isEmpty()) {
            return LyricsPlaybackState()
        }
        val pos = positionMs.coerceAtLeast(0L)
        val idx = activeLineIndex(pos)
        if (idx < 0) {
            return LyricsPlaybackState(
                activeIndex = -1,
                activeLine = null,
                nextLine = syncedLines.firstOrNull(),
                progressInLineFraction = 0f,
                isInInstrumentalGap = true,
            )
        }
        val active = syncedLines[idx]
        val next = syncedLines.getOrNull(idx + 1)
        val effectiveEnd = active.endTimeMs ?: next?.timeMs
        val inGap = active.endTimeMs != null && pos > active.endTimeMs
        val fraction = if (effectiveEnd != null && effectiveEnd > active.timeMs) {
            ((pos - active.timeMs).toFloat() / (effectiveEnd - active.timeMs).toFloat()).coerceIn(0f, 1f)
        } else {
            1f
        }
        return LyricsPlaybackState(
            activeIndex = idx,
            activeLine = active,
            nextLine = next,
            progressInLineFraction = fraction,
            isInInstrumentalGap = inGap,
        )
    }
}

/**
 * Privacy-safe external lookup input containing ONLY musical metadata.
 * Telegram chat IDs, message IDs, file IDs, profile IDs, captions, and sources are never included.
 */
@Immutable
data class LyricsLookupQuery(
    val title: String,
    val artist: String = "",
    val album: String = "",
    val durationSec: Int = 0,
) {
    fun cacheKey(): String {
        val cleaned = MusicMetadataNormalizer.cleanTitleForLookup(title)
        val normTitle = MusicMetadataNormalizer.normalizeComparisonKey(cleaned.ifBlank { title })
        val normArtist = MusicMetadataNormalizer.normalizeComparisonKey(artist)
        val normAlbum = MusicMetadataNormalizer.normalizeComparisonKey(album)
        val durationBucket = if (durationSec > 0) (durationSec / 2) * 2 else 0
        return "v2|t=$normTitle|a=$normArtist|al=$normAlbum|d=$durationBucket"
    }

    fun metadataHash(): String = sha256(cacheKey().encodeToByteArray()).toHexLower()

    companion object {
        fun fromTrack(track: MusicLibraryTrack): LyricsLookupQuery = LyricsLookupQuery(
            title = track.title,
            artist = track.artist.ifBlank { track.performer },
            album = track.album,
            durationSec = track.durationSec,
        )
    }
}

/** Result of querying a remote lyrics provider. */
sealed interface MusicLyricsLookupResult {
    data class Found(val document: MusicLyricsDocument) : MusicLyricsLookupResult
    data object NotFound : MusicLyricsLookupResult
    data class TransientFailure(val code: Int = 0, val reason: String = "") : MusicLyricsLookupResult
}

/** Pluggable lyrics provider contract independent of LRCLIB transport details. */
interface MusicLyricsProvider {
    val providerId: String
    suspend fun lookup(query: LyricsLookupQuery): MusicLyricsLookupResult
}
