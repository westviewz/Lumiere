package com.lumiere.app.desktop.music

import com.lumiere.app.data.AccountStamp
import com.lumiere.app.data.Accounts
import com.lumiere.app.desktop.player.MpvPlaybackEngine
import com.lumiere.app.desktop.player.OpenPrefs
import com.lumiere.app.desktop.player.PlaybackEngine
import com.lumiere.app.desktop.player.PlaybackStatus
import com.lumiere.app.music.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.openani.mediamp.source.MediaData

/** Audio playback over the desktop engine and the shared Music queue state machine. */
internal class DesktopMusicSession(private val owner: AccountStamp) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val _state = MutableStateFlow(MusicQueueState())
    val state: StateFlow<MusicQueueState> = _state.asStateFlow()
    private var engine: PlaybackEngine? = null
    private var media: MediaData? = null
    private var openJob: Job? = null
    private var watchJob: Job? = null
    private var generation = 0L
    private var lastSave = 0L
    private val saveLock = Any()
    private val saveRevision = java.util.concurrent.atomic.AtomicLong()
    private var closed = false
    private var volume = 100

    suspend fun restore() {
        val saved = withContext(Dispatchers.IO) { DesktopMusicRuntime.playback.stateIfCurrent(owner) }
        if (!closed && owner == Accounts.stamp && saved != null && _state.value.isEmpty) {
            _state.value = saved.copy(phase = if (saved.isEmpty) MusicPlaybackPhase.Idle else MusicPlaybackPhase.Paused,
                playWhenReady = false, error = null)
        }
    }

    fun play(tracks: List<MusicLibraryTrack>, index: Int = 0, shuffle: Boolean = false) {
        if (tracks.isEmpty() || closed || owner != Accounts.stamp) return
        val queue = MusicQueueMachine.setQueue(_state.value.copy(shuffleEnabled = shuffle),
            tracks.map { MusicQueueItem.fromLibraryTrack(it) }, index, true)
        open(queue)
    }

    fun enqueue(track: MusicLibraryTrack, next: Boolean) {
        val queue = if (next) MusicQueueMachine.playNext(_state.value, MusicQueueItem.fromLibraryTrack(track))
            else MusicQueueMachine.enqueue(_state.value, listOf(MusicQueueItem.fromLibraryTrack(track)))
        _state.value = queue
        persist()
    }

    fun jump(index: Int) { open(MusicQueueMachine.jumpToIndex(_state.value, index, true)) }
    fun next() {
        val before = _state.value
        if (before.hasNext) open(MusicQueueMachine.skipToNext(before))
    }
    fun previous() {
        val before = _state.value
        val after = MusicQueueMachine.skipToPrevious(before)
        if (after.currentIndex != before.currentIndex) open(after)
        else seek(0L)
    }
    fun toggle() {
        val current = _state.value
        val player = engine
        if (current.activeTrack == null) return
        if (current.phase == MusicPlaybackPhase.Buffering && current.playWhenReady) {
            closeMedia()
            _state.value = current.copy(playWhenReady = false, phase = MusicPlaybackPhase.Paused)
            persist()
        } else if (player == null || current.phase == MusicPlaybackPhase.Error || current.phase == MusicPlaybackPhase.Ended) {
            open(current.copy(playWhenReady = true, phase = MusicPlaybackPhase.Buffering))
        } else if (current.playWhenReady) {
            player.pause()
            _state.value = current.copy(playWhenReady = false, phase = MusicPlaybackPhase.Paused)
            persist()
        } else {
            player.play()
            _state.value = current.copy(playWhenReady = true)
        }
    }
    fun seek(ms: Long) { engine?.seekToExact(ms) ?: run { _state.value = _state.value.copy(positionMs = ms); persist() } }
    fun volume(value: Int) { volume = value.coerceIn(0,100); engine?.setVolume(volume) }
    fun shuffle() { _state.value = MusicQueueMachine.setShuffleEnabled(_state.value, !_state.value.shuffleEnabled); persist() }
    fun repeat() { _state.value = MusicQueueMachine.cycleRepeatMode(_state.value); persist() }
    fun remove(index: Int) {
        val before = _state.value
        val after = MusicQueueMachine.removeAt(before, index)
        if (after.isEmpty) { closeMedia(); _state.value = after; persist() }
        else if (after.activeTrack?.stableId != before.activeTrack?.stableId) open(after)
        else { _state.value = after; persist() }
    }
    fun clear() { closeMedia(); _state.value = MusicQueueMachine.clear(_state.value); persist() }

    private fun open(queue: MusicQueueState) {
        if (closed || owner != Accounts.stamp) return
        val item = queue.activeTrack ?: return
        closeMedia()
        val ticket = generation
        if (!queue.playWhenReady) {
            _state.value = queue.copy(phase = MusicPlaybackPhase.Paused, error = null)
            persist()
            return
        }
        _state.value = queue.copy(phase = MusicPlaybackPhase.Buffering, error = null)
        persist()
        openJob = scope.launch {
            var data: MediaData? = null
            try {
                val player = MpvPlaybackEngine(audioOnly = true)
                if (ticket != generation) { player.close(); return@launch }
                engine = player
                data = DesktopMusicRuntime.mediaFor(item, owner)
                if (ticket != generation || owner != Accounts.stamp) { data.close(); return@launch }
                media = data
                player.open(data, queue.positionMs, OpenPrefs(volume = volume))
                if (ticket != generation || owner != Accounts.stamp) return@launch
                if (player.state.value.error == null) {
                    scope.launch(Dispatchers.IO) { DesktopMusicRuntime.library.recordPlayback(item.stableId, owner = owner) }
                }
                watchJob = scope.launch {
                    player.state.collect { status ->
                        if (ticket != generation || owner != Accounts.stamp) return@collect
                        update(status)
                    }
                }
            } catch (cancelled: CancellationException) {
                if (media !== data) data?.close()
                throw cancelled
            } catch (error: Throwable) {
                if (ticket == generation && owner == Accounts.stamp) {
                    _state.value = _state.value.copy(phase = MusicPlaybackPhase.Error, playWhenReady = false,
                        error = MusicPlaybackError(error.message ?: "Playback failed"))
                    persist()
                }
            }
        }
    }

    private fun update(status: PlaybackStatus) {
        val current = _state.value
        if (status.ended && current.phase != MusicPlaybackPhase.Ended) {
            val next = MusicQueueMachine.onTrackEnded(current)
            if (next.phase == MusicPlaybackPhase.Ended) {
                _state.value = next
                persist()
            } else open(next)
            return
        }
        val phase = when {
            status.error != null -> MusicPlaybackPhase.Error
            status.ended -> MusicPlaybackPhase.Ended
            status.buffering -> MusicPlaybackPhase.Buffering
            status.playing -> MusicPlaybackPhase.Playing
            status.opened -> MusicPlaybackPhase.Paused
            else -> MusicPlaybackPhase.Ready
        }
        _state.value = current.copy(positionMs = status.positionMs,
            trackDurationMs = status.durationMs.takeIf { it > 0 } ?: current.trackDurationMs,
            phase = phase, playWhenReady = status.playing || (status.buffering && current.playWhenReady),
            error = status.error?.let { MusicPlaybackError(it) })
        if (System.currentTimeMillis() - lastSave > 10_000L || phase != current.phase) persist()
    }

    private fun persist() {
        lastSave = System.currentTimeMillis()
        val snapshot = _state.value
        val revision = saveRevision.incrementAndGet()
        scope.launch(Dispatchers.IO) {
            synchronized(saveLock) {
                if (revision == saveRevision.get() && owner == Accounts.stamp) DesktopMusicRuntime.playback.save(snapshot, owner)
            }
        }
    }

    private fun closeMedia() {
        generation++
        openJob?.cancel()
        watchJob?.cancel()
        openJob = null
        watchJob = null
        runCatching { engine?.close() }
        runCatching { media?.close() }
        engine = null
        media = null
    }

    fun close() {
        if (closed) return
        closed = true
        val saved = _state.value.copy(playWhenReady = false, phase = MusicPlaybackPhase.Paused)
        closeMedia()
        saveRevision.incrementAndGet()
        synchronized(saveLock) {
            if (owner == Accounts.stamp) DesktopMusicRuntime.playback.save(saved, owner)
        }
        scope.cancel()
    }
}
