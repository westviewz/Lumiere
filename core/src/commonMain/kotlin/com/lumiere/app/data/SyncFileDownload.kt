package com.lumiere.app.data

import com.lumiere.app.i18n.L
import dev.g000sha256.tdl.TdlResult
import dev.g000sha256.tdl.dto.Data
import dev.g000sha256.tdl.dto.Message
import dev.g000sha256.tdl.dto.MessageDocument
import dev.g000sha256.tdl.dto.UpdateFile
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.Paths

internal sealed interface SyncTdCall<out T> {
    data class Ok<T>(val value: T) : SyncTdCall<T>
    data class Error(val message: String?) : SyncTdCall<Nothing>
}

internal fun <T> TdlResult<T>.toSyncCall(): SyncTdCall<T> = when (this) {
    is TdlResult.Success -> SyncTdCall.Ok(result)
    is TdlResult.Failure -> SyncTdCall.Error(errorMessage)
}

/**
 * TDLib file operations needed by [SyncFileDownloader], kept small so unit tests drive every
 * local-path, cache, update, and failure case without a live TDLib binary.
 */
internal interface SyncFileClient {
    val fileUpdates: Flow<UpdateFile>
    suspend fun downloadFile(fileId: Int): SyncTdCall<dev.g000sha256.tdl.dto.File>
    suspend fun readFilePart(fileId: Int): SyncTdCall<Data>
}

internal sealed interface PathValidation {
    data class Valid(val path: Path, val inCache: Boolean) : PathValidation
    data object Missing : PathValidation
    data object Invalid : PathValidation
}

internal sealed interface BoundedRead {
    class Bytes(val bytes: ByteArray) : BoundedRead
    data object TooLarge : BoundedRead
    data object Missing : BoundedRead
    data object Unreadable : BoundedRead
}

/**
 * Validates sync-file locations and coordinates direct reads with [sweep] so expired upload
 * cleanup never deletes a folder while a sync read is actively reading from it.
 */
internal object SyncFileAccess {

    private const val SWEEP_MAX_AGE_MS = 60 * 60 * 1000L
    private const val READ_BUFFER_BYTES = 16 * 1024

    private val lock = Any()
    private val activeReads = HashMap<Path, Int>()
    private val sweeping = HashSet<Path>()

    fun validatePath(
        rawPath: String?,
        uploadDir: File?,
        cacheDir: File?,
        legacyUploadDir: File? = null,
        isSymbolicLink: (Path) -> Boolean = { Files.isSymbolicLink(it) },
    ): PathValidation {
        if (rawPath.isNullOrBlank()) return PathValidation.Missing
        val parsed = runCatching { Paths.get(rawPath) }.getOrNull() ?: return PathValidation.Invalid
        val normalized = parsed.toAbsolutePath().normalize()

        val cacheNorm = cacheDir?.toPath()?.toAbsolutePath()?.normalize()
        val uploadNorm = uploadDir?.toPath()?.toAbsolutePath()?.normalize()
        val legacyNorm = legacyUploadDir?.toPath()?.toAbsolutePath()?.normalize()
        val cacheReal = cacheDir?.let { runCatching { it.toPath().toRealPath() }.getOrNull() }
        val uploadReal = uploadDir?.let { runCatching { it.toPath().toRealPath() }.getOrNull() }
        val legacyReal = legacyUploadDir?.let { runCatching { it.toPath().toRealPath() }.getOrNull() }

        if (!Files.exists(normalized, LinkOption.NOFOLLOW_LINKS)) {
            return classifyMissing(normalized, uploadNorm, uploadReal, legacyNorm, legacyReal, cacheNorm, cacheReal, isSymbolicLink)
        }
        if (isSymbolicLink(normalized)) return PathValidation.Invalid

        val realFile = runCatching { normalized.toRealPath() }.getOrNull() ?: return PathValidation.Invalid
        val matched = when {
            cacheReal != null && realFile.startsWith(cacheReal) -> cacheReal to true
            uploadReal != null && realFile.startsWith(uploadReal) -> uploadReal to false
            legacyReal != null && realFile.startsWith(legacyReal) -> legacyReal to false
            else -> return PathValidation.Invalid
        }
        val (realRoot, inCache) = matched
        if (hasSymlinkUnderRoot(normalized.parent, realRoot, isSymbolicLink)) return PathValidation.Invalid
        if (!Files.isRegularFile(realFile, LinkOption.NOFOLLOW_LINKS)) return PathValidation.Invalid
        return PathValidation.Valid(realFile, inCache)
    }

    private fun classifyMissing(
        normalized: Path,
        uploadNorm: Path?,
        uploadReal: Path?,
        legacyNorm: Path?,
        legacyReal: Path?,
        cacheNorm: Path?,
        cacheReal: Path?,
        isSymbolicLink: (Path) -> Boolean,
    ): PathValidation {
        val matchingNormRoot = when {
            cacheNorm != null && normalized.startsWith(cacheNorm) -> cacheNorm to cacheReal
            uploadNorm != null && normalized.startsWith(uploadNorm) -> uploadNorm to uploadReal
            legacyNorm != null && normalized.startsWith(legacyNorm) -> legacyNorm to legacyReal
            cacheReal != null && normalized.startsWith(cacheReal) -> cacheReal to cacheReal
            uploadReal != null && normalized.startsWith(uploadReal) -> uploadReal to uploadReal
            legacyReal != null && normalized.startsWith(legacyReal) -> legacyReal to legacyReal
            else -> null
        } ?: return PathValidation.Invalid

        val (_, realRoot) = matchingNormRoot
        if (realRoot != null) {
            var existing = normalized.parent
            while (existing != null && !Files.exists(existing, LinkOption.NOFOLLOW_LINKS)) {
                existing = existing.parent
            }
            if (existing != null) {
                val realExisting = runCatching { existing.toRealPath() }.getOrNull() ?: return PathValidation.Invalid
                if (!realExisting.startsWith(realRoot)) return PathValidation.Invalid
                if (hasSymlinkUnderRoot(existing, realRoot, isSymbolicLink)) return PathValidation.Invalid
            }
        }
        return PathValidation.Missing
    }

    private fun hasSymlinkUnderRoot(
        start: Path?,
        realRoot: Path,
        isSymbolicLink: (Path) -> Boolean,
    ): Boolean {
        var cur = start
        while (cur != null) {
            val realCur = runCatching { cur.toRealPath() }.getOrNull() ?: return true
            if (realCur == realRoot) return false
            if (!realCur.startsWith(realRoot)) return true
            if (isSymbolicLink(cur)) return true
            cur = cur.parent
        }
        return true
    }

    fun readBounded(
        path: Path,
        maxBytes: Int = SyncDocuments.MAX_READ_BYTES,
        isReadable: (Path) -> Boolean = { Files.isReadable(it) },
        openStream: (Path) -> InputStream = { Files.newInputStream(it) },
    ): BoundedRead {
        synchronized(lock) {
            if (sweeping.any { path.startsWith(it) }) return BoundedRead.Missing
            if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) return BoundedRead.Missing
            activeReads[path] = (activeReads[path] ?: 0) + 1
        }
        return try {
            if (!isReadable(path)) return BoundedRead.Unreadable
            val size = try {
                Files.size(path)
            } catch (_: NoSuchFileException) {
                return BoundedRead.Missing
            } catch (_: SecurityException) {
                return BoundedRead.Unreadable
            } catch (_: IOException) {
                return BoundedRead.Unreadable
            }
            if (size > maxBytes) return BoundedRead.TooLarge
            try {
                openStream(path).use { input ->
                    val out = ByteArrayOutputStream(size.toInt().coerceIn(0, maxBytes))
                    val buffer = ByteArray(READ_BUFFER_BYTES)
                    var total = 0L
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        total += n
                        if (total > maxBytes) return BoundedRead.TooLarge
                        out.write(buffer, 0, n)
                    }
                    BoundedRead.Bytes(out.toByteArray())
                }
            } catch (_: NoSuchFileException) {
                BoundedRead.Missing
            } catch (_: FileNotFoundException) {
                BoundedRead.Missing
            } catch (_: SecurityException) {
                BoundedRead.Unreadable
            } catch (_: IOException) {
                BoundedRead.Unreadable
            }
        } finally {
            synchronized(lock) {
                val next = (activeReads[path] ?: 1) - 1
                if (next <= 0) activeReads.remove(path) else activeReads[path] = next
            }
        }
    }

    fun sweep(
        dir: File,
        maxAgeMs: Long = SWEEP_MAX_AGE_MS,
        now: Long = System.currentTimeMillis(),
    ) {
        val old = now - maxAgeMs
        val children = dir.listFiles() ?: return
        for (child in children) {
            if (child.lastModified() >= old) continue
            val childPath = runCatching { child.toPath().toRealPath() }
                .getOrElse { child.toPath().toAbsolutePath().normalize() }
            val canDelete = synchronized(lock) {
                val protected = activeReads.keys.any { active -> active.startsWith(childPath) }
                if (protected) {
                    false
                } else {
                    sweeping.add(childPath)
                    true
                }
            }
            if (!canDelete) continue
            try {
                child.deleteRecursively()
            } finally {
                synchronized(lock) {
                    sweeping.remove(childPath)
                }
            }
        }
    }
}

/**
 * Reads a synced document from either Lumiere's upload directory or TDLib's cache without calling
 * `readFilePart` on paths outside TDLib's cache, and re-downloads via `downloadFile` +
 * `fileUpdates` when the local copy is missing.
 */
internal object SyncFileDownloader {

    private const val DOWNLOAD_TIMEOUT_MS = 30_000L

    private sealed interface CompletedRead {
        data class Done(val download: ResumeSync.Download) : CompletedRead
        data object NotReadyOrMissing : CompletedRead
    }

    suspend fun download(
        client: SyncFileClient,
        message: Message,
        uploadDir: File?,
        cacheDir: File?,
        legacyUploadDir: File? = null,
        timeoutMs: Long = DOWNLOAD_TIMEOUT_MS,
        isReadable: (Path) -> Boolean = { Files.isReadable(it) },
        openStream: (Path) -> InputStream = { Files.newInputStream(it) },
    ): ResumeSync.Download {
        val file = (message.content as? MessageDocument)?.document?.document ?: return ResumeSync.Download.TooLarge
        if (exceedsMaxRead(file)) return ResumeSync.Download.TooLarge

        if (file.local.isDownloadingCompleted) {
            when (val completed = tryReadCompleted(client, file, uploadDir, cacheDir, legacyUploadDir, isReadable, openStream)) {
                is CompletedRead.Done -> return completed.download
                CompletedRead.NotReadyOrMissing -> Unit
            }
        }

        return requestAndWait(client, file.id, uploadDir, cacheDir, legacyUploadDir, timeoutMs, isReadable, openStream)
    }

    private suspend fun requestAndWait(
        client: SyncFileClient,
        fileId: Int,
        uploadDir: File?,
        cacheDir: File?,
        legacyUploadDir: File?,
        timeoutMs: Long,
        isReadable: (Path) -> Boolean,
        openStream: (Path) -> InputStream,
    ): ResumeSync.Download = withTimeoutOrNull(timeoutMs) {
        coroutineScope {
            val updates = Channel<dev.g000sha256.tdl.dto.File>(Channel.UNLIMITED)
            val listener = launch(start = CoroutineStart.UNDISPATCHED) {
                client.fileUpdates.collect { update ->
                    if (update.file.id == fileId) updates.trySend(update.file)
                }
            }
            try {
                val result = client.downloadFile(fileId)
                if (result !is SyncTdCall.Ok) {
                    val err = (result as SyncTdCall.Error).message
                    return@coroutineScope ResumeSync.Download.Failed(Failures.humanise(err ?: "download"))
                }
                val returned = result.value
                if (exceedsMaxRead(returned)) return@coroutineScope ResumeSync.Download.TooLarge

                // Recheck the returned file; do not assume downloadFile() immediately restored a
                // missing local file unless the path is confirmed present and readable.
                when (val immediate = tryReadCompleted(client, returned, uploadDir, cacheDir, legacyUploadDir, isReadable, openStream)) {
                    is CompletedRead.Done -> return@coroutineScope immediate.download
                    CompletedRead.NotReadyOrMissing -> Unit
                }

                var sawActive = returned.local.isDownloadingActive
                for (updated in updates) {
                    if (exceedsMaxRead(updated)) return@coroutineScope ResumeSync.Download.TooLarge
                    if (updated.local.isDownloadingActive) {
                        sawActive = true
                    }
                    if (updated.local.isDownloadingCompleted) {
                        when (val done = tryReadCompleted(client, updated, uploadDir, cacheDir, legacyUploadDir, isReadable, openStream)) {
                            is CompletedRead.Done -> return@coroutineScope done.download
                            CompletedRead.NotReadyOrMissing -> {
                                return@coroutineScope ResumeSync.Download.Failed(Failures.humanise("missing"))
                            }
                        }
                    } else if (sawActive && !updated.local.isDownloadingActive) {
                        return@coroutineScope ResumeSync.Download.Failed(Failures.humanise("download"))
                    }
                }
                ResumeSync.Download.Failed(L.settingsResumeSyncOffline)
            } finally {
                listener.cancel()
                updates.close()
            }
        }
    } ?: ResumeSync.Download.Failed(L.settingsResumeSyncOffline)

    private suspend fun tryReadCompleted(
        client: SyncFileClient,
        file: dev.g000sha256.tdl.dto.File,
        uploadDir: File?,
        cacheDir: File?,
        legacyUploadDir: File?,
        isReadable: (Path) -> Boolean,
        openStream: (Path) -> InputStream,
    ): CompletedRead {
        if (!file.local.isDownloadingCompleted) return CompletedRead.NotReadyOrMissing
        if (exceedsMaxRead(file)) return CompletedRead.Done(ResumeSync.Download.TooLarge)

        return when (val validated = SyncFileAccess.validatePath(file.local.path, uploadDir, cacheDir, legacyUploadDir)) {
            PathValidation.Invalid -> CompletedRead.Done(ResumeSync.Download.Failed(Failures.humanise("invalid path")))
            PathValidation.Missing -> CompletedRead.NotReadyOrMissing
            is PathValidation.Valid -> {
                when (val read = SyncFileAccess.readBounded(validated.path, SyncDocuments.MAX_READ_BYTES, isReadable, openStream)) {
                    is BoundedRead.Bytes -> CompletedRead.Done(ResumeSync.Download.Bytes(read.bytes))
                    BoundedRead.TooLarge -> CompletedRead.Done(ResumeSync.Download.TooLarge)
                    BoundedRead.Missing -> CompletedRead.NotReadyOrMissing
                    BoundedRead.Unreadable -> {
                        if (validated.inCache) {
                            CompletedRead.Done(readCacheViaTd(client, file.id))
                        } else {
                            // Never call readFilePart on an external path outside TDLib's cache.
                            CompletedRead.Done(ResumeSync.Download.Failed(Failures.humanise("read")))
                        }
                    }
                }
            }
        }
    }

    private suspend fun readCacheViaTd(client: SyncFileClient, fileId: Int): ResumeSync.Download =
        when (val data = client.readFilePart(fileId)) {
            is SyncTdCall.Ok -> {
                val bytes = data.value.data
                if (bytes.size > SyncDocuments.MAX_READ_BYTES) ResumeSync.Download.TooLarge else ResumeSync.Download.Bytes(bytes)
            }
            is SyncTdCall.Error -> ResumeSync.Download.Failed(Failures.humanise(data.message ?: "read"))
        }

    private fun exceedsMaxRead(file: dev.g000sha256.tdl.dto.File): Boolean {
        val limit = SyncDocuments.MAX_READ_BYTES.toLong()
        return file.size > limit || file.expectedSize > limit || file.local.downloadedSize > limit
    }
}
