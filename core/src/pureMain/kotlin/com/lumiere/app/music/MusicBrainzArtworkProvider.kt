package com.lumiere.app.music

import com.lumiere.app.json.JSONArray
import com.lumiere.app.json.JSONObject
import com.lumiere.app.online.HttpRequest
import com.lumiere.app.online.HttpResponse
import com.lumiere.app.online.HttpTransport
import com.lumiere.app.online.RateLimiter
import com.lumiere.app.online.defaultTransport
import com.lumiere.app.platform.IOException
import com.lumiere.app.platform.Logger
import com.lumiere.app.platform.formEncode
import com.lumiere.app.platform.nowMillis
import kotlinx.coroutines.delay
import kotlin.math.abs
import kotlin.random.Random

/**
 * MusicBrainz WS/2 + Cover Art Archive artwork provider.
 *
 * Enforces MusicBrainz and Cover Art Archive operational rules:
 * - Meaningful User-Agent (`Lumiere/<version> (+https://github.com/westviewz/Lumiere)`)
 * - Minimum 1-second request spacing via serialized [RateLimiter]
 * - Exponential backoff with jitter on HTTP 503, 429, 5xx, and transient I/O errors
 * - Strict confidence scoring (no weak filename-only matches; ambiguous conflicts stay NoMatch)
 * - Image header validation rejecting corrupted/truncated/HTML responses
 */
class MusicBrainzArtworkProvider(
    appVersion: String,
    private val http: HttpTransport = defaultTransport,
    private val now: () -> Long = { nowMillis() },
    private val sleep: suspend (Long) -> Unit = { delay(it) },
    private val musicBrainzGapMs: Long = MIN_REQUEST_GAP_MS,
    private val coverArtGapMs: Long = MIN_REQUEST_GAP_MS,
    private val maxRetries: Int = DEFAULT_MAX_RETRIES,
    private val baseBackoffMs: Long = DEFAULT_BASE_BACKOFF_MS,
    private val jitterMs: (Long) -> Long = { bound -> if (bound <= 0L) 0L else Random.nextLong(bound + 1L) },
) : MusicArtworkProvider {

    override val providerId: String = PROVIDER_ID

    private val userAgent = "Lumiere/$appVersion (+https://github.com/westviewz/Lumiere)"
    private val apiLimiter = RateLimiter(maxOf(musicBrainzGapMs, coverArtGapMs, MIN_REQUEST_GAP_MS), now, sleep)

    override suspend fun lookup(query: ArtworkLookupQuery): MusicArtworkMatchResult {
        if (!hasMinimumSearchMetadata(query)) return MusicArtworkMatchResult.NoMatch

        if (query.existingReleaseId.isNotBlank()) {
            val urls = artworkUrlsForIds(query.existingReleaseId, query.existingReleaseGroupId)
            return MusicArtworkMatchResult.Matched(
                providerId = providerId,
                primaryArtworkUrl = urls.firstOrNull(),
                fallbackArtworkUrls = urls.drop(1),
                mbids = MusicBrainzIds(
                    recordingId = query.existingRecordingId,
                    releaseId = query.existingReleaseId,
                    releaseGroupId = query.existingReleaseGroupId,
                    matchedTitle = query.title,
                    matchedArtist = query.artist,
                    matchedAlbum = query.album,
                    confidence = 1.0,
                ),
            )
        }

        val lucene = buildLuceneQuery(query) ?: return MusicArtworkMatchResult.NoMatch
        val primary = queryRecordings(lucene, query)
        if (primary !is MusicArtworkMatchResult.NoMatch) return primary
        val releaseFallback = buildReleaseFallbackLuceneQuery(query)
        if (releaseFallback != null && releaseFallback != lucene) {
            return queryRecordings(releaseFallback, query)
        }
        return primary
    }

    private suspend fun queryRecordings(
        lucene: String,
        query: ArtworkLookupQuery,
    ): MusicArtworkMatchResult {
        val url = "$MB_BASE/recording?query=${formEncode(lucene)}&fmt=json&limit=$SEARCH_LIMIT"
        val response = executeWithRetry(apiLimiter, url, accept = "application/json")
            ?: return MusicArtworkMatchResult.TransientFailure(reason = "Network failure")

        return when (response.code) {
            in 200..299 -> parseAndMatchRecordings(response.text, query)
            404 -> MusicArtworkMatchResult.NoMatch
            503, 429, in 500..599 -> MusicArtworkMatchResult.TransientFailure(
                code = response.code,
                reason = "MusicBrainz HTTP ${response.code}",
            )
            else -> {
                Logger.w(TAG, "MusicBrainz unexpected status ${response.code}")
                MusicArtworkMatchResult.TransientFailure(code = response.code, reason = "HTTP ${response.code}")
            }
        }
    }

    override suspend fun fetchArtwork(url: String): ArtworkImageFetchResult {
        val initialHost = hostOf(url) ?: return ArtworkImageFetchResult.InvalidImage("Malformed URL")
        if (!url.startsWith("https://") || !isAllowedCoverHost(initialHost)) {
            return ArtworkImageFetchResult.InvalidImage("Disallowed host $initialHost")
        }

        var currentUrl = url
        for (hop in 0..MAX_REDIRECTS) {
            val limiter = if (hostOf(currentUrl) == "coverartarchive.org") apiLimiter else null
            val response = executeWithRetry(limiter, currentUrl, accept = "image/*")
                ?: return ArtworkImageFetchResult.TransientFailure(reason = "Network error")

            if (response.code in REDIRECT_CODES) {
                val location = response.header("location")?.trim().orEmpty()
                if (location.isEmpty()) {
                    return ArtworkImageFetchResult.InvalidImage("Missing redirect location")
                }
                val nextHost = hostOf(location)
                if (!location.startsWith("https://") || nextHost == null || !isAllowedCoverHost(nextHost)) {
                    return ArtworkImageFetchResult.InvalidImage("Unsafe redirect target")
                }
                currentUrl = location
                continue
            }

            return when (response.code) {
                in 200..299 -> validateImageResponse(response)
                404 -> ArtworkImageFetchResult.NotFound
                503, 429, in 500..599 -> ArtworkImageFetchResult.TransientFailure(
                    code = response.code,
                    reason = "CAA HTTP ${response.code}",
                )
                else -> ArtworkImageFetchResult.InvalidImage("CAA status ${response.code}")
            }
        }
        return ArtworkImageFetchResult.TransientFailure(reason = "Too many redirects")
    }

    private suspend fun executeWithRetry(
        limiter: RateLimiter?,
        url: String,
        accept: String,
    ): HttpResponse? {
        var lastResponse: HttpResponse? = null
        val totalAttempts = maxRetries.coerceAtLeast(0) + 1
        for (attempt in 0 until totalAttempts) {
            limiter?.acquire()
            val response = try {
                http.send(
                    HttpRequest(
                        method = "GET",
                        url = url,
                        headers = mapOf(
                            "User-Agent" to userAgent,
                            "Accept" to accept,
                        ),
                    ),
                )
            } catch (e: IOException) {
                if (attempt >= totalAttempts - 1) return null
                sleep(backoffDelayMs(attempt, retryAfterMs = null))
                continue
            }

            if (response.code !in RETRYABLE_CODES) return response
            lastResponse = response
            if (attempt >= totalAttempts - 1) break
            val headerWait = parseRetryAfterMs(response)
            sleep(backoffDelayMs(attempt, retryAfterMs = headerWait))
        }
        return lastResponse
    }

    private fun backoffDelayMs(attempt: Int, retryAfterMs: Long?): Long {
        if (retryAfterMs != null && retryAfterMs > 0L) {
            return retryAfterMs + jitterMs(baseBackoffMs / 4L)
        }
        val exp = baseBackoffMs * (1L shl attempt.coerceAtMost(6))
        val jitter = jitterMs(baseBackoffMs / 2L)
        return (exp + jitter).coerceIn(MIN_REQUEST_GAP_MS, MAX_BACKOFF_MS)
    }

    private fun parseRetryAfterMs(response: HttpResponse): Long? {
        val raw = response.header("retry-after")?.trim() ?: return null
        val sec = raw.toLongOrNull() ?: return null
        return (sec * 1000L).coerceIn(MIN_REQUEST_GAP_MS, MAX_BACKOFF_MS)
    }

    private fun parseAndMatchRecordings(
        jsonText: String,
        query: ArtworkLookupQuery,
    ): MusicArtworkMatchResult {
        val root = runCatching { JSONObject(jsonText) }.getOrNull()
            ?: return MusicArtworkMatchResult.TransientFailure(reason = "Malformed MusicBrainz JSON")
        val recordings = root.optJSONArray("recordings") ?: return MusicArtworkMatchResult.NoMatch
        if (recordings.length() == 0) return MusicArtworkMatchResult.NoMatch

        val scored = ArrayList<ScoredMatch>(recordings.length())
        for (i in 0 until recordings.length()) {
            val rec = recordings.optJSONObject(i) ?: continue
            val candidate = evaluateRecording(rec, query) ?: continue
            scored += candidate
        }
        if (scored.isEmpty()) return MusicArtworkMatchResult.NoMatch

        val sorted = scored.sortedByDescending { it.confidence }
        val top = sorted.first()
        if (top.confidence < MIN_CONFIDENCE) return MusicArtworkMatchResult.NoMatch

        // Guard against genuine ambiguity across conflicting artists or non-equivalent albums.
        val runnerUp = sorted.drop(1).firstOrNull { other ->
            normalizeBase(other.mbids.matchedArtist) != normalizeBase(top.mbids.matchedArtist) ||
                (
                    query.album.isNotBlank() &&
                        other.mbids.releaseGroupId.isNotEmpty() &&
                        other.mbids.releaseGroupId != top.mbids.releaseGroupId &&
                        normalizeBase(stripEditionNoise(other.mbids.matchedAlbum)) != normalizeBase(stripEditionNoise(top.mbids.matchedAlbum))
                    )
        }
        if (runnerUp != null && top.confidence - runnerUp.confidence < AMBIGUITY_MARGIN && top.confidence < HIGH_CONFIDENCE) {
            return MusicArtworkMatchResult.NoMatch
        }

        val urls = top.releaseIds
            .distinct()
            .take(MAX_CANDIDATE_RELEASES)
            .map { "$CAA_BASE/release/$it/front-500" } +
            listOfNotNull(
                top.mbids.releaseGroupId.takeIf { it.isNotBlank() }?.let { "$CAA_BASE/release-group/$it/front-500" },
            )

        return MusicArtworkMatchResult.Matched(
            providerId = providerId,
            primaryArtworkUrl = urls.firstOrNull(),
            fallbackArtworkUrls = urls.drop(1),
            mbids = top.mbids,
        )
    }

    private fun evaluateRecording(rec: JSONObject, query: ArtworkLookupQuery): ScoredMatch? {
        val recId = rec.optString("id").trim()
        val recTitle = rec.optString("title").trim()
        if (recId.isEmpty() || recTitle.isEmpty()) return null

        val cleanedQueryTitle = stripEditionNoise(MusicMetadataNormalizer.cleanTitleForLookup(query.title))
        val titleSim = maxOf(
            textSimilarity(stripEditionNoise(query.title), stripEditionNoise(recTitle)),
            textSimilarity(cleanedQueryTitle, stripEditionNoise(MusicMetadataNormalizer.cleanTitleForLookup(recTitle))),
        )
        if (titleSim < MIN_TITLE_SIMILARITY) return null

        val artistCreditName = extractArtistCredit(rec.optJSONArray("artist-credit"))
        val queryArtistClean = MusicMetadataNormalizer.normalizeComparisonKey(query.artist)
        val isVaQuery = isVariousArtistsLabel(queryArtistClean)

        val artistScore = when {
            queryArtistClean.isEmpty() -> 0.55 // Album-based lookup when artist tag absent
            isVaQuery -> if (isVariousArtistsLabel(artistCreditName)) 0.90 else 0.70
            else -> artistSimilarity(query.artist, rec.optJSONArray("artist-credit"), artistCreditName)
        }
        if (queryArtistClean.isNotEmpty() && !isVaQuery && artistScore < MIN_ARTIST_SIMILARITY) {
            return null
        }

        val recLengthMs = rec.optLong("length", 0L)
        val durationAdjust = if (query.durationSec > 0 && recLengthMs > 0L) {
            val queryMs = query.durationSec * 1000L
            val diffSec = abs(queryMs - recLengthMs) / 1000.0
            when {
                diffSec <= 5.0 -> 0.10
                diffSec <= 15.0 -> 0.05
                diffSec > 45.0 && minOf(queryMs, recLengthMs).toDouble() / maxOf(queryMs, recLengthMs) < 0.70 -> -0.25
                else -> 0.0
            }
        } else {
            0.0
        }

        val rankedReleases = rankReleases(rec.optJSONArray("releases"), query)
        val bestRelease = rankedReleases.firstOrNull()
        val releaseAdjust = bestRelease?.scoreDelta ?: -0.15

        val mbApiBonus = (rec.optInt("score", 0).coerceIn(0, 100) / 100.0) * 0.05
        val rawConfidence = (titleSim * 0.45) + (artistScore * 0.35) + releaseAdjust + durationAdjust + mbApiBonus
        val confidence = rawConfidence.coerceIn(0.0, 1.0)

        val effectiveArtist = artistCreditName.ifBlank { bestRelease?.artistCredit.orEmpty() }
        val mbids = MusicBrainzIds(
            recordingId = recId,
            releaseId = bestRelease?.id.orEmpty(),
            releaseGroupId = bestRelease?.releaseGroupId.orEmpty(),
            year = bestRelease?.year ?: 0,
            matchedTitle = recTitle,
            matchedArtist = effectiveArtist,
            matchedAlbum = bestRelease?.title.orEmpty(),
            isVariousArtists = bestRelease?.isVariousArtists == true || isVariousArtistsLabel(artistCreditName),
            confidence = confidence,
        )

        return ScoredMatch(
            confidence = confidence,
            mbids = mbids,
            releaseIds = rankedReleases.map { it.id },
        )
    }

    private fun rankReleases(array: JSONArray?, query: ArtworkLookupQuery): List<RankedRelease> {
        if (array == null || array.length() == 0) return emptyList()
        val queryAlbumClean = stripEditionNoise(query.album)
        val list = ArrayList<RankedRelease>(array.length())

        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            val id = obj.optString("id").trim()
            val title = obj.optString("title").trim()
            if (id.isEmpty() || title.isEmpty()) continue

            val status = obj.optString("status")
            val rg = obj.optJSONObject("release-group")
            val rgId = rg?.optString("id").orEmpty().trim()
            val primaryType = rg?.optString("primary-type").orEmpty()
            val secondaryTypes = rg?.optJSONArray("secondary-types")?.toList()?.mapNotNull { it?.toString() }.orEmpty()
            val releaseArtist = extractArtistCredit(obj.optJSONArray("artist-credit"))
            val isVa = isVariousArtistsLabel(releaseArtist) || secondaryTypes.any { it.equals("Compilation", ignoreCase = true) }
            val dateYear = obj.optString("date").take(4).toIntOrNull()?.takeIf { it in 1900..2100 } ?: 0

            var score = 0.0
            score += when {
                status.equals("Official", ignoreCase = true) -> 0.12
                status.equals("Bootleg", ignoreCase = true) -> -0.25
                status.equals("Pseudo-Release", ignoreCase = true) -> -0.15
                else -> 0.0
            }

            if (queryAlbumClean.isNotEmpty()) {
                val relAlbumClean = stripEditionNoise(title)
                val albumSim = textSimilarity(queryAlbumClean, relAlbumClean)
                score += when {
                    albumSim >= 0.90 -> 0.22
                    albumSim >= 0.70 -> 0.14
                    albumSim >= 0.45 -> 0.04
                    else -> -0.12
                }
                if (isVa && !isVariousArtistsLabel(query.artist) && albumSim < 0.70) {
                    score -= 0.08
                }
            } else {
                // Without an album tag, prefer official studio albums/singles over compilations/live sets.
                score += when {
                    primaryType.equals("Album", ignoreCase = true) && !isVa && secondaryTypes.none { it.equals("Live", ignoreCase = true) } -> 0.12
                    primaryType.equals("Single", ignoreCase = true) && !isVa -> 0.09
                    primaryType.equals("EP", ignoreCase = true) && !isVa -> 0.08
                    isVa -> -0.05
                    else -> 0.02
                }
            }

            // Require album match when artist was not provided cleanly in the query.
            if (query.artist.isBlank() && queryAlbumClean.isNotEmpty()) {
                val albumSim = textSimilarity(queryAlbumClean, stripEditionNoise(title))
                if (albumSim < MIN_ALBUM_ONLY_SIMILARITY) continue
            }

            list += RankedRelease(
                id = id,
                title = title,
                releaseGroupId = rgId,
                year = dateYear,
                artistCredit = releaseArtist,
                isVariousArtists = isVa,
                scoreDelta = score,
            )
        }

        return list.sortedWith(
            compareByDescending<RankedRelease> { it.scoreDelta }
                .thenBy { it.year == 0 }
                .thenBy { it.year },
        )
    }

    private fun extractArtistCredit(array: JSONArray?): String {
        if (array == null || array.length() == 0) return ""
        val sb = StringBuilder()
        for (i in 0 until array.length()) {
            val credit = array.optJSONObject(i) ?: continue
            val name = credit.optString("name").ifBlank {
                credit.optJSONObject("artist")?.optString("name").orEmpty()
            }
            if (name.isEmpty()) continue
            sb.append(name)
            sb.append(credit.optString("joinphrase"))
        }
        return MusicMetadataNormalizer.cleanDisplayText(sb.toString())
    }

    private fun artistSimilarity(
        queryArtist: String,
        creditArray: JSONArray?,
        joinedCredit: String,
    ): Double {
        val artistVariants = (listOf(stripFeat(queryArtist)) + MusicMetadataNormalizer.splitArtistNames(queryArtist))
            .map { stripFeat(it) }
            .filter { it.isNotBlank() }
            .distinctBy { normalizeBase(it) }
        val cleanJoined = stripFeat(joinedCredit)
        var best = artistVariants.maxOfOrNull { textSimilarity(it, cleanJoined) } ?: 0.0
        if (creditArray != null) {
            for (i in 0 until creditArray.length()) {
                val credit = creditArray.optJSONObject(i) ?: continue
                val individual = credit.optString("name").ifBlank {
                    credit.optJSONObject("artist")?.optString("name").orEmpty()
                }
                if (individual.isNotEmpty()) {
                    for (variant in artistVariants) {
                        best = maxOf(best, textSimilarity(variant, individual))
                    }
                }
            }
        }
        return best
    }

    private fun validateImageResponse(response: HttpResponse): ArtworkImageFetchResult {
        val bytes = response.body
        if (bytes.size < MIN_IMAGE_BYTES || bytes.size > MAX_IMAGE_BYTES) {
            return ArtworkImageFetchResult.InvalidImage("Invalid image byte length: ${bytes.size}")
        }
        val contentType = response.header("content-type")?.substringBefore(';')?.trim()?.lowercase().orEmpty()
        if (contentType.startsWith("text/") || contentType == "application/json" || contentType == "application/xml") {
            return ArtworkImageFetchResult.InvalidImage("Non-image content type: $contentType")
        }
        val detectedMime = detectImageMime(bytes)
            ?: return ArtworkImageFetchResult.InvalidImage("Unrecognized or corrupt image header")
        return ArtworkImageFetchResult.ValidImage(bytes = bytes, mimeType = detectedMime)
    }

    private fun artworkUrlsForIds(releaseId: String, releaseGroupId: String): List<String> {
        val out = ArrayList<String>(2)
        if (releaseId.isNotBlank()) out += "$CAA_BASE/release/${releaseId.trim()}/front-500"
        if (releaseGroupId.isNotBlank()) out += "$CAA_BASE/release-group/${releaseGroupId.trim()}/front-500"
        return out
    }

    private data class ScoredMatch(
        val confidence: Double,
        val mbids: MusicBrainzIds,
        val releaseIds: List<String>,
    )

    private data class RankedRelease(
        val id: String,
        val title: String,
        val releaseGroupId: String,
        val year: Int,
        val artistCredit: String,
        val isVariousArtists: Boolean,
        val scoreDelta: Double,
    )

    companion object {
        private const val TAG = "MusicBrainzArtwork"
        const val PROVIDER_ID = "musicbrainz"
        const val MB_BASE = "https://musicbrainz.org/ws/2"
        const val CAA_BASE = "https://coverartarchive.org"

        /** Enforce at least 1,050 ms between MusicBrainz/CAA calls to stay cleanly under 1 req/s. */
        const val MIN_REQUEST_GAP_MS = 1_050L
        const val DEFAULT_MAX_RETRIES = 2
        const val DEFAULT_BASE_BACKOFF_MS = 1_200L
        private const val MAX_BACKOFF_MS = 30_000L

        private const val SEARCH_LIMIT = 10
        private const val MAX_CANDIDATE_RELEASES = 3
        private const val MAX_REDIRECTS = 4

        const val MIN_CONFIDENCE = 0.68
        private const val HIGH_CONFIDENCE = 0.85
        private const val AMBIGUITY_MARGIN = 0.05
        private const val MIN_TITLE_SIMILARITY = 0.55
        private const val MIN_ARTIST_SIMILARITY = 0.50
        private const val MIN_ALBUM_ONLY_SIMILARITY = 0.65

        const val MIN_IMAGE_BYTES = 64
        const val MAX_IMAGE_BYTES = 4 * 1024 * 1024

        private val RETRYABLE_CODES = setOf(429, 502, 503, 504)
        private val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)

        private val LUCENE_SPECIAL = Regex("""[+\-&|!(){}\[\]^"~*?:\\/]""")
        private val EDITION_TAGS = Regex(
            """\s*[\[(][^)\]]*(?:remaster(?:ed)?|deluxe|super deluxe|expanded|anniversary|collector|special edition|bonus track|explicit|clean|version|edition|mono|stereo|hi-?res)[^)\]]*[\])]\s*""",
            RegexOption.IGNORE_CASE,
        )
        private val FEAT_TAIL = Regex("""\s+(?:feat\.?|ft\.?|featuring)\s+.*$""", RegexOption.IGNORE_CASE)
        private val NON_ALNUM = Regex("""[^\p{L}\p{N}]+""")
        private val VARIOUS_LABELS = setOf("various artists", "various", "va", "compilation")

        /** Rejects bare untitled/weak filename lookups without artist or album anchor. */
        fun hasMinimumSearchMetadata(query: ArtworkLookupQuery): Boolean {
            if (query.existingReleaseId.isNotBlank()) return true
            val title = MusicMetadataNormalizer.cleanDisplayText(query.title)
            if (title.isEmpty() || AudioClassification.isGenericAudioName(title) || title.equals("Untitled track", ignoreCase = true)) {
                return false
            }
            val artist = MusicMetadataNormalizer.cleanDisplayText(query.artist)
            val album = MusicMetadataNormalizer.cleanDisplayText(query.album)
            return artist.isNotEmpty() || album.isNotEmpty()
        }

        internal fun buildLuceneQuery(query: ArtworkLookupQuery): String? {
            val cleanedTitle = MusicMetadataNormalizer.cleanTitleForLookup(query.title)
            val title = sanitizeLuceneTerm(stripEditionNoise(cleanedTitle))
            if (title.isEmpty()) return null
            val primaryArtist = MusicMetadataNormalizer.splitArtistNames(query.artist).firstOrNull().orEmpty()
            val artist = sanitizeLuceneTerm(stripFeat(primaryArtist))
            val album = sanitizeLuceneTerm(stripEditionNoise(query.album))

            return when {
                artist.isNotEmpty() && !isVariousArtistsLabel(artist) -> "recording:\"$title\" AND artist:\"$artist\""
                album.isNotEmpty() -> "recording:\"$title\" AND release:\"$album\""
                else -> null
            }
        }

        internal fun buildReleaseFallbackLuceneQuery(query: ArtworkLookupQuery): String? {
            val cleanedTitle = MusicMetadataNormalizer.cleanTitleForLookup(query.title)
            val title = sanitizeLuceneTerm(stripEditionNoise(cleanedTitle))
            val album = sanitizeLuceneTerm(stripEditionNoise(query.album))
            if (title.isEmpty() || album.isEmpty()) return null
            return "recording:\"$title\" AND release:\"$album\""
        }

        internal fun stripEditionNoise(text: String): String {
            val cleaned = MusicMetadataNormalizer.cleanDisplayText(text)
            if (cleaned.isEmpty()) return ""
            val stripped = EDITION_TAGS.replace(cleaned, " ").trim()
            return MusicMetadataNormalizer.cleanDisplayText(if (stripped.isNotEmpty()) stripped else cleaned)
        }

        internal fun stripFeat(text: String): String {
            val cleaned = MusicMetadataNormalizer.cleanDisplayText(text)
            val stripped = FEAT_TAIL.replace(cleaned, "").trim()
            return if (stripped.isNotEmpty()) stripped else cleaned
        }

        internal fun normalizeBase(text: String): String =
            MusicMetadataNormalizer.normalizeComparisonKey(text)

        internal fun isVariousArtistsLabel(text: String): Boolean =
            normalizeBase(text) in VARIOUS_LABELS

        internal fun textSimilarity(a: String, b: String): Double {
            val normA = normalizeBase(a)
            val normB = normalizeBase(b)
            if (normA.isEmpty() || normB.isEmpty()) return 0.0
            if (normA == normB) return 1.0

            val tokensA = NON_ALNUM.replace(normA, " ").trim().split(' ').filter { it.isNotEmpty() }.toSet()
            val tokensB = NON_ALNUM.replace(normB, " ").trim().split(' ').filter { it.isNotEmpty() }.toSet()
            if (tokensA.isEmpty() || tokensB.isEmpty()) return 0.0

            val intersection = tokensA.intersect(tokensB).size.toDouble()
            val union = tokensA.union(tokensB).size.toDouble()
            val jaccard = intersection / union
            val contained = if (normA.length >= 5 && normB.length >= 5 && (normA.contains(normB) || normB.contains(normA))) 0.85 else 0.0
            return maxOf(jaccard, contained)
        }

        internal fun detectImageMime(bytes: ByteArray): String? {
            if (bytes.size < 12) return null
            if (
                (bytes[0].toInt() and 0xFF) == 0xFF &&
                (bytes[1].toInt() and 0xFF) == 0xD8 &&
                (bytes[2].toInt() and 0xFF) == 0xFF
            ) {
                return "image/jpeg"
            }
            if (
                bytes[0] == 0x89.toByte() &&
                bytes[1] == 0x50.toByte() &&
                bytes[2] == 0x4E.toByte() &&
                bytes[3] == 0x47.toByte() &&
                bytes[4] == 0x0D.toByte() &&
                bytes[5] == 0x0A.toByte() &&
                bytes[6] == 0x1A.toByte() &&
                bytes[7] == 0x0A.toByte()
            ) {
                return "image/png"
            }
            if (matchesAscii(bytes, 0, "RIFF") && matchesAscii(bytes, 8, "WEBP")) {
                return "image/webp"
            }
            if (matchesAscii(bytes, 0, "GIF87a") || matchesAscii(bytes, 0, "GIF89a")) {
                return "image/gif"
            }
            return null
        }

        private fun matchesAscii(bytes: ByteArray, offset: Int, tag: String): Boolean {
            if (offset + tag.length > bytes.size) return false
            for (i in tag.indices) {
                if (bytes[offset + i].toInt().toChar() != tag[i]) return false
            }
            return true
        }

        private fun sanitizeLuceneTerm(raw: String): String =
            MusicMetadataNormalizer.cleanDisplayText(LUCENE_SPECIAL.replace(raw, " "))

        private fun hostOf(url: String): String? {
            val afterScheme = url.substringAfter("://", "")
            if (afterScheme.isEmpty()) return null
            return afterScheme.substringBefore('/').substringBefore(':').lowercase().ifEmpty { null }
        }

        private fun isAllowedCoverHost(host: String): Boolean =
            host == "coverartarchive.org" ||
                host == "archive.org" ||
                host.endsWith(".archive.org")
    }
}
