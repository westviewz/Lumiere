package com.lumiere.app.music

import com.lumiere.app.data.DownloadFiles

/** Policy helpers for Music streaming MIME detection, safe offline filenames, file checks, and storage budgets. */
object MusicDownloadPolicy {

    /** Conservative minimum free headroom alongside the track's remaining download bytes. */
    const val DEFAULT_HEADROOM_BYTES: Long = 64L * 1024L * 1024L

    private const val FALLBACK_TRACK_NAME = "track"

    private val AUDIO_MIME_BY_EXT = mapOf(
        "mp3" to "audio/mpeg",
        "flac" to "audio/flac",
        "m4a" to "audio/mp4",
        "aac" to "audio/aac",
        "ogg" to "audio/ogg",
        "oga" to "audio/ogg",
        "opus" to "audio/opus",
        "wav" to "audio/wav",
        "wma" to "audio/x-ms-wma",
        "alac" to "audio/mp4",
        "aiff" to "audio/aiff",
        "aif" to "audio/aiff",
        "mka" to "audio/x-matroska",
        "weba" to "audio/webm",
    )

    private val EXT_BY_AUDIO_MIME = mapOf(
        "audio/mpeg" to "mp3",
        "audio/mp3" to "mp3",
        "audio/flac" to "flac",
        "audio/x-flac" to "flac",
        "audio/mp4" to "m4a",
        "audio/m4a" to "m4a",
        "audio/aac" to "aac",
        "audio/x-aac" to "aac",
        "audio/ogg" to "ogg",
        "audio/opus" to "opus",
        "audio/wav" to "wav",
        "audio/x-wav" to "wav",
        "audio/vnd.wave" to "wav",
        "audio/x-ms-wma" to "wma",
        "audio/aiff" to "aiff",
        "audio/x-aiff" to "aiff",
        "audio/x-matroska" to "mka",
        "audio/webm" to "weba",
    )

    /**
     * Resolves an audio container MIME type for Media3 `Content-Type` header optimization on custom
     * `musicstream://` URIs without touching Video Mode's `streamType`.
     */
    fun musicStreamType(mimeType: String, fileName: String): String? {
        val cleanMime = mimeType.trim().lowercase().substringBefore(';').trim()
        if (cleanMime.startsWith("audio/")) return cleanMime
        val ext = fileName.substringAfterLast('.', "").lowercase()
        return AUDIO_MIME_BY_EXT[ext]
    }

    /** Evaluates whether a completed offline record still maps to an intact local/SAF file. */
    fun isPresentFile(localPath: String?, actualLength: Long?, recordedSize: Long): Boolean {
        if (localPath.isNullOrBlank()) return false
        if (actualLength == null || actualLength <= 0L) return false
        if (recordedSize > 0L && actualLength < recordedSize) return false
        return true
    }

    fun remainingBytes(sizeBytes: Long, alreadyLandedBytes: Long): Long =
        (sizeBytes - alreadyLandedBytes.coerceAtLeast(0L)).coerceAtLeast(0L)

    fun hasEnoughRoom(
        sizeBytes: Long,
        alreadyLandedBytes: Long,
        freeBytes: Long,
        headroomBytes: Long = DEFAULT_HEADROOM_BYTES,
    ): Boolean {
        val need = remainingBytes(sizeBytes, alreadyLandedBytes)
        if (need == 0L) return true
        return freeBytes >= need + headroomBytes.coerceAtLeast(0L)
    }

    fun missingBytes(
        sizeBytes: Long,
        alreadyLandedBytes: Long,
        freeBytes: Long,
        headroomBytes: Long = DEFAULT_HEADROOM_BYTES,
    ): Long {
        val required = remainingBytes(sizeBytes, alreadyLandedBytes) + headroomBytes.coerceAtLeast(0L)
        return (required - freeBytes).coerceAtLeast(0L)
    }

    /** Builds a filesystem-safe audio filename preserving artist/title metadata and extension. */
    fun safeTrackFileName(
        artist: String,
        title: String,
        originalFileName: String,
        mimeType: String,
    ): String {
        val cleanOrig = originalFileName.trim()
        val origExt = cleanOrig.substringAfterLast('.', "").lowercase().takeIf { it in AUDIO_MIME_BY_EXT }
        val mimeExt = EXT_BY_AUDIO_MIME[mimeType.trim().lowercase().substringBefore(';').trim()]
        val ext = origExt ?: mimeExt ?: "mp3"

        val baseTitle = listOf(artist.trim(), title.trim())
            .filter { it.isNotBlank() }
            .joinToString(" - ")
            .ifBlank { cleanOrig.substringBeforeLast('.', cleanOrig) }
            .ifBlank { FALLBACK_TRACK_NAME }

        val candidate = "$baseTitle.$ext"
        return DownloadFiles.safeName(baseTitle, candidate)
    }
}
