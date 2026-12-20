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
import kotlin.math.roundToInt
import kotlin.random.Random

/**
 * Direct LRCLIB (`https://lrclib.net`) lyrics provider without any custom backend or API key.
 *
 * Queries `/api/get` when definitive track + artist + (album or duration) metadata exists, and
 * falls back to `/api/search` when `/api/get` misses or metadata is partial. Enforces strict
 * title/artist/duration matching so unrelated or out-of-sync lyrics are rejected cleanly.
 */
class LrclibLyricsProvider(
    appVersion: String,
    private val http: HttpTransport = defaultTransport,
    private val now: () -> Long = { nowMillis() },
    private val sleep: suspend (Long) -> Unit = { delay(it) },
    requestGapMs: Long = MIN_REQUEST_GAP_MS,
    private val maxRetries: Int = DEFAULT_MAX_RETRIES,
    private val baseBackoffMs: Long = DEFAULT_BASE_BACKOFF_MS,
    private val jitterMs: (Long) -> Long = { bound -> if (bound <= 0L) 0L else Random.nextLong(bound + 1L) },
) : MusicLyricsProvider {

    override val providerId: String = PROVIDER_ID

    private val clientId = "Lumiere/$appVersion (+https://github.com/westviewz/Lumiere)"
    private val limiter = RateLimiter(requestGapMs.coerceAtLeast(MIN_REQUEST_GAP_MS), now, sleep)

    override suspend fun lookup(query: LyricsLookupQuery): MusicLyricsLookupResult {
        if (!hasMinimumMetadata(query)) return MusicLyricsLookupResult.NotFound

        val lookupTitle = MusicBrainzArtworkProvider.stripEditionNoise(
            MusicMetadataNormalizer.cleanTitleForLookup(query.title),
        )
        val artistTokens = MusicMetadataNormalizer.splitArtistNames(query.artist)
        val cleanArtist = artistTokens.firstOrNull().orEmpty()
        val cleanAlbum = MusicBrainzArtworkProvider.stripEditionNoise(query.album)
        val hasConcreteArtist = cleanArtist.isNotBlank() && !MusicBrainzArtworkProvider.isVariousArtistsLabel(cleanArtist)

        // 1. Exact GET lookup first when artist and (album or duration) are known.
        if (hasConcreteArtist && (cleanAlbum.isNotBlank() || query.durationSec > 0)) {
            val getUrl = buildGetUrl(lookupTitle, cleanArtist, cleanAlbum, query.durationSec)
            val getResp = executeWithRetry(getUrl)
                ?: return MusicLyricsLookupResult.TransientFailure(reason = "Network failure")

            when (getResp.code) {
                in 200..299 -> {
                    val obj = runCatching { JSONObject(getResp.text) }.getOrNull()
                        ?: return MusicLyricsLookupResult.TransientFailure(getResp.code, "Malformed LRCLIB JSON")
                    val exactCandidate = evaluateRecord(obj, query)
                    if (exactCandidate != null && exactCandidate.confidence >= MIN_CONFIDENCE) {
                        return MusicLyricsLookupResult.Found(exactCandidate.document)
                    }
                    // Fall through to search if /api/get returned an unusable or mismatched entry.
                }
                404 -> Unit
                429, in 500..599 -> return MusicLyricsLookupResult.TransientFailure(
                    code = getResp.code,
                    reason = "LRCLIB HTTP ${getResp.code}",
                )
                else -> return MusicLyricsLookupResult.TransientFailure(
                    code = getResp.code,
                    reason = "LRCLIB HTTP ${getResp.code}",
                )
            }
        }

        // 2. Primary structured search (cleaned title + primary artist or album).
        val titleCandidates = buildTitleCandidates(lookupTitle, query.title)
        val primarySearch = searchUrlResult(
            url = buildSearchUrl(titleCandidates.first(), cleanArtist, cleanAlbum, hasConcreteArtist),
            query = query,
        )
        if (primarySearch is MusicLyricsLookupResult.Found || primarySearch is MusicLyricsLookupResult.TransientFailure) {
            return primarySearch
        }

        // 3. Fallback lookups for uncleaned hyphen/ripper tags, multi-artist credits, or composer vs singer mismatches.
        val triedUrls = HashSet<String>(4).apply {
            add(buildSearchUrl(titleCandidates.first(), cleanArtist, cleanAlbum, hasConcreteArtist))
        }
        val fallbackUrls = buildList {
            for (candTitle in titleCandidates.drop(1)) {
                add(buildSearchUrl(candTitle, cleanArtist, cleanAlbum, hasConcreteArtist))
            }
            if (hasConcreteArtist) {
                add(buildTitleOnlySearchUrl(titleCandidates.first()))
                if (titleCandidates.first().isNotBlank()) {
                    add(buildGeneralSearchUrl("${titleCandidates.first()} $cleanArtist"))
                }
            }
        }
        for (url in fallbackUrls) {
            if (!triedUrls.add(url)) continue
            when (val res = searchUrlResult(url, query)) {
                is MusicLyricsLookupResult.Found -> return res
                is MusicLyricsLookupResult.TransientFailure -> return res
                MusicLyricsLookupResult.NotFound -> Unit
            }
        }
        return MusicLyricsLookupResult.NotFound
    }

    private suspend fun searchUrlResult(url: String, query: LyricsLookupQuery): MusicLyricsLookupResult {
        val resp = executeWithRetry(url)
            ?: return MusicLyricsLookupResult.TransientFailure(reason = "Network failure")
        return when (resp.code) {
            in 200..299 -> parseAndScoreSearchResults(resp.text, query)
            404 -> MusicLyricsLookupResult.NotFound
            429, in 500..599 -> MusicLyricsLookupResult.TransientFailure(
                code = resp.code,
                reason = "LRCLIB HTTP ${resp.code}",
            )
            else -> {
                Logger.w(TAG, "LRCLIB unexpected status ${resp.code}")
                MusicLyricsLookupResult.TransientFailure(code = resp.code, reason = "HTTP ${resp.code}")
            }
        }
    }

    private suspend fun executeWithRetry(url: String): HttpResponse? {
        var lastResponse: HttpResponse? = null
        val totalAttempts = maxRetries.coerceAtLeast(0) + 1
        for (attempt in 0 until totalAttempts) {
            limiter.acquire()
            val response = try {
                http.send(
                    HttpRequest(
                        method = "GET",
                        url = url,
                        headers = mapOf(
                            "User-Agent" to clientId,
                            "Lrclib-Client" to clientId,
                            "Accept" to "application/json",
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
            sleep(backoffDelayMs(attempt, retryAfterMs = parseRetryAfterMs(response)))
        }
        return lastResponse
    }

    private fun parseAndScoreSearchResults(
        jsonText: String,
        query: LyricsLookupQuery,
    ): MusicLyricsLookupResult {
        val array = runCatching { JSONArray(jsonText) }.getOrNull()
            ?: return MusicLyricsLookupResult.TransientFailure(reason = "Malformed LRCLIB search JSON")
        if (array.length() == 0) return MusicLyricsLookupResult.NotFound

        val scored = ArrayList<ScoredLyrics>(array.length())
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            val evaluated = evaluateRecord(obj, query) ?: continue
            scored += evaluated
        }
        if (scored.isEmpty()) return MusicLyricsLookupResult.NotFound

        val sorted = scored.sortedWith(
            compareByDescending<ScoredLyrics> { it.totalScore }
                .thenByDescending { it.document.kind == LyricsKind.Synced },
        )
        val top = sorted.first()
        if (top.confidence < MIN_CONFIDENCE) return MusicLyricsLookupResult.NotFound

        // Guard against conflicting artists, or conflicting albums when artist cannot disambiguate.
        val queryArtistNorm = MusicMetadataNormalizer.normalizeComparisonKey(query.artist)
        val noConcreteArtist = queryArtistNorm.isEmpty() || MusicBrainzArtworkProvider.isVariousArtistsLabel(queryArtistNorm)
        val conflict = sorted.drop(1).firstOrNull { other ->
            val diffArtist = MusicBrainzArtworkProvider.normalizeBase(other.document.matchedArtist) !=
                MusicBrainzArtworkProvider.normalizeBase(top.document.matchedArtist)
            val diffAlbum = query.album.isNotBlank() &&
                MusicBrainzArtworkProvider.normalizeBase(MusicBrainzArtworkProvider.stripEditionNoise(other.document.matchedAlbum)) !=
                MusicBrainzArtworkProvider.normalizeBase(MusicBrainzArtworkProvider.stripEditionNoise(top.document.matchedAlbum))
            val diffDuration = other.document.durationSec > 0 && top.document.durationSec > 0 &&
                abs(other.document.durationSec - top.document.durationSec) > 5
            diffArtist || (diffAlbum && (noConcreteArtist || diffDuration))
        }
        if (conflict != null &&
            top.confidence - conflict.confidence < AMBIGUITY_MARGIN &&
            top.confidence < HIGH_CONFIDENCE
        ) {
            return MusicLyricsLookupResult.NotFound
        }

        return MusicLyricsLookupResult.Found(top.document)
    }

    private fun evaluateRecord(
        obj: JSONObject,
        query: LyricsLookupQuery,
    ): ScoredLyrics? {
        val recTitle = obj.optString("trackName").ifBlank { obj.optString("name") }.trim()
        val recArtist = obj.optString("artistName").trim()
        val recAlbum = obj.optString("albumName").trim()
        if (recTitle.isEmpty()) return null

        val rawSynced = if (obj.isNull("syncedLyrics")) "" else obj.optString("syncedLyrics")
        val rawPlain = if (obj.isNull("plainLyrics")) "" else obj.optString("plainLyrics")
        val instrumental = obj.optBoolean("instrumental", false)

        val parsedLrc = LrcParser.parse(rawSynced)
        val plainLines = LrcParser.parsePlainLines(rawPlain).ifEmpty {
            if (parsedLrc.lines.isNotEmpty()) parsedLrc.lines.map { it.text } else emptyList()
        }
        val kind = when {
            parsedLrc.lines.isNotEmpty() -> LyricsKind.Synced
            plainLines.isNotEmpty() -> LyricsKind.Plain
            instrumental -> LyricsKind.Instrumental
            else -> return null
        }

        val cleanedQueryTitle = MusicBrainzArtworkProvider.stripEditionNoise(
            MusicMetadataNormalizer.cleanTitleForLookup(query.title),
        )
        val cleanedRecTitle = MusicBrainzArtworkProvider.stripEditionNoise(
            MusicMetadataNormalizer.cleanTitleForLookup(recTitle),
        )
        val titleSim = maxOf(
            MusicBrainzArtworkProvider.textSimilarity(
                MusicBrainzArtworkProvider.stripEditionNoise(query.title),
                MusicBrainzArtworkProvider.stripEditionNoise(recTitle),
            ),
            MusicBrainzArtworkProvider.textSimilarity(cleanedQueryTitle, cleanedRecTitle),
            bestSegmentTitleSimilarity(cleanedQueryTitle, cleanedRecTitle),
        )
        if (titleSim < MIN_TITLE_SIMILARITY) return null

        val queryArtistClean = MusicMetadataNormalizer.normalizeComparisonKey(query.artist)
        val isVaQuery = MusicBrainzArtworkProvider.isVariousArtistsLabel(queryArtistClean)
        val queryArtists = MusicMetadataNormalizer.splitArtistNames(query.artist)
        val recArtists = MusicMetadataNormalizer.splitArtistNames(recArtist)
        val artistSim = when {
            queryArtistClean.isEmpty() -> 0.55
            isVaQuery -> if (MusicBrainzArtworkProvider.isVariousArtistsLabel(recArtist)) 0.90 else 0.70
            else -> {
                var best = MusicBrainzArtworkProvider.textSimilarity(
                    MusicBrainzArtworkProvider.stripFeat(query.artist),
                    MusicBrainzArtworkProvider.stripFeat(recArtist),
                )
                for (qa in queryArtists) {
                    for (ra in recArtists) {
                        best = maxOf(best, MusicBrainzArtworkProvider.textSimilarity(qa, ra))
                    }
                }
                best
            }
        }

        val queryAlbumClean = MusicBrainzArtworkProvider.stripEditionNoise(query.album)
        val recAlbumClean = MusicBrainzArtworkProvider.stripEditionNoise(recAlbum)
        val albumSim = if (queryAlbumClean.isNotEmpty() && recAlbumClean.isNotEmpty()) {
            MusicBrainzArtworkProvider.textSimilarity(queryAlbumClean, recAlbumClean)
        } else {
            0.0
        }

        val recDurationDouble = obj.optDouble("duration", 0.0)
        val recDurationSec = if (!recDurationDouble.isNaN() && recDurationDouble > 0.0) {
            recDurationDouble.roundToInt()
        } else {
            0
        }
        val durationDiffSec = if (query.durationSec > 0 && recDurationSec > 0) abs(query.durationSec - recDurationSec) else null

        val strongAlbumAndDurationFallback = queryArtistClean.isNotEmpty() &&
            !isVaQuery &&
            albumSim >= 0.85 &&
            titleSim >= 0.88 &&
            (durationDiffSec == null || durationDiffSec <= 4)

        if (queryArtistClean.isNotEmpty() && !isVaQuery && artistSim < MIN_ARTIST_SIMILARITY && !strongAlbumAndDurationFallback) {
            return null
        }

        // Compilation / artistless lookups require stronger title + album alignment.
        if (queryArtistClean.isEmpty() || isVaQuery) {
            if (albumSim < MIN_ALBUM_ONLY_SIMILARITY || titleSim < 0.80) return null
        }

        val durationAdjust = if (durationDiffSec != null) {
            if (kind == LyricsKind.Synced && durationDiffSec > MAX_SYNCED_DURATION_DRIFT_SEC) return null
            if (durationDiffSec > MAX_PLAIN_DURATION_DRIFT_SEC) return null
            when {
                durationDiffSec <= 3 -> 0.14
                durationDiffSec <= 10 -> 0.08
                durationDiffSec > 15 -> -0.10
                else -> 0.0
            }
        } else {
            0.0
        }

        val albumAdjust = when {
            queryAlbumClean.isEmpty() || recAlbumClean.isEmpty() -> 0.04
            albumSim >= 0.85 -> 0.10
            albumSim >= 0.65 -> 0.05
            albumSim < 0.35 -> -0.04
            else -> 0.0
        }

        val effectiveArtistWeight = if (strongAlbumAndDurationFallback && artistSim < 0.55) 0.55 else artistSim
        val confidence = ((titleSim * 0.45) + (effectiveArtistWeight * 0.35) + albumAdjust + durationAdjust).coerceIn(0.0, 1.0)
        val syncTieBonus = when (kind) {
            LyricsKind.Synced -> 0.03
            LyricsKind.Plain -> 0.01
            else -> 0.0
        }

        val doc = MusicLyricsDocument(
            providerId = providerId,
            externalId = obj.optLong("id", 0L).takeIf { it > 0L }?.toString().orEmpty(),
            kind = kind,
            matchedTitle = recTitle,
            matchedArtist = recArtist,
            matchedAlbum = recAlbum,
            durationSec = recDurationSec,
            instrumental = instrumental,
            rawSyncedLrc = rawSynced,
            syncedLines = parsedLrc.lines,
            plainLines = plainLines,
            rawPlainLyrics = rawPlain,
            offsetMs = parsedLrc.offsetMs,
            confidence = confidence,
            fetchedAtMs = now(),
        )
        return ScoredLyrics(
            document = doc,
            confidence = confidence,
            totalScore = confidence + syncTieBonus,
        )
    }

    private fun buildGetUrl(
        title: String,
        artist: String,
        album: String,
        durationSec: Int,
    ): String = buildString {
        append(BASE_URL).append("/get")
        append("?track_name=").append(formEncode(title))
        append("&artist_name=").append(formEncode(artist))
        if (album.isNotBlank()) append("&album_name=").append(formEncode(album))
        if (durationSec > 0) append("&duration=").append(durationSec)
    }

    private fun buildSearchUrl(
        title: String,
        artist: String,
        album: String,
        hasConcreteArtist: Boolean,
    ): String = buildString {
        append(BASE_URL).append("/search")
        append("?track_name=").append(formEncode(title))
        if (hasConcreteArtist) {
            append("&artist_name=").append(formEncode(artist))
        } else if (album.isNotBlank()) {
            append("&album_name=").append(formEncode(album))
        }
    }

    private fun buildTitleOnlySearchUrl(title: String): String =
        "$BASE_URL/search?track_name=${formEncode(title)}"

    private fun buildGeneralSearchUrl(query: String): String =
        "$BASE_URL/search?q=${formEncode(query)}"

    private fun buildTitleCandidates(cleanedTitle: String, rawTitle: String): List<String> {
        val list = ArrayList<String>(4)
        fun addUnique(s: String) {
            val t = MusicMetadataNormalizer.cleanDisplayText(s)
            if (t.length >= 2 && list.none { it.equals(t, ignoreCase = true) }) list += t
        }
        addUnique(cleanedTitle)
        // If unspaced hyphen/pipe ripper suffix remains (e.g. "Chiri Thottu-UnknownRip"), try left segment
        val dashCut = cleanedTitle.substringBeforeLast('-').trim()
        if (cleanedTitle.contains('-') && !cleanedTitle.contains(" - ") && dashCut.length >= 3) {
            addUnique(dashCut)
        }
        val spacedSplit = cleanedTitle.split(" - ").map { it.trim() }.filter { it.length >= 2 }
        if (spacedSplit.size >= 2) {
            addUnique(spacedSplit.first())
            addUnique(spacedSplit.last())
        }
        val fallbackClean = MusicBrainzArtworkProvider.stripEditionNoise(rawTitle)
        if (fallbackClean.isNotBlank()) addUnique(fallbackClean)
        return list.ifEmpty { listOf(cleanedTitle.ifBlank { rawTitle }) }
    }

    private fun bestSegmentTitleSimilarity(cleanedQueryTitle: String, cleanedRecTitle: String): Double {
        if (!cleanedQueryTitle.contains('-')) return 0.0
        var best = 0.0
        for (candidate in buildTitleCandidates(cleanedQueryTitle, cleanedQueryTitle)) {
            if (candidate.length >= 3) {
                best = maxOf(best, MusicBrainzArtworkProvider.textSimilarity(candidate, cleanedRecTitle))
            }
        }
        return best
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

    private data class ScoredLyrics(
        val document: MusicLyricsDocument,
        val confidence: Double,
        val totalScore: Double,
    )

    companion object {
        private const val TAG = "LrclibLyrics"
        const val PROVIDER_ID = "lrclib"
        const val BASE_URL = "https://lrclib.net/api"

        const val MIN_REQUEST_GAP_MS = 250L
        const val DEFAULT_MAX_RETRIES = 2
        const val DEFAULT_BASE_BACKOFF_MS = 1_000L
        private const val MAX_BACKOFF_MS = 30_000L

        const val MIN_CONFIDENCE = 0.72
        private const val HIGH_CONFIDENCE = 0.86
        private const val AMBIGUITY_MARGIN = 0.05
        private const val MIN_TITLE_SIMILARITY = 0.65
        private const val MIN_ARTIST_SIMILARITY = 0.55
        private const val MIN_ALBUM_ONLY_SIMILARITY = 0.70

        const val MAX_SYNCED_DURATION_DRIFT_SEC = 15
        const val MAX_PLAIN_DURATION_DRIFT_SEC = 30

        private val RETRYABLE_CODES = setOf(429, 502, 503, 504)

        fun hasMinimumMetadata(query: LyricsLookupQuery): Boolean {
            val title = MusicMetadataNormalizer.cleanDisplayText(query.title)
            if (title.isEmpty() || AudioClassification.isGenericAudioName(title) || title.equals("Untitled track", ignoreCase = true)) {
                return false
            }
            val artist = MusicMetadataNormalizer.cleanDisplayText(query.artist)
            val album = MusicMetadataNormalizer.cleanDisplayText(query.album)
            return artist.isNotEmpty() || album.isNotEmpty()
        }
    }
}
