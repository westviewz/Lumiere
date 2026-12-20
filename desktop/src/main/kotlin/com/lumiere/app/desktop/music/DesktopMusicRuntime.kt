package com.lumiere.app.desktop.music

import com.lumiere.app.data.AccountStamp
import com.lumiere.app.data.Accounts
import com.lumiere.app.data.OfflineDownloads
import com.lumiere.app.data.Td
import com.lumiere.app.data.valueOrNull
import com.lumiere.app.desktop.BuildInfo
import com.lumiere.app.desktop.DesktopPaths
import com.lumiere.app.desktop.player.ActiveStreams
import com.lumiere.app.desktop.player.TdMediaData
import com.lumiere.app.desktop.player.TdStreamBytes
import com.lumiere.app.music.*
import com.lumiere.app.platform.Background
import com.lumiere.app.platform.SecretFiles
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import org.openani.mediamp.source.MediaData
import org.openani.mediamp.source.UriMediaData
import java.io.File
import java.io.IOException

/** Profile-scoped stores shared by every desktop music page and playback session. */
internal object DesktopMusicRuntime {
    private val directory = File(DesktopPaths.dataDir, "music")
    val sources = MusicSourcesStore(directory)
    val libraryStore = MusicLibraryStore(directory)
    val discovery = MusicDiscoveryRepository(sources)
    val library = MusicLibraryRepository(libraryStore, discovery)
    val playback = MusicPlaybackStore(directory)
    val offline = MusicOfflineStore(directory)
    val artworkCache = MusicArtworkCache(File(DesktopPaths.cacheDir, "music-artwork"))
    val artwork = MusicArtworkCoordinator(libraryStore, artworkCache, listOf(MusicBrainzArtworkProvider(BuildInfo.VERSION)))
    val lyrics = MusicLyricsCoordinator(MusicLyricsCache(File(DesktopPaths.cacheDir, "music-lyrics")),
        listOf(LrclibLyricsProvider(BuildInfo.VERSION)))
    val geminiKey = MusicGeminiKeyStore(directory)
    private val picksFile = File(directory, "gemini-picks.txt")

    fun register() {
        // Initializing this object registers the shared stores with Accounts before purge.
    }

    init {
        Accounts.onPurge { folder ->
            Accounts.scopedFile(picksFile, folder).delete()
            val dir = downloadDirectory(folder)
            dir.listFiles()?.filter { it.isFile }?.forEach { it.delete() }
            dir.delete()
        }
    }

    fun loadPicks(owner: AccountStamp): List<MusicMessageId> {
        if (owner != Accounts.stamp) return emptyList()
        val file = Accounts.scopedFile(picksFile, owner)
        return if (file.isFile && file.length() <= 4096L) {
            file.readLines().mapNotNull(MusicMessageReferenceParser::parse).distinct().take(12)
        } else emptyList()
    }

    fun savePicks(owner: AccountStamp, picks: List<MusicMessageId>) {
        if (owner == Accounts.stamp && picks.isNotEmpty()) {
            SecretFiles.writeAtomic(Accounts.scopedFile(picksFile, owner),
                picks.distinct().take(12).joinToString("\n") { it.storageKey })
        }
    }

    fun clearPicks(owner: AccountStamp) {
        if (owner == Accounts.stamp) Accounts.scopedFile(picksFile, owner).delete()
    }

    private fun downloadDirectory(folder: String?) =
        File(directory, "offline-" + folder.orEmpty().ifBlank { "default" })

    private fun fileFor(owner: AccountStamp, id: MusicMessageId, name: String): File {
        val extension = name.substringAfterLast('.', "").lowercase().takeIf {
            it.length in 2..5 && it.all(Char::isLetterOrDigit)
        } ?: "audio"
        val fileName = id.chatId.toString() + "_" + id.messageId + "." + extension
        return File(downloadDirectory(owner.folder), fileName)
    }

    fun savedFile(id: MusicMessageId, owner: AccountStamp): File? {
        val entry = offline.entryOf(id, owner) ?: return null
        val file = entry.localPath?.let(::File) ?: return null
        return file.takeIf { entry.isOfflineReady && it.isFile && it.length() > 0L &&
            runCatching { it.canonicalFile.parentFile == downloadDirectory(owner.folder).canonicalFile }.getOrDefault(false) }
    }

    /** Opens the kept file first, or a seekable TDLib audio stream with the current file handle. */
    suspend fun mediaFor(item: MusicQueueItem, owner: AccountStamp): MediaData = withContext(Dispatchers.IO) {
        check(owner == Accounts.stamp)
        savedFile(item.stableId, owner)?.let { return@withContext UriMediaData(it.absolutePath) }
        val resolution = discovery.resolveCurrentFileId(item.stableId, owner = owner) as? MusicFileResolution.Ready
            ?: throw IOException("This song is unavailable in Telegram.")
        check(owner == Accounts.stamp)
        val session = Td.sessionFor(owner) ?: throw IOException("Telegram is offline.")
        resolution.localPath?.let { path ->
            if (resolution.isDownloadingCompleted && File(path).isFile) return@withContext UriMediaData(path)
        }
        val bytes = TdStreamBytes(session.client, resolution.fileId)
        try {
            bytes.start()
            check(owner == Accounts.stamp)
            ActiveStreams.opened(resolution.fileId, streaming = true)
            MusicCacheProtection.beginStreaming(owner, resolution.fileId)
            val name = resolution.track.fileName.ifBlank { item.title }
                .replace(Regex("[^A-Za-z0-9._-]"), "_").ifBlank { "audio" }
            TdMediaData(bytes, "tdmusic/" + resolution.fileId + "/" + name) {
                ActiveStreams.closed(resolution.fileId)
                MusicCacheProtection.endStreaming(owner, resolution.fileId)
                Background.scope.launch {
                    if (owner == Accounts.stamp && !ActiveStreams.isOpen(resolution.fileId) &&
                        !MusicCacheProtection.isDownloading(resolution.fileId, owner) &&
                        !OfflineDownloads.isDownloading(resolution.fileId)) {
                        runCatching { session.client.cancelDownloadFile(resolution.fileId, onlyIfPending = false) }
                    }
                }
            }
        } catch (e: Throwable) {
            bytes.close()
            throw e
        }
    }

    /** Keeps a complete audio file outside TDLib's evictable cache. */
    suspend fun download(track: MusicLibraryTrack, owner: AccountStamp) = withContext(Dispatchers.IO) {
        if (owner != Accounts.stamp || !track.canBeSaved || savedFile(track.stableId, owner) != null) return@withContext
        offline.enqueueOrResume(track, MusicDownloadStage.Running, owner)
        var partial: File? = null
        var protectedId = 0
        try {
            val resolution = discovery.resolveCurrentFileId(track.stableId, owner = owner) as? MusicFileResolution.Ready
                ?: throw IOException("This song is unavailable.")
            if (!resolution.track.canBeSaved || owner != Accounts.stamp) throw IOException("This song cannot be saved.")
            val session = Td.sessionFor(owner) ?: throw IOException("Telegram is offline.")
            offline.updateStage(track.stableId, MusicDownloadStage.Running,
                sizeBytes = resolution.sizeBytes, cachedFileId = resolution.fileId, owner = owner)
            protectedId = resolution.fileId
            MusicCacheProtection.beginDownload(owner, protectedId)
            val downloaded = if (resolution.isDownloadingCompleted) session.client.getFile(resolution.fileId).valueOrNull
            else session.client.downloadFile(resolution.fileId, 16, 0L, 0L, true).valueOrNull
            val source = downloaded?.local?.path?.takeIf { it.isNotBlank() }?.let(::File)
                ?: throw IOException("Download did not finish.")
            if (!downloaded.local.isDownloadingCompleted || !source.isFile || source.length() <= 0L) throw IOException("Download did not finish.")
            check(owner == Accounts.stamp)
            val target = fileFor(owner, track.stableId, resolution.track.fileName)
            check(target.parentFile.isDirectory || target.parentFile.mkdirs())
            val temp = File(target.path + ".part")
            partial = temp
            offline.updateStage(track.stableId, MusicDownloadStage.Moving, owner = owner)
            source.copyTo(temp, overwrite = true)
            check(owner == Accounts.stamp)
            check(temp.length() == source.length())
            java.nio.file.Files.move(temp.toPath(), target.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            partial = null
            offline.markCompleted(track.stableId, resolution.fileId, target.absolutePath, target.length(), owner)
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable) { offline.updateStage(track.stableId, MusicDownloadStage.Paused, owner = owner) }
            throw cancelled
        } catch (e: Exception) {
            offline.updateStage(track.stableId, MusicDownloadStage.Failed, failureMessage = e.message, owner = owner)
        } finally {
            partial?.delete()
            MusicCacheProtection.endDownload(owner, protectedId)
        }
    }

    fun removeOffline(id: MusicMessageId, owner: AccountStamp) {
        if (owner != Accounts.stamp) return
        savedFile(id, owner)?.delete()
        offline.remove(id, owner)
    }
}
