package com.lumiere.app.data

import com.lumiere.app.i18n.L
import dev.g000sha256.tdl.dto.Data
import dev.g000sha256.tdl.dto.Document
import dev.g000sha256.tdl.dto.File
import dev.g000sha256.tdl.dto.FormattedText
import dev.g000sha256.tdl.dto.LocalFile
import dev.g000sha256.tdl.dto.Message
import dev.g000sha256.tdl.dto.MessageDocument
import dev.g000sha256.tdl.dto.MessageSenderUser
import dev.g000sha256.tdl.dto.RemoteFile
import dev.g000sha256.tdl.dto.UpdateFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class SyncFileDownloadTest {

    @get:Rule
    val temp = TemporaryFolder()

    private class FakeSyncFileClient(
        var onDownload: suspend (Int, MutableSharedFlow<UpdateFile>) -> SyncTdCall<File> = { id, _ ->
            SyncTdCall.Error("unexpected downloadFile($id)")
        },
        var onReadFilePart: suspend (Int) -> SyncTdCall<Data> = { _ ->
            SyncTdCall.Error("File is not inside the cache")
        },
    ) : SyncFileClient {
        override val fileUpdates = MutableSharedFlow<UpdateFile>(extraBufferCapacity = 16)
        val downloadCalls = ArrayList<Int>()
        val readPartCalls = ArrayList<Int>()

        override suspend fun downloadFile(fileId: Int): SyncTdCall<File> {
            downloadCalls += fileId
            return onDownload(fileId, fileUpdates)
        }

        override suspend fun readFilePart(fileId: Int): SyncTdCall<Data> {
            readPartCalls += fileId
            return onReadFilePart(fileId)
        }
    }

    private fun tdFile(
        id: Int = 7,
        size: Long = 128L,
        expectedSize: Long = size,
        path: String = "",
        completed: Boolean = false,
        active: Boolean = false,
        downloadedSize: Long = if (completed) size else 0L,
    ) = File(
        id = id,
        size = size,
        expectedSize = expectedSize,
        local = LocalFile(
            path = path,
            canBeDownloaded = true,
            canBeDeleted = true,
            isDownloadingActive = active,
            isDownloadingCompleted = completed,
            downloadOffset = 0L,
            downloadedPrefixSize = downloadedSize,
            downloadedSize = downloadedSize,
        ),
        remote = RemoteFile("r$id", "u$id", false, true, size),
    )

    private fun docMessage(
        file: File,
        fileName: String = "lumiere-sync.json.gz",
        tag: String = ResumeSync.FILE_TAG,
    ): Message = Message(
        id = 100L,
        senderId = MessageSenderUser(1L),
        receiverId = null,
        chatId = 1L,
        sendingState = null,
        schedulingState = null,
        isOutgoing = true,
        isPinned = true,
        isFromOffline = false,
        canBeSaved = true,
        hasTimestampedMedia = false,
        isChannelPost = false,
        isPaidStarSuggestedPost = false,
        isPaidGramSuggestedPost = false,
        containsUnreadMention = false,
        containsUnreadPollVotes = false,
        date = 1_700_000_000,
        editDate = 0,
        forwardInfo = null,
        importInfo = null,
        interactionInfo = null,
        unreadReactions = emptyArray(),
        factCheck = null,
        suggestedPostInfo = null,
        replyTo = null,
        topicId = null,
        selfDestructType = null,
        selfDestructIn = 0.0,
        autoDeleteIn = 0.0,
        viaBotUserId = 0L,
        guestBotCallerId = null,
        senderBusinessBotUserId = 0L,
        senderBoostCount = 0,
        senderTag = "",
        paidMessageStarCount = 0L,
        authorSignature = "",
        mediaAlbumId = 0L,
        effectId = 0L,
        restrictionInfo = null,
        summaryLanguageCode = "",
        content = MessageDocument(
            Document(fileName, "application/gzip", null, null, file),
            FormattedText("$tag\nsync", emptyArray()),
        ),
        ephemeralContent = null,
        replyMarkup = null,
        ephemeralMessageId = 0,
        chatInstance = 0L,
    )

    @Test
    fun completedFileOutsideTdlibCacheIsReadDirectlyWithoutReadFilePart() = runBlocking {
        val uploadDir = temp.newFolder("lumiere-sync")
        val cacheDir = temp.newFolder("files")
        val folder = java.io.File(uploadDir, "1700000000").apply { mkdirs() }
        val payload = "sync-bytes-outside-cache".encodeToByteArray()
        val syncFile = java.io.File(folder, "lumiere-sync.json.gz").apply { writeBytes(payload) }

        val client = FakeSyncFileClient(
            onReadFilePart = { throw AssertionError("readFilePart must not be called for external upload path") },
        )
        val msg = docMessage(tdFile(size = payload.size.toLong(), path = syncFile.absolutePath, completed = true))

        val result = SyncFileDownloader.download(client, msg, uploadDir, cacheDir)
        assertTrue(result is ResumeSync.Download.Bytes)
        assertArrayEquals(payload, (result as ResumeSync.Download.Bytes).bytes)
        assertTrue(client.readPartCalls.isEmpty())
        assertTrue(client.downloadCalls.isEmpty())
    }

    @Test
    fun completedFileInsideTdlibCacheReadsDirectlyAndFallsBackToReadFilePartWhenUnreadable() = runBlocking {
        val uploadDir = temp.newFolder("tmplayer-sync")
        val cacheDir = temp.newFolder("files")
        val docsDir = java.io.File(cacheDir, "documents").apply { mkdirs() }
        val payload = "sync-bytes-in-cache".encodeToByteArray()
        val cachedFile = java.io.File(docsDir, "tmplayer-sync.json.gz").apply { writeBytes(payload) }

        val clientDirect = FakeSyncFileClient(
            onReadFilePart = { throw AssertionError("readFilePart not needed when cache file is directly readable") },
        )
        val msg = docMessage(tdFile(size = payload.size.toLong(), path = cachedFile.absolutePath, completed = true))

        val direct = SyncFileDownloader.download(clientDirect, msg, uploadDir, cacheDir)
        assertTrue(direct is ResumeSync.Download.Bytes)
        assertArrayEquals(payload, (direct as ResumeSync.Download.Bytes).bytes)
        assertTrue(clientDirect.readPartCalls.isEmpty())

        val clientFallback = FakeSyncFileClient(
            onReadFilePart = { SyncTdCall.Ok(Data(payload)) },
        )
        val fallback = SyncFileDownloader.download(
            client = clientFallback,
            message = msg,
            uploadDir = uploadDir,
            cacheDir = cacheDir,
            isReadable = { false },
        )
        assertTrue(fallback is ResumeSync.Download.Bytes)
        assertArrayEquals(payload, (fallback as ResumeSync.Download.Bytes).bytes)
        assertEquals(listOf(7), clientFallback.readPartCalls)
    }

    @Test
    fun missingLocalFileRequestsDownloadAndWaitsForCompletionUpdate() = runBlocking {
        val uploadDir = temp.newFolder("tmplayer-sync")
        val cacheDir = temp.newFolder("files")
        val missingExternal = java.io.File(uploadDir, "1700000000/tmplayer-sync.json.gz")
        val restoredInCache = java.io.File(cacheDir, "documents/tmplayer-sync.json.gz")
        val payload = "restored-from-telegram".encodeToByteArray()

        val client = FakeSyncFileClient(
            onDownload = { id, updates ->
                // Return stale/in-progress result first; completion arrives asynchronously via UpdateFile.
                launch {
                    delay(20)
                    updates.emit(UpdateFile(tdFile(id = id, size = 10, path = "", completed = false, active = true, downloadedSize = 10)))
                    delay(20)
                    restoredInCache.parentFile.mkdirs()
                    restoredInCache.writeBytes(payload)
                    updates.emit(
                        UpdateFile(
                            tdFile(
                                id = id,
                                size = payload.size.toLong(),
                                path = restoredInCache.absolutePath,
                                completed = true,
                            ),
                        ),
                    )
                }
                SyncTdCall.Ok(tdFile(id = id, size = payload.size.toLong(), path = missingExternal.absolutePath, completed = true))
            },
            onReadFilePart = { throw AssertionError("should read restored cache path directly") },
        )

        val msg = docMessage(
            tdFile(size = payload.size.toLong(), path = missingExternal.absolutePath, completed = true),
        )
        val result = SyncFileDownloader.download(client, msg, uploadDir, cacheDir, timeoutMs = 1_000L)
        assertTrue(result is ResumeSync.Download.Bytes)
        assertArrayEquals(payload, (result as ResumeSync.Download.Bytes).bytes)
        assertEquals(listOf(7), client.downloadCalls)
        assertTrue(client.readPartCalls.isEmpty())
    }

    @Test
    fun missingLocalFileDoesNotAssumeDownloadFileRestoredItWhenStillAbsent() = runBlocking {
        val uploadDir = temp.newFolder("tmplayer-sync")
        val cacheDir = temp.newFolder("files")
        val missingFile = java.io.File(uploadDir, "1700000000/tmplayer-sync.json.gz")

        val client = FakeSyncFileClient(
            onDownload = { id, _ ->
                // Even if downloadFile claims completed=true, the file is still absent on disk.
                SyncTdCall.Ok(tdFile(id = id, size = 64, path = missingFile.absolutePath, completed = true))
            },
        )

        val msg = docMessage(tdFile(size = 64, path = missingFile.absolutePath, completed = true))
        val result = SyncFileDownloader.download(client, msg, uploadDir, cacheDir, timeoutMs = 120L)
        assertTrue(result is ResumeSync.Download.Failed)
        assertEquals(listOf(7), client.downloadCalls)
        assertTrue(client.readPartCalls.isEmpty())
    }

    @Test
    fun filesLargerThanMaxReadBytesAreRejectedBeforeAndDuringReading() = runBlocking {
        val uploadDir = temp.newFolder("tmplayer-sync")
        val cacheDir = temp.newFolder("files")

        // 1. Metadata exceeds MAX_READ_BYTES
        val metaHuge = docMessage(tdFile(size = SyncDocuments.MAX_READ_BYTES + 1L, completed = false))
        val client = FakeSyncFileClient()
        assertEquals(ResumeSync.Download.TooLarge, SyncFileDownloader.download(client, metaHuge, uploadDir, cacheDir))
        assertTrue(client.downloadCalls.isEmpty())

        // 2. Actual file on disk exceeds MAX_READ_BYTES even though metadata says small
        val bigFile = java.io.File(uploadDir, "1700000000/tmplayer-sync.json.gz").apply {
            parentFile.mkdirs()
            writeBytes(ByteArray(SyncDocuments.MAX_READ_BYTES + 1))
        }
        val diskHuge = docMessage(tdFile(size = 100L, path = bigFile.absolutePath, completed = true))
        assertEquals(ResumeSync.Download.TooLarge, SyncFileDownloader.download(client, diskHuge, uploadDir, cacheDir))

        // 3. Stream grows past MAX_READ_BYTES during reading
        val smallFile = java.io.File(uploadDir, "1700000001/tmplayer-sync.json.gz").apply {
            parentFile.mkdirs()
            writeBytes(ByteArray(64))
        }
        val growingMsg = docMessage(tdFile(size = 64L, path = smallFile.absolutePath, completed = true))
        val growingResult = SyncFileDownloader.download(
            client = client,
            message = growingMsg,
            uploadDir = uploadDir,
            cacheDir = cacheDir,
            openStream = { ByteArrayInputStream(ByteArray(SyncDocuments.MAX_READ_BYTES + 10)) },
        )
        assertEquals(ResumeSync.Download.TooLarge, growingResult)
    }

    @Test
    fun unreadableExternalFileFailsWithoutCallingReadFilePart() = runBlocking {
        val uploadDir = temp.newFolder("tmplayer-sync")
        val cacheDir = temp.newFolder("files")
        val syncFile = java.io.File(uploadDir, "1700000000/tmplayer-sync.json.gz").apply {
            parentFile.mkdirs()
            writeBytes("data".encodeToByteArray())
        }
        val client = FakeSyncFileClient(
            onReadFilePart = { throw AssertionError("readFilePart must not be called for external path") },
        )
        val msg = docMessage(tdFile(size = 4, path = syncFile.absolutePath, completed = true))

        val denied = SyncFileDownloader.download(client, msg, uploadDir, cacheDir, isReadable = { false })
        assertTrue(denied is ResumeSync.Download.Failed)
        assertTrue(client.readPartCalls.isEmpty())

        val ioError = SyncFileDownloader.download(
            client = client,
            message = msg,
            uploadDir = uploadDir,
            cacheDir = cacheDir,
            openStream = { throw IOException("permission denied") },
        )
        assertTrue(ioError is ResumeSync.Download.Failed)
        assertTrue(client.readPartCalls.isEmpty())
    }

    @Test
    fun unexpectedPathsAndSymlinkEscapesAreRejected() = runBlocking {
        val uploadDir = temp.newFolder("tmplayer-sync")
        val cacheDir = temp.newFolder("files")
        val outside = temp.newFolder("outside")
        val secret = java.io.File(outside, "secret.txt").apply { writeText("secret") }
        val client = FakeSyncFileClient(
            onReadFilePart = { throw AssertionError("readFilePart must not be called for invalid path") },
        )

        // 1. Completely outside uploadDir and cacheDir
        val outsideResult = SyncFileDownloader.download(
            client,
            docMessage(tdFile(size = 6, path = secret.absolutePath, completed = true)),
            uploadDir,
            cacheDir,
        )
        assertTrue(outsideResult is ResumeSync.Download.Failed)
        assertTrue(client.readPartCalls.isEmpty())
        assertTrue(client.downloadCalls.isEmpty())

        // 2. Traversal string trying to escape uploadDir
        val traversal = java.io.File(uploadDir, "../outside/secret.txt").path
        val traversalResult = SyncFileDownloader.download(
            client,
            docMessage(tdFile(size = 6, path = traversal, completed = true)),
            uploadDir,
            cacheDir,
        )
        assertTrue(traversalResult is ResumeSync.Download.Failed)
        assertTrue(client.readPartCalls.isEmpty())

        // 3. Symlink file inside uploadDir pointing outside (or Windows junction / symlink check)
        val symlinkFile = uploadDir.toPath().resolve("escape.gz")
        if (createSymlinkOrSkipReason(symlinkFile, secret.toPath())) {
            val linkResult = SyncFileDownloader.download(
                client,
                docMessage(tdFile(size = 6, path = symlinkFile.toString(), completed = true)),
                uploadDir,
                cacheDir,
            )
            assertTrue(linkResult is ResumeSync.Download.Failed)
            assertTrue(client.readPartCalls.isEmpty())
        }

        // 4. Symlink directory inside uploadDir pointing outside (POSIX symlink or Windows NTFS junction)
        val symlinkDir = uploadDir.toPath().resolve("dir-escape")
        if (createDirectoryEscape(symlinkDir, outside.toPath())) {
            try {
                val dirLinkResult = SyncFileDownloader.download(
                    client,
                    docMessage(tdFile(size = 6, path = symlinkDir.resolve("secret.txt").toString(), completed = true)),
                    uploadDir,
                    cacheDir,
                )
                assertTrue(dirLinkResult is ResumeSync.Download.Failed)
                assertTrue(client.readPartCalls.isEmpty())
            } finally {
                // Clean up Windows NTFS junction before TemporaryFolder deletes temp dir
                java.io.File(symlinkDir.toString()).delete()
            }
        }

        // 5. Explicit symbolic link rejection for both leaf file and intermediate directory under uploadDir
        val realFolder = java.io.File(uploadDir, "sub").apply { mkdirs() }
        val realInside = java.io.File(realFolder, "tmplayer-sync.json.gz").apply { writeText("ok") }
        assertEquals(
            PathValidation.Invalid,
            SyncFileAccess.validatePath(realInside.absolutePath, uploadDir, cacheDir) { p -> p.fileName.toString() == "tmplayer-sync.json.gz" },
        )
        assertEquals(
            PathValidation.Invalid,
            SyncFileAccess.validatePath(realInside.absolutePath, uploadDir, cacheDir) { p -> p.fileName.toString() == "sub" },
        )
    }

    private fun createDirectoryEscape(link: Path, target: Path): Boolean {
        if (createSymlinkOrSkipReason(link, target)) return true
        if (!System.getProperty("os.name").orEmpty().contains("Windows", ignoreCase = true)) return false
        return runCatching {
            val proc = ProcessBuilder("cmd", "/c", "mklink", "/J", link.toString(), target.toString())
                .redirectErrorStream(true)
                .start()
            proc.waitFor() == 0 && Files.exists(link)
        }.getOrDefault(false)
    }

    private fun createSymlinkOrSkipReason(link: Path, target: Path): Boolean = try {
        Files.createSymbolicLink(link, target)
        true
    } catch (_: UnsupportedOperationException) {
        false
    } catch (_: java.nio.file.FileSystemException) {
        // Windows without Developer Mode / symlink privilege throws FileSystemException.
        false
    }

    @Test
    fun downloadFailureTimeoutAndCancellationAreHandledCleanly() = runBlocking {
        val uploadDir = temp.newFolder("tmplayer-sync")
        val cacheDir = temp.newFolder("files")
        val msg = docMessage(tdFile(size = 32, path = "", completed = false))

        // 1. downloadFile returns Failure
        val failClient = FakeSyncFileClient(
            onDownload = { _, _ -> SyncTdCall.Error("Connection reset") },
        )
        val failResult = SyncFileDownloader.download(failClient, msg, uploadDir, cacheDir, timeoutMs = 500L)
        assertTrue(failResult is ResumeSync.Download.Failed)
        assertEquals(L.errorsOffline, (failResult as ResumeSync.Download.Failed).reason)

        // 2. downloadFile starts active then aborts via UpdateFile
        val abortClient = FakeSyncFileClient(
            onDownload = { id, updates ->
                launch {
                    delay(10)
                    updates.emit(UpdateFile(tdFile(id = id, size = 32, completed = false, active = true)))
                    delay(10)
                    updates.emit(UpdateFile(tdFile(id = id, size = 32, completed = false, active = false)))
                }
                SyncTdCall.Ok(tdFile(id = id, size = 32, completed = false, active = true))
            },
        )
        val abortResult = SyncFileDownloader.download(abortClient, msg, uploadDir, cacheDir, timeoutMs = 500L)
        assertTrue(abortResult is ResumeSync.Download.Failed)

        // 3. Timeout with no completion update
        val timeoutClient = FakeSyncFileClient(
            onDownload = { id, _ -> SyncTdCall.Ok(tdFile(id = id, size = 32, completed = false, active = true)) },
        )
        val timeoutResult = SyncFileDownloader.download(timeoutClient, msg, uploadDir, cacheDir, timeoutMs = 80L)
        assertTrue(timeoutResult is ResumeSync.Download.Failed)
        assertEquals(L.settingsResumeSyncOffline, (timeoutResult as ResumeSync.Download.Failed).reason)

        // 4. Cancellation propagates
        val started = CompletableDeferred<Unit>()
        val cancelClient = FakeSyncFileClient(
            onDownload = { id, _ ->
                started.complete(Unit)
                SyncTdCall.Ok(tdFile(id = id, size = 32, completed = false, active = true))
            },
        )
        val job = launch {
            SyncFileDownloader.download(cancelClient, msg, uploadDir, cacheDir, timeoutMs = 5_000L)
        }
        started.await()
        job.cancel()
        job.join()
        assertTrue(job.isCancelled)
    }

    @Test
    fun sweepDoesNotDeleteFolderWhileActivelyBeingRead() = runBlocking {
        val uploadDir = temp.newFolder("tmplayer-sync")
        val cacheDir = temp.newFolder("files")
        val now = 10_000_000_000L
        val oldStamp = now - 2 * 60 * 60 * 1000L

        val activeFolder = java.io.File(uploadDir, "100").apply { mkdirs() }
        val payload = "active-sync-bytes".encodeToByteArray()
        val activeFile = java.io.File(activeFolder, "tmplayer-sync.json.gz").apply { writeBytes(payload) }
        activeFolder.setLastModified(oldStamp)

        val idleFolder = java.io.File(uploadDir, "50").apply { mkdirs() }
        java.io.File(idleFolder, "tmplayer-sync.json.gz").writeBytes("stale".encodeToByteArray())
        idleFolder.setLastModified(oldStamp)

        val readStarted = CountDownLatch(1)
        val releaseRead = CountDownLatch(1)
        val client = FakeSyncFileClient()
        val msg = docMessage(tdFile(size = payload.size.toLong(), path = activeFile.absolutePath, completed = true))

        val reader = async(Dispatchers.IO) {
            SyncFileDownloader.download(
                client = client,
                message = msg,
                uploadDir = uploadDir,
                cacheDir = cacheDir,
                openStream = { path ->
                    val real = Files.newInputStream(path)
                    object : InputStream() {
                        override fun read(): Int {
                            readStarted.countDown()
                            assertTrue(releaseRead.await(5, TimeUnit.SECONDS))
                            return real.read()
                        }

                        override fun read(b: ByteArray, off: Int, len: Int): Int {
                            readStarted.countDown()
                            assertTrue(releaseRead.await(5, TimeUnit.SECONDS))
                            return real.read(b, off, len)
                        }

                        override fun close() = real.close()
                    }
                },
            )
        }

        assertTrue(readStarted.await(5, TimeUnit.SECONDS))
        // Concurrent sweep deletes the idle expired folder but protects the actively read folder.
        SyncFileAccess.sweep(uploadDir, now = now)
        assertFalse(idleFolder.exists())
        assertTrue(activeFile.exists())

        releaseRead.countDown()
        val result = reader.await()
        assertTrue(result is ResumeSync.Download.Bytes)
        assertArrayEquals(payload, (result as ResumeSync.Download.Bytes).bytes)

        // Once the read completes, the next sweep cleans up the expired folder.
        SyncFileAccess.sweep(uploadDir, now = now)
        assertFalse(activeFolder.exists())
    }

    @Test
    fun subsequentSyncAfterFirstSuccessfulUploadReadsAndMergesCleanly() = runBlocking {
        val uploadDir = temp.newFolder("tmplayer-sync")
        val cacheDir = temp.newFolder("files")
        val account = 42L
        val now = 1_700_000_000_000L

        // Pass 1: First sync wrote tmplayer-sync.json.gz to uploadDir and uploaded via InputFileLocal.
        val firstDoc = SyncDocument(
            account = account,
            updatedAt = now,
            appVersion = "1.4.6",
            resume = listOf(
                ResumeRecord(
                    chatId = -100L,
                    messageId = 55L,
                    fileId = 10,
                    title = "First Movie",
                    chatTitle = "",
                    sizeBytes = 1_000L,
                    durationSec = 600,
                    positionMs = 120_000L,
                    durationMs = 600_000L,
                    updatedAt = now,
                ),
            ),
        )
        val firstBytes = SyncDocuments.encode(firstDoc).bytes
        val firstUploadFolder = java.io.File(uploadDir, "1700000000").apply { mkdirs() }
        val firstLocalFile = java.io.File(firstUploadFolder, "tmplayer-sync.json.gz").apply { writeBytes(firstBytes) }

        // Pass 2: Subsequent sync while TDLib still points local.path at the external uploadDir file.
        // An unfixed implementation calling readFilePart() would fail with "File is not inside the cache".
        val client = FakeSyncFileClient(
            onReadFilePart = { SyncTdCall.Error("File is not inside the cache") },
        )
        val pass2Msg = docMessage(tdFile(id = 99, size = firstBytes.size.toLong(), path = firstLocalFile.absolutePath, completed = true))
        val pass2Download = SyncFileDownloader.download(client, pass2Msg, uploadDir, cacheDir)
        assertTrue(pass2Download is ResumeSync.Download.Bytes)
        assertTrue(client.readPartCalls.isEmpty())

        val decoded2 = SyncDocuments.decode((pass2Download as ResumeSync.Download.Bytes).bytes, account)
        assertTrue(decoded2 is SyncRead.Ok)
        val remote2 = (decoded2 as SyncRead.Ok).doc
        val local2 = SyncDocument(
            account = account,
            updatedAt = now + 5_000L,
            appVersion = "1.4.6",
            watched = listOf(WatchedRecord(-100L, 56L, 11, "Second Movie", "", 1_000L, 600, now + 5_000L, manual = true)),
        )
        val merged2 = SyncDocuments.merge(remote2, local2, now + 5_000L)
        assertEquals(1, merged2.resume.size)
        assertEquals(1, merged2.watched.size)

        // Pass 3: After sweep deletes the old upload folder, next sync re-downloads into cacheDir and reads cleanly.
        val pass2Bytes = SyncDocuments.encode(merged2).bytes
        firstUploadFolder.setLastModified(now - 2 * 60 * 60 * 1000L)
        SyncFileAccess.sweep(uploadDir, now = now)
        assertFalse(firstLocalFile.exists())

        val cachedAfterRedownload = java.io.File(cacheDir, "documents/tmplayer-sync.json.gz")
        val redownloadClient = FakeSyncFileClient(
            onDownload = { id, updates ->
                launch {
                    cachedAfterRedownload.parentFile.mkdirs()
                    cachedAfterRedownload.writeBytes(pass2Bytes)
                    updates.emit(
                        UpdateFile(
                            tdFile(
                                id = id,
                                size = pass2Bytes.size.toLong(),
                                path = cachedAfterRedownload.absolutePath,
                                completed = true,
                            ),
                        ),
                    )
                }
                SyncTdCall.Ok(tdFile(id = id, size = pass2Bytes.size.toLong(), path = "", completed = false, active = true))
            },
        )
        val pass3Download = SyncFileDownloader.download(
            redownloadClient,
            docMessage(tdFile(id = 99, size = pass2Bytes.size.toLong(), path = firstLocalFile.absolutePath, completed = true)),
            uploadDir,
            cacheDir,
            timeoutMs = 1_000L,
        )
        assertTrue(pass3Download is ResumeSync.Download.Bytes)
        val decoded3 = SyncDocuments.decode((pass3Download as ResumeSync.Download.Bytes).bytes, account)
        assertTrue(decoded3 is SyncRead.Ok)
        assertEquals(1, (decoded3 as SyncRead.Ok).doc.resume.size)
        assertEquals(1, decoded3.doc.watched.size)
    }

    @Test
    fun lumiereSyncFileNamingAndLegacyMigrationRecognition() {
        assertEquals("#LumiereSyncFile", ResumeSync.FILE_TAG)

        val current = docMessage(tdFile(), fileName = "lumiere-sync.json.gz", tag = "#LumiereSyncFile")
        val legacy = docMessage(tdFile(), fileName = "tmplayer-sync.json.gz", tag = "#TMPlayerSyncFile")
        val mismatched = docMessage(tdFile(), fileName = "tmplayer-sync.json.gz", tag = "#LumiereSyncFile")
        val unrelated = docMessage(tdFile(), fileName = "movie.mp4", tag = "#Other")

        assertTrue(ResumeSync.isCurrentFile(current))
        assertFalse(ResumeSync.isLegacyFile(current))
        assertTrue(ResumeSync.isFile(current))
        assertFalse(ResumeSync.needsRename(listOf(current)))

        assertFalse(ResumeSync.isCurrentFile(legacy))
        assertTrue(ResumeSync.isLegacyFile(legacy))
        assertTrue(ResumeSync.isFile(legacy))
        assertTrue(ResumeSync.needsRename(listOf(legacy)))
        assertTrue(ResumeSync.needsRename(listOf(current, legacy)))

        assertFalse(ResumeSync.isFile(mismatched))
        assertFalse(ResumeSync.isFile(unrelated))
    }

    @Test
    fun legacyUploadDirectoryIsStillReadDirectlyDuringUpgrade() = runBlocking {
        val uploadDir = temp.newFolder("lumiere-sync")
        val legacyDir = temp.newFolder("tmplayer-sync")
        val cacheDir = temp.newFolder("files")
        val legacyFile = java.io.File(legacyDir, "1700000000/tmplayer-sync.json.gz").apply {
            parentFile.mkdirs()
            writeBytes("legacy-sync-bytes".encodeToByteArray())
        }
        val client = FakeSyncFileClient(
            onReadFilePart = { throw AssertionError("readFilePart must not be called for legacy external upload dir") },
        )
        val msg = docMessage(
            file = tdFile(size = 17L, path = legacyFile.absolutePath, completed = true),
            fileName = "tmplayer-sync.json.gz",
            tag = "#TMPlayerSyncFile",
        )
        val result = SyncFileDownloader.download(client, msg, uploadDir, cacheDir, legacyUploadDir = legacyDir)
        assertTrue(result is ResumeSync.Download.Bytes)
        assertArrayEquals("legacy-sync-bytes".encodeToByteArray(), (result as ResumeSync.Download.Bytes).bytes)
        assertTrue(client.readPartCalls.isEmpty())
    }
}
