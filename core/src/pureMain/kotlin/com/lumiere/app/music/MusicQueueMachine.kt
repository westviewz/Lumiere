package com.lumiere.app.music

import kotlin.random.Random

/**
 * Pure deterministic queue state machine for Lumiere Music.
 *
 * Keeps [MusicQueueState.currentIndex] and [MusicQueueState.shuffleOrder] consistent across queue
 * additions, removals, moves, repeats, track completions, and state restoration.
 */
object MusicQueueMachine {

    const val NO_INDEX = -1
    const val PREVIOUS_RESTART_THRESHOLD_MS = 3_000L

    /** Replaces the queue with [tracks] starting at [startIndex]. */
    fun setQueue(
        state: MusicQueueState,
        tracks: List<MusicQueueItem>,
        startIndex: Int = 0,
        playWhenReady: Boolean = true,
        random: Random = Random.Default,
    ): MusicQueueState {
        if (tracks.isEmpty()) {
            return clear(state)
        }
        val safeStart = startIndex.coerceIn(0, tracks.lastIndex)
        val shuffleOrder = if (state.shuffleEnabled) {
            buildShuffleOrder(tracks.size, pinnedFirst = safeStart, random = random)
        } else {
            emptyList()
        }
        return state.copy(
            items = tracks,
            currentIndex = safeStart,
            shuffleOrder = shuffleOrder,
            positionMs = 0L,
            trackDurationMs = tracks[safeStart].durationMs,
            phase = if (playWhenReady) MusicPlaybackPhase.Buffering else MusicPlaybackPhase.Ready,
            playWhenReady = playWhenReady,
            pausedForVideo = false,
            error = null,
        )
    }

    /** Appends [tracks] to the end of the queue without disturbing the current track or history before it. */
    fun enqueue(
        state: MusicQueueState,
        tracks: List<MusicQueueItem>,
        random: Random = Random.Default,
    ): MusicQueueState {
        if (tracks.isEmpty()) return state
        if (state.items.isEmpty()) {
            return setQueue(
                state = state,
                tracks = tracks,
                startIndex = 0,
                playWhenReady = state.playWhenReady,
                random = random,
            )
        }
        val oldSize = state.items.size
        val merged = state.items + tracks
        val newOrder = if (state.shuffleEnabled) {
            val base = validOrderOrLinear(state).toMutableList()
            val addedIndices = (oldSize until merged.size).toMutableList()
            addedIndices.shuffle(random)
            base + addedIndices
        } else {
            emptyList()
        }
        return state.copy(items = merged, shuffleOrder = newOrder)
    }

    /** Inserts [track] to play immediately after the active track in both canonical and shuffle order. */
    fun playNext(
        state: MusicQueueState,
        track: MusicQueueItem,
    ): MusicQueueState {
        if (state.items.isEmpty() || state.currentIndex !in state.items.indices) {
            return setQueue(state, listOf(track), startIndex = 0, playWhenReady = state.playWhenReady)
        }
        val insertAt = (state.currentIndex + 1).coerceIn(0, state.items.size)
        val merged = state.items.toMutableList().apply { add(insertAt, track) }
        val newOrder = if (state.shuffleEnabled) {
            val shifted = validOrderOrLinear(state).map { if (it >= insertAt) it + 1 else it }.toMutableList()
            val currentOrderPos = shifted.indexOf(state.currentIndex)
            if (currentOrderPos >= 0) {
                shifted.add(currentOrderPos + 1, insertAt)
            } else {
                shifted.add(insertAt)
            }
            shifted
        } else {
            emptyList()
        }
        return state.copy(items = merged, shuffleOrder = newOrder)
    }

    /** Removes the item at [index], adjusting [MusicQueueState.currentIndex] and shuffle permutation cleanly. */
    fun removeAt(state: MusicQueueState, index: Int): MusicQueueState {
        if (index !in state.items.indices) return state
        if (state.items.size == 1) return clear(state)

        val oldOrder = validOrderOrLinear(state)
        val oldOrderPos = oldOrder.indexOf(state.currentIndex).coerceAtLeast(0)
        val updatedItems = state.items.toMutableList().apply { removeAt(index) }
        val mappedOrder = oldOrder.filter { it != index }.map { if (it > index) it - 1 else it }
        val newShuffleOrder = if (state.shuffleEnabled) mappedOrder else emptyList()

        return when {
            index < state.currentIndex -> state.copy(
                items = updatedItems,
                currentIndex = state.currentIndex - 1,
                shuffleOrder = newShuffleOrder,
            )
            index > state.currentIndex -> state.copy(
                items = updatedItems,
                shuffleOrder = newShuffleOrder,
            )
            else -> {
                val nextIndex = when {
                    oldOrderPos < mappedOrder.size -> mappedOrder[oldOrderPos]
                    state.repeatMode == MusicRepeatMode.All -> mappedOrder.first()
                    else -> mappedOrder.last()
                }
                val nextTrack = updatedItems[nextIndex]
                state.copy(
                    items = updatedItems,
                    currentIndex = nextIndex,
                    shuffleOrder = newShuffleOrder,
                    positionMs = 0L,
                    trackDurationMs = nextTrack.durationMs,
                    phase = if (state.playWhenReady) MusicPlaybackPhase.Buffering else MusicPlaybackPhase.Ready,
                    error = null,
                )
            }
        }
    }

    /** Moves an item from [fromIndex] to [toIndex] while preserving the active track and shuffle order targets. */
    fun moveItem(state: MusicQueueState, fromIndex: Int, toIndex: Int): MusicQueueState {
        if (fromIndex !in state.items.indices || toIndex !in state.items.indices || fromIndex == toIndex) {
            return state
        }
        val updated = state.items.toMutableList().apply {
            val moved = removeAt(fromIndex)
            add(toIndex, moved)
        }
        fun remap(old: Int): Int = when {
            old == fromIndex -> toIndex
            fromIndex < toIndex && old in (fromIndex + 1)..toIndex -> old - 1
            toIndex < fromIndex && old in toIndex until fromIndex -> old + 1
            else -> old
        }
        val newCurrent = if (state.currentIndex in state.items.indices) remap(state.currentIndex) else NO_INDEX
        val newOrder = if (state.shuffleEnabled) validOrderOrLinear(state).map(::remap) else emptyList()
        return state.copy(
            items = updated,
            currentIndex = newCurrent,
            shuffleOrder = newOrder,
        )
    }

    /** Clears all queued items while keeping shuffle and repeat preferences intact. */
    fun clear(state: MusicQueueState): MusicQueueState = state.copy(
        items = emptyList(),
        currentIndex = NO_INDEX,
        shuffleOrder = emptyList(),
        positionMs = 0L,
        trackDurationMs = 0L,
        phase = MusicPlaybackPhase.Idle,
        playWhenReady = false,
        audioFocusHeld = false,
        pausedForVideo = false,
        error = null,
    )

    /** Switches directly to [index] inside the current queue. */
    fun jumpToIndex(
        state: MusicQueueState,
        index: Int,
        playWhenReady: Boolean = state.playWhenReady,
    ): MusicQueueState {
        if (index !in state.items.indices) return state
        val target = state.items[index]
        return state.copy(
            currentIndex = index,
            positionMs = 0L,
            trackDurationMs = target.durationMs,
            phase = if (playWhenReady) MusicPlaybackPhase.Buffering else MusicPlaybackPhase.Ready,
            playWhenReady = playWhenReady,
            pausedForVideo = false,
            error = null,
        )
    }

    /** Advances to the next track or handles track completion under [MusicQueueState.repeatMode]. */
    fun skipToNext(
        state: MusicQueueState,
        fromTrackEnd: Boolean = false,
    ): MusicQueueState {
        if (state.items.isEmpty()) return state
        if (fromTrackEnd && state.repeatMode == MusicRepeatMode.One) {
            val current = state.activeTrack ?: return state
            return state.copy(
                positionMs = 0L,
                trackDurationMs = current.durationMs,
                phase = MusicPlaybackPhase.Playing,
                playWhenReady = true,
                error = null,
            )
        }
        val order = validOrderOrLinear(state)
        val pos = order.indexOf(state.currentIndex)
        val targetPlayWhenReady = if (fromTrackEnd) true else state.playWhenReady
        val nextPos = pos + 1
        return when {
            pos >= 0 && nextPos in order.indices ->
                jumpToIndex(state, order[nextPos], playWhenReady = targetPlayWhenReady)
            state.repeatMode == MusicRepeatMode.All && order.isNotEmpty() ->
                jumpToIndex(state, order.first(), playWhenReady = targetPlayWhenReady)
            fromTrackEnd -> {
                val endPos = state.effectiveDurationMs
                state.copy(
                    positionMs = endPos,
                    phase = MusicPlaybackPhase.Ended,
                    playWhenReady = false,
                    audioFocusHeld = false,
                )
            }
            else -> state
        }
    }

    /** Restarts the active track when past [PREVIOUS_RESTART_THRESHOLD_MS], otherwise steps backward. */
    fun skipToPrevious(
        state: MusicQueueState,
        forcePreviousTrack: Boolean = false,
    ): MusicQueueState {
        if (state.items.isEmpty() || state.currentIndex !in state.items.indices) return state
        if (!forcePreviousTrack && state.positionMs > PREVIOUS_RESTART_THRESHOLD_MS) {
            return state.copy(positionMs = 0L, error = null)
        }
        val order = validOrderOrLinear(state)
        val pos = order.indexOf(state.currentIndex)
        val prevPos = pos - 1
        return when {
            prevPos in order.indices -> jumpToIndex(state, order[prevPos], playWhenReady = state.playWhenReady)
            state.repeatMode == MusicRepeatMode.All && order.isNotEmpty() ->
                jumpToIndex(state, order.last(), playWhenReady = state.playWhenReady)
            else -> state.copy(positionMs = 0L, error = null)
        }
    }

    /** Called by the Media3 listener when the active track finishes playing. */
    fun onTrackEnded(state: MusicQueueState): MusicQueueState =
        skipToNext(state, fromTrackEnd = true)

    /** Enables or disables shuffle while keeping the currently active track valid. */
    fun setShuffleEnabled(
        state: MusicQueueState,
        enabled: Boolean,
        random: Random = Random.Default,
    ): MusicQueueState {
        if (enabled == state.shuffleEnabled && (!enabled || isValidPermutation(state.shuffleOrder, state.items.size))) {
            return state
        }
        if (!enabled) {
            return state.copy(shuffleEnabled = false, shuffleOrder = emptyList())
        }
        if (state.items.isEmpty()) {
            return state.copy(shuffleEnabled = true, shuffleOrder = emptyList())
        }
        val pinned = state.currentIndex.takeIf { it in state.items.indices }
        return state.copy(
            shuffleEnabled = true,
            shuffleOrder = buildShuffleOrder(state.items.size, pinnedFirst = pinned, random = random),
        )
    }

    fun setRepeatMode(state: MusicQueueState, mode: MusicRepeatMode): MusicQueueState =
        state.copy(repeatMode = mode)

    fun cycleRepeatMode(state: MusicQueueState): MusicQueueState =
        state.copy(repeatMode = state.repeatMode.next())

    /** Updates progress and Media3 phase safely with non-negative clamped timestamps. */
    fun onPlaybackProgress(
        state: MusicQueueState,
        positionMs: Long,
        durationMs: Long = state.trackDurationMs,
        phase: MusicPlaybackPhase = state.phase,
        playWhenReady: Boolean = state.playWhenReady,
        audioFocusHeld: Boolean = state.audioFocusHeld,
    ): MusicQueueState {
        val safeDuration = durationMs.coerceAtLeast(0L)
        val clampedPosition = positionMs.coerceAtLeast(0L).let { pos ->
            if (safeDuration > 0L) pos.coerceAtMost(safeDuration) else pos
        }
        return state.copy(
            positionMs = clampedPosition,
            trackDurationMs = if (safeDuration > 0L) safeDuration else state.trackDurationMs,
            phase = phase,
            playWhenReady = playWhenReady,
            audioFocusHeld = audioFocusHeld,
            error = if (phase == MusicPlaybackPhase.Playing || phase == MusicPlaybackPhase.Ready) null else state.error,
        )
    }

    /** Updates track metadata/URI in-place when resolved asynchronously or refreshed in the library. */
    fun updateTrack(
        state: MusicQueueState,
        updated: MusicQueueItem,
    ): MusicQueueState {
        var changed = false
        val mapped = state.items.map { item ->
            if (item.stableId == updated.stableId) {
                changed = true
                updated
            } else {
                item
            }
        }
        if (!changed) return state
        val activeDuration = mapped.getOrNull(state.currentIndex)?.durationMs ?: state.trackDurationMs
        return state.copy(
            items = mapped,
            trackDurationMs = if (state.trackDurationMs > 0L) state.trackDurationMs else activeDuration,
        )
    }

    /** Repairs restored or partially corrupt state so invariants always hold. */
    fun sanitized(state: MusicQueueState): MusicQueueState {
        if (state.items.isEmpty()) {
            return clear(state)
        }
        val safeIndex = state.currentIndex.coerceIn(0, state.items.lastIndex)
        val safeOrder = when {
            !state.shuffleEnabled -> emptyList()
            isValidPermutation(state.shuffleOrder, state.items.size) -> state.shuffleOrder
            else -> buildShuffleOrder(state.items.size, pinnedFirst = safeIndex)
        }
        val safeDuration = state.trackDurationMs.coerceAtLeast(0L)
        val safePosition = state.positionMs.coerceAtLeast(0L).let { pos ->
            val cap = if (safeDuration > 0L) safeDuration else state.items[safeIndex].durationMs
            if (cap > 0L) pos.coerceAtMost(cap) else pos
        }
        return state.copy(
            currentIndex = safeIndex,
            shuffleOrder = safeOrder,
            positionMs = safePosition,
            trackDurationMs = safeDuration,
        )
    }

    fun buildShuffleOrder(
        size: Int,
        pinnedFirst: Int? = null,
        random: Random = Random.Default,
    ): List<Int> {
        if (size <= 0) return emptyList()
        if (pinnedFirst != null && pinnedFirst in 0 until size) {
            val rest = (0 until size).filterTo(ArrayList(size - 1)) { it != pinnedFirst }
            rest.shuffle(random)
            return buildList(size) {
                add(pinnedFirst)
                addAll(rest)
            }
        }
        return (0 until size).toMutableList().apply { shuffle(random) }
    }

    fun isValidPermutation(order: List<Int>, size: Int): Boolean {
        if (size < 0 || order.size != size) return false
        if (size == 0) return true
        val seen = BooleanArray(size)
        for (value in order) {
            if (value !in 0 until size || seen[value]) return false
            seen[value] = true
        }
        return true
    }

    private fun validOrderOrLinear(state: MusicQueueState): List<Int> = state.playbackOrder
}
