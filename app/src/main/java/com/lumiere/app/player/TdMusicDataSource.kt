package com.lumiere.app.player

import android.net.Uri
import android.os.SystemClock
import com.lumiere.app.platform.Logger
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.DataSpec
import com.lumiere.app.data.AccountStamp
import com.lumiere.app.data.Accounts
import com.lumiere.app.data.Failures
import com.lumiere.app.data.GoneReason
import com.lumiere.app.data.Td
import com.lumiere.app.music.MusicCacheProtection
import com.lumiere.app.music.MusicDiscoveryRepository
import com.lumiere.app.music.MusicDownloadPolicy
import com.lumiere.app.music.MusicFileResolution
import com.lumiere.app.music.MusicMessageId
import com.lumiere.app.music.MusicSourceUnavailableReason
import dev.g000sha256.tdl.TdlClient
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.EOFException
import java.io.IOException
import java.io.InterruptedIOException

/** Testable window over [TdByteWindow] for partial reads, random seeks, and stale file refresh. */
interface MusicByteWindow {
    val fileId: Int
    val size: Long
    val completed: Boolean

    fun watch(fileId: Int)
    suspend fun lookUp(): Long
    suspend fun requestUnlessOnDisk(offset: Long)
    fun cachedAvailable(target: Long): Long?
    suspend fun awaitBytesAt(target: Long): Long
    fun read(position: Long, buffer: ByteArray, offset: Int, length: Int): Int
    fun close()
}

/** Live adapter forwarding straight to Lumiere's shared [TdByteWindow] without touching Video Mode. */
class TdMusicByteWindow(td: TdlClient) : MusicByteWindow {
    private val delegate = TdByteWindow(td)

    override val fileId: Int get() = delegate.fileId
    override val size: Long get() = delegate.size
    override val completed: Boolean get() = delegate.completed

    override fun watch(fileId: Int) = delegate.watch(fileId)
    override suspend fun lookUp(): Long = delegate.lookUp()
    override suspend fun requestUnlessOnDisk(offset: Long) = delegate.requestUnlessOnDisk(offset)
    override fun cachedAvailable(target: Long): Long? = delegate.cachedAvailable(target)
    override suspend fun awaitBytesAt(target: Long): Long = delegate.awaitBytesAt(target)
    override fun read(position: Long, buffer: ByteArray, offset: Int, length: Int): Int =
        delegate.read(position, buffer, offset, length)
    override fun close() = delegate.close()
}

/** Resolves a fresh TDLib `fileId` from permanent `(chatId, messageId)` identity for [owner]. */
fun interface MusicFileRefResolver {
    suspend fun resolve(id: MusicMessageId, owner: AccountStamp): MusicFileResolution
}

/** Distinct exception when a Telegram music message was permanently deleted or cannot be played. */
class MusicStreamUnavailableException(
    val reason: MusicSourceUnavailableReason?,
    message: String,
    cause: Throwable? = null,
) : IOException(message, cause)

/**
 * Seekable Media3 [DataSource] for Music Mode over [TdByteWindow].
 *
 * Accepts `musicstream://<chatId>/<messageId>?fileId=<hint>&profile=<folder>&type=<mime>`:
 * - Supports arbitrary byte-range opens and random seeking without downloading the entire track.
 * - Uses [MusicFileRefResolver] to resolve `(chatId, messageId)` cleanly when `hintFileId <= 0`
 *   or when TDLib rejects an expired file reference during `open()` or mid-stream `read()`.
 * - Registers active streaming holds in [MusicCacheProtection] so `WatchCache` never sweeps or
 *   evicts an audio file while it is playing or paused, releasing the hold cleanly on [close].
 * - Rejects stale reads if the active Telegram profile switched mid-stream.
 */
@UnstableApi
class TdMusicDataSource(
    private val windowFactory: suspend (AccountStamp) -> MusicByteWindow,
    private val refResolver: MusicFileRefResolver,
    private val activeOwner: () -> AccountStamp = { Accounts.stamp },
    private val onResolvedFileId: ((id: MusicMessageId, fileId: Int, owner: AccountStamp) -> Unit)? = null,
) : BaseDataSource(true) {

    private var window: MusicByteWindow? = null
    private var uri: Uri? = null
    private var headers: Map<String, List<String>> = emptyMap()
    private var trackId: MusicMessageId? = null
    private var streamOwner: AccountStamp? = null
    private var activeFileId: Int = 0
    private var position: Long = 0L
    private var bytesRemaining: Long = 0L
    private var opened: Boolean = false

    private val ahead = ByteArray(AHEAD_BYTES)
    private var aheadAt: Long = -1L
    private var aheadLength: Int = 0

    override fun getUri(): Uri? = uri

    override fun getResponseHeaders(): Map<String, List<String>> = headers

    override fun open(dataSpec: DataSpec): Long {
        val startedAt = SystemClock.elapsedRealtime()
        transferInitializing(dataSpec)
        val parsed = parseUri(dataSpec.uri)
        val currentOwner = activeOwner()
        if (parsed.hasProfileParam && parsed.profileFolder != currentOwner.folder) {
            throw IOException("Telegram profile switched before opening track")
        }

        uri = dataSpec.uri
        trackId = parsed.id
        streamOwner = currentOwner
        headers = parsed.mimeType?.let { mapOf("Content-Type" to listOf(it)) } ?: emptyMap()
        position = dataSpec.position
        aheadAt = -1L
        aheadLength = 0

        var fileId = parsed.hintFileId
        if (fileId <= 0) {
            fileId = resolveFreshFileIdOrThrow(parsed.id, currentOwner, previousId = 0)
        }

        var attempt = 0
        while (true) {
            ensureSameProfile(currentOwner)
            try {
                val win = blocking(OPEN_TIMEOUT_MS) { windowFactory(currentOwner) }
                replaceWindow(win, currentOwner, fileId)
                win.watch(fileId)
                val size = blocking(OPEN_TIMEOUT_MS) { win.lookUp() }
                if (position > size) {
                    closeWindowAndProtection()
                    throw DataSourceException(C.RESULT_END_OF_INPUT)
                }
                bytesRemaining = if (dataSpec.length == C.LENGTH_UNSET.toLong()) {
                    size - position
                } else {
                    minOf(dataSpec.length, size - position).coerceAtLeast(0L)
                }
                if (!win.completed && bytesRemaining > 0L) {
                    blocking(OPEN_TIMEOUT_MS) { win.requestUnlessOnDisk(position) }
                }
                break
            } catch (e: IOException) {
                closeWindowAndProtection()
                if (e is InterruptedIOException || e is MusicStreamUnavailableException) throw e
                if (!shouldRefreshOnError(e) || attempt >= MAX_REFRESH_ATTEMPTS) throw e
                attempt++
                fileId = resolveFreshFileIdOrThrow(parsed.id, currentOwner, previousId = fileId)
            }
        }

        opened = true
        transferStarted(dataSpec)
        val took = SystemClock.elapsedRealtime() - startedAt
        if (took >= SLOW_LOG_MS) {
            Logger.i(LOG_TAG, "Music open ${parsed.id} file=$activeFileId pos=$position took ${took}ms")
        }
        return bytesRemaining
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        val owner = streamOwner ?: throw IOException("Stream closed")
        ensureSameProfile(owner)
        if (bytesRemaining == 0L) return C.RESULT_END_OF_INPUT

        var refreshes = 0
        while (true) {
            try {
                val read = readOnce(buffer, offset, length)
                position += read
                bytesRemaining -= read
                bytesTransferred(read)
                return read
            } catch (e: IOException) {
                if (e is InterruptedIOException || e is MusicStreamUnavailableException) throw e
                if (!shouldRefreshOnError(e) || refreshes >= MAX_REFRESH_ATTEMPTS) throw e
                val id = trackId ?: throw e
                refreshes++
                val freshId = resolveFreshFileIdOrThrow(id, owner, previousId = activeFileId)
                reopenAtCurrentPosition(freshId, owner)
            }
        }
    }

    private fun readOnce(buffer: ByteArray, offset: Int, length: Int): Int {
        if (aheadAt >= 0 && position >= aheadAt && position < aheadAt + aheadLength) {
            val from = (position - aheadAt).toInt()
            val count = minOf(length.toLong(), (aheadLength - from).toLong(), bytesRemaining).toInt()
            System.arraycopy(ahead, from, buffer, offset, count)
            return count
        }
        if (length < SMALL_READ_BYTES) {
            val filled = readThrough(ahead, 0, minOf(AHEAD_BYTES.toLong(), bytesRemaining).toInt())
            aheadAt = position
            aheadLength = filled
            val count = minOf(length, filled)
            System.arraycopy(ahead, 0, buffer, offset, count)
            return count
        }
        return readThrough(buffer, offset, length)
    }

    private fun readThrough(buffer: ByteArray, offset: Int, length: Int): Int {
        val win = window ?: throw IOException("Stream window is closed")
        var attempt = 0
        while (true) {
            val available = win.cachedAvailable(position) ?: awaitLogged(win)
            val wanted = minOf(length.toLong(), bytesRemaining, available).toInt()
            if (wanted <= 0) return C.RESULT_END_OF_INPUT
            try {
                return win.read(position, buffer, offset, wanted)
            } catch (e: EOFException) {
                if (++attempt >= SHORT_READ_RETRIES) throw e
            }
        }
    }

    private fun awaitLogged(win: MusicByteWindow): Long {
        val startedAt = SystemClock.elapsedRealtime()
        val available = blocking(READ_TIMEOUT_MS) { win.awaitBytesAt(position) }
        val took = SystemClock.elapsedRealtime() - startedAt
        if (took >= SLOW_LOG_MS) {
            Logger.i(LOG_TAG, "Music waited ${took}ms for bytes at $position file=$activeFileId")
        }
        return available
    }

    private fun reopenAtCurrentPosition(newFileId: Int, owner: AccountStamp) {
        ensureSameProfile(owner)
        aheadAt = -1L
        aheadLength = 0
        closeWindowAndProtection()
        val win = blocking(OPEN_TIMEOUT_MS) { windowFactory(owner) }
        replaceWindow(win, owner, newFileId)
        win.watch(newFileId)
        val size = blocking(OPEN_TIMEOUT_MS) { win.lookUp() }
        if (position > size) {
            closeWindowAndProtection()
            throw DataSourceException(C.RESULT_END_OF_INPUT)
        }
        if (!win.completed && bytesRemaining > 0L) {
            blocking(OPEN_TIMEOUT_MS) { win.requestUnlessOnDisk(position) }
        }
    }

    private fun replaceWindow(newWindow: MusicByteWindow, owner: AccountStamp, newFileId: Int) {
        closeWindowAndProtection()
        MusicCacheProtection.beginStreaming(owner, newFileId)
        activeFileId = newFileId
        window = newWindow
    }

    private fun closeWindowAndProtection() {
        val owner = streamOwner
        val fileId = activeFileId
        activeFileId = 0
        val win = window
        window = null
        try {
            win?.close()
        } finally {
            if (owner != null && fileId > 0) {
                MusicCacheProtection.endStreaming(owner, fileId)
            }
        }
    }

    private fun resolveFreshFileIdOrThrow(
        id: MusicMessageId,
        owner: AccountStamp,
        previousId: Int,
    ): Int {
        ensureSameProfile(owner)
        val res = blocking(OPEN_TIMEOUT_MS) { refResolver.resolve(id, owner) }
        ensureSameProfile(owner)
        return when (res) {
            is MusicFileResolution.Ready -> {
                if (res.fileId <= 0 || (previousId > 0 && res.fileId == previousId)) {
                    onResolvedFileId?.invoke(id, res.fileId, owner)
                    if (res.fileId > 0) res.fileId else throw IOException("Telegram returned empty file id for $id")
                } else {
                    onResolvedFileId?.invoke(id, res.fileId, owner)
                    res.fileId
                }
            }
            is MusicFileResolution.Gone -> {
                val mapped = when (res.reason) {
                    GoneReason.ChatClosed -> MusicSourceUnavailableReason.ChatClosed
                    else -> MusicSourceUnavailableReason.ChatGone
                }
                throw MusicStreamUnavailableException(mapped, "Track unavailable (${res.reason})")
            }
            MusicFileResolution.NotMusic ->
                throw MusicStreamUnavailableException(MusicSourceUnavailableReason.ChatGone, "Telegram message no longer contains audio")
            is MusicFileResolution.Unreachable ->
                throw IOException(res.message.orEmpty().ifBlank { "Telegram unreachable while refreshing track" })
        }
    }

    private fun ensureSameProfile(expected: AccountStamp) {
        if (activeOwner() != expected) {
            throw IOException("Telegram profile changed; aborting stream")
        }
    }

    private fun shouldRefreshOnError(error: IOException): Boolean {
        val msg = error.message.orEmpty()
        return Failures.needsFreshFileReference(msg) ||
            msg.contains("lost track of file", ignoreCase = true) ||
            msg.contains("disappeared", ignoreCase = true) ||
            msg.contains("stopped sending", ignoreCase = true) ||
            msg.contains("Unknown size for file", ignoreCase = true)
    }

    override fun close() {
        try {
            closeWindowAndProtection()
        } finally {
            aheadAt = -1L
            aheadLength = 0
            uri = null
            trackId = null
            streamOwner = null
            headers = emptyMap()
            if (opened) {
                opened = false
                transferEnded()
            }
        }
    }

    private fun <T> blocking(timeoutMs: Long, block: suspend () -> T): T = try {
        runBlocking { withTimeout(timeoutMs) { block() } }
    } catch (e: InterruptedException) {
        Thread.currentThread().interrupt()
        throw InterruptedIOException("Cancelled")
    } catch (e: TimeoutCancellationException) {
        throw IOException("Telegram did not respond in time", e)
    }

    class Factory(
        private val windowFactory: suspend (AccountStamp) -> MusicByteWindow = { owner ->
            val session = Td.sessionFor(owner, OPEN_TIMEOUT_MS)
                ?: throw IOException("No active Telegram session for music playback")
            TdMusicByteWindow(session.client)
        },
        private val refResolver: MusicFileRefResolver,
        private val activeOwner: () -> AccountStamp = { Accounts.stamp },
        private val onResolvedFileId: ((id: MusicMessageId, fileId: Int, owner: AccountStamp) -> Unit)? = null,
    ) : DataSource.Factory {
        override fun createDataSource(): DataSource = TdMusicDataSource(
            windowFactory = windowFactory,
            refResolver = refResolver,
            activeOwner = activeOwner,
            onResolvedFileId = onResolvedFileId,
        )
    }

    private data class ParsedUri(
        val id: MusicMessageId,
        val hintFileId: Int,
        val mimeType: String?,
        val profileFolder: String?,
        val hasProfileParam: Boolean,
    )

    private fun parseUri(uri: Uri): ParsedUri {
        if (uri.scheme != SCHEME) throw IOException("Not a music stream URI: $uri")
        val chatId = uri.authority?.toLongOrNull()
            ?: throw IOException("Missing chatId in music stream URI: $uri")
        val messageId = uri.pathSegments.firstOrNull()?.toLongOrNull()
            ?: throw IOException("Missing messageId in music stream URI: $uri")
        val hint = uri.getQueryParameter(PARAM_FILE_ID)?.toIntOrNull() ?: 0
        val mime = uri.getQueryParameter(PARAM_TYPE)?.takeIf { it.isNotBlank() }
        val hasProfile = uri.getQueryParameter(PARAM_HAS_PROFILE) == "1"
        val profile = uri.getQueryParameter(PARAM_PROFILE)?.takeIf { it.isNotEmpty() }
        return ParsedUri(
            id = MusicMessageId(chatId, messageId),
            hintFileId = hint,
            mimeType = mime,
            profileFolder = profile,
            hasProfileParam = hasProfile,
        )
    }

    companion object {
        const val SCHEME = "musicstream"
        private const val PARAM_FILE_ID = "fileId"
        private const val PARAM_TYPE = "type"
        private const val PARAM_PROFILE = "profile"
        private const val PARAM_HAS_PROFILE = "scoped"
        private const val OPEN_TIMEOUT_MS = 120_000L
        private const val READ_TIMEOUT_MS = TdByteWindow.STALL_TIMEOUT_MS + 10_000L
        private const val SHORT_READ_RETRIES = 3
        private const val MAX_REFRESH_ATTEMPTS = 2
        private const val AHEAD_BYTES = 64 * 1024
        private const val SMALL_READ_BYTES = 4 * 1024
        private const val SLOW_LOG_MS = 250L
        private const val LOG_TAG = "MusicStream"

        fun buildStreamUri(
            chatId: Long,
            messageId: Long,
            hintFileId: Int = 0,
            profileFolder: String? = Accounts.stamp.folder,
            mimeType: String = "",
            fileName: String = "",
        ): Uri {
            val streamMime = MusicDownloadPolicy.musicStreamType(mimeType, fileName)
            val builder = Uri.Builder()
                .scheme(SCHEME)
                .encodedAuthority(chatId.toString())
                .appendPath(messageId.toString())
                .appendQueryParameter(PARAM_FILE_ID, hintFileId.coerceAtLeast(0).toString())
                .appendQueryParameter(PARAM_HAS_PROFILE, "1")
            if (!profileFolder.isNullOrEmpty()) {
                builder.appendQueryParameter(PARAM_PROFILE, profileFolder)
            }
            if (streamMime != null) {
                builder.appendQueryParameter(PARAM_TYPE, streamMime)
            }
            return builder.build()
        }

        fun discoveryRefResolver(discovery: MusicDiscoveryRepository): MusicFileRefResolver =
            MusicFileRefResolver { id, owner -> discovery.resolveCurrentFileId(id, owner = owner) }
    }
}

/**
 * Routes `musicstream://` URIs through [streamFactory] (with seekable TDLib streaming + expired
 * reference recovery) and routes `file://`, `content://` (SAF), `android.resource://`, and HTTP
 * URIs through [defaultFactory].
 */
@UnstableApi
class MusicRoutingDataSourceFactory(
    private val defaultFactory: DataSource.Factory,
    private val streamFactory: DataSource.Factory,
) : DataSource.Factory {
    override fun createDataSource(): DataSource = RoutingDataSource(
        defaultSource = defaultFactory.createDataSource(),
        streamSource = streamFactory.createDataSource(),
    )

    private class RoutingDataSource(
        private val defaultSource: DataSource,
        private val streamSource: DataSource,
    ) : DataSource {
        private var current: DataSource? = null
        private val listeners = ArrayList<androidx.media3.datasource.TransferListener>()

        override fun addTransferListener(transferListener: androidx.media3.datasource.TransferListener) {
            listeners += transferListener
            defaultSource.addTransferListener(transferListener)
            streamSource.addTransferListener(transferListener)
        }

        override fun open(dataSpec: DataSpec): Long {
            val target = if (dataSpec.uri.scheme == TdMusicDataSource.SCHEME) streamSource else defaultSource
            current = target
            return target.open(dataSpec)
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
            current?.read(buffer, offset, length) ?: C.RESULT_END_OF_INPUT

        override fun getUri(): Uri? = current?.uri

        override fun getResponseHeaders(): Map<String, List<String>> =
            current?.responseHeaders ?: emptyMap()

        override fun close() {
            try {
                current?.close()
            } finally {
                current = null
            }
        }
    }
}
