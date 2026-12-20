package com.lumiere.app.player

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.session.MediaSession
import com.lumiere.app.data.AccountStamp
import com.lumiere.app.data.Accounts
import com.lumiere.app.data.BeforeSwitch
import com.lumiere.app.i18n.L
import com.lumiere.app.music.MusicArtworkCache
import com.lumiere.app.music.MusicLibraryRepository
import com.lumiere.app.music.MusicLibraryTrack
import com.lumiere.app.music.MusicMessageId
import com.lumiere.app.music.MusicPlaybackError
import com.lumiere.app.music.MusicPlaybackPhase
import com.lumiere.app.music.MusicPlaybackStore
import com.lumiere.app.music.MusicQueueItem
import com.lumiere.app.music.MusicQueueMachine
import com.lumiere.app.music.MusicQueueState
import com.lumiere.app.music.MusicRepeatMode
import com.lumiere.app.platform.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Bridge around [PlaybackService] for unit/Robolectric verification and foreground lifecycle control. */
interface MusicPlaybackServiceBridge {
    fun start(
        context: Context,
        session: MediaSession,
        playWhenReady: Boolean,
        onStop: () -> Unit,
        onCannotContinue: () -> Unit,
    ): Boolean

    fun stop(context: Context)
    fun setPlayWhenReady(playWhenReady: Boolean)
    fun notifyStopped(context: Context)
    fun clearStopped(context: Context)
}

object AndroidPlaybackServiceBridge : MusicPlaybackServiceBridge {
    override fun start(
        context: Context,
        session: MediaSession,
        playWhenReady: Boolean,
        onStop: () -> Unit,
        onCannotContinue: () -> Unit,
    ): Boolean = PlaybackService.start(
        context = context,
        session = session,
        playWhenReady = playWhenReady,
        onStop = onStop,
        onCannotContinue = onCannotContinue,
    )

    override fun stop(context: Context) = PlaybackService.stop(context)

    override fun setPlayWhenReady(playWhenReady: Boolean) = PlaybackService.setPlayWhenReady(playWhenReady)

    override fun notifyStopped(context: Context) = PlaybackService.notifyStopped(context)

    override fun clearStopped(context: Context) = PlaybackService.clearStopped(context)
}

/**
 * Shared Music Mode playback host integrated with Lumiere's Media3/ExoPlayer infrastructure,
 * [MediaSession], [PlaybackService], profile locking, and persistent [MusicPlaybackStore].
 *
 * Guarantees at most one live player/session through [SharedPlaybackCoordinator] and exposes live
 * millisecond playback position for Phase 5/8 synchronized lyrics (`MusicLyricsDocument.stateAt`).
 */
class MusicPlaybackController(
    context: Context,
    private val store: MusicPlaybackStore,
    private val libraryRepository: MusicLibraryRepository? = null,
    private val artworkCache: MusicArtworkCache? = null,
    private val sourceResolver: MusicMediaSourceResolver = LocalMusicMediaSourceResolver,
    private val coordinator: SharedPlaybackCoordinator = SharedPlaybackCoordinator,
    private val playerFactory: (Context) -> Player = { coordinator.buildSharedMusicPlayer(it) },
    private val serviceBridge: MusicPlaybackServiceBridge = AndroidPlaybackServiceBridge,
    private val sessionPrivateProvider: () -> Boolean = { false },
    private val scope: CoroutineScope,
    private val clockMs: () -> Long = System::currentTimeMillis,
) {
    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())

    private val _state = MutableStateFlow(store.currentState())
    val state: StateFlow<MusicQueueState> = _state.asStateFlow()

    private val _lyricsSyncPositionMs = MutableStateFlow(_state.value.positionMs)

    /** High-frequency playback position stream in milliseconds for `MusicLyricsDocument.stateAt`. */
    val lyricsSyncPositionMs: StateFlow<Long> = _lyricsSyncPositionMs.asStateFlow()

    private var player: Player? = null
    private var sessionPlayer: MusicSessionPlayer? = null
    private var mediaSession: MediaSession? = null
    private var currentOwnerStamp: AccountStamp = Accounts.stamp
    private var loadedGeneration: Long = 0L
    private var lastRecordedPlayGeneration: Long = -1L
    private var handledEndedInCurrentItem: Boolean = false
    private var lastLoadedTrackKey: MusicMessageId? = null
    private var lastPersistAtMs: Long = 0L
    private var lastPersistedPositionMs: Long = _state.value.positionMs
    private var serviceStarted: Boolean = false
    private var released: Boolean = false

    private var loadJob: Job? = null
    private var tickerJob: Job? = null
    private var switchHookRegistered: Boolean = false
    private val persistMutex = Mutex()
    private val persistGeneration = AtomicLong(0L)

    private val neutralArtwork: ByteArray? by lazy {
        MusicMediaItemFactory.loadNeutralAppIconBytes(appContext)
    }

    private val yieldHook: () -> Unit = {
        yieldForVideoSync()
    }

    private val beforeProfileSwitchHook: suspend () -> Unit = {
        runOnMain {
            pauseAndReleasePlayer(
                pausedForVideo = false,
                stopService = true,
                savePosition = true,
            )
        }
    }

    private val sessionCallbacks = object : MusicSessionPlayer.Callbacks {
        override fun canGoNext(): Boolean = _state.value.hasNext
        override fun canGoPrevious(): Boolean = _state.value.hasPreviousAction
        override fun currentRepeatMode(): MusicRepeatMode = _state.value.repeatMode
        override fun isShuffleEnabled(): Boolean = _state.value.shuffleEnabled
        override fun onSkipToNext() {
            scope.launch { skipToNext() }
        }

        override fun onSkipToPrevious() {
            scope.launch { skipToPrevious() }
        }

        override fun onSetRepeatMode(mode: MusicRepeatMode) {
            scope.launch { setRepeatMode(mode) }
        }

        override fun onSetShuffleEnabled(enabled: Boolean) {
            scope.launch { setShuffleEnabled(enabled) }
        }

        override fun onStopFromSession() {
            mainHandler.post { stopFromSession() }
        }
    }

    @Volatile
    private var lastCapturedEmbeddedSig: String? = null

    private val playerListener = object : Player.Listener {
        override fun onPlaybackStateChanged(playbackState: Int) {
            syncStateFromPlayer(playbackState = playbackState)
            if (playbackState == Player.STATE_READY) {
                player?.mediaMetadata?.let(::maybeCaptureEmbeddedArtwork)
            }
        }

        override fun onMediaMetadataChanged(mediaMetadata: MediaMetadata) {
            maybeCaptureEmbeddedArtwork(mediaMetadata)
        }

        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            syncStateFromPlayer(playWhenReadyChanged = playWhenReady)
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            syncStateFromPlayer()
        }

        override fun onPlaybackSuppressionReasonChanged(playbackSuppressionReason: Int) {
            syncStateFromPlayer()
        }

        override fun onPositionDiscontinuity(
            oldPosition: Player.PositionInfo,
            newPosition: Player.PositionInfo,
            reason: Int,
        ) {
            syncStateFromPlayer()
        }

        override fun onPlayerError(error: PlaybackException) {
            val active = _state.value.activeTrack ?: return
            stopPositionTicker()
            val errorMsg = error.localizedMessage?.takeIf { it.isNotBlank() } ?: ERROR_PLAYBACK_FAILED
            publishState(
                _state.value.copy(
                    phase = MusicPlaybackPhase.Error,
                    playWhenReady = false,
                    audioFocusHeld = false,
                    error = MusicPlaybackError(message = errorMsg, recoverable = true),
                ),
                persist = true,
                owner = currentOwnerStamp,
            )
            serviceBridge.setPlayWhenReady(false)
            Logger.w(TAG, "Music playback error for ${active.stableId}: ${error.errorCodeName}")
        }
    }

    init {
        coordinator.registerMusicHost(yieldHook)
        Accounts.onSwitch {
            scope.launch {
                runOnMain {
                    handleAccountSwitch()
                }
            }
        }
    }

    /** Returns live playback position in milliseconds for synchronized lyrics and scrubbers. */
    fun currentPositionMs(): Long {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            val p = player
            if (p != null && _state.value.activeTrack != null) {
                val raw = p.currentPosition.coerceAtLeast(0L)
                val dur = resolvedDurationMs(p, _state.value.activeTrack)
                return if (dur > 0L) raw.coerceAtMost(dur) else raw
            }
        }
        val current = _state.value
        return if (current.activeTrack != null && current.phase == MusicPlaybackPhase.Playing) {
            _lyricsSyncPositionMs.value
        } else {
            current.positionMs
        }
    }

    suspend fun playLibraryTracks(
        tracks: List<MusicLibraryTrack>,
        startIndex: Int = 0,
        mediaUris: Map<MusicMessageId, String> = emptyMap(),
    ) {
        val queueItems = tracks.map { track ->
            MusicQueueItem.fromLibraryTrack(track, mediaUri = mediaUris[track.stableId])
        }
        playTracks(queueItems, startIndex = startIndex)
    }

    suspend fun playTracks(
        tracks: List<MusicQueueItem>,
        startIndex: Int = 0,
        playWhenReady: Boolean = true,
    ) = runOnMain {
        checkNotReleased()
        val nextState = MusicQueueMachine.setQueue(_state.value, tracks, startIndex, playWhenReady = playWhenReady)
        publishState(nextState, persist = true)
        if (nextState.isEmpty) {
            pauseAndReleasePlayer(pausedForVideo = false, stopService = true, savePosition = false)
            return@runOnMain
        }
        prepareActiveTrack(startPositionMs = 0L, autoPlay = playWhenReady)
    }

    suspend fun enqueue(tracks: List<MusicQueueItem>) = runOnMain {
        checkNotReleased()
        val wasEmpty = _state.value.isEmpty
        val updated = MusicQueueMachine.enqueue(_state.value, tracks)
        publishState(updated, persist = true)
        sessionPlayer?.notifyQueueControlsChanged()
        if (wasEmpty && updated.activeTrack != null) {
            prepareActiveTrack(startPositionMs = 0L, autoPlay = updated.playWhenReady)
        }
    }

    suspend fun playNext(track: MusicQueueItem) = runOnMain {
        checkNotReleased()
        val wasEmpty = _state.value.isEmpty
        val updated = MusicQueueMachine.playNext(_state.value, track)
        publishState(updated, persist = true)
        sessionPlayer?.notifyQueueControlsChanged()
        if (wasEmpty && updated.activeTrack != null) {
            prepareActiveTrack(startPositionMs = 0L, autoPlay = updated.playWhenReady)
        }
    }

    suspend fun removeAt(index: Int) = runOnMain {
        checkNotReleased()
        val previousTrack = _state.value.activeTrack
        val previousIndex = _state.value.currentIndex
        val updated = MusicQueueMachine.removeAt(_state.value, index)
        publishState(updated, persist = true)
        if (updated.isEmpty) {
            pauseAndReleasePlayer(pausedForVideo = false, stopService = true, savePosition = false)
            return@runOnMain
        }
        sessionPlayer?.notifyQueueControlsChanged()
        val nextActive = updated.activeTrack
        if (nextActive != null && (nextActive != previousTrack || updated.currentIndex != previousIndex)) {
            if (nextActive.stableId != lastLoadedTrackKey) {
                prepareActiveTrack(startPositionMs = updated.positionMs, autoPlay = updated.playWhenReady)
            }
        }
    }

    suspend fun moveItem(fromIndex: Int, toIndex: Int) = runOnMain {
        checkNotReleased()
        val updated = MusicQueueMachine.moveItem(_state.value, fromIndex, toIndex)
        publishState(updated, persist = true)
        sessionPlayer?.notifyQueueControlsChanged()
    }

    suspend fun clear() = runOnMain {
        checkNotReleased()
        publishState(MusicQueueMachine.clear(_state.value), persist = true)
        pauseAndReleasePlayer(pausedForVideo = false, stopService = true, savePosition = false)
    }

    suspend fun play() = runOnMain { playOnMain() }

    suspend fun pause() = runOnMain { pauseOnMain() }

    suspend fun togglePlayPause() = runOnMain {
        val current = _state.value
        if (current.playWhenReady) {
            pauseOnMain()
        } else {
            playOnMain()
        }
    }

    private fun playOnMain() {
        checkNotReleased()
        val snapshot = _state.value
        val active = snapshot.activeTrack ?: return
        val existingPlayer = player
        if (existingPlayer != null && lastLoadedTrackKey == null && loadJob?.isActive == true) {
            publishState(snapshot.copy(playWhenReady = true, phase = MusicPlaybackPhase.Buffering, pausedForVideo = false, error = null), persist = true)
            return
        }
        if (existingPlayer != null && lastLoadedTrackKey == active.stableId) {
            coordinator.acquireForMusic()
            if (!ensureServiceRunning(playWhenReady = true)) {
                return
            }
            if (existingPlayer.playbackState == Player.STATE_ENDED) {
                existingPlayer.seekTo(0L)
            }
            existingPlayer.playWhenReady = true
            existingPlayer.play()
            publishState(
                _state.value.copy(playWhenReady = existingPlayer.playWhenReady, pausedForVideo = false, error = null),
                persist = true,
            )
            startPositionTicker()
        } else {
            prepareActiveTrack(startPositionMs = snapshot.positionMs, autoPlay = true)
        }
    }

    private fun pauseOnMain() {
        checkNotReleased()
        val p = player
        val livePos = currentPositionMs()
        if (p != null) {
            p.pause()
            p.playWhenReady = false
        }
        stopPositionTicker()
        serviceBridge.setPlayWhenReady(false)
        publishState(
            _state.value.copy(
                positionMs = livePos,
                phase = if (_state.value.activeTrack != null) MusicPlaybackPhase.Paused else MusicPlaybackPhase.Idle,
                playWhenReady = false,
                audioFocusHeld = false,
            ),
            persist = true,
        )
    }

    suspend fun skipToNext() = runOnMain {
        checkNotReleased()
        val before = _state.value
        val next = MusicQueueMachine.skipToNext(before, fromTrackEnd = false)
        if (next == before) return@runOnMain
        publishState(next, persist = true)
        prepareActiveTrack(startPositionMs = 0L, autoPlay = next.playWhenReady)
    }

    suspend fun skipToPrevious(forcePreviousTrack: Boolean = false) = runOnMain {
        checkNotReleased()
        val live = _state.value.copy(positionMs = currentPositionMs())
        val prev = MusicQueueMachine.skipToPrevious(live, forcePreviousTrack = forcePreviousTrack)
        val sameTrackRestart = prev.currentIndex == live.currentIndex && prev.activeTrack == live.activeTrack
        publishState(prev, persist = true)
        val existingPlayer = player
        if (sameTrackRestart && existingPlayer != null && lastLoadedTrackKey == prev.activeTrack?.stableId) {
            existingPlayer.seekTo(0L)
            if (prev.playWhenReady) existingPlayer.play()
        } else if (prev.activeTrack != null) {
            prepareActiveTrack(startPositionMs = 0L, autoPlay = prev.playWhenReady)
        }
    }

    suspend fun jumpToIndex(index: Int, playWhenReady: Boolean = true) = runOnMain {
        checkNotReleased()
        val next = MusicQueueMachine.jumpToIndex(_state.value, index, playWhenReady = playWhenReady)
        if (next.currentIndex != index) return@runOnMain
        publishState(next, persist = true)
        prepareActiveTrack(startPositionMs = 0L, autoPlay = playWhenReady)
    }

    suspend fun seekTo(positionMs: Long) = runOnMain {
        checkNotReleased()
        val cap = _state.value.effectiveDurationMs
        val target = positionMs.coerceAtLeast(0L).let { if (cap > 0L) it.coerceAtMost(cap) else it }
        player?.seekTo(target)
        publishState(
            MusicQueueMachine.onPlaybackProgress(
                _state.value,
                positionMs = target,
                durationMs = cap,
            ),
            persist = true,
        )
    }

    suspend fun setShuffleEnabled(enabled: Boolean) = runOnMain {
        checkNotReleased()
        val updated = MusicQueueMachine.setShuffleEnabled(_state.value, enabled)
        publishState(updated, persist = true)
        sessionPlayer?.notifyQueueControlsChanged(shuffleChanged = true)
    }

    suspend fun setRepeatMode(mode: MusicRepeatMode) = runOnMain { setRepeatModeOnMain(mode) }

    suspend fun cycleRepeatMode() = runOnMain {
        setRepeatModeOnMain(_state.value.repeatMode.next())
    }

    private fun setRepeatModeOnMain(mode: MusicRepeatMode) {
        checkNotReleased()
        val updated = MusicQueueMachine.setRepeatMode(_state.value, mode)
        publishState(updated, persist = true)
        sessionPlayer?.notifyQueueControlsChanged(repeatChanged = true)
    }

    /** Refreshes MediaSession metadata in-place (for example when AppLock or artwork changes) without re-buffering. */
    suspend fun refreshSessionMetadata() = runOnMain {
        val p = player ?: return@runOnMain
        val track = _state.value.activeTrack ?: return@runOnMain
        val currentItem = p.currentMediaItem ?: return@runOnMain
        val privateNow = sessionPrivateProvider()
        val artworkFile = if (privateNow) null else artworkFileFor(track, currentOwnerStamp)
        val refreshed = MusicMediaItemFactory.buildMetadata(
            context = appContext,
            track = track,
            artworkFile = artworkFile,
            sessionPrivate = privateNow,
            neutralArtwork = neutralArtwork,
        )
        if (currentItem.mediaMetadata != refreshed) {
            runCatching {
                p.replaceMediaItem(
                    p.currentMediaItemIndex,
                    // profile-notifications: refreshed from MusicMediaItemFactory.buildMetadata(), masked while profile is hidden/locked
                    currentItem.buildUpon().setMediaMetadata(refreshed).build(),
                )
            }
        }
    }

    /** Releases player/session resources when tearing down the controller (for tests/shutdown). */
    suspend fun release() = runOnMain {
        if (released) return@runOnMain
        released = true
        coordinator.unregisterMusicHost(yieldHook)
        pauseAndReleasePlayer(pausedForVideo = false, stopService = true, savePosition = true)
    }

    private fun yieldForVideoSync() {
        val action = Runnable {
            if (_state.value.activeTrack != null) {
                pauseAndReleasePlayer(
                    pausedForVideo = true,
                    stopService = true,
                    savePosition = true,
                )
            } else {
                pauseAndReleasePlayer(
                    pausedForVideo = false,
                    stopService = true,
                    savePosition = false,
                )
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            action.run()
        } else {
            mainHandler.post(action)
        }
    }

    private fun stopFromSession() {
        pauseAndReleasePlayer(
            pausedForVideo = false,
            stopService = true,
            savePosition = true,
        )
    }

    private fun handleCannotContinueInBackground() {
        val action = Runnable {
            val pos = currentPositionMs()
            player?.pause()
            player?.playWhenReady = false
            stopPositionTicker()
            serviceStarted = false
            publishState(
                _state.value.copy(
                    positionMs = pos,
                    phase = if (_state.value.activeTrack != null) MusicPlaybackPhase.Paused else MusicPlaybackPhase.Idle,
                    playWhenReady = false,
                    audioFocusHeld = false,
                ),
                persist = true,
            )
            serviceBridge.notifyStopped(appContext)
        }
        if (Looper.myLooper() == Looper.getMainLooper()) action.run() else mainHandler.post(action)
    }

    private fun handleAccountSwitch() {
        val oldOwner = currentOwnerStamp
        val newOwner = Accounts.stamp
        if (oldOwner == newOwner) return
        pauseAndReleasePlayer(pausedForVideo = false, stopService = true, savePosition = true, persistOwner = oldOwner)
        currentOwnerStamp = newOwner
        lastLoadedTrackKey = null
        val restored = store.currentState()
        _state.value = restored
        _lyricsSyncPositionMs.value = restored.positionMs
    }

    private fun prepareActiveTrack(startPositionMs: Long, autoPlay: Boolean) {
        val track = _state.value.activeTrack ?: return
        val owner = Accounts.stamp
        currentOwnerStamp = owner
        coordinator.acquireForMusic()
        coordinator.registerMusicHost(yieldHook)

        loadJob?.cancel()
        val gen = ++loadedGeneration
        lastLoadedTrackKey = null
        lastCapturedEmbeddedSig = null
        handledEndedInCurrentItem = false

        val activePlayer = ensurePlayerAndSession()
        runCatching {
            activePlayer.stop()
            activePlayer.setMediaItems(emptyList())
        }
        publishState(
            _state.value.copy(
                positionMs = startPositionMs.coerceAtLeast(0L),
                phase = if (autoPlay) MusicPlaybackPhase.Buffering else MusicPlaybackPhase.Ready,
                playWhenReady = autoPlay,
                pausedForVideo = false,
                error = null,
            ),
            persist = false,
            owner = owner,
        )
        sessionPlayer?.notifyQueueControlsChanged()

        loadJob = scope.launch {
            var resolveFailure: Throwable? = null
            val resolved = try {
                sourceResolver.resolve(track, owner)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                resolveFailure = t
                null
            }
            runOnMain {
                if (released || gen != loadedGeneration || owner != Accounts.stamp || currentOwnerStamp != owner) {
                    return@runOnMain
                }
                if (resolved == null) {
                    stopPositionTicker()
                    activePlayer.stop()
                    activePlayer.playWhenReady = false
                    val errMsg = resolveFailure?.message?.takeIf { it.isNotBlank() } ?: ERROR_SOURCE_UNAVAILABLE
                    val recoverable = resolveFailure !is MusicStreamUnavailableException
                    publishState(
                        _state.value.copy(
                            phase = MusicPlaybackPhase.Error,
                            playWhenReady = false,
                            audioFocusHeld = false,
                            error = MusicPlaybackError(errMsg, recoverable = recoverable),
                        ),
                        persist = true,
                        owner = owner,
                    )
                    serviceBridge.setPlayWhenReady(false)
                    return@runOnMain
                }

                val updatedTrack = track.copy(
                    cachedFileId = resolved.resolvedFileId.takeIf { it > 0 } ?: track.cachedFileId,
                    durationSec = resolved.updatedDurationSec.takeIf { it > 0 } ?: track.durationSec,
                    mimeType = resolved.mimeType ?: track.mimeType,
                )
                if (updatedTrack != track) {
                    publishState(
                        MusicQueueMachine.updateTrack(_state.value, updatedTrack),
                        persist = false,
                        owner = owner,
                    )
                }

                val privateNow = sessionPrivateProvider()
                val artFile = if (privateNow) null else artworkFileFor(updatedTrack, owner)
                val item: MediaItem = MusicMediaItemFactory.buildMediaItem(
                    context = appContext,
                    track = updatedTrack,
                    resolved = resolved,
                    artworkFile = artFile,
                    sessionPrivate = privateNow,
                    neutralArtwork = neutralArtwork,
                )
                val shouldPlay = if (_state.value.playWhenReady) ensureServiceRunning(playWhenReady = true) else run {
                    ensureServiceRunning(playWhenReady = false)
                    false
                }
                activePlayer.setMediaItem(item)
                lastLoadedTrackKey = updatedTrack.stableId
                handledEndedInCurrentItem = false
                if (startPositionMs > 0L) {
                    activePlayer.seekTo(startPositionMs)
                }
                activePlayer.playWhenReady = shouldPlay
                activePlayer.prepare()
                sessionPlayer?.notifyQueueControlsChanged()
                if (shouldPlay) startPositionTicker()
            }
        }
    }

    private fun ensurePlayerAndSession(): Player {
        val existing = player
        if (existing != null) {
            if (!switchHookRegistered) {
                BeforeSwitch.addPlayer(beforeProfileSwitchHook) { L.profilesWaitingPlayer }
                switchHookRegistered = true
            }
            return existing
        }

        val built = playerFactory(appContext).also { p ->
            p.addListener(playerListener)
        }
        val forwarding = MusicSessionPlayer(built, sessionCallbacks)
        // profile-notifications: items carry MusicMediaItemFactory metadata (private/neutral while locked)
        val builtSession = MediaSession.Builder(appContext, forwarding)
            .setId("lumiere-music-${sessionCounter.incrementAndGet()}-${SystemClock.elapsedRealtime()}")
            .build()

        player = built
        sessionPlayer = forwarding
        mediaSession = builtSession
        if (!switchHookRegistered) {
            BeforeSwitch.addPlayer(beforeProfileSwitchHook) { L.profilesWaitingPlayer }
            switchHookRegistered = true
        }
        return built
    }

    private fun ensureServiceRunning(playWhenReady: Boolean): Boolean {
        val session = mediaSession ?: return false
        val started = if (serviceStarted) {
            serviceBridge.setPlayWhenReady(playWhenReady)
            true
        } else {
            serviceBridge.start(
                context = appContext,
                session = session,
                playWhenReady = playWhenReady,
                onStop = {
                    if (Looper.myLooper() == Looper.getMainLooper()) {
                        stopFromSession()
                    } else {
                        mainHandler.post { stopFromSession() }
                    }
                },
                onCannotContinue = { handleCannotContinueInBackground() },
            ).also { ok ->
                serviceStarted = ok
            }
        }
        if (!started && playWhenReady) {
            stopPositionTicker()
            player?.pause()
            player?.playWhenReady = false
            val pos = currentPositionMs()
            publishState(
                _state.value.copy(
                    positionMs = pos,
                    phase = if (_state.value.activeTrack != null) MusicPlaybackPhase.Paused else MusicPlaybackPhase.Idle,
                    playWhenReady = false,
                    audioFocusHeld = false,
                ),
                persist = true,
            )
            serviceBridge.notifyStopped(appContext)
            return false
        }
        return started
    }

    private fun pauseAndReleasePlayer(
        pausedForVideo: Boolean,
        stopService: Boolean,
        savePosition: Boolean,
        persistOwner: AccountStamp = currentOwnerStamp,
    ) {
        loadJob?.cancel()
        loadJob = null
        stopPositionTicker()

        val p = player
        val livePos = if (p != null && _state.value.activeTrack != null) {
            val dur = resolvedDurationMs(p, _state.value.activeTrack)
            val raw = p.currentPosition.coerceAtLeast(0L)
            if (dur > 0L) raw.coerceAtMost(dur) else raw
        } else {
            _state.value.positionMs
        }

        if (switchHookRegistered) {
            BeforeSwitch.removePlayer(beforeProfileSwitchHook)
            switchHookRegistered = false
        }

        if (stopService) {
            serviceBridge.stop(appContext)
            serviceStarted = false
        }

        mediaSession?.let { s ->
            runCatching { s.release() }
        }
        mediaSession = null
        sessionPlayer = null

        p?.let { existing ->
            runCatching { existing.removeListener(playerListener) }
            runCatching { existing.stop() }
            runCatching { existing.release() }
        }
        player = null
        lastLoadedTrackKey = null

        if (coordinator.owner.value == SharedPlaybackCoordinator.Owner.Music) {
            coordinator.releaseMusic()
        }

        val current = _state.value
        val updated = if (current.activeTrack != null) {
            current.copy(
                positionMs = livePos,
                phase = if (current.phase == MusicPlaybackPhase.Ended && !pausedForVideo) {
                    MusicPlaybackPhase.Ended
                } else {
                    MusicPlaybackPhase.Paused
                },
                playWhenReady = false,
                audioFocusHeld = false,
                pausedForVideo = pausedForVideo,
            )
        } else {
            current.copy(
                positionMs = 0L,
                phase = MusicPlaybackPhase.Idle,
                playWhenReady = false,
                audioFocusHeld = false,
                pausedForVideo = false,
            )
        }
        publishState(updated, persist = savePosition, owner = persistOwner)
    }

    private fun syncStateFromPlayer(
        playbackState: Int? = null,
        playWhenReadyChanged: Boolean? = null,
    ) {
        val p = player ?: return
        val current = _state.value
        val active = current.activeTrack ?: return

        // The previous media item may still emit events while a new Telegram source resolves.
        if (loadJob?.isActive == true && lastLoadedTrackKey != active.stableId) return
        val stateCode = playbackState ?: p.playbackState
        val pwr = playWhenReadyChanged ?: p.playWhenReady
        val suppression = p.playbackSuppressionReason

        if (stateCode != Player.STATE_ENDED) {
            handledEndedInCurrentItem = false
        }

        if (stateCode == Player.STATE_ENDED &&
            !handledEndedInCurrentItem &&
            loadJob?.isActive != true &&
            lastLoadedTrackKey == active.stableId
        ) {
            handledEndedInCurrentItem = true
            stopPositionTicker()
            val afterEnd = MusicQueueMachine.onTrackEnded(
                current.copy(positionMs = resolvedDurationMs(p, active)),
            )
            publishState(afterEnd, persist = true, owner = currentOwnerStamp)
            if (afterEnd.phase == MusicPlaybackPhase.Ended) {
                serviceBridge.setPlayWhenReady(false)
                sessionPlayer?.notifyQueueControlsChanged()
            } else {
                // Repeat.One or advance to next track
                if (afterEnd.activeTrack?.stableId == active.stableId && current.repeatMode == MusicRepeatMode.One) {
                    p.seekTo(0L)
                    p.playWhenReady = true
                    p.play()
                    startPositionTicker()
                } else {
                    prepareActiveTrack(startPositionMs = 0L, autoPlay = true)
                }
            }
            return
        }
        if (stateCode == Player.STATE_ENDED) {
            return
        }

        val phase = when {
            stateCode == Player.STATE_IDLE && current.error != null -> MusicPlaybackPhase.Error
            stateCode == Player.STATE_IDLE -> if (current.isEmpty) MusicPlaybackPhase.Idle else MusicPlaybackPhase.Ready
            stateCode == Player.STATE_BUFFERING -> if (pwr) MusicPlaybackPhase.Buffering else MusicPlaybackPhase.Paused
            stateCode == Player.STATE_READY && suppression == Player.PLAYBACK_SUPPRESSION_REASON_TRANSIENT_AUDIO_FOCUS_LOSS ->
                MusicPlaybackPhase.Paused
            stateCode == Player.STATE_READY && p.isPlaying -> MusicPlaybackPhase.Playing
            stateCode == Player.STATE_READY && pwr -> MusicPlaybackPhase.Playing
            stateCode == Player.STATE_READY -> MusicPlaybackPhase.Paused
            else -> current.phase
        }

        val dur = resolvedDurationMs(p, active)
        val pos = p.currentPosition.coerceAtLeast(0L).let { if (dur > 0L) it.coerceAtMost(dur) else it }
        val focusHeld = phase == MusicPlaybackPhase.Playing ||
            (phase == MusicPlaybackPhase.Buffering && suppression == Player.PLAYBACK_SUPPRESSION_REASON_NONE)

        val updated = MusicQueueMachine.onPlaybackProgress(
            state = current,
            positionMs = pos,
            durationMs = dur,
            phase = phase,
            playWhenReady = pwr,
            audioFocusHeld = focusHeld,
        )

        val playPauseEdge = playWhenReadyChanged != null || phase != current.phase
        publishState(updated, persist = playPauseEdge, owner = currentOwnerStamp)
        if (playWhenReadyChanged != null) {
            serviceBridge.setPlayWhenReady(playWhenReadyChanged)
        }

        if (phase == MusicPlaybackPhase.Playing) {
            recordPlayHistoryOnce(active.stableId, currentOwnerStamp)
            startPositionTicker()
        } else {
            stopPositionTicker()
        }
    }

    private fun recordPlayHistoryOnce(id: MusicMessageId, owner: AccountStamp) {
        val gen = loadedGeneration
        if (gen == lastRecordedPlayGeneration) return
        lastRecordedPlayGeneration = gen
        val repo = libraryRepository ?: return
        scope.launch {
            runCatching { repo.recordPlayback(id, playedAtMs = clockMs(), owner = owner) }
        }
    }

    private fun startPositionTicker() {
        if (tickerJob?.isActive == true) return
        tickerJob = scope.launch {
            while (isActive) {
                delay(POSITION_TICK_MS)
                runOnMain {
                    val p = player ?: return@runOnMain
                    val current = _state.value
                    val active = current.activeTrack ?: return@runOnMain
                    if (current.phase != MusicPlaybackPhase.Playing && !p.isPlaying) {
                        stopPositionTicker()
                        return@runOnMain
                    }
                    val dur = resolvedDurationMs(p, active)
                    val pos = p.currentPosition.coerceAtLeast(0L).let { if (dur > 0L) it.coerceAtMost(dur) else it }
                    if (_lyricsSyncPositionMs.value != pos) {
                        _lyricsSyncPositionMs.value = pos
                    }
                    val now = clockMs()
                    if (now - lastPersistAtMs >= PERIODIC_PERSIST_MS &&
                        kotlin.math.abs(pos - lastPersistedPositionMs) >= 1_000L
                    ) {
                        lastPersistAtMs = now
                        lastPersistedPositionMs = pos
                        val snapshotToSave = MusicQueueMachine.onPlaybackProgress(
                            state = current,
                            positionMs = pos,
                            durationMs = dur,
                            phase = MusicPlaybackPhase.Playing,
                            playWhenReady = true,
                            audioFocusHeld = true,
                        )
                        val seq = persistGeneration.incrementAndGet()
                        val saveOwner = currentOwnerStamp
                        scope.launch(Dispatchers.IO) {
                            persistMutex.withLock {
                                if (persistGeneration.get() == seq) {
                                    store.save(snapshotToSave, owner = saveOwner)
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    private fun stopPositionTicker() {
        tickerJob?.cancel()
        tickerJob = null
    }

    private fun artworkFileFor(track: MusicQueueItem, owner: AccountStamp): File? {
        val cache = artworkCache ?: return null
        if (track.artworkCacheKey.isBlank()) return null
        return cache.imageByKey(track.artworkCacheKey, owner)
    }

    private fun maybeCaptureEmbeddedArtwork(metadata: MediaMetadata) {
        val bytes = metadata.artworkData ?: return
        if (bytes.size < 64 || bytes.size > 4 * 1024 * 1024) {
            return
        }
        val cache = artworkCache ?: return
        val active = _state.value.activeTrack ?: return
        val owner = currentOwnerStamp
        if (released || owner != Accounts.stamp || lastLoadedTrackKey != active.stableId) return

        val embeddedKey = MusicArtworkCache.embeddedCacheKey(active.stableId)
        val sig = "${owner.folder.orEmpty()}:${active.stableId.storageKey}:${bytes.size}:${bytes[0]}:${bytes[bytes.size / 2]}:${bytes[bytes.size - 1]}"
        if (lastCapturedEmbeddedSig == sig && active.artworkCacheKey == embeddedKey) return
        lastCapturedEmbeddedSig = sig

        val bytesCopy = bytes.copyOf()
        val previousKey = active.artworkCacheKey
        val trackId = active.stableId
        scope.launch(Dispatchers.IO) {
            if (released || owner != Accounts.stamp) return@launch
            if (previousKey == embeddedKey && cache.imageByKey(embeddedKey, owner) != null) return@launch
            if (previousKey.isNotBlank() && previousKey != embeddedKey) {
                val existingBytes = runCatching { cache.imageByKey(previousKey, owner)?.readBytes() }.getOrNull()
                if (existingBytes != null && existingBytes.contentEquals(bytesCopy)) {
                    // Metadata carries our already-cached remote artwork from initial MediaItem, not new embedded art.
                    return@launch
                }
            }
            val savedKey = cache.putImage(
                url = MusicArtworkCache.embeddedArtworkUrl(trackId),
                bytes = bytesCopy,
                owner = owner,
            ) ?: return@launch

            runCatching { libraryRepository?.updateEmbeddedArtwork(trackId, savedKey, owner = owner) }
            runOnMain {
                if (released || owner != Accounts.stamp || currentOwnerStamp != owner) return@runOnMain
                val currentItem = _state.value.items.firstOrNull { it.stableId == trackId } ?: return@runOnMain
                if (currentItem.artworkCacheKey != savedKey) {
                    val updatedState = MusicQueueMachine.updateTrack(
                        _state.value,
                        currentItem.copy(artworkCacheKey = savedKey),
                    )
                    publishState(updatedState, persist = true, asyncPersist = true, owner = owner)
                }
            }
        }
    }

    private fun resolvedDurationMs(p: Player, track: MusicQueueItem?): Long {
        val raw = runCatching { p.duration }.getOrDefault(C.TIME_UNSET)
        return when {
            raw != C.TIME_UNSET && raw > 0L -> raw
            track != null && track.durationMs > 0L -> track.durationMs
            else -> 0L
        }
    }

    private fun publishState(
        next: MusicQueueState,
        persist: Boolean,
        asyncPersist: Boolean = false,
        owner: AccountStamp = Accounts.stamp,
    ) {
        if (owner == Accounts.stamp) {
            _state.value = next
            _lyricsSyncPositionMs.value = next.positionMs
        }
        if (persist) {
            lastPersistAtMs = clockMs()
            lastPersistedPositionMs = next.positionMs
            val seq = persistGeneration.incrementAndGet()
            if (asyncPersist || next.items.size > ASYNC_PERSIST_QUEUE_THRESHOLD) {
                scope.launch(Dispatchers.IO) {
                    persistMutex.withLock {
                        if (persistGeneration.get() == seq) {
                            store.save(next, owner = owner)
                        }
                    }
                }
            } else {
                store.save(next, owner = owner)
            }
        }
    }

    private suspend fun <T> runOnMain(block: () -> T): T {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            return block()
        }
        return suspendCancellableCoroutine { cont ->
            val runnable = Runnable {
                if (!cont.isActive) return@Runnable
                try {
                    cont.resume(block())
                } catch (t: Throwable) {
                    cont.resumeWithException(t)
                }
            }
            mainHandler.post(runnable)
            cont.invokeOnCancellation { mainHandler.removeCallbacks(runnable) }
        }
    }

    private fun checkNotReleased() {
        check(!released) { "MusicPlaybackController has been released" }
    }

    private companion object {
        const val TAG = "MusicPlaybackController"
        const val POSITION_TICK_MS = 100L
        const val PERIODIC_PERSIST_MS = 5_000L
        const val ASYNC_PERSIST_QUEUE_THRESHOLD = 100
        const val ERROR_SOURCE_UNAVAILABLE = "Track source is not available yet" // i18n-ok: Phase 6 internal state before Phase 7 streaming
        const val ERROR_PLAYBACK_FAILED = "Unable to play audio track" // i18n-ok: fallback playback status
        val sessionCounter = AtomicLong(0L)
    }
}
