package com.lumiere.app.music

import com.lumiere.app.data.AccountOwner
import com.lumiere.app.data.AccountStamp
import com.lumiere.app.data.Accounts
import com.lumiere.app.platform.JobFailures
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap

/** Outcome of resolving lyrics for a track or query cleanly without blocking UI/playback. */
sealed interface TrackLyricsOutcome {
    data class Available(
        val document: MusicLyricsDocument,
        val fromCache: Boolean,
    ) : TrackLyricsOutcome

    data object NotFound : TrackLyricsOutcome
    data class TransientFailure(val reason: String) : TrackLyricsOutcome
    data object AbortedByProfileSwitch : TrackLyricsOutcome
}

/**
 * Coordinates profile-scoped lyrics caching, pluggable [MusicLyricsProvider] querying, request
 * deduplication, and non-blocking prefetching. Never exposes Telegram identifiers externally.
 */
class MusicLyricsCoordinator(
    private val cache: MusicLyricsCache,
    private val providers: List<MusicLyricsProvider>,
) {

    private val queryLocks = ConcurrentHashMap<String, Mutex>()

    /** Resolves lyrics for [track] asynchronously using normalized musical metadata only. */
    suspend fun lyricsForTrack(
        track: MusicLibraryTrack,
        forceRefresh: Boolean = false,
        owner: AccountStamp? = null,
        allowRemoteLookup: Boolean = true,
    ): TrackLyricsOutcome = lyricsForQuery(
        query = LyricsLookupQuery.fromTrack(track),
        forceRefresh = forceRefresh,
        owner = owner,
        allowRemoteLookup = allowRemoteLookup,
    )

    /** Resolves lyrics for a pure musical [query] safely scoped to the active Telegram profile. */
    suspend fun lyricsForQuery(
        query: LyricsLookupQuery,
        forceRefresh: Boolean = false,
        owner: AccountStamp? = null,
        allowRemoteLookup: Boolean = true,
    ): TrackLyricsOutcome {
        val stamp = resolveOwner(owner)
        if (stamp != Accounts.stamp) return TrackLyricsOutcome.AbortedByProfileSwitch

        if (!LrclibLyricsProvider.hasMinimumMetadata(query)) {
            return TrackLyricsOutcome.NotFound
        }

        val lockKey = "${stamp.folder.orEmpty()}:${query.cacheKey()}"
        return lockFor(lockKey).withLock {
            currentCoroutineContext().ensureActive()
            if (stamp != Accounts.stamp) return@withLock TrackLyricsOutcome.AbortedByProfileSwitch

            if (!forceRefresh) {
                for (provider in providers) {
                    val cached = cache.get(provider.providerId, query, stamp)
                    if (cached is MusicLyricsLookupResult.Found) {
                        return@withLock TrackLyricsOutcome.Available(cached.document, fromCache = true)
                    }
                }
            }

            var sawTransient = false
            var transientReason = ""

            for (provider in providers) {
                currentCoroutineContext().ensureActive()
                if (stamp != Accounts.stamp) return@withLock TrackLyricsOutcome.AbortedByProfileSwitch

                val cached = if (!forceRefresh) cache.get(provider.providerId, query, stamp) else null
                if (cached == MusicLyricsLookupResult.NotFound) continue
                if (cached == null && !allowRemoteLookup) continue

                val reply = cached ?: try {
                    provider.lookup(query)
                } catch (e: CancellationException) {
                    throw e
                }

                if (stamp != Accounts.stamp) return@withLock TrackLyricsOutcome.AbortedByProfileSwitch

                when (reply) {
                    is MusicLyricsLookupResult.Found -> {
                        if (cached == null) cache.put(provider.providerId, query, reply, stamp)
                        return@withLock TrackLyricsOutcome.Available(reply.document, fromCache = cached != null)
                    }
                    MusicLyricsLookupResult.NotFound -> {
                        if (cached == null) cache.put(provider.providerId, query, MusicLyricsLookupResult.NotFound, stamp)
                    }
                    is MusicLyricsLookupResult.TransientFailure -> {
                        sawTransient = true
                        transientReason = reply.reason.ifBlank { "HTTP ${reply.code}" }
                    }
                }
            }

            if (sawTransient) {
                TrackLyricsOutcome.TransientFailure(transientReason)
            } else {
                TrackLyricsOutcome.NotFound
            }
        }
    }

    /** Launches background lyrics prefetching for upcoming tracks without blocking callers. */
    fun launchPrefetch(
        scope: CoroutineScope,
        tracks: List<MusicLibraryTrack>,
        owner: AccountStamp = Accounts.stamp,
    ): Job = scope.launch(AccountOwner(owner) + JobFailures.handler(TAG)) {
        for (track in tracks) {
            currentCoroutineContext().ensureActive()
            if (owner != Accounts.stamp) break
            lyricsForTrack(track, forceRefresh = false, owner = owner)
        }
    }

    fun pruneCache(owner: AccountStamp = Accounts.stamp) {
        cache.prune(owner)
    }

    private suspend fun resolveOwner(explicit: AccountStamp?): AccountStamp =
        explicit ?: currentCoroutineContext()[AccountOwner]?.stamp ?: Accounts.stamp

    private fun lockFor(key: String): Mutex =
        queryLocks.computeIfAbsent(key) { Mutex() }

    companion object {
        private const val TAG = "MusicLyricsCoordinator"
    }
}
