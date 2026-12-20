package com.lumiere.app.music

import com.lumiere.app.data.AccountOwner
import com.lumiere.app.data.AccountStamp
import com.lumiere.app.data.Accounts
import com.lumiere.app.data.GoneReason
import com.lumiere.app.i18n.L
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import java.util.UUID

/**
 * High-level Music library coordinator built over Phase 2 [MusicDiscoveryRepository] and
 * [MusicLibraryStore].
 *
 * Handles incremental and full-rescan synchronisation, manual track lifecycle, deletion &
 * temporary-offline resilience, artist/album groupings, playlist curation, search, and sorting
 * per Telegram profile (`Accounts.stamp`).
 */
class MusicLibraryRepository(
    private val store: MusicLibraryStore,
    private val discovery: MusicDiscoveryRepository,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {

    @Volatile private var cachedSearchIndex: MusicSearchIndex? = null
    private val searchIndexLock = Any()

    private fun searchIndex(snapshot: MusicLibraryStore.Snapshot): MusicSearchIndex {
        val sources = discovery.sourcesState.value.sources
        cachedSearchIndex?.takeIf { it.tracks === snapshot.tracksById && it.sources == sources }?.let { return it }
        return synchronized(searchIndexLock) {
            val previous = cachedSearchIndex
            if (previous != null && previous.tracks === snapshot.tracksById && previous.sources == sources) previous
            else MusicSearchIndex(snapshot.tracksById, sources, previous, snapshot.artists, snapshot.albums).also { cachedSearchIndex = it }
        }
    }

    /** Prepare the local index off the UI thread when entering Music mode. */
    fun prepareSearch() {
        searchIndex(store.currentSnapshot())
    }

    /** Live library snapshot for the currently open Telegram profile. */
    val libraryState: StateFlow<MusicLibraryStore.Snapshot> get() = store.state
    val observedLibraryState: StateFlow<MusicLibraryStore.Snapshot> get() = store.observedState

    /** Looks up one track by canonical Telegram identity `(chatId, messageId)`. */
    fun trackById(id: MusicMessageId): MusicLibraryTrack? =
        store.currentSnapshot().tracksById[id]

    /** Queries the active profile's Music library with text scope, filters, and sort order. */
    fun tracks(query: MusicLibraryQuery = MusicLibraryQuery()): List<MusicLibraryTrack> {
        val snap = store.currentSnapshot()
        val needle = MusicMetadataNormalizer.normalizeSearchKey(query.query)
        val candidates = if (needle.isEmpty()) snap.tracksById.values
            else searchIndex(snap).matching(needle, query.searchScope, query.rankByRelevance)
        val filtered = candidates.filter { track ->
            (query.includeUnavailable || track.isActiveInLibrary) &&
                (query.sourceKey == null || query.sourceKey in track.sourceKeys) &&
                (query.chatId == null || track.chatId == query.chatId) &&
                (query.artistKey == null || track.artistKey == query.artistKey) &&
                (query.albumKey == null || track.albumKey == query.albumKey) &&
                (!query.manualOnly || track.manual)
        }
        return if (query.rankByRelevance && needle.isNotEmpty()) filtered else sortTracksFast(filtered, query.sort)
    }

    /** Most recently added active tracks, newest first. */
    fun recentlyAdded(limit: Int = DEFAULT_SECTION_LIMIT): List<MusicLibraryTrack> {
        val safeLimit = limit.coerceAtLeast(0)
        val cached = store.currentSnapshot().cachedRecentlyAdded
        if (cached != null && safeLimit <= MusicLibraryStore.PRECOMPUTED_SECTION_LIMIT) {
            return cached.take(safeLimit)
        }
        return tracks(MusicLibraryQuery(sort = MusicLibrarySort.RecentlyAdded)).take(safeLimit)
    }

    /** Tracks with recorded playback history, most recently played first. */
    fun recentlyPlayed(limit: Int = DEFAULT_SECTION_LIMIT): List<MusicLibraryTrack> {
        val safeLimit = limit.coerceAtLeast(0)
        val snap = store.currentSnapshot()
        val cached = snap.cachedRecentlyPlayed
        if (cached != null && safeLimit <= DEFAULT_SECTION_LIMIT) {
            return cached.take(safeLimit)
        }
        return snap.tracksById.values
            .filter { it.isActiveInLibrary && it.lastPlayedAtMs > 0L }
            .sortedWith(compareByDescending<MusicLibraryTrack> { it.lastPlayedAtMs }.thenByDescending { it.addedAtMs })
            .take(safeLimit)
    }

    /** Grouped artist directory with case/whitespace normalization and optional text filter. */
    fun artists(query: String = ""): List<MusicArtistGroup> {
        val snap = store.currentSnapshot()
        val needle = MusicMetadataNormalizer.normalizeSearchKey(query)
        return if (needle.isEmpty()) snap.artists else searchIndex(snap).matchingArtists(needle)
    }

    /** Grouped album directory filtered optionally by [query] and/or [artistKey]. */
    fun albums(query: String = "", artistKey: String? = null): List<MusicAlbumGroup> {
        val snap = store.currentSnapshot()
        val needle = MusicMetadataNormalizer.normalizeSearchKey(query)
        val albums = if (needle.isEmpty()) snap.albums else searchIndex(snap).matchingAlbums(needle)
        return if (artistKey == null) albums else albums.filter { it.artistKey == artistKey }
    }

    /** Active tracks belonging to one normalized [artistKey], using pre-grouped order when sorted by album. */
    fun tracksByArtist(
        artistKey: String,
        sort: MusicLibrarySort = MusicLibrarySort.AlbumAsc,
    ): List<MusicLibraryTrack> {
        if (sort == MusicLibrarySort.AlbumAsc) {
            val snap = store.currentSnapshot()
            val pregrouped = snap.artists.firstOrNull { it.key == artistKey }?.trackIds
            if (pregrouped != null) {
                return pregrouped.mapNotNull { id -> snap.tracksById[id]?.takeIf { it.isActiveInLibrary } }
            }
        }
        return tracks(MusicLibraryQuery(artistKey = artistKey, sort = sort))
    }

    /** Active tracks belonging to one normalized [albumKey], ordered by disc and track number. */
    fun tracksByAlbum(albumKey: String): List<MusicLibraryTrack> {
        val snap = store.currentSnapshot()
        val pregrouped = snap.albums.firstOrNull { it.key == albumKey }?.trackIds
        if (pregrouped != null) {
            return pregrouped.mapNotNull { id -> snap.tracksById[id]?.takeIf { it.isActiveInLibrary } }
        }
        val filtered = snap.tracksById.values.filter { it.isActiveInLibrary && it.albumKey == albumKey }
        if (filtered.size <= 1) return filtered
        val normTitles = HashMap<MusicMessageId, String>(filtered.size)
        for (track in filtered) {
            normTitles[track.stableId] = MusicMetadataNormalizer.normalizeComparisonKey(track.title)
        }
        return filtered.sortedWith(
            compareBy<MusicLibraryTrack>(
                { if (it.discNumber > 0) it.discNumber else Int.MAX_VALUE },
                { if (it.trackNumber > 0) it.trackNumber else Int.MAX_VALUE },
                { normTitles[it.stableId].orEmpty() },
                { it.messageId },
            ),
        )
    }

    fun playlists(): List<MusicPlaylist> = store.currentSnapshot().playlists

    /** Resolves ordered tracks in [playlistId], skipping missing entries. */
    fun playlistTracks(
        playlistId: String,
        includeUnavailable: Boolean = false,
    ): List<MusicLibraryTrack> {
        val snap = store.currentSnapshot()
        val playlist = snap.playlists.firstOrNull { it.id == playlistId } ?: return emptyList()
        return playlist.trackIds.mapNotNull { id ->
            snap.tracksById[id]?.takeIf { includeUnavailable || it.isActiveInLibrary }
        }
    }

    /**
     * Synchronises one selected Telegram music source into the persistent Music library.
     *
     * Incremental scans append new tracks without dropping existing entries. Completed full scans
     * reconcile messages deleted from Telegram. Transient network or FloodWait errors preserve all
     * previously indexed tracks and partial progress.
     */
    suspend fun syncSource(
        key: MusicSourceKey,
        pageSize: Int = MusicDiscoveryRepository.DEFAULT_PAGE_SIZE,
        forceFullRescan: Boolean = false,
        waitOnFloodWait: Boolean = true,
        onProgress: (MusicScanProgress) -> Unit = {},
        owner: AccountStamp? = null,
    ): MusicLibrarySyncResult = withContext(Dispatchers.IO) {
        val stamp = resolveOwner(owner)
        val beforeSnap = store.snapshotIfCurrent(stamp)
            ?: return@withContext MusicLibrarySyncResult(abortedByProfileSwitch = true)

        val seenIds = HashSet<MusicMessageId>()
        var committedChunks = 0
        var chunkAborted = false
        val scan = try {
            discovery.scanSource(
                key = key,
                pageSize = pageSize,
                forceFullRescan = forceFullRescan,
                waitOnFloodWait = waitOnFloodWait,
                pageDelayMs = if (waitOnFloodWait) DEFAULT_SCAN_PACE_MS else 0L,
                chunkPages = CHUNK_COMMIT_PAGES,
                onChunk = { chunkTracks, _ ->
                    if (stamp != Accounts.stamp || discovery.selectedSources().none { it.key == key && it.enabled }) {
                        chunkAborted = true
                        return@scanSource
                    }
                    val snap = store.snapshotIfCurrent(stamp) ?: run {
                        chunkAborted = true
                        return@scanSource
                    }
                    val now = clockMs()
                    val upserts = ArrayList<MusicLibraryTrack>(chunkTracks.size)
                    for (discovered in chunkTracks) {
                        currentCoroutineContext().ensureActive()
                        seenIds += discovered.stableId
                        upserts += MusicMetadataNormalizer.normalize(
                            discovered = discovered,
                            existing = snap.tracksById[discovered.stableId],
                            sourceKey = key,
                            nowMs = now,
                            fallbackTitle = L.musicUntitledTrack,
                        )
                    }
                    if (!store.upsertBatch(tracks = upserts, owner = stamp)) {
                        chunkAborted = true
                    } else {
                        committedChunks += upserts.size
                    }
                },
                onProgress = onProgress,
                owner = stamp,
            )
        } catch (e: CancellationException) {
            throw e
        }

        if (scan == null || chunkAborted || stamp != Accounts.stamp || discovery.selectedSources().none { it.key == key && it.enabled }) {
            return@withContext MusicLibrarySyncResult(abortedByProfileSwitch = true)
        }

        val currentSnap = store.snapshotIfCurrent(stamp) ?: beforeSnap
        val now = clockMs()
        val upserts = ArrayList<MusicLibraryTrack>(scan.tracks.size)
        for (discovered in scan.tracks) {
            currentCoroutineContext().ensureActive()
            seenIds += discovered.stableId
            val existing = currentSnap.tracksById[discovered.stableId]
            upserts += MusicMetadataNormalizer.normalize(
                discovered = discovered,
                existing = existing,
                sourceKey = key,
                nowMs = now,
                fallbackTitle = L.musicUntitledTrack,
            )
        }

        val unavailable = LinkedHashMap<MusicMessageId, Pair<MusicTrackAvailability, MusicSourceUnavailableReason?>>()
        val permanentSourceAvail = when (scan.unavailableReason) {
            MusicSourceUnavailableReason.ChatClosed -> MusicTrackAvailability.GoneChatClosed
            MusicSourceUnavailableReason.ChatGone,
            MusicSourceUnavailableReason.TopicGone -> MusicTrackAvailability.GoneDeleted
            MusicSourceUnavailableReason.OfflineOrTimeout,
            MusicSourceUnavailableReason.FloodWait,
            null -> null
        }

        if (permanentSourceAvail != null) {
            for (existing in currentSnap.tracksById.values) {
                if (key in existing.sourceKeys && !existing.manual && (existing.sourceKeys - key).isEmpty()) {
                    unavailable[existing.stableId] = permanentSourceAvail to scan.unavailableReason
                }
            }
        } else if (forceFullRescan && scan.completed && scan.unavailableReason == null) {
            for (existing in currentSnap.tracksById.values) {
                if (key !in existing.sourceKeys || existing.stableId in seenIds) continue
                val remainingSources = existing.sourceKeys - key
                if (remainingSources.isEmpty() && !existing.manual) {
                    unavailable[existing.stableId] = MusicTrackAvailability.GoneDeleted to MusicSourceUnavailableReason.ChatGone
                } else if (!existing.manual || remainingSources != existing.sourceKeys) {
                    upserts += existing.copy(sourceKeys = remainingSources, updatedAtMs = now)
                }
            }
        }

        if (!store.upsertBatch(tracks = upserts, unavailableIds = unavailable, owner = stamp)) {
            return@withContext MusicLibrarySyncResult(abortedByProfileSwitch = true)
        }
        reconcileSourceVisibility(stamp)

        MusicLibrarySyncResult(
            upsertedCount = committedChunks + upserts.size,
            removedOrGoneCount = unavailable.size,
            sourceResults = listOf(scan),
            unavailableReason = scan.unavailableReason,
            abortedByProfileSwitch = false,
        )
    }

    /** Synchronises every enabled source plus manually added tracks for the active profile. */
    suspend fun syncAllSources(
        pageSize: Int = MusicDiscoveryRepository.DEFAULT_PAGE_SIZE,
        forceFullRescan: Boolean = false,
        waitOnFloodWait: Boolean = true,
        onProgress: (MusicScanProgress) -> Unit = {},
        owner: AccountStamp? = null,
    ): MusicLibrarySyncResult = withContext(Dispatchers.IO) {
        val stamp = resolveOwner(owner)
        if (stamp != Accounts.stamp) return@withContext MusicLibrarySyncResult(abortedByProfileSwitch = true)

        val enabled = discovery.selectedSources().filter { it.enabled }
        val results = ArrayList<MusicSourceScanResult>(enabled.size)
        var totalUpserted = 0
        var totalGone = 0

        for (source in enabled) {
            currentCoroutineContext().ensureActive()
            if (stamp != Accounts.stamp) {
                return@withContext MusicLibrarySyncResult(
                    upsertedCount = totalUpserted,
                    removedOrGoneCount = totalGone,
                    sourceResults = results,
                    abortedByProfileSwitch = true,
                )
            }
            val res = syncSource(
                key = source.key,
                pageSize = pageSize,
                forceFullRescan = forceFullRescan,
                waitOnFloodWait = waitOnFloodWait,
                onProgress = onProgress,
                owner = stamp,
            )
            if (res.abortedByProfileSwitch) {
                return@withContext res.copy(
                    upsertedCount = totalUpserted,
                    removedOrGoneCount = totalGone,
                    sourceResults = results + res.sourceResults,
                )
            }
            totalUpserted += res.upsertedCount
            totalGone += res.removedOrGoneCount
            results.addAll(res.sourceResults)
        }

        val manualSync = syncManualTracksInternal(stamp)
        if (manualSync.abortedByProfileSwitch) {
            return@withContext manualSync.copy(
                upsertedCount = totalUpserted,
                removedOrGoneCount = totalGone,
                sourceResults = results,
            )
        }
        totalUpserted += manualSync.upsertedCount
        totalGone += manualSync.removedOrGoneCount

        MusicLibrarySyncResult(
            upsertedCount = totalUpserted,
            removedOrGoneCount = totalGone,
            sourceResults = results,
        )
    }

    /** Manually adds one Telegram message `(chatId, messageId)` into the library while enforcing protection rules. */
    suspend fun addManualTrack(
        chatId: Long,
        messageId: Long,
        owner: AccountStamp? = null,
    ): MusicMessageResolution {
        val stamp = resolveOwner(owner)
        val outcome = discovery.addManualTrack(chatId, messageId, owner = stamp)
        if (stamp != Accounts.stamp) {
            return MusicMessageResolution.Unreachable(message = ERROR_PROFILE_SWITCHED)
        }
        val id = MusicMessageId(chatId, messageId)
        val snap = store.snapshotIfCurrent(stamp) ?: return MusicMessageResolution.Unreachable(message = ERROR_PROFILE_SWITCHED)
        val existing = snap.tracksById[id]

        when (outcome) {
            is MusicMessageResolution.Available -> {
                val normalized = MusicMetadataNormalizer.normalize(
                    discovered = outcome.track,
                    existing = existing,
                    sourceKey = null,
                    nowMs = clockMs(),
                    fallbackTitle = L.musicUntitledTrack,
                ).copy(manual = true, canBeSaved = outcome.track.canBeSaved)
                store.upsertTrack(normalized, owner = stamp)
            }
            MusicMessageResolution.NotMusic -> {
                if (existing != null) {
                    store.updateAvailability(id, MusicTrackAvailability.GoneNotMusic, null, clockMs(), stamp)
                }
            }
            is MusicMessageResolution.Gone -> {
                if (existing != null) {
                    store.updateAvailability(id, availabilityForGone(outcome.reason), reasonForGone(outcome.reason), clockMs(), stamp)
                }
            }
            is MusicMessageResolution.Unreachable -> {
                // Keep indexed metadata untouched on transient offline/timeout failures.
                if (existing != null && existing.availability == MusicTrackAvailability.Available) {
                    store.updateAvailability(
                        id = id,
                        availability = MusicTrackAvailability.TemporarilyUnreachable,
                        reason = MusicSourceUnavailableReason.OfflineOrTimeout,
                        owner = stamp,
                    )
                }
            }
        }
        return outcome
    }

    /** Removes manual status for [id], deleting the library entry unless an active source still owns it. */
    suspend fun removeManualTrack(
        id: MusicMessageId,
        owner: AccountStamp? = null,
    ): Boolean {
        val stamp = resolveOwner(owner)
        if (stamp != Accounts.stamp) return false
        discovery.removeManualTrack(id, owner = stamp)
        val snap = store.snapshotIfCurrent(stamp) ?: return false
        val existing = snap.tracksById[id] ?: return true
        return if (existing.sourceKeys.isNotEmpty()) {
            store.upsertTrack(existing.copy(manual = false, updatedAtMs = clockMs()), owner = stamp)
        } else {
            store.removeTrack(id, owner = stamp)
        }
    }

    /** Removes a selected Telegram source and optionally removes non-manual tracks exclusive to it. */
    suspend fun removeSource(
        key: MusicSourceKey,
        removeExclusiveTracks: Boolean = true,
        owner: AccountStamp? = null,
    ): Boolean {
        val stamp = resolveOwner(owner)
        if (stamp != Accounts.stamp) return false
        if (!discovery.removeSource(key, owner = stamp)) return false
        val snap = store.snapshotIfCurrent(stamp) ?: return false
        val now = clockMs()
        val upserts = ArrayList<MusicLibraryTrack>()
        val removeIds = LinkedHashSet<MusicMessageId>()

        for (track in snap.tracksById.values) {
            if (key !in track.sourceKeys) continue
            val remaining = track.sourceKeys - key
            if (removeExclusiveTracks && !track.manual && remaining.isEmpty()) {
                removeIds += track.stableId
            } else {
                upserts += track.copy(sourceKeys = remaining, updatedAtMs = now)
            }
        }
        if (removeIds.isNotEmpty() || upserts.isNotEmpty()) {
            if (!store.upsertBatch(tracks = upserts, removeIds = removeIds, owner = stamp)) return false
        }
        return reconcileSourceVisibility(stamp)
    }

    /**
     * Enables or disables a selected Telegram source and immediately updates visibility of non-manual
     * tracks exclusive to it (hiding disabled tracks via [MusicTrackAvailability.DisabledBySource] and
     * restoring them cleanly when re-enabled).
     */
    suspend fun setSourceEnabled(
        key: MusicSourceKey,
        enabled: Boolean,
        owner: AccountStamp? = null,
    ): Boolean {
        val stamp = resolveOwner(owner)
        if (stamp != Accounts.stamp) return false
        if (!discovery.setSourceEnabled(key, enabled, owner = stamp)) return false
        return reconcileSourceVisibility(stamp)
    }

    /** Reconciles persisted track visibility against current enabled/disabled sources for [owner]. */
    suspend fun reconcileDisabledSources(owner: AccountStamp? = null): Boolean {
        val stamp = resolveOwner(owner)
        if (stamp != Accounts.stamp) return false
        return reconcileSourceVisibility(stamp)
    }

    private suspend fun reconcileSourceVisibility(stamp: AccountStamp): Boolean {
        val snap = store.snapshotIfCurrent(stamp) ?: return false
        val sources = discovery.selectedSources()
        val enabledKeys = sources.filter { it.enabled }.mapTo(HashSet()) { it.key }
        val disabledKeys = sources.filterNot { it.enabled }.mapTo(HashSet()) { it.key }
        if (disabledKeys.isEmpty() && snap.tracksById.values.none { it.availability == MusicTrackAvailability.DisabledBySource }) {
            return true
        }

        val updates = LinkedHashMap<MusicMessageId, Pair<MusicTrackAvailability, MusicSourceUnavailableReason?>>()
        for (track in snap.tracksById.values) {
            if (track.manual || track.sourceKeys.isEmpty()) continue
            val hasEnabledOwner = track.sourceKeys.any { it in enabledKeys }
            val onlyDisabledOwners = !hasEnabledOwner && track.sourceKeys.any { it in disabledKeys }
            if (track.isActiveInLibrary && onlyDisabledOwners) {
                updates[track.stableId] = MusicTrackAvailability.DisabledBySource to null
            } else if (track.availability == MusicTrackAvailability.DisabledBySource && hasEnabledOwner) {
                updates[track.stableId] = MusicTrackAvailability.Available to null
            }
        }
        if (updates.isEmpty()) return true
        return store.upsertBatch(tracks = emptyList(), unavailableIds = updates, owner = stamp)
    }

    /** Refreshes ephemeral TDLib `fileId` and file availability for [id] without full library rewrite. */
    suspend fun verifyTrack(
        id: MusicMessageId,
        owner: AccountStamp? = null,
    ): MusicFileResolution {
        val stamp = resolveOwner(owner)
        val snap = store.snapshotIfCurrent(stamp)
            ?: return MusicFileResolution.Unreachable(message = ERROR_PROFILE_SWITCHED)
        val existing = snap.tracksById[id]
        val outcome = discovery.resolveCurrentFileId(id, manual = existing?.manual == true, owner = stamp)
        if (stamp != Accounts.stamp) {
            return MusicFileResolution.Unreachable(message = ERROR_PROFILE_SWITCHED)
        }
        val now = clockMs()
        when (outcome) {
            is MusicFileResolution.Ready -> {
                val normalized = MusicMetadataNormalizer.normalize(
                    discovered = outcome.track,
                    existing = existing,
                    sourceKey = null,
                    nowMs = now,
                    fallbackTitle = L.musicUntitledTrack,
                )
                val persisted = normalized.copy(
                    cachedFileId = outcome.fileId,
                    sizeBytes = outcome.sizeBytes,
                    canBeSaved = outcome.track.canBeSaved,
                    lastVerifiedAtMs = now,
                )
                val unchangedWithinCooldown = existing != null &&
                    existing.lastVerifiedAtMs > 0L &&
                    now - existing.lastVerifiedAtMs < VERIFY_SKIP_WINDOW_MS &&
                    persisted.copy(
                        updatedAtMs = existing.updatedAtMs,
                        lastVerifiedAtMs = existing.lastVerifiedAtMs,
                    ) == existing
                if (!unchangedWithinCooldown) {
                    store.upsertTrack(persisted, owner = stamp)
                }
            }
            is MusicFileResolution.Gone -> {
                if (existing != null) {
                    store.updateAvailability(id, availabilityForGone(outcome.reason), reasonForGone(outcome.reason), now, stamp)
                }
            }
            MusicFileResolution.NotMusic -> {
                if (existing != null) {
                    store.updateAvailability(id, MusicTrackAvailability.GoneNotMusic, null, now, stamp)
                }
            }
            is MusicFileResolution.Unreachable -> {
                if (existing != null && existing.availability == MusicTrackAvailability.Available) {
                    store.updateAvailability(
                        id = id,
                        availability = MusicTrackAvailability.TemporarilyUnreachable,
                        reason = MusicSourceUnavailableReason.OfflineOrTimeout,
                        owner = stamp,
                    )
                }
            }
        }
        return outcome
    }

    /** Updates editable metadata on an indexed track while keeping `raw*` Telegram values untouched. */
    suspend fun updateTrackMetadata(
        id: MusicMessageId,
        title: String? = null,
        artist: String? = null,
        album: String? = null,
        albumArtist: String? = null,
        trackNumber: Int? = null,
        discNumber: Int? = null,
        year: Int? = null,
        genre: String? = null,
        owner: AccountStamp? = null,
    ): Boolean {
        val stamp = resolveOwner(owner)
        val snap = store.snapshotIfCurrent(stamp) ?: return false
        val existing = snap.tracksById[id] ?: return false
        val modified = MusicMetadataNormalizer.refreshGroupingKeys(
            existing.copy(
                title = title ?: existing.title,
                artist = artist ?: existing.artist,
                album = album ?: existing.album,
                albumArtist = albumArtist ?: existing.albumArtist,
                trackNumber = trackNumber ?: existing.trackNumber,
                discNumber = discNumber ?: existing.discNumber,
                year = year ?: existing.year,
                genre = genre ?: existing.genre,
                updatedAtMs = clockMs(),
            ),
            fallbackTitle = L.musicUntitledTrack,
        )
        return store.upsertTrack(modified, owner = stamp)
    }

    /** Records cached embedded cover art discovered during local file inspection or audio playback. */
    suspend fun updateEmbeddedArtwork(
        id: MusicMessageId,
        artworkCacheKey: String,
        owner: AccountStamp? = null,
    ): Boolean {
        if (artworkCacheKey.isBlank()) return false
        val stamp = resolveOwner(owner)
        if (stamp != Accounts.stamp) return false
        val snap = store.snapshotIfCurrent(stamp) ?: return false
        val existing = snap.tracksById[id] ?: return false
        if (existing.hasEmbeddedArtwork &&
            existing.artworkPriority == ArtworkSourcePriority.Embedded &&
            existing.artworkCacheKey == artworkCacheKey
        ) {
            return true
        }
        val now = clockMs()
        val updated = existing.copy(
            hasEmbeddedArtwork = true,
            artworkPriority = ArtworkSourcePriority.Embedded,
            artworkUrl = "",
            artworkCacheKey = artworkCacheKey,
            artworkMetadataHash = ArtworkLookupQuery.fromTrack(existing).metadataHash(),
            artworkCheckedAtMs = now,
            updatedAtMs = now,
        )
        return store.upsertTrack(updated, owner = stamp)
    }

    /** Records track playback timestamp and count via minimal journal append for Recently Played. */
    suspend fun recordPlayback(
        id: MusicMessageId,
        playedAtMs: Long = clockMs(),
        owner: AccountStamp? = null,
    ): Boolean = store.recordPlay(id, playedAtMs, owner)

    suspend fun createPlaylist(
        name: String,
        initialTrackIds: List<MusicMessageId> = emptyList(),
        owner: AccountStamp? = null,
    ): MusicPlaylist? {
        val cleanName = MusicMetadataNormalizer.cleanDisplayText(name)
        if (cleanName.isEmpty()) return null
        val stamp = resolveOwner(owner)
        val now = clockMs()
        val playlist = MusicPlaylist(
            id = UUID.randomUUID().toString(),
            name = cleanName,
            trackIds = initialTrackIds.distinct(),
            createdAtMs = now,
            updatedAtMs = now,
        )
        return if (store.upsertPlaylist(playlist, owner = stamp)) playlist else null
    }

    suspend fun renamePlaylist(
        playlistId: String,
        newName: String,
        owner: AccountStamp? = null,
    ): Boolean {
        val cleanName = MusicMetadataNormalizer.cleanDisplayText(newName)
        if (cleanName.isEmpty()) return false
        val stamp = resolveOwner(owner)
        val existing = store.snapshotIfCurrent(stamp)?.playlists?.firstOrNull { it.id == playlistId } ?: return false
        return store.upsertPlaylist(existing.copy(name = cleanName, updatedAtMs = clockMs()), owner = stamp)
    }

    suspend fun deletePlaylist(playlistId: String, owner: AccountStamp? = null): Boolean =
        store.deletePlaylist(playlistId, owner)

    suspend fun addTrackToPlaylist(
        playlistId: String,
        trackId: MusicMessageId,
        owner: AccountStamp? = null,
    ): Boolean {
        val stamp = resolveOwner(owner)
        val existing = store.snapshotIfCurrent(stamp)?.playlists?.firstOrNull { it.id == playlistId } ?: return false
        if (trackId in existing.trackIds) return true
        return store.upsertPlaylist(
            existing.copy(trackIds = existing.trackIds + trackId, updatedAtMs = clockMs()),
            owner = stamp,
        )
    }

    suspend fun removeTrackFromPlaylist(
        playlistId: String,
        trackId: MusicMessageId,
        owner: AccountStamp? = null,
    ): Boolean {
        val stamp = resolveOwner(owner)
        val existing = store.snapshotIfCurrent(stamp)?.playlists?.firstOrNull { it.id == playlistId } ?: return false
        if (trackId !in existing.trackIds) return true
        return store.upsertPlaylist(
            existing.copy(trackIds = existing.trackIds - trackId, updatedAtMs = clockMs()),
            owner = stamp,
        )
    }

    suspend fun movePlaylistTrack(
        playlistId: String,
        fromIndex: Int,
        toIndex: Int,
        owner: AccountStamp? = null,
    ): Boolean {
        val stamp = resolveOwner(owner)
        val existing = store.snapshotIfCurrent(stamp)?.playlists?.firstOrNull { it.id == playlistId } ?: return false
        if (fromIndex !in existing.trackIds.indices || toIndex !in existing.trackIds.indices) return false
        if (fromIndex == toIndex) return true
        val mutable = existing.trackIds.toMutableList()
        val moved = mutable.removeAt(fromIndex)
        mutable.add(toIndex, moved)
        return store.upsertPlaylist(
            existing.copy(trackIds = mutable, updatedAtMs = clockMs()),
            owner = stamp,
        )
    }

    private suspend fun syncManualTracksInternal(stamp: AccountStamp): MusicLibrarySyncResult {
        val beforeSnap = store.snapshotIfCurrent(stamp)
            ?: return MusicLibrarySyncResult(abortedByProfileSwitch = true)
        val beforeManualIds = discovery.sourcesState.value.manualTracks
        val scanned = try {
            discovery.scanManualTracks(owner = stamp)
        } catch (e: CancellationException) {
            throw e
        }
        if (stamp != Accounts.stamp) return MusicLibrarySyncResult(abortedByProfileSwitch = true)

        val afterManualIds = discovery.sourcesState.value.manualTracks
        val now = clockMs()
        val upserts = ArrayList<MusicLibraryTrack>(scanned.size)
        for (discovered in scanned) {
            val existing = beforeSnap.tracksById[discovered.stableId]
            upserts += MusicMetadataNormalizer.normalize(
                discovered = discovered,
                existing = existing,
                sourceKey = null,
                nowMs = now,
                fallbackTitle = L.musicUntitledTrack,
            ).copy(manual = true)
        }

        // Only anchors pruned by discovery.scanManualTracks (confirmed Gone/NotMusic) become Gone;
        // offline anchors kept in afterManualIds stay untouched cleanly.
        val unavailable = LinkedHashMap<MusicMessageId, Pair<MusicTrackAvailability, MusicSourceUnavailableReason?>>()
        val prunedAnchors = beforeManualIds - afterManualIds
        for (id in prunedAnchors) {
            val existing = beforeSnap.tracksById[id] ?: continue
            if (existing.sourceKeys.isEmpty()) {
                unavailable[id] = MusicTrackAvailability.GoneDeleted to MusicSourceUnavailableReason.ChatGone
            } else {
                upserts += existing.copy(manual = false, updatedAtMs = now)
            }
        }

        if (!store.upsertBatch(tracks = upserts, unavailableIds = unavailable, owner = stamp)) {
            return MusicLibrarySyncResult(abortedByProfileSwitch = true)
        }
        return MusicLibrarySyncResult(
            upsertedCount = upserts.size,
            removedOrGoneCount = unavailable.size,
        )
    }

    private fun sortTracksFast(tracks: List<MusicLibraryTrack>, sort: MusicLibrarySort): List<MusicLibraryTrack> {
        if (tracks.size <= 1) return tracks
        return when (sort) {
            MusicLibrarySort.RecentlyAdded,
            MusicLibrarySort.RecentlyPlayed,
            MusicLibrarySort.DurationDesc,
            -> tracks.sortedWith(comparatorFor(sort))
            MusicLibrarySort.TitleAsc -> {
                val titles = HashMap<MusicMessageId, String>(tracks.size)
                val artists = HashMap<MusicMessageId, String>(tracks.size)
                for (t in tracks) {
                    titles[t.stableId] = MusicMetadataNormalizer.normalizeComparisonKey(t.title)
                    artists[t.stableId] = MusicMetadataNormalizer.normalizeComparisonKey(t.artist)
                }
                tracks.sortedWith(
                    compareBy<MusicLibraryTrack>(
                        { titles[it.stableId].orEmpty() },
                        { artists[it.stableId].orEmpty() },
                        { it.messageId },
                    ),
                )
            }
            MusicLibrarySort.ArtistAsc -> {
                val artists = HashMap<MusicMessageId, String>(tracks.size)
                val albums = HashMap<MusicMessageId, String>(tracks.size)
                val titles = HashMap<MusicMessageId, String>(tracks.size)
                for (t in tracks) {
                    artists[t.stableId] = MusicMetadataNormalizer.normalizeComparisonKey(t.artist)
                    albums[t.stableId] = MusicMetadataNormalizer.normalizeComparisonKey(t.album)
                    titles[t.stableId] = MusicMetadataNormalizer.normalizeComparisonKey(t.title)
                }
                tracks.sortedWith(
                    compareBy<MusicLibraryTrack>(
                        { it.artistKey == MusicMetadataNormalizer.UNKNOWN_ARTIST_KEY },
                        { artists[it.stableId].orEmpty() },
                        { it.albumKey == MusicMetadataNormalizer.UNKNOWN_ALBUM_KEY },
                        { albums[it.stableId].orEmpty() },
                        { if (it.discNumber > 0) it.discNumber else Int.MAX_VALUE },
                        { if (it.trackNumber > 0) it.trackNumber else Int.MAX_VALUE },
                        { titles[it.stableId].orEmpty() },
                    ),
                )
            }
            MusicLibrarySort.AlbumAsc -> {
                val albums = HashMap<MusicMessageId, String>(tracks.size)
                val titles = HashMap<MusicMessageId, String>(tracks.size)
                for (t in tracks) {
                    albums[t.stableId] = MusicMetadataNormalizer.normalizeComparisonKey(t.album)
                    titles[t.stableId] = MusicMetadataNormalizer.normalizeComparisonKey(t.title)
                }
                tracks.sortedWith(
                    compareBy<MusicLibraryTrack>(
                        { it.albumKey == MusicMetadataNormalizer.UNKNOWN_ALBUM_KEY },
                        { albums[it.stableId].orEmpty() },
                        { if (it.discNumber > 0) it.discNumber else Int.MAX_VALUE },
                        { if (it.trackNumber > 0) it.trackNumber else Int.MAX_VALUE },
                        { titles[it.stableId].orEmpty() },
                    ),
                )
            }
        }
    }

    private fun comparatorFor(sort: MusicLibrarySort): Comparator<MusicLibraryTrack> = when (sort) {
        MusicLibrarySort.RecentlyAdded ->
            compareByDescending<MusicLibraryTrack> { it.addedAtMs }
                .thenByDescending { it.telegramDateSec }
                .thenByDescending { it.messageId }
        MusicLibrarySort.RecentlyPlayed ->
            compareByDescending<MusicLibraryTrack> { it.lastPlayedAtMs > 0L }
                .thenByDescending { it.lastPlayedAtMs }
                .thenByDescending { it.addedAtMs }
                .thenByDescending { it.messageId }
        MusicLibrarySort.TitleAsc ->
            compareBy<MusicLibraryTrack>(
                { MusicMetadataNormalizer.normalizeComparisonKey(it.title) },
                { MusicMetadataNormalizer.normalizeComparisonKey(it.artist) },
                { it.messageId },
            )
        MusicLibrarySort.ArtistAsc ->
            compareBy<MusicLibraryTrack>(
                { it.artistKey == MusicMetadataNormalizer.UNKNOWN_ARTIST_KEY },
                { MusicMetadataNormalizer.normalizeComparisonKey(it.artist) },
                { it.albumKey == MusicMetadataNormalizer.UNKNOWN_ALBUM_KEY },
                { MusicMetadataNormalizer.normalizeComparisonKey(it.album) },
                { if (it.discNumber > 0) it.discNumber else Int.MAX_VALUE },
                { if (it.trackNumber > 0) it.trackNumber else Int.MAX_VALUE },
                { MusicMetadataNormalizer.normalizeComparisonKey(it.title) },
            )
        MusicLibrarySort.AlbumAsc ->
            compareBy<MusicLibraryTrack>(
                { it.albumKey == MusicMetadataNormalizer.UNKNOWN_ALBUM_KEY },
                { MusicMetadataNormalizer.normalizeComparisonKey(it.album) },
                { if (it.discNumber > 0) it.discNumber else Int.MAX_VALUE },
                { if (it.trackNumber > 0) it.trackNumber else Int.MAX_VALUE },
                { MusicMetadataNormalizer.normalizeComparisonKey(it.title) },
            )
        MusicLibrarySort.DurationDesc ->
            compareByDescending<MusicLibraryTrack> { it.durationSec }
                .thenBy { MusicMetadataNormalizer.normalizeComparisonKey(it.title) }
    }

    private fun availabilityForGone(reason: GoneReason): MusicTrackAvailability = when (reason) {
        GoneReason.ChatClosed -> MusicTrackAvailability.GoneChatClosed
        GoneReason.Deleted -> MusicTrackAvailability.GoneDeleted
        GoneReason.NotVideo -> MusicTrackAvailability.GoneNotMusic
    }

    private fun reasonForGone(reason: GoneReason): MusicSourceUnavailableReason = when (reason) {
        GoneReason.ChatClosed -> MusicSourceUnavailableReason.ChatClosed
        GoneReason.Deleted, GoneReason.NotVideo -> MusicSourceUnavailableReason.ChatGone
    }

    private suspend fun resolveOwner(explicit: AccountStamp?): AccountStamp =
        explicit ?: currentCoroutineContext()[AccountOwner]?.stamp ?: Accounts.stamp

    companion object {
        const val DEFAULT_SECTION_LIMIT = 50
        private const val CHUNK_COMMIT_PAGES = 10
        private const val DEFAULT_SCAN_PACE_MS = 35L
        private const val VERIFY_SKIP_WINDOW_MS = 6L * 60L * 60L * 1000L
        private const val ERROR_PROFILE_SWITCHED = "Profile changed" // i18n-ok: internal status
    }
}
