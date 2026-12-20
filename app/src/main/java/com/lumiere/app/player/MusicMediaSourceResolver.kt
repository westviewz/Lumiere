package com.lumiere.app.player

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.net.Uri
import androidx.core.content.ContextCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import com.lumiere.app.data.AccountStamp
import com.lumiere.app.data.LocalFileAvailability
import com.lumiere.app.data.MusicOfflineManager
import com.lumiere.app.data.tdLocalFileAvailability
import com.lumiere.app.music.DiscoveredMusicTrack
import com.lumiere.app.music.MusicDownloadPolicy
import com.lumiere.app.music.MusicFileResolution
import com.lumiere.app.music.MusicQueueItem
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException

/** Playback source descriptor returned for a queue track (streaming default or offline copy). */
data class MusicResolvedMediaSource(
    val uri: String,
    val mimeType: String? = null,
    val isLocal: Boolean = false,
    val resolvedFileId: Int = 0,
    val updatedDurationSec: Int = 0,
)

/** Pluggable source resolver backing both local offline tracks and seekable TDLib streaming. */
fun interface MusicMediaSourceResolver {
    suspend fun resolve(track: MusicQueueItem, owner: AccountStamp): MusicResolvedMediaSource?
}

/** Resolves explicit local, content, resource, or HTTP URIs attached directly to queue items. */
object LocalMusicMediaSourceResolver : MusicMediaSourceResolver {
    override suspend fun resolve(track: MusicQueueItem, owner: AccountStamp): MusicResolvedMediaSource? {
        val uri = track.mediaUri?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (uri.startsWith("${TdMusicDataSource.SCHEME}://", ignoreCase = true)) return null
        val local = isLocalUri(uri)
        val normalizedUri = if (uri.startsWith("/")) Uri.fromFile(File(uri)).toString() else uri
        return MusicResolvedMediaSource(
            uri = normalizedUri,
            mimeType = MusicDownloadPolicy.musicStreamType(track.mimeType, uri)
                ?: track.mimeType.takeIf { it.isNotBlank() },
            isLocal = local,
            resolvedFileId = track.cachedFileId,
            updatedDurationSec = track.durationSec,
        )
    }

    internal fun isLocalUri(uri: String): Boolean =
        uri.startsWith("file://", ignoreCase = true) ||
            uri.startsWith("content://", ignoreCase = true) ||
            uri.startsWith("android.resource://", ignoreCase = true) ||
            uri.startsWith("/")
}

/**
 * Phase 7 hybrid resolver connecting playback to BOTH verified offline audio files (disk or SAF
 * `DownloadTree`) and seekable Telegram streaming (`musicstream://` over [TdMusicDataSource]).
 *
 * Offline files play immediately without Telegram network access; missing/removed offline files
 * fall back cleanly to Telegram streaming with permanent `(chatId, messageId)` resolution and
 * expired `fileId` recovery.
 */
class HybridMusicMediaSourceResolver(
    private val offlineUriProvider: (track: MusicQueueItem, owner: AccountStamp) -> String?,
    private val refResolver: MusicFileRefResolver,
    private val localAvailability: suspend (Int, AccountStamp) -> LocalFileAvailability = { fileId, owner ->
        tdLocalFileAvailability(fileId, owner)
    },
    private val onTrackRefreshed: ((DiscoveredMusicTrack, AccountStamp) -> Unit)? = null,
) : MusicMediaSourceResolver {

    constructor(
        offlineManager: MusicOfflineManager?,
        refResolver: MusicFileRefResolver,
        localAvailability: suspend (Int, AccountStamp) -> LocalFileAvailability = { fileId, owner ->
            tdLocalFileAvailability(fileId, owner)
        },
        onTrackRefreshed: ((DiscoveredMusicTrack, AccountStamp) -> Unit)? = null,
    ) : this(
        offlineUriProvider = { track, owner -> offlineManager?.resolvedOfflineUri(track.stableId, owner) },
        refResolver = refResolver,
        localAvailability = localAvailability,
        onTrackRefreshed = onTrackRefreshed,
    )

    override suspend fun resolve(track: MusicQueueItem, owner: AccountStamp): MusicResolvedMediaSource? {
        // 1. Prefer verified local offline copy (internal disk, SD/USB volume, or SAF tree URI).
        offlineUriProvider(track, owner)?.takeIf { it.isNotBlank() }?.let { offlineUri ->
            val streamMime = MusicDownloadPolicy.musicStreamType(track.mimeType, offlineUri)
                ?: track.mimeType.takeIf { it.isNotBlank() }
            return MusicResolvedMediaSource(
                uri = offlineUri,
                mimeType = streamMime,
                isLocal = true,
                resolvedFileId = track.cachedFileId,
                updatedDurationSec = track.durationSec,
            )
        }

        // 2. Honor explicit local or test URIs attached directly to queue items.
        LocalMusicMediaSourceResolver.resolve(track, owner)?.let { return it }

        // 3. Fast path when the TDLib file is already completely cached locally.
        if (track.cachedFileId > 0 && localAvailability(track.cachedFileId, owner) == LocalFileAvailability.Complete) {
            val streamUri = TdMusicDataSource.buildStreamUri(
                chatId = track.chatId,
                messageId = track.messageId,
                hintFileId = track.cachedFileId,
                profileFolder = owner.folder,
                mimeType = track.mimeType,
                fileName = formatFileNameHint(track),
            ).toString()
            return MusicResolvedMediaSource(
                uri = streamUri,
                mimeType = MusicDownloadPolicy.musicStreamType(track.mimeType, formatFileNameHint(track))
                    ?: track.mimeType.takeIf { it.isNotBlank() },
                isLocal = false,
                resolvedFileId = track.cachedFileId,
                updatedDurationSec = track.durationSec,
            )
        }

        // 4. Streaming default: resolve current fileId + metadata using permanent (chatId, messageId).
        return when (val outcome = refResolver.resolve(track.stableId, owner)) {
            is MusicFileResolution.Ready -> {
                onTrackRefreshed?.invoke(outcome.track, owner)
                val freshName = outcome.track.fileName.ifBlank { formatFileNameHint(track) }
                val freshMime = outcome.track.mimeType.ifBlank { track.mimeType }
                val streamUri = TdMusicDataSource.buildStreamUri(
                    chatId = track.chatId,
                    messageId = track.messageId,
                    hintFileId = outcome.fileId,
                    profileFolder = owner.folder,
                    mimeType = freshMime,
                    fileName = freshName,
                ).toString()
                MusicResolvedMediaSource(
                    uri = streamUri,
                    mimeType = MusicDownloadPolicy.musicStreamType(freshMime, freshName)
                        ?: freshMime.takeIf { it.isNotBlank() },
                    isLocal = false,
                    resolvedFileId = outcome.fileId,
                    updatedDurationSec = outcome.track.durationSec.takeIf { it > 0 } ?: track.durationSec,
                )
            }
            is MusicFileResolution.Gone -> {
                val msg = when (outcome.reason) {
                    com.lumiere.app.data.GoneReason.ChatClosed -> "Source chat or channel is no longer accessible"
                    else -> "This song was deleted or removed from Telegram"
                }
                throw MusicStreamUnavailableException(
                    reason = if (outcome.reason == com.lumiere.app.data.GoneReason.ChatClosed) {
                        com.lumiere.app.music.MusicSourceUnavailableReason.ChatClosed
                    } else {
                        com.lumiere.app.music.MusicSourceUnavailableReason.ChatGone
                    },
                    message = msg,
                )
            }
            MusicFileResolution.NotMusic ->
                throw MusicStreamUnavailableException(
                    reason = com.lumiere.app.music.MusicSourceUnavailableReason.ChatGone,
                    message = "This Telegram message no longer contains supported music",
                )
            is MusicFileResolution.Unreachable -> {
                if (track.cachedFileId > 0) {
                    val streamUri = TdMusicDataSource.buildStreamUri(
                        chatId = track.chatId,
                        messageId = track.messageId,
                        hintFileId = track.cachedFileId,
                        profileFolder = owner.folder,
                        mimeType = track.mimeType,
                        fileName = formatFileNameHint(track),
                    ).toString()
                    MusicResolvedMediaSource(
                        uri = streamUri,
                        mimeType = MusicDownloadPolicy.musicStreamType(track.mimeType, formatFileNameHint(track))
                            ?: track.mimeType.takeIf { it.isNotBlank() },
                        isLocal = false,
                        resolvedFileId = track.cachedFileId,
                        updatedDurationSec = track.durationSec,
                    )
                } else {
                    throw IOException(outcome.message.orEmpty().ifBlank { "Telegram is unreachable right now" })
                }
            }
        }
    }

    private fun formatFileNameHint(track: MusicQueueItem): String =
        if (track.format.isNotBlank()) "track.${track.format.lowercase()}" else ""
}

/** Converts [MusicQueueItem] into Media3 [MediaItem] + privacy-aware [MediaMetadata]. */
object MusicMediaItemFactory {

    /** Caps embedded notification artwork bytes cleanly under Android Binder transaction limits. */
    private const val MAX_SESSION_ARTWORK_BYTES = 256 * 1024

    fun buildMetadata(
        context: Context,
        track: MusicQueueItem,
        artworkFile: File?,
        sessionPrivate: Boolean,
        neutralArtwork: ByteArray? = null,
    ): MediaMetadata {
        if (sessionPrivate) {
            val appLabel = context.applicationInfo.loadLabel(context.packageManager)
            val iconRes = context.applicationInfo.icon
            return MediaMetadata.Builder()
                .setTitle(appLabel)
                .setDisplayTitle("")
                .setArtist("")
                .setAlbumTitle("")
                .setSubtitle("")
                .setDescription("")
                .apply {
                    if (iconRes != 0) {
                        setArtworkUri(Uri.parse("android.resource://${context.packageName}/$iconRes"))
                    }
                    neutralArtwork?.let { setArtworkData(it, MediaMetadata.PICTURE_TYPE_FRONT_COVER) }
                }
                .build()
        }

        val validArt = artworkFile?.takeIf { it.isFile && it.canRead() }
        val artBytes = validArt
            ?.takeIf { it.length() in 1..MAX_SESSION_ARTWORK_BYTES }
            ?.let { file -> runCatching { file.readBytes() }.getOrNull() }

        return MediaMetadata.Builder()
            .setTitle(track.title)
            .setDisplayTitle(track.title)
            .setArtist(track.artist)
            .setAlbumTitle(track.album)
            .setSubtitle(track.artist.ifBlank { track.album })
            .setDescription("")
            .setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC)
            .setIsPlayable(true)
            .setIsBrowsable(false)
            .apply {
                if (validArt != null) {
                    setArtworkUri(Uri.fromFile(validArt))
                }
                if (artBytes != null) {
                    setArtworkData(artBytes, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
                }
            }
            .build()
    }

    fun buildMediaItem(
        context: Context,
        track: MusicQueueItem,
        resolved: MusicResolvedMediaSource,
        artworkFile: File?,
        sessionPrivate: Boolean,
        neutralArtwork: ByteArray? = null,
    ): MediaItem = MediaItem.Builder()
        .setMediaId("${track.chatId}:${track.messageId}")
        .setUri(resolved.uri)
        .apply { resolved.mimeType?.let(::setMimeType) }
        // profile-notifications: MusicMediaItemFactory.buildMetadata(), masked via neutralArtwork while profile is hidden/locked
        .setMediaMetadata(
            buildMetadata(
                context = context,
                track = track,
                artworkFile = artworkFile,
                sessionPrivate = sessionPrivate,
                neutralArtwork = neutralArtwork,
            ),
        )
        .build()

    /** Renders the app's own launcher icon into compact PNG bytes for locked lock-screen privacy. */
    fun loadNeutralAppIconBytes(context: Context): ByteArray? = runCatching {
        val iconId = context.applicationInfo.icon
        if (iconId == 0) return@runCatching null
        val drawable = ContextCompat.getDrawable(context, iconId) ?: return@runCatching null
        val size = 96
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        drawable.setBounds(0, 0, size, size)
        drawable.draw(canvas)
        ByteArrayOutputStream().use { out ->
            bitmap.compress(Bitmap.CompressFormat.PNG, 90, out)
            bitmap.recycle()
            out.toByteArray()
        }
    }.getOrNull()
}
