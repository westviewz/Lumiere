package com.lumiere.app.music

import com.lumiere.app.data.MediaText
import com.lumiere.app.data.SplitPieces

/**
 * Strict classification and filename/tag normalization rules for Telegram music discovery.
 *
 * Kept separate from [MediaText] and video mapping so Video Mode's video-only invariant stays
 * untouched, while filtering out voice messages, voice-like exports, videos, animations, split
 * archives, and unrelated documents.
 */
object AudioClassification {

    /**
     * Music audio extensions verified against Lumiere's Media3 + NextLib `-tm4` decoder matrix.
     * Excludes speech/phone dictaphone containers (`.amr`, `.awb`, `.spx`) and video containers.
     */
    val MUSIC_EXTENSIONS: Set<String> = setOf(
        "mp3", "flac", "m4a", "aac", "ogg", "oga", "opus", "wav",
        "alac", "wma", "wv", "ape", "tta", "aiff", "aif", "mka", "mp2", "mp1",
    )

    /** Explicitly supported audio MIME types for music classification. */
    val SUPPORTED_AUDIO_MIMES: Set<String> = setOf(
        "audio/mpeg", "audio/mp3", "audio/mpg", "audio/mpeg3", "audio/x-mpeg-3",
        "audio/flac", "audio/x-flac",
        "audio/mp4", "audio/m4a", "audio/x-m4a", "audio/mp4a-latm",
        "audio/aac", "audio/aacp", "audio/x-aac",
        "audio/ogg", "application/ogg", "audio/vorbis", "audio/opus",
        "audio/wav", "audio/x-wav", "audio/wave", "audio/vnd.wave",
        "audio/alac",
        "audio/x-ms-wma", "audio/wma",
        "audio/x-matroska", "audio/matroska",
        "audio/aiff", "audio/x-aiff",
        "audio/ape", "audio/x-ape",
        "audio/wavpack", "audio/x-wavpack",
        "audio/tta", "audio/x-tta",
    )

    val LOSSLESS_EXTENSIONS: Set<String> = setOf(
        "flac", "alac", "wav", "aiff", "aif", "ape", "wv", "tta",
    )

    private val EXCLUDED_SPEECH_EXTENSIONS: Set<String> = setOf("amr", "awb", "spx", "3ga")

    private val EXCLUDED_DOCUMENT_EXTENSIONS: Set<String> = setOf(
        "pdf", "doc", "docx", "txt", "md", "rtf", "epub", "mobi",
        "zip", "rar", "7z", "tar", "gz", "bz2", "xz", "iso", "apk", "exe",
        "srt", "ass", "ssa", "vtt", "sub", "idx", "lrc",
        "jpg", "jpeg", "png", "webp", "gif", "bmp", "svg", "ico",
        "json", "xml", "html", "htm", "csv",
    ) + MediaText.VIDEO_EXTENSIONS + EXCLUDED_SPEECH_EXTENSIONS

    private val EXCLUDED_SPEECH_MIMES: Set<String> = setOf(
        "audio/amr", "audio/amr-wb", "audio/3gpp", "audio/3gpp2", "audio/speex",
    )

    /** Rejects exported voice memos, WhatsApp push-to-talk files, call recordings, and Telegram date voice exports. */
    private val VOICE_FILE_PATTERNS: List<Regex> = listOf(
        Regex("""^voice(\(\d+\)|[-_ ]+\d+.*|[-_ ]+(note|msg|message|memo|clip|rec|record|recording).*)?$""", RegexOption.IGNORE_CASE),
        Regex("""^(ptt|vn)[-_ ].*""", RegexOption.IGNORE_CASE),
        Regex(""".*-wa\d+$""", RegexOption.IGNORE_CASE),
        Regex("""^call[-_ ]?rec(ord(ing)?)?([._ -].*)?$""", RegexOption.IGNORE_CASE),
        Regex("""^audio[-_ ]?\d{4}[-_.]\d{2}[-_.]\d{2}([._ -].*)?$""", RegexOption.IGNORE_CASE),
        Regex("""^(memo|dictation|speech)([-_ ]?\d+.*|[-_ ]+(note|msg|message|clip|rec|record|recording).*)?$""", RegexOption.IGNORE_CASE),
        Regex("""^record(ing)?([-_ ]?\d+.*|[-_ ]+(note|msg|message|clip).*)?$""", RegexOption.IGNORE_CASE),
    )

    private val LEADING_TRACK_NUM = Regex("""^\s*\d{1,3}\s*[.\-)\]]\s*(?:\s+|(?=\p{L}))""")
    private val SEPARATOR = Regex("""\s+[-\u002D\u2013\u2014|]\s+|\s+-\s+""")
    private val GENERIC_AUDIO_NAMES: List<Regex> = listOf(
        Regex("""^(audio|aud|track|song|music|sound|unknown|untitled|new audio|voice|memo)([ _-]*\(?\d+\)?)?$""", RegexOption.IGNORE_CASE),
        Regex("""^(aud|audio|track|ptt|vn)[ _-]*\d[\d _.:-]*(wa\d+)?([ _-]?\(\d+\))?$""", RegexOption.IGNORE_CASE),
    )

    /** Smallest plausible encoded song file size (1 KB) to filter 0-byte or corrupt stubs. */
    const val MIN_AUDIO_BYTES = 1024L

    /** Minimum clip duration in seconds when an `Audio` attachment has neither artist nor title metadata. */
    const val MIN_UNTAGGED_DURATION_SEC = 15

    /** Normalized lowercase extension or format token derived from filename or MIME. */
    fun formatOf(fileName: String, mimeType: String): String {
        val ext = fileName.trim().substringAfterLast('.', "").lowercase()
        if (ext in MUSIC_EXTENSIONS) return ext
        return when (normalizedMime(mimeType)) {
            "audio/mpeg", "audio/mp3", "audio/mpg", "audio/mpeg3", "audio/x-mpeg-3" -> "mp3"
            "audio/flac", "audio/x-flac" -> "flac"
            "audio/mp4", "audio/m4a", "audio/x-m4a", "audio/mp4a-latm" -> "m4a"
            "audio/aac", "audio/aacp", "audio/x-aac" -> "aac"
            "audio/opus" -> "opus"
            "audio/ogg", "application/ogg", "audio/vorbis" -> "ogg"
            "audio/wav", "audio/x-wav", "audio/wave", "audio/vnd.wave" -> "wav"
            "audio/alac" -> "alac"
            "audio/x-ms-wma", "audio/wma" -> "wma"
            "audio/x-matroska", "audio/matroska" -> "mka"
            "audio/aiff", "audio/x-aiff" -> "aiff"
            "audio/ape", "audio/x-ape" -> "ape"
            "audio/wavpack", "audio/x-wavpack" -> "wv"
            "audio/tta", "audio/x-tta" -> "tta"
            else -> ""
        }
    }

    /** Verdict for a Telegram `MessageAudio` attachment. */
    fun isMusicAudio(
        fileName: String,
        mimeType: String,
        title: String,
        performer: String,
        durationSec: Int,
        sizeBytes: Long,
        manual: Boolean = false,
    ): Boolean {
        if (sizeBytes < MIN_AUDIO_BYTES) return false
        val name = fileName.trim()
        val mime = normalizedMime(mimeType)
        val ext = name.substringAfterLast('.', "").lowercase()
        if (isExplicitlyNonMusic(name, mime, ext, sizeBytes)) return false

        val hasTags = title.isNotBlank() && performer.isNotBlank()
        val hasMeaningfulTag = (title.isNotBlank() && !isGenericAudioName(title)) ||
            (performer.isNotBlank() && !isGenericAudioName(performer))

        if (!manual) {
            if (!hasTags && isVoiceLikeName(name)) return false
            if (durationSec in 1 until MIN_UNTAGGED_DURATION_SEC && !hasTags) {
                val allowedShort = hasMeaningfulTag ||
                    looksLikeSongTitleAndArtist(name) ||
                    ext in LOSSLESS_EXTENSIONS
                if (!allowedShort) return false
            }
        }

        if (ext in MUSIC_EXTENSIONS) return true
        if (mime in SUPPORTED_AUDIO_MIMES) return true
        return mime.isEmpty() && ext.isEmpty() && (hasTags || hasMeaningfulTag || manual)
    }

    /** Verdict and document fallback check for a Telegram `MessageDocument` attachment. */
    fun isMusicDocument(
        fileName: String,
        mimeType: String,
        sizeBytes: Long,
        manual: Boolean = false,
    ): Boolean {
        if (sizeBytes < MIN_AUDIO_BYTES) return false
        val name = fileName.trim()
        val mime = normalizedMime(mimeType)
        val ext = name.substringAfterLast('.', "").lowercase()
        if (isExplicitlyNonMusic(name, mime, ext, sizeBytes)) return false
        if (!manual && isVoiceLikeName(name)) return false

        if (ext in MUSIC_EXTENSIONS) {
            return mime.isEmpty() || mime == "application/octet-stream" || mime == "binary/octet-stream" || mime in SUPPORTED_AUDIO_MIMES
        }
        return ext.isEmpty() && mime in SUPPORTED_AUDIO_MIMES
    }

    private fun isExplicitlyNonMusic(name: String, mime: String, ext: String, sizeBytes: Long): Boolean {
        if (SplitPieces.isArchiveVolume(name) || SplitPieces.pieceOf(name) != null) return true
        if (MediaText.looksLikeVideoArchive(name, sizeBytes)) return true
        if (mime.startsWith("video/") || mime.startsWith("image/") || mime.startsWith("text/")) return true
        if (mime in EXCLUDED_SPEECH_MIMES) return true
        if (ext in EXCLUDED_DOCUMENT_EXTENSIONS) return true
        // Reject files whose MIME explicitly names a video or non-music container even if sent as Audio.
        if (MediaText.looksLikeVideo(name, mime)) return true
        return false
    }

    /** True when [raw] is empty or carries only a generic device/audio placeholder name. */
    fun isGenericAudioName(raw: String): Boolean {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return true
        val stem = trimmed.substringBeforeLast('.', trimmed).trim()
        if (stem.isEmpty()) return true
        return MediaText.isGenericName(trimmed) || GENERIC_AUDIO_NAMES.any { it.matches(stem) }
    }

    fun isVoiceLikeName(fileName: String): Boolean {
        val base = fileName.trim().substringBeforeLast('.', fileName.trim()).trim()
        if (base.isEmpty()) return false
        return VOICE_FILE_PATTERNS.any { it.matches(base) }
    }

    private fun looksLikeSongTitleAndArtist(fileName: String): Boolean {
        val stem = fileName.trim().substringBeforeLast('.', "").trim()
        return SEPARATOR.containsMatchIn(stem)
    }

    private fun normalizedMime(raw: String): String =
        raw.substringBefore(';').trim().lowercase()

    /**
     * Parses `(title, artist)` with fallback order:
     * explicit TDLib audio tags -> `"Artist - Title"` in filename -> filename stem -> caption -> [fallbackTitle].
     */
    fun extractTitleAndArtist(
        tagTitle: String?,
        tagPerformer: String?,
        fileName: String?,
        caption: String?,
        fallbackTitle: String,
    ): Pair<String, String> {
        val cleanTitle = tagTitle?.trim().orEmpty()
        val cleanArtist = tagPerformer?.trim().orEmpty()
        val parsed = parseFileName(fileName.orEmpty())
        val captionLine = MediaText.captionOf(caption)
            .lineSequence()
            .firstOrNull { it.isNotBlank() }
            ?.trim()
            .orEmpty()

        val resolvedArtist = when {
            cleanArtist.isNotEmpty() -> cleanArtist
            parsed.second.isNotEmpty() -> parsed.second
            else -> ""
        }
        val resolvedTitle = when {
            cleanTitle.isNotEmpty() && !isGenericAudioName(cleanTitle) -> cleanTitle
            parsed.first.isNotEmpty() && !isGenericAudioName(fileName.orEmpty()) -> parsed.first
            captionLine.isNotEmpty() -> captionLine.take(120)
            else -> fallbackTitle
        }
        return resolvedTitle to resolvedArtist
    }

    /** Splits `"01 - Artist - Song Title.flac"` or `"Artist - Song Title.mp3"` into `(title, artist)`. */
    fun parseFileName(fileName: String): Pair<String, String> {
        val trimmed = fileName.trim()
        if (trimmed.isEmpty()) return "" to ""
        val withoutExt = trimmed.substringBeforeLast('.').ifBlank { trimmed }.trim()
        val stripped = LEADING_TRACK_NUM.replaceFirst(withoutExt, "").trim()
        val match = SEPARATOR.find(stripped) ?: return stripped.replace('_', ' ').trim() to ""
        val artist = stripped.substring(0, match.range.first).replace('_', ' ').trim()
        val title = stripped.substring(match.range.last + 1).replace('_', ' ').trim()
        return if (artist.isNotEmpty() && title.isNotEmpty()) title to artist else stripped.replace('_', ' ').trim() to ""
    }

    /**
     * Merges [incoming] tracks onto [existing] deduplicated by stable `(chatId, messageId)`.
     * Incoming updates overwrite volatile fields (like refreshed [DiscoveredMusicTrack.fileId])
     * while preserving manual additions when matched against a chat source scan.
     */
    fun deduplicateTracks(
        existing: List<DiscoveredMusicTrack>,
        incoming: List<DiscoveredMusicTrack>,
    ): List<DiscoveredMusicTrack> {
        if (incoming.isEmpty()) return existing
        if (existing.isEmpty()) {
            val map = LinkedHashMap<MusicMessageId, DiscoveredMusicTrack>(incoming.size)
            for (track in incoming) {
                val prev = map[track.stableId]
                map[track.stableId] = if (prev == null) track else track.copy(manual = prev.manual || track.manual)
            }
            return map.values.toList()
        }
        val byId = LinkedHashMap<MusicMessageId, DiscoveredMusicTrack>(existing.size + incoming.size)
        for (track in existing) byId[track.stableId] = track
        for (track in incoming) {
            val prev = byId[track.stableId]
            byId[track.stableId] = if (prev == null) track else track.copy(manual = prev.manual || track.manual)
        }
        return byId.values.toList()
    }
}
