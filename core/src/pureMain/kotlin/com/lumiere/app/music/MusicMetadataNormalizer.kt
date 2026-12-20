package com.lumiere.app.music

import com.lumiere.app.data.MediaText
import com.lumiere.app.i18n.L
import com.lumiere.app.platform.stripCombiningMarks

/**
 * Pure metadata normalization and artist/album grouping rules for [MusicLibraryTrack].
 *
 * Normalizes messy Telegram filenames, ID3 strings, and whitespace/casing variants for display and
 * grouping while preserving original `raw*` Telegram metadata untouched.
 */
object MusicMetadataNormalizer {

    const val UNKNOWN_ARTIST_KEY = "__unknown_artist__"
    const val UNKNOWN_ALBUM_KEY = "__unknown_album__"

    private const val ARTIST_PREFIX = "artist:"
    private const val ALBUM_PREFIX = "album:"

    private val MULTI_WHITESPACE = Regex("""\s+""")
    private val SEARCH_SEPARATORS = Regex("""[\-_./(),\[\]{}:;'\"&+|]+""")
    private val ZERO_WIDTH = Regex("""[\u200B-\u200D\uFEFF]""")
    private val LEADING_TRACK_NO = Regex("""^\s*(?:track\s*)?(?:\[(\d{1,3})\]|\((\d{1,3})\)|(\d{1,3})\s*[.\-)\]])(?:\s+|(?=\p{L}))""", RegexOption.IGNORE_CASE)
    private val SEGMENT_DASH = Regex("""\s+[-\u2013\u2014|]\s+|\s+-\s+""")
    private val AUDIO_EXT_TAIL = Regex("""\.(?:mp3|flac|m4a|aac|ogg|oga|opus|wav|alac|wma|wv|ape|tta|aiff|aif|mka)\s*$""", RegexOption.IGNORE_CASE)
    private val SOUNDTRACK_PAREN = Regex("""\s*[\[(]\s*(?:from|ost|original\s+motion\s+picture\s+soundtrack|original\s+soundtrack|from\s+["'\u201C\u2018]?[^)\]]+)[\])]""", RegexOption.IGNORE_CASE)
    private val MEDIA_VIDEO_PARENS = Regex("""\s*[\[(][^)\]]*(?:official\s+(?:music\s+)?video|lyric(?:s)?\s+video|audio\s+only|full\s+video|video\s+song|hd\s+video|4k|1080p|720p|320\s*kbps|256\s*kbps|192\s*kbps|128\s*kbps|flac|m4a|mp3|download|masstamilan|musicstore|sensongs|pagalworld|starmusiq|songspk|djpunjab)[^)\]]*[\])]""", RegexOption.IGNORE_CASE)
    private val TRAILING_RIPPER_TAG = Regex(
        """(?:\s*[-_|]\s*(?:musicstore|masstamilan(?:\.[a-z]+)?|sensongs(?:mp3)?(?:\.[a-z]+)?|pagalworld(?:\.[a-z]+)?|starmusiq(?:\.[a-z]+)?|songspk(?:\.[a-z]+)?|djpunjab(?:\.[a-z]+)?|naasongs(?:\.[a-z]+)?|isaimini(?:\.[a-z]+)?|tamiltunes(?:\.[a-z]+)?|kuttyweb(?:\.[a-z]+)?|jiosaavn|gaana|wynk|spotify|itunes(?:\s*rip)?|apple\s*music|\d{2,3}\s*kbps|mp3|flac|aac|m4a|wav|hq|hd|original|official\s*(?:audio|video|lyric)?))$""",
        RegexOption.IGNORE_CASE,
    )
    private val TRAILING_DOMAIN_TOKEN = Regex("""\s*[-_|]\s*[a-z0-9-]+\.(?:com|net|org|in|info|cc|co|me|to|ws|fm|dev|vip|mobi)\s*$""", RegexOption.IGNORE_CASE)
    private val ARTIST_SPLIT = Regex("""\s*(?:;|,|/|\||&|\bfeat\.?\b|\bft\.?\b|\bfeaturing\b|\bwith\b)\s*""", RegexOption.IGNORE_CASE)
    private val PROMO_SUFFIX = Regex(
        """(?:\s*(?:\[(?:320\s*kbps|256\s*kbps|192\s*kbps|128\s*kbps|flac|24bit[^]]*|mp3|wav|official\s+audio|official\s+lyric[^]]*|hd|hq|www\.[^]]+)\]|\((?:320\s*kbps|256\s*kbps|128\s*kbps|official\s+audio|official\s+lyric[^)]*|www\.[^)]+)\)|(?:via\s+)?@[A-Za-z0-9_]{3,}|https?://\S+|t\.me/\S+))+$""",
        RegexOption.IGNORE_CASE,
    )
    private val CAPTION_ARTIST = Regex("""^(?:artist|performer|by)\s*:\s*(.+)$""", RegexOption.IGNORE_CASE)
    private val CAPTION_ALBUM = Regex("""^album\s*:\s*(.+)$""", RegexOption.IGNORE_CASE)

    /** Result of parsing artist, album, title, and leading track number from a filename. */
    data class ParsedFileMetadata(
        val title: String = "",
        val artist: String = "",
        val album: String = "",
        val trackNumber: Int = 0,
    )

    /** Collapses extra whitespace, removes zero-width characters, and trims edges cleanly. */
    fun cleanDisplayText(raw: String): String {
        if (raw.isEmpty()) return ""
        val withoutZeroWidth = ZERO_WIDTH.replace(raw, "")
        return MULTI_WHITESPACE.replace(withoutZeroWidth, " ").trim()
    }

    /** Strips noisy bitrate/channel/URL suffixes from display tags while keeping musical cues. */
    fun stripPromoNoise(raw: String): String {
        val cleaned = cleanDisplayText(raw)
        if (cleaned.isEmpty()) return ""
        val stripped = PROMO_SUFFIX.replace(cleaned, "").trim().trimEnd('-', '\u2013', '\u2014', '|').trim()
        return if (stripped.isNotEmpty()) stripped else cleaned
    }

    /** Strips noisy bitrate/channel/URL suffixes and leading track numbers from a musical title for external lyrics/artwork search. */
    fun cleanTitleForLookup(rawTitle: String, rawFileName: String = ""): String {
        val candidate = cleanDisplayText(rawTitle).ifBlank { normalizeFileNameStem(rawFileName) }
        if (candidate.isEmpty()) return ""
        var work = AUDIO_EXT_TAIL.replace(candidate, "").replace('_', ' ').trim()
        work = extractLeadingTrackNumber(work).second
        var previous: String
        do {
            previous = work
            work = stripPromoNoise(work)
            work = TRAILING_DOMAIN_TOKEN.replace(work, "").trim()
            work = TRAILING_RIPPER_TAG.replace(work, "").trim()
            work = MEDIA_VIDEO_PARENS.replace(work, " ").trim()
            work = SOUNDTRACK_PAREN.replace(work, " ").trim()
            work = cleanDisplayText(work).trimEnd('-', '\u2013', '\u2014', '|').trim()
        } while (work != previous && work.isNotEmpty())
        work = extractLeadingTrackNumber(work).second
        return cleanDisplayText(work).ifBlank { candidate }
    }

    /** Splits combined artist credits (`"Artist A;Artist B"`, `"X feat. Y"`, `"A, B"`) into distinct clean tokens. */
    fun splitArtistNames(rawArtist: String): List<String> {
        var cleaned = stripPromoNoise(rawArtist)
        if (cleaned.isEmpty()) return emptyList()
        cleaned = TRAILING_DOMAIN_TOKEN.replace(cleaned, "").trim()
        cleaned = TRAILING_RIPPER_TAG.replace(cleaned, "").trim()
        if (cleaned.isEmpty()) return emptyList()
        val parts = ARTIST_SPLIT.split(cleaned)
            .map { token ->
                var item = cleanDisplayText(token)
                item = TRAILING_DOMAIN_TOKEN.replace(item, "").trim()
                item = TRAILING_RIPPER_TAG.replace(item, "").trim()
                cleanDisplayText(item)
            }
            .filter { it.isNotEmpty() }
        return if (parts.isEmpty()) listOf(cleaned) else parts.distinctBy { normalizeComparisonKey(it) }
    }

    /** Extracts a leading track number (`1..99`) from `"01 - Title"`, `"01-Title"`, or `"[03] Song"` when present. */
    fun extractLeadingTrackNumber(raw: String): Pair<Int, String> {
        val cleaned = cleanDisplayText(raw)
        val match = LEADING_TRACK_NO.find(cleaned) ?: return 0 to cleaned
        val digits = match.groupValues.drop(1).firstOrNull { it.isNotEmpty() }?.toIntOrNull() ?: 0
        if (digits !in 1..99) return 0 to cleaned
        val remainder = cleaned.substring(match.range.last + 1).trim()
        return if (remainder.isNotEmpty()) digits to remainder else 0 to cleaned
    }

    /** Normalizes filename stems (`_`, scene dot spacing) while keeping decimals and initials intact. */
    fun normalizeFileNameStem(fileName: String): String {
        val trimmed = cleanDisplayText(fileName)
        if (trimmed.isEmpty()) return ""
        val withoutExt = trimmed.substringBeforeLast('.').ifBlank { trimmed }.trim()
        val unUnderscored = withoutExt.replace('_', ' ')
        val dedotted = if (!unUnderscored.contains(' ') && unUnderscored.count { it == '.' } >= 2) {
            unUnderscored.replace('.', ' ')
        } else {
            unUnderscored
        }
        return cleanDisplayText(dedotted)
    }

    /**
     * Parses track number, artist, optional album, and title from common Telegram filename shapes:
     * `"01 - Artist - Title.mp3"`, `"Artist - Album - Title.flac"`, `"Artist - Title.mp3"`.
     */
    fun parseFileMetadata(fileName: String): ParsedFileMetadata {
        val stem = normalizeFileNameStem(fileName)
        if (stem.isEmpty()) return ParsedFileMetadata()
        val (trackNo, withoutNo) = extractLeadingTrackNumber(stem)
        val cleaned = stripPromoNoise(withoutNo)
        val parts = cleaned.split(SEGMENT_DASH).map { cleanDisplayText(it) }.filter { it.isNotEmpty() }
        return when {
            parts.size >= 3 -> ParsedFileMetadata(
                artist = parts[0],
                album = parts[1],
                title = parts.drop(2).joinToString(" - "),
                trackNumber = trackNo,
            )
            parts.size == 2 -> ParsedFileMetadata(
                artist = parts[0],
                title = parts[1],
                trackNumber = trackNo,
            )
            else -> ParsedFileMetadata(
                title = cleaned,
                trackNumber = trackNo,
            )
        }
    }

    /** Canonical case- and diacritic-folded grouping key (`""` if blank). */
    fun normalizeComparisonKey(displayName: String): String {
        val cleaned = cleanDisplayText(displayName)
        if (cleaned.isEmpty()) return ""
        return stripCombiningMarks(cleaned)
            .lowercase()
            .let { MULTI_WHITESPACE.replace(it, " ").trim() }
    }

    /** Folded search key treating `-`, `_`, `.`, `/`, and brackets as spaces so hyphenated filenames match cleanly. */
    fun normalizeSearchKey(raw: String): String {
        val cleaned = cleanDisplayText(raw)
        if (cleaned.isEmpty()) return ""
        return stripCombiningMarks(cleaned)
            .let { SEARCH_SEPARATORS.replace(it, " ") }
            .lowercase()
            .let { MULTI_WHITESPACE.replace(it, " ").trim() }
    }

    /** True when [rawQuery] matches across normalized track metadata or source titles (phrase or all tokens). */
    fun matchesSearchQuery(rawQuery: String, vararg fields: String): Boolean {
        val needle = normalizeSearchKey(rawQuery)
        if (needle.isEmpty()) return true
        val normalizedFields = fields.mapNotNull { field ->
            normalizeSearchKey(field).takeIf { it.isNotEmpty() }
        }
        if (normalizedFields.isEmpty()) return false
        if (normalizedFields.any { it.contains(needle) }) return true
        val tokens = needle.split(' ').filter { it.isNotEmpty() }
        if (tokens.size <= 1) return false
        val combined = normalizedFields.joinToString(" ")
        return tokens.all { token -> combined.contains(token) }
    }

    fun artistGroupingKey(displayArtist: String): String {
        val key = normalizeComparisonKey(displayArtist)
        return if (key.isEmpty()) UNKNOWN_ARTIST_KEY else "$ARTIST_PREFIX$key"
    }

    fun albumGroupingKey(displayAlbum: String, displayAlbumArtist: String): String {
        val albumNorm = normalizeComparisonKey(displayAlbum)
        if (albumNorm.isEmpty()) return UNKNOWN_ALBUM_KEY
        val artistNorm = normalizeComparisonKey(displayAlbumArtist).ifEmpty { UNKNOWN_ARTIST_KEY }
        return "$ALBUM_PREFIX$albumNorm|$artistNorm"
    }

    /**
     * Chooses the cleaner human-facing label when merging two differently cased/spaced names for the
     * same normalized group key (prefers Mixed Case over ALL CAPS or all-lowercase).
     */
    fun choosePreferredDisplayName(existing: String, candidate: String): String {
        val a = cleanDisplayText(existing)
        val b = cleanDisplayText(candidate)
        if (a.isEmpty()) return b
        if (b.isEmpty()) return a
        if (a == b) return a
        val scoreA = displayScore(a)
        val scoreB = displayScore(b)
        return when {
            scoreB > scoreA -> b
            scoreA > scoreB -> a
            else -> if (b.length <= a.length) b else a
        }
    }

    /** Normalizes a newly discovered [DiscoveredMusicTrack], preserving any richer fields on [existing]. */
    fun normalize(
        discovered: DiscoveredMusicTrack,
        existing: MusicLibraryTrack? = null,
        sourceKey: MusicSourceKey? = null,
        nowMs: Long = 0L,
        fallbackTitle: String = L.musicUntitledTrack,
    ): MusicLibraryTrack {
        val rawTitle = discovered.rawTitle.ifEmpty { existing?.rawTitle.orEmpty() }
        val rawPerformer = discovered.rawPerformer.ifEmpty { existing?.rawPerformer.orEmpty() }
        val rawAlbum = discovered.rawAlbum.ifEmpty { existing?.rawAlbum.orEmpty() }
        val rawFileName = discovered.fileName.ifEmpty { existing?.rawFileName.orEmpty() }
        val rawCaption = discovered.caption.ifEmpty { existing?.rawCaption.orEmpty() }

        val parsed = parseFileMetadata(rawFileName)
        val captionMeta = extractCaptionHints(rawCaption)

        val cleanedRawTagTitle = stripPromoNoise(rawTitle)
        val (tagTrackNo, cleanedTagTitleNoNum) = extractLeadingTrackNumber(cleanedRawTagTitle)

        val cleanedPerformer = stripPromoNoise(rawPerformer)
        val resolvedPerformer = cleanedPerformer
            .ifBlank { cleanDisplayText(discovered.artist) }
            .ifBlank { existing?.performer.orEmpty() }

        val resolvedArtist = cleanedPerformer
            .ifBlank { stripPromoNoise(discovered.artist) }
            .ifBlank { parsed.artist }
            .ifBlank { captionMeta.artist }
            .ifBlank { existing?.artist.orEmpty() }

        val resolvedAlbum = stripPromoNoise(rawAlbum)
            .ifBlank { parsed.album }
            .ifBlank { captionMeta.album }
            .ifBlank { existing?.album.orEmpty() }

        val resolvedAlbumArtist = cleanDisplayText(existing?.albumArtist.orEmpty())
            .ifBlank { resolvedArtist }

        val cleanedDiscoveredTitle = stripPromoNoise(discovered.title)
        val parsedStemTitle = parseFileMetadata(rawFileName).title
        val preferParsedFileTitle = rawTitle.isEmpty() &&
            parsed.title.isNotEmpty() &&
            !AudioClassification.isGenericAudioName(rawFileName) &&
            (
                parsed.album.isNotEmpty() ||
                    cleanedDiscoveredTitle.isEmpty() ||
                    cleanedDiscoveredTitle == fallbackTitle ||
                    cleanedDiscoveredTitle == parsedStemTitle ||
                    discovered.title.contains('_')
                )
        val resolvedTitle = when {
            cleanedTagTitleNoNum.isNotEmpty() && !AudioClassification.isGenericAudioName(cleanedTagTitleNoNum) -> cleanedTagTitleNoNum
            preferParsedFileTitle -> parsed.title
            cleanedDiscoveredTitle.isNotEmpty() && !AudioClassification.isGenericAudioName(cleanedDiscoveredTitle) && cleanedDiscoveredTitle != fallbackTitle ->
                extractLeadingTrackNumber(cleanedDiscoveredTitle).second
            parsed.title.isNotEmpty() && !AudioClassification.isGenericAudioName(rawFileName) -> parsed.title
            captionMeta.fallbackTitle.isNotEmpty() -> captionMeta.fallbackTitle
            existing != null && existing.title.isNotBlank() && existing.title != fallbackTitle -> existing.title
            else -> fallbackTitle
        }

        val resolvedTrackNumber = when {
            existing != null && existing.trackNumber > 0 -> existing.trackNumber
            tagTrackNo > 0 -> tagTrackNo
            else -> parsed.trackNumber
        }

        val nextSourceKeys = if (sourceKey != null) {
            existing?.sourceKeys.orEmpty() + sourceKey
        } else {
            existing?.sourceKeys.orEmpty()
        }

        val effectiveArtistKey = artistGroupingKey(resolvedArtist)
        val effectiveAlbumKey = albumGroupingKey(resolvedAlbum, resolvedAlbumArtist)

        return MusicLibraryTrack(
            chatId = discovered.chatId,
            messageId = discovered.messageId,
            profileFolder = discovered.profileFolder ?: existing?.profileFolder,
            topicId = if (discovered.topicId != 0) discovered.topicId else (existing?.topicId ?: 0),
            albumId = if (discovered.albumId != 0L) discovered.albumId else (existing?.albumId ?: 0L),
            sourceKeys = nextSourceKeys,
            sourceKind = discovered.sourceKind,
            manual = (existing?.manual == true) || discovered.manual,
            cachedFileId = if (discovered.fileId > 0) discovered.fileId else (existing?.cachedFileId ?: 0),
            rawTitle = rawTitle,
            rawPerformer = rawPerformer,
            rawAlbum = rawAlbum,
            rawFileName = rawFileName,
            rawCaption = rawCaption,
            title = resolvedTitle,
            artist = resolvedArtist,
            performer = resolvedPerformer.ifBlank { resolvedArtist },
            album = resolvedAlbum,
            albumArtist = resolvedAlbumArtist,
            trackNumber = resolvedTrackNumber,
            discNumber = existing?.discNumber ?: 0,
            year = existing?.year ?: 0,
            genre = existing?.genre.orEmpty(),
            artistKey = effectiveArtistKey,
            albumKey = effectiveAlbumKey,
            fileName = cleanDisplayText(rawFileName),
            mimeType = discovered.mimeType.ifBlank { existing?.mimeType.orEmpty() },
            format = discovered.format.ifBlank { existing?.format.orEmpty() },
            durationSec = if (discovered.durationSec > 0) discovered.durationSec else (existing?.durationSec ?: 0),
            sizeBytes = if (discovered.sizeBytes > 0L) discovered.sizeBytes else (existing?.sizeBytes ?: 0L),
            thumbnailFileId = discovered.thumbnailFileId.coerceAtLeast(0),
            miniThumbnail = when {
                discovered.miniThumbnail == null -> existing?.miniThumbnail
                existing?.miniThumbnail != null && discovered.miniThumbnail.contentEquals(existing.miniThumbnail) ->
                    existing.miniThumbnail
                else -> discovered.miniThumbnail
            },
            hasEmbeddedArtwork = existing?.hasEmbeddedArtwork == true ||
                discovered.miniThumbnail != null ||
                discovered.thumbnailFileId > 0,
            canBeSaved = discovered.canBeSaved,
            availability = MusicTrackAvailability.Available,
            unavailableReason = null,
            telegramDateSec = if (discovered.date > 0) discovered.date else (existing?.telegramDateSec ?: 0),
            addedAtMs = existing?.addedAtMs?.takeIf { it > 0L } ?: nowMs,
            updatedAtMs = nowMs,
            lastVerifiedAtMs = nowMs,
            lastPlayedAtMs = existing?.lastPlayedAtMs ?: 0L,
            playCount = existing?.playCount ?: 0,
            recordingMbid = existing?.recordingMbid.orEmpty(),
            albumMbid = existing?.albumMbid.orEmpty(),
            releaseGroupMbid = existing?.releaseGroupMbid.orEmpty(),
            artworkPriority = when {
                existing?.artworkCacheKey?.isNotBlank() == true ->
                    if (existing.artworkPriority == ArtworkSourcePriority.Embedded) {
                        ArtworkSourcePriority.Embedded
                    } else {
                        ArtworkSourcePriority.RemoteProvider
                    }
                discovered.thumbnailFileId > 0 ||
                    discovered.miniThumbnail != null || existing?.miniThumbnail != null -> ArtworkSourcePriority.TelegramHint
                else -> ArtworkSourcePriority.Placeholder
            },
            artworkUrl = existing?.artworkUrl.orEmpty(),
            artworkCacheKey = existing?.artworkCacheKey.orEmpty(),
            artworkMetadataHash = existing?.artworkMetadataHash.orEmpty(),
            artworkCheckedAtMs = existing?.artworkCheckedAtMs ?: 0L,
        )
    }

    /** Re-normalizes grouping keys after editing [track] metadata (artist, album, title). */
    fun refreshGroupingKeys(track: MusicLibraryTrack, fallbackTitle: String = L.musicUntitledTrack): MusicLibraryTrack {
        val cleanTitle = cleanDisplayText(track.title).ifBlank { fallbackTitle }
        val cleanArtist = cleanDisplayText(track.artist)
        val cleanAlbum = cleanDisplayText(track.album)
        val cleanAlbumArtist = cleanDisplayText(track.albumArtist).ifBlank { cleanArtist }
        return track.copy(
            title = cleanTitle,
            artist = cleanArtist,
            performer = cleanDisplayText(track.performer).ifBlank { cleanArtist },
            album = cleanAlbum,
            albumArtist = cleanAlbumArtist,
            artistKey = artistGroupingKey(cleanArtist),
            albumKey = albumGroupingKey(cleanAlbum, cleanAlbumArtist),
        )
    }

    /** Derives canonical deduplicated artist groups from active library tracks. */
    fun buildArtistGroups(
        tracks: Collection<MusicLibraryTrack>,
        unknownArtistLabel: String = L.musicUnknownArtist,
    ): List<MusicArtistGroup> {
        val active = tracks.filter { it.isActiveInLibrary }
        if (active.isEmpty()) return emptyList()

        val normAlbumCache = HashMap<MusicMessageId, String>(active.size)
        val normTitleCache = HashMap<MusicMessageId, String>(active.size)
        for (track in active) {
            normAlbumCache[track.stableId] = normalizeComparisonKey(track.album)
            normTitleCache[track.stableId] = normalizeComparisonKey(track.title)
        }

        val grouped = LinkedHashMap<String, MutableList<MusicLibraryTrack>>()
        for (track in active) {
            grouped.getOrPut(track.artistKey) { ArrayList() }.add(track)
        }

        val result = ArrayList<MusicArtistGroup>(grouped.size)
        for ((key, members) in grouped) {
            val isUnknown = key == UNKNOWN_ARTIST_KEY
            val displayName = if (isUnknown) {
                unknownArtistLabel
            } else {
                var preferred = members.first().artist
                for (m in members) preferred = choosePreferredDisplayName(preferred, m.artist)
                preferred.ifBlank { unknownArtistLabel }
            }
            val ordered = members.sortedWith(
                compareBy<MusicLibraryTrack>(
                    { it.albumKey == UNKNOWN_ALBUM_KEY },
                    { normAlbumCache[it.stableId].orEmpty() },
                    { if (it.discNumber > 0) it.discNumber else Int.MAX_VALUE },
                    { if (it.trackNumber > 0) it.trackNumber else Int.MAX_VALUE },
                    { normTitleCache[it.stableId].orEmpty() },
                    { it.messageId },
                ),
            )
            val realAlbums = ordered.map { it.albumKey }.filter { it != UNKNOWN_ALBUM_KEY }.distinct().size
            val representative = ordered.firstOrNull {
                it.artworkCacheKey.isNotBlank() || it.thumbnailFileId > 0 || it.miniThumbnail != null
            }?.stableId ?: ordered.firstOrNull()?.stableId
            result += MusicArtistGroup(
                key = key,
                displayName = displayName,
                isUnknown = isUnknown,
                trackCount = ordered.size,
                albumCount = realAlbums,
                totalDurationSec = ordered.sumOf { it.durationSec.coerceAtLeast(0) },
                trackIds = ordered.map { it.stableId },
                representativeTrackId = representative,
            )
        }

        val artistSortKeys = result.associate { it.key to normalizeComparisonKey(it.displayName) }
        return result.sortedWith(
            compareBy<MusicArtistGroup>(
                { it.isUnknown },
                { artistSortKeys[it.key].orEmpty() },
            ),
        )
    }

    /** Derives canonical deduplicated album groups from active library tracks. */
    fun buildAlbumGroups(
        tracks: Collection<MusicLibraryTrack>,
        unknownArtistLabel: String = L.musicUnknownArtist,
        unknownAlbumLabel: String = L.musicUnknownAlbum,
    ): List<MusicAlbumGroup> {
        val active = tracks.filter { it.isActiveInLibrary }
        if (active.isEmpty()) return emptyList()

        val normTitleCache = HashMap<MusicMessageId, String>(active.size)
        for (track in active) {
            normTitleCache[track.stableId] = normalizeComparisonKey(track.title)
        }

        val grouped = LinkedHashMap<String, MutableList<MusicLibraryTrack>>()
        for (track in active) {
            grouped.getOrPut(track.albumKey) { ArrayList() }.add(track)
        }

        val result = ArrayList<MusicAlbumGroup>(grouped.size)
        for ((key, members) in grouped) {
            val isUnknown = key == UNKNOWN_ALBUM_KEY
            val displayName = if (isUnknown) {
                unknownAlbumLabel
            } else {
                var preferred = members.first().album
                for (m in members) preferred = choosePreferredDisplayName(preferred, m.album)
                preferred.ifBlank { unknownAlbumLabel }
            }
            val artistKey = if (isUnknown) {
                UNKNOWN_ARTIST_KEY
            } else {
                artistGroupingKey(members.firstOrNull { it.albumArtist.isNotBlank() }?.albumArtist ?: members.first().artist)
            }
            val artistDisplayName = if (artistKey == UNKNOWN_ARTIST_KEY) {
                unknownArtistLabel
            } else {
                var preferredArtist = ""
                for (m in members) {
                    val candidate = m.albumArtist.ifBlank { m.artist }
                    if (artistGroupingKey(candidate) == artistKey) {
                        preferredArtist = choosePreferredDisplayName(preferredArtist, candidate)
                    }
                }
                preferredArtist.ifBlank { unknownArtistLabel }
            }
            val ordered = members.sortedWith(
                compareBy<MusicLibraryTrack>(
                    { if (it.discNumber > 0) it.discNumber else Int.MAX_VALUE },
                    { if (it.trackNumber > 0) it.trackNumber else Int.MAX_VALUE },
                    { normTitleCache[it.stableId].orEmpty() },
                    { it.messageId },
                ),
            )
            val representative = ordered.firstOrNull {
                it.artworkCacheKey.isNotBlank() || it.thumbnailFileId > 0 || it.miniThumbnail != null
            }?.stableId ?: ordered.firstOrNull()?.stableId
            val albumYear = ordered.maxOfOrNull { it.year } ?: 0
            result += MusicAlbumGroup(
                key = key,
                displayName = displayName,
                artistKey = artistKey,
                artistDisplayName = artistDisplayName,
                isUnknown = isUnknown,
                year = albumYear,
                trackCount = ordered.size,
                totalDurationSec = ordered.sumOf { it.durationSec.coerceAtLeast(0) },
                trackIds = ordered.map { it.stableId },
                representativeTrackId = representative,
            )
        }

        val albumSortKeys = result.associate { it.key to normalizeComparisonKey(it.displayName) }
        val albumArtistSortKeys = result.associate { it.key to normalizeComparisonKey(it.artistDisplayName) }
        return result.sortedWith(
            compareBy<MusicAlbumGroup>(
                { it.isUnknown },
                { albumSortKeys[it.key].orEmpty() },
                { albumArtistSortKeys[it.key].orEmpty() },
            ),
        )
    }

    private data class CaptionHints(
        val artist: String = "",
        val album: String = "",
        val fallbackTitle: String = "",
    )

    private fun extractCaptionHints(caption: String): CaptionHints {
        val cleaned = MediaText.captionOf(caption)
        if (cleaned.isEmpty()) return CaptionHints()
        var artist = ""
        var album = ""
        var firstMeaningful = ""
        for (rawLine in cleaned.lineSequence()) {
            val line = cleanDisplayText(rawLine)
            if (line.isEmpty()) continue
            val aMatch = CAPTION_ARTIST.matchEntire(line)
            if (aMatch != null) {
                if (artist.isEmpty()) artist = stripPromoNoise(aMatch.groupValues[1])
                continue
            }
            val alMatch = CAPTION_ALBUM.matchEntire(line)
            if (alMatch != null) {
                if (album.isEmpty()) album = stripPromoNoise(alMatch.groupValues[1])
                continue
            }
            if (firstMeaningful.isEmpty()) {
                firstMeaningful = stripPromoNoise(line).take(120)
            }
        }
        return CaptionHints(artist = artist, album = album, fallbackTitle = firstMeaningful)
    }

    private fun displayScore(text: String): Int {
        var upper = 0
        var lower = 0
        for (ch in text) {
            if (ch.isUpperCase()) upper++ else if (ch.isLowerCase()) lower++
        }
        return when {
            upper > 0 && lower > 0 -> 3 // Mixed case wins cleanly over all-lower or ALL CAPS
            upper > 0 -> 2
            lower > 0 -> 1
            else -> 0
        }
    }
}
