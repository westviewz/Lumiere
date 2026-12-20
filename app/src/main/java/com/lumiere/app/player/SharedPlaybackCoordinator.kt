package com.lumiere.app.player

import android.content.Context
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.extractor.DefaultExtractorsFactory
import com.lumiere.app.data.FormFactor
import com.lumiere.app.player.demux.FfmpegExtractors
import io.github.anilbeesetti.nextlib.media3ext.ffdecoder.NextRenderersFactory
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Coordinates exclusive playback ownership across Video Mode ([PlayerActivity]) and Music Mode
 * ([MusicPlaybackController]) so only one active ExoPlayer/MediaSession holds audio focus and
 * media controls at a time.
 */
object SharedPlaybackCoordinator {

    enum class Owner {
        None,
        Video,
        Music,
    }

    private const val RELEASE_TIMEOUT_MS = 500L

    private val lock = Any()
    private val _owner = MutableStateFlow(Owner.None)
    val owner: StateFlow<Owner> = _owner.asStateFlow()

    private var activeVideoToken: Any? = null
    private var videoYieldHandler: (() -> Unit)? = null
    private var musicYieldHandler: (() -> Unit)? = null

    /** Registers how active Music playback pauses, saves position, and releases its session/player. */
    fun registerMusicHost(onYieldForVideo: () -> Unit) {
        synchronized(lock) {
            musicYieldHandler = onYieldForVideo
        }
    }

    fun unregisterMusicHost(handler: (() -> Unit)? = null) {
        synchronized(lock) {
            if (handler == null || musicYieldHandler === handler) {
                musicYieldHandler = null
            }
            if (_owner.value == Owner.Music) {
                _owner.value = if (activeVideoToken != null) Owner.Video else Owner.None
            }
        }
    }

    /**
     * Registers or refreshes the active Video Mode playback host for [videoToken].
     * Any active Music session yields synchronously before Video starts so two ExoPlayers/sessions
     * never coexist or compete for audio focus.
     */
    fun acquireForVideo(videoToken: Any, onYieldForMusic: () -> Unit = {}) {
        val yieldMusic: (() -> Unit)?
        synchronized(lock) {
            activeVideoToken = videoToken
            videoYieldHandler = onYieldForMusic
            yieldMusic = if (_owner.value == Owner.Music) musicYieldHandler else null
            _owner.value = Owner.Video
        }
        yieldMusic?.invoke()
    }

    /** Releases the Video Mode lease only when [videoToken] still matches the active instance. */
    fun releaseVideo(videoToken: Any) {
        synchronized(lock) {
            if (activeVideoToken !== videoToken) return
            activeVideoToken = null
            videoYieldHandler = null
            if (_owner.value == Owner.Video) {
                _owner.value = Owner.None
            }
        }
    }

    /** True only when Video Mode holds the lease specifically for [videoToken]. */
    fun isVideoOwner(videoToken: Any): Boolean = synchronized(lock) {
        _owner.value == Owner.Video && activeVideoToken === videoToken
    }

    /** Claims exclusive playback ownership for Music Mode, yielding any active Video host first. */
    fun acquireForMusic() {
        val yieldVideo: (() -> Unit)?
        synchronized(lock) {
            yieldVideo = if (_owner.value == Owner.Video) videoYieldHandler else null
            activeVideoToken = null
            videoYieldHandler = null
            _owner.value = Owner.Music
        }
        yieldVideo?.invoke()
    }

    /** Releases Music Mode ownership when playback pauses to idle or stops completely. */
    fun releaseMusic() {
        synchronized(lock) {
            if (_owner.value == Owner.Music) {
                _owner.value = Owner.None
            }
        }
    }

    /** Clears transient coordination state; for deterministic unit tests only. */
    fun resetForTest() {
        synchronized(lock) {
            activeVideoToken = null
            videoYieldHandler = null
            musicYieldHandler = null
            _owner.value = Owner.None
        }
    }

    /** Shared audio attributes for Music Mode: media usage, music content type, audio focus enabled. */
    val musicAudioAttributes: AudioAttributes = AudioAttributes.Builder()
        .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
        .setUsage(C.USAGE_MEDIA)
        .build()

    /**
     * Builds Lumiere's shared audio-configured Media3 [ExoPlayer] reusing NextLib's FFmpeg codecs
     * and [FfmpegExtractors], hardware audio focus, noisy-device auto-pause, local CPU wake lock,
     * and pluggable routing [dataSourceFactory] (local/SAF + `musicstream://` TDLib streaming).
     */
    @OptIn(UnstableApi::class)
    fun buildSharedMusicPlayer(
        context: Context,
        dataSourceFactory: DataSource.Factory? = null,
    ): ExoPlayer {
        val appContext = context.applicationContext
        val renderers = NextRenderersFactory(appContext).apply {
            setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON)
        }
        val extractors = FfmpegExtractors(
            DefaultExtractorsFactory()
                .setConstantBitrateSeekingEnabled(true),
        )
        val resolvedDataSource = dataSourceFactory ?: DefaultDataSource.Factory(appContext)
        return ExoPlayer.Builder(appContext, renderers)
            .setMediaSourceFactory(
                DefaultMediaSourceFactory(
                    resolvedDataSource,
                    extractors,
                ),
            )
            .experimentalSetDynamicSchedulingEnabled(FormFactor.isTv(appContext))
            .setReleaseTimeoutMs(RELEASE_TIMEOUT_MS)
            .build()
            .apply {
                setAudioAttributes(musicAudioAttributes, /* handleAudioFocus = */ true)
                setHandleAudioBecomingNoisy(true)
                setWakeMode(C.WAKE_MODE_LOCAL)
            }
    }
}
