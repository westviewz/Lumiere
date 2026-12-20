package com.lumiere.app.music

import com.lumiere.app.data.AccountOwner
import com.lumiere.app.data.AccountStamp
import com.lumiere.app.data.Accounts
import com.lumiere.app.platform.JobFailures
import com.lumiere.app.platform.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap

/** Outcome of enriching one track's artwork and release metadata. */
sealed interface TrackArtworkEnrichmentResult {
    data class Enriched(
        val artwork: ResolvedMusicArtwork,
        val mbids: MusicBrainzIds,
    ) : TrackArtworkEnrichmentResult

    data object AlreadyCurrent : TrackArtworkEnrichmentResult
    data object SkippedHigherPriority : TrackArtworkEnrichmentResult
    data object NoMatch : TrackArtworkEnrichmentResult
    data class TransientFailure(val reason: String) : TrackArtworkEnrichmentResult
    data object TrackNotFoundOrSwitched : TrackArtworkEnrichmentResult
}

/**
 * Coordinates artwork priority resolution and asynchronous enrichment using pluggable
 * [MusicArtworkProvider] implementations (initially [MusicBrainzArtworkProvider]) and
 * profile-safe [MusicArtworkCache].
 *
 * Strictly separates remote lookups from Telegram internals: only musical metadata
 * ([ArtworkLookupQuery]) ever reaches external providers, and every disk/store write re-verifies
 * [AccountStamp] ownership cleanly.
 */
class MusicArtworkCoordinator(
    private val libraryStore: MusicLibraryStore,
    private val cache: MusicArtworkCache,
    private val providers: List<MusicArtworkProvider>,
    private val embeddedArtworkLocator: (MusicLibraryTrack) -> String? = { null },
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val embeddedArtworkExtractor: (suspend (MusicLibraryTrack, AccountStamp) -> ByteArray?)? = null,
) {

    private val trackLocks = ConcurrentHashMap<String, Mutex>()

    /**
     * Resolves display artwork in strict priority order:
     * 1. Embedded local/cached audio file artwork ([embeddedArtworkLocator] or cached [ArtworkSourcePriority.Embedded])
     * 2. Valid Telegram high-res thumbnail (`thumbnailFileId > 0`)
     * 3. Cached MusicBrainz + Cover Art Archive local image (`artworkCacheKey`)
     * 4. Valid inline Telegram mini-thumbnail fallback if present
     * 5. Placeholder
     */
    fun resolveArtwork(
        track: MusicLibraryTrack,
        owner: AccountStamp = Accounts.stamp,
    ): ResolvedMusicArtwork {
        val embeddedPath = embeddedArtworkLocator(track)?.takeIf { it.isNotBlank() }
        if (embeddedPath != null) {
            return ResolvedMusicArtwork.Embedded(embeddedPath)
        }
        if (track.artworkPriority == ArtworkSourcePriority.Embedded && track.artworkCacheKey.isNotBlank()) {
            val cached = cache.imageByKey(track.artworkCacheKey, owner)
            if (cached != null) {
                return ResolvedMusicArtwork.Embedded(cached.absolutePath)
            }
        }
        if (track.thumbnailFileId > 0) {
            return ResolvedMusicArtwork.TelegramHint(
                thumbnailFileId = track.thumbnailFileId,
                miniThumbnail = track.miniThumbnail,
            )
        }
        if (track.artworkCacheKey.isNotBlank()) {
            val cached = cache.imageByKey(track.artworkCacheKey, owner)
            if (cached != null) {
                return ResolvedMusicArtwork.RemoteCached(
                    cacheKey = track.artworkCacheKey,
                    cachedFilePath = cached.absolutePath,
                    sourceUrl = track.artworkUrl,
                )
            }
        }
        if (track.miniThumbnail != null && track.miniThumbnail.isNotEmpty()) {
            return ResolvedMusicArtwork.TelegramHint(
                thumbnailFileId = 0,
                miniThumbnail = track.miniThumbnail,
            )
        }
        return ResolvedMusicArtwork.Placeholder
    }

    /** Enriches a single track asynchronously-safe without blocking library reads or discovery. */
    suspend fun enrichTrack(
        id: MusicMessageId,
        force: Boolean = false,
        owner: AccountStamp? = null,
    ): TrackArtworkEnrichmentResult {
        val stamp = resolveOwner(owner)
        if (stamp != Accounts.stamp) return TrackArtworkEnrichmentResult.TrackNotFoundOrSwitched

        val lockKey = "${stamp.folder.orEmpty()}:${id.storageKey}"
        return lockFor(lockKey).withLock {
            currentCoroutineContext().ensureActive()
            val snap = libraryStore.snapshotIfCurrent(stamp)
                ?: return@withLock TrackArtworkEnrichmentResult.TrackNotFoundOrSwitched
            val track = snap.tracksById[id]
                ?: return@withLock TrackArtworkEnrichmentResult.TrackNotFoundOrSwitched
            if (!track.isActiveInLibrary) return@withLock TrackArtworkEnrichmentResult.TrackNotFoundOrSwitched

            if (embeddedArtworkLocator(track)?.isNotBlank() == true) {
                return@withLock TrackArtworkEnrichmentResult.SkippedHigherPriority
            }
            if (track.artworkPriority == ArtworkSourcePriority.Embedded &&
                track.artworkCacheKey.isNotBlank() &&
                cache.imageByKey(track.artworkCacheKey, stamp) != null &&
                !force
            ) {
                return@withLock TrackArtworkEnrichmentResult.AlreadyCurrent
            }
            if (embeddedArtworkExtractor != null) {
                val embeddedBytes = try {
                    embeddedArtworkExtractor.invoke(track, stamp)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    null
                }
                if (stamp != Accounts.stamp) return@withLock TrackArtworkEnrichmentResult.TrackNotFoundOrSwitched
                if (embeddedBytes != null && MusicBrainzArtworkProvider.detectImageMime(embeddedBytes) != null) {
                    val embeddedUrl = MusicArtworkCache.embeddedArtworkUrl(track.stableId)
                    val embeddedKey = cache.putImage(embeddedUrl, embeddedBytes, stamp)
                    val embeddedFile = embeddedKey?.let { cache.imageByKey(it, stamp) }
                    if (embeddedKey != null && embeddedFile != null) {
                        val now = clockMs()
                        val updated = track.copy(
                            hasEmbeddedArtwork = true,
                            artworkPriority = ArtworkSourcePriority.Embedded,
                            artworkUrl = "",
                            artworkCacheKey = embeddedKey,
                            artworkMetadataHash = ArtworkLookupQuery.fromTrack(track).metadataHash(),
                            artworkCheckedAtMs = now,
                            updatedAtMs = now,
                        )
                        if (!libraryStore.upsertTrack(updated, owner = stamp)) {
                            return@withLock TrackArtworkEnrichmentResult.TrackNotFoundOrSwitched
                        }
                        return@withLock TrackArtworkEnrichmentResult.Enriched(
                            artwork = ResolvedMusicArtwork.Embedded(embeddedFile.absolutePath),
                            mbids = MusicBrainzIds(
                                recordingId = track.recordingMbid,
                                releaseId = track.albumMbid,
                                releaseGroupId = track.releaseGroupMbid,
                                year = track.year,
                                matchedTitle = track.title,
                                matchedArtist = track.artist,
                                matchedAlbum = track.album,
                                confidence = 1.0,
                            ),
                        )
                    }
                }
            }
            if (track.thumbnailFileId > 0 && !force) {
                return@withLock TrackArtworkEnrichmentResult.SkippedHigherPriority
            }

            val rawQuery = ArtworkLookupQuery.fromTrack(track)
            val currentHash = rawQuery.metadataHash()
            val metadataChanged = track.artworkMetadataHash.isNotBlank() && track.artworkMetadataHash != currentHash
            val query = if (force || metadataChanged) {
                rawQuery.copy(
                    existingRecordingId = "",
                    existingReleaseId = "",
                    existingReleaseGroupId = "",
                )
            } else {
                rawQuery
            }

            if (!force && !metadataChanged && track.artworkMetadataHash == currentHash) {
                if (track.artworkCacheKey.isNotBlank() && cache.imageByKey(track.artworkCacheKey, stamp) != null) {
                    return@withLock TrackArtworkEnrichmentResult.AlreadyCurrent
                }
                if (track.artworkCacheKey.isBlank() && track.artworkCheckedAtMs > 0L) {
                    val freshNegative = providers.any { provider ->
                        cache.lookupAnswer(provider.providerId, query, stamp) != null
                    }
                    if (freshNegative) return@withLock TrackArtworkEnrichmentResult.AlreadyCurrent
                }
            }

            var sawTransient = false
            var lastTransientReason = ""
            var matched: MusicArtworkMatchResult.Matched? = null

            for (provider in providers) {
                currentCoroutineContext().ensureActive()
                if (stamp != Accounts.stamp) return@withLock TrackArtworkEnrichmentResult.TrackNotFoundOrSwitched

                val cachedAnswer = if (!force) cache.lookupAnswer(provider.providerId, query, stamp) else null
                val reply = cachedAnswer ?: try {
                    provider.lookup(query)
                } catch (e: CancellationException) {
                    throw e
                }

                when (reply) {
                    is MusicArtworkMatchResult.Matched -> {
                        if (stamp != Accounts.stamp) return@withLock TrackArtworkEnrichmentResult.TrackNotFoundOrSwitched
                        if (cachedAnswer == null) {
                            cache.putAnswer(provider.providerId, query, reply, stamp)
                        }
                        val imageResult = resolveCoverImageForMatch(provider, reply, stamp)
                        when (imageResult) {
                            is CoverResolution.Found -> {
                                return@withLock applyMatchedTrackUpdate(
                                    stamp = stamp,
                                    track = track,
                                    match = reply,
                                    artworkUrl = imageResult.url,
                                    artworkCacheKey = imageResult.cacheKey,
                                    cachedFilePath = imageResult.filePath,
                                )
                            }
                            CoverResolution.NoCover -> {
                                matched = reply
                                // Try remaining providers if any, otherwise still store MBIDs cleanly below.
                            }
                            is CoverResolution.Transient -> {
                                sawTransient = true
                                lastTransientReason = imageResult.reason
                            }
                        }
                    }
                    MusicArtworkMatchResult.NoMatch -> {
                        if (stamp != Accounts.stamp) return@withLock TrackArtworkEnrichmentResult.TrackNotFoundOrSwitched
                        if (cachedAnswer == null) {
                            cache.putAnswer(provider.providerId, query, MusicArtworkMatchResult.NoMatch, stamp)
                        }
                    }
                    is MusicArtworkMatchResult.TransientFailure -> {
                        sawTransient = true
                        lastTransientReason = reply.reason.ifBlank { "HTTP ${reply.code}" }
                    }
                }
            }

            if (stamp != Accounts.stamp) return@withLock TrackArtworkEnrichmentResult.TrackNotFoundOrSwitched

            if (matched != null) {
                return@withLock applyMatchedTrackUpdate(
                    stamp = stamp,
                    track = track,
                    match = matched,
                    artworkUrl = "",
                    artworkCacheKey = "",
                    cachedFilePath = "",
                )
            }

            if (sawTransient) {
                // Do not persist failure as NoMatch; future sync/enrichment passes will retry.
                return@withLock TrackArtworkEnrichmentResult.TransientFailure(lastTransientReason)
            }

            // Verified NoMatch across providers: clear any obsolete remote art links from previous metadata.
            val fallbackPriority = if (track.miniThumbnail != null) {
                ArtworkSourcePriority.TelegramHint
            } else {
                ArtworkSourcePriority.Placeholder
            }
            val clearedDraft = track.copy(
                recordingMbid = "",
                albumMbid = "",
                releaseGroupMbid = "",
                artworkPriority = fallbackPriority,
                artworkUrl = "",
                artworkCacheKey = "",
                artworkCheckedAtMs = clockMs(),
            )
            val cleared = clearedDraft.copy(
                artworkMetadataHash = ArtworkLookupQuery.fromTrack(clearedDraft).metadataHash(),
            )
            libraryStore.upsertTrack(cleared, owner = stamp)
            TrackArtworkEnrichmentResult.NoMatch
        }
    }

    /** Enriches up to [limit] active tracks that need remote artwork lookup or metadata re-match. */
    suspend fun enrichMissingTracks(
        limit: Int = DEFAULT_BATCH_LIMIT,
        owner: AccountStamp? = null,
    ): Int {
        val stamp = resolveOwner(owner)
        val snap = libraryStore.snapshotIfCurrent(stamp) ?: return 0
        val candidates = snap.tracksById.values
            .asSequence()
            .filter { needsEnrichment(it, stamp) }
            .sortedByDescending { it.addedAtMs }
            .take(limit.coerceAtLeast(0))
            .toList()

        var enriched = 0
        for (track in candidates) {
            currentCoroutineContext().ensureActive()
            if (stamp != Accounts.stamp) break
            when (enrichTrack(track.stableId, force = false, owner = stamp)) {
                is TrackArtworkEnrichmentResult.Enriched -> enriched++
                TrackArtworkEnrichmentResult.TrackNotFoundOrSwitched -> break
                else -> Unit
            }
        }
        return enriched
    }

    /** Launches background enrichment scoped to the caller's profile without blocking UI/sync. */
    fun launchBackgroundEnrichment(
        scope: CoroutineScope,
        limit: Int = DEFAULT_BATCH_LIMIT,
        owner: AccountStamp = Accounts.stamp,
    ): Job = scope.launch(AccountOwner(owner) + JobFailures.handler(TAG)) {
        enrichMissingTracks(limit = limit, owner = owner)
    }

    fun pruneCache(owner: AccountStamp = Accounts.stamp) {
        cache.prune(owner)
    }

    private fun needsEnrichment(track: MusicLibraryTrack, stamp: AccountStamp): Boolean {
        if (!track.isActiveInLibrary) return false
        if (embeddedArtworkLocator(track)?.isNotBlank() == true) return false
        if (track.artworkPriority == ArtworkSourcePriority.Embedded &&
            track.artworkCacheKey.isNotBlank() &&
            cache.imageByKey(track.artworkCacheKey, stamp) != null
        ) {
            return false
        }
        if (track.thumbnailFileId > 0) return false
        val currentHash = ArtworkLookupQuery.fromTrack(track).metadataHash()
        if (track.artworkMetadataHash != currentHash) return true
        if (track.artworkCacheKey.isNotBlank() && cache.imageByKey(track.artworkCacheKey, stamp) == null) return true
        return track.artworkCheckedAtMs == 0L
    }

    private suspend fun resolveCoverImageForMatch(
        provider: MusicArtworkProvider,
        match: MusicArtworkMatchResult.Matched,
        stamp: AccountStamp,
    ): CoverResolution {
        val urls = (listOfNotNull(match.primaryArtworkUrl) + match.fallbackArtworkUrls)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
        if (urls.isEmpty()) return CoverResolution.NoCover

        var lastTransient: CoverResolution.Transient? = null
        for (url in urls) {
            currentCoroutineContext().ensureActive()
            if (stamp != Accounts.stamp) return CoverResolution.Transient("Profile switched")

            val existing = cache.imageForUrl(url, stamp)
            if (existing != null) {
                return CoverResolution.Found(
                    url = url,
                    cacheKey = MusicArtworkCache.imageCacheKey(url),
                    filePath = existing.absolutePath,
                )
            }

            when (val fetched = provider.fetchArtwork(url)) {
                is ArtworkImageFetchResult.ValidImage -> {
                    val key = cache.putImage(url, fetched.bytes, stamp)
                    val file = key?.let { cache.imageByKey(it, stamp) }
                    if (key != null && file != null) {
                        return CoverResolution.Found(url = url, cacheKey = key, filePath = file.absolutePath)
                    }
                    lastTransient = CoverResolution.Transient("Failed writing artwork cache")
                }
                ArtworkImageFetchResult.NotFound -> continue
                is ArtworkImageFetchResult.InvalidImage -> {
                    Logger.w(TAG, "Discarding invalid artwork image from $url: ${fetched.reason}")
                    continue
                }
                is ArtworkImageFetchResult.TransientFailure -> {
                    lastTransient = CoverResolution.Transient(fetched.reason.ifBlank { "HTTP ${fetched.code}" })
                    break
                }
            }
        }
        return lastTransient ?: CoverResolution.NoCover
    }

    private suspend fun applyMatchedTrackUpdate(
        stamp: AccountStamp,
        track: MusicLibraryTrack,
        match: MusicArtworkMatchResult.Matched,
        artworkUrl: String,
        artworkCacheKey: String,
        cachedFilePath: String,
    ): TrackArtworkEnrichmentResult {
        if (stamp != Accounts.stamp) return TrackArtworkEnrichmentResult.TrackNotFoundOrSwitched

        val mb = match.mbids
        val updatedAlbum = if (track.album.isBlank() && mb.matchedAlbum.isNotBlank()) {
            MusicMetadataNormalizer.cleanDisplayText(mb.matchedAlbum)
        } else {
            track.album
        }
        val updatedYear = if (track.year == 0 && mb.year > 0) mb.year else track.year
        val nextPriority = when {
            artworkCacheKey.isNotBlank() -> ArtworkSourcePriority.RemoteProvider
            track.thumbnailFileId > 0 || track.miniThumbnail != null -> ArtworkSourcePriority.TelegramHint
            else -> ArtworkSourcePriority.Placeholder
        }

        val draftTrack = MusicMetadataNormalizer.refreshGroupingKeys(
            track.copy(
                album = updatedAlbum,
                year = updatedYear,
                recordingMbid = mb.recordingId,
                albumMbid = mb.releaseId,
                releaseGroupMbid = mb.releaseGroupId,
                artworkPriority = nextPriority,
                artworkUrl = artworkUrl,
                artworkCacheKey = artworkCacheKey,
                artworkCheckedAtMs = clockMs(),
                updatedAtMs = clockMs(),
            ),
        )
        val enrichedTrack = draftTrack.copy(
            artworkMetadataHash = ArtworkLookupQuery.fromTrack(draftTrack).metadataHash(),
        )
        if (!libraryStore.upsertTrack(enrichedTrack, owner = stamp)) {
            return TrackArtworkEnrichmentResult.TrackNotFoundOrSwitched
        }
        val resolvedArtwork = if (artworkCacheKey.isNotBlank() && cachedFilePath.isNotBlank()) {
            ResolvedMusicArtwork.RemoteCached(artworkCacheKey, cachedFilePath, artworkUrl)
        } else {
            resolveArtwork(enrichedTrack, owner = stamp)
        }
        return TrackArtworkEnrichmentResult.Enriched(artwork = resolvedArtwork, mbids = mb)
    }

    private suspend fun resolveOwner(explicit: AccountStamp?): AccountStamp =
        explicit ?: currentCoroutineContext()[AccountOwner]?.stamp ?: Accounts.stamp

    private fun lockFor(key: String): Mutex =
        trackLocks.computeIfAbsent(key) { Mutex() }

    private sealed interface CoverResolution {
        data class Found(val url: String, val cacheKey: String, val filePath: String) : CoverResolution
        data object NoCover : CoverResolution
        data class Transient(val reason: String) : CoverResolution
    }

    companion object {
        private const val TAG = "MusicArtworkCoordinator"
        const val DEFAULT_BATCH_LIMIT = 25
    }
}
