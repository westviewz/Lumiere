package com.lumiere.app.player

import android.content.Context
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import com.lumiere.app.App
import com.lumiere.app.BuildConfig
import com.lumiere.app.data.AccountStamp
import com.lumiere.app.data.Accounts
import com.lumiere.app.data.AndroidMusicStorageDestination
import com.lumiere.app.data.MusicOfflineManager
import com.lumiere.app.data.ProfileUnlock
import com.lumiere.app.data.SettingsStore
import com.lumiere.app.data.Td
import com.lumiere.app.data.TdMusicDownloadBackend
import com.lumiere.app.data.tdLocalFileAvailability
import com.lumiere.app.music.DiscoveredMusicTrack
import com.lumiere.app.music.LrclibLyricsProvider
import com.lumiere.app.music.MusicArtworkCache
import com.lumiere.app.music.MusicArtworkCoordinator
import com.lumiere.app.music.MusicBrainzArtworkProvider
import com.lumiere.app.music.MusicDiscoveryRepository
import com.lumiere.app.music.MusicLibraryRepository
import com.lumiere.app.music.MusicLibraryStore
import com.lumiere.app.music.MusicLibraryTrack
import com.lumiere.app.music.MusicLyricsCache
import com.lumiere.app.music.MusicLyricsCoordinator
import com.lumiere.app.music.MusicMetadataNormalizer
import com.lumiere.app.music.MusicOfflineEntry
import com.lumiere.app.music.MusicOfflineStore
import com.lumiere.app.music.MusicPlaybackStore
import com.lumiere.app.music.MusicScanProgress
import com.lumiere.app.music.MusicSourceKey
import com.lumiere.app.music.MusicSourcesStore
import com.lumiere.app.platform.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import java.io.File

/** Snapshot of an ongoing background Music scan, hosted safely outside Compose lifetimes. */
data class MusicScanUiState(
    val isScanning: Boolean = false,
    val activeSourceKey: MusicSourceKey? = null,
    val sourceTitle: String? = null,
    val pagesScanned: Int = 0,
    val discoveredCount: Int = 0,
)

/**
 * Process-wide holder connecting Music persistence stores, repository, offline manager, caches,
 * and shared [MusicPlaybackController] to [App]'s profile lifecycle and App Lock privacy state.
 */
object MusicRuntime {

    private val lock = Any()

    @Volatile
    private var initializedStores = false

    @Volatile
    private var sourcesStore: MusicSourcesStore? = null

    @Volatile
    private var libraryStore: MusicLibraryStore? = null

    @Volatile
    private var playbackStore: MusicPlaybackStore? = null

    @Volatile
    private var offlineStore: MusicOfflineStore? = null

    @Volatile
    private var artworkCache: MusicArtworkCache? = null

    @Volatile
    private var lyricsCache: MusicLyricsCache? = null

    @Volatile
    private var discoveryRepository: MusicDiscoveryRepository? = null

    @Volatile
    private var libraryRepository: MusicLibraryRepository? = null

    @Volatile
    private var offlineManager: MusicOfflineManager? = null

    @Volatile
    private var controller: MusicPlaybackController? = null

    @Volatile
    private var artworkCoordinator: MusicArtworkCoordinator? = null

    @Volatile
    private var lyricsCoordinator: MusicLyricsCoordinator? = null

    @Volatile
    private var storageDestination: AndroidMusicStorageDestination? = null

    @Volatile
    private var sessionPrivate: Boolean = false

    private var geminiKeyStore: com.lumiere.app.music.MusicGeminiKeyStore? = null
    private var cloudSync: com.lumiere.app.music.MusicCloudSync? = null
    private var geminiOrganizationStore: com.lumiere.app.ui.music.MusicGeminiOrganizationStore? = null
    private var geminiPicksCache: com.lumiere.app.ui.music.MusicGeminiPicksCache? = null

    fun cloudSync(context: Context): com.lumiere.app.music.MusicCloudSync {
        registerStores(context)
        return cloudSync!!
    }

    internal fun geminiOrganizationStore(context: Context): com.lumiere.app.ui.music.MusicGeminiOrganizationStore {
        registerStores(context)
        return geminiOrganizationStore!!
    }

    internal fun geminiPicksCache(context: Context): com.lumiere.app.ui.music.MusicGeminiPicksCache {
        registerStores(context)
        return geminiPicksCache!!
    }

    fun geminiKeyStore(context: Context): com.lumiere.app.music.MusicGeminiKeyStore {
        registerStores(context)
        return geminiKeyStore!!
    }

    private val _scanState = MutableStateFlow(MusicScanUiState())
    val scanState: StateFlow<MusicScanUiState> = _scanState.asStateFlow()
    private var scanJob: Job? = null

    /**
     * Instantiates all profile-scoped Music stores before [com.lumiere.app.data.Accounts.storesRegistered]
     * so profile cleanup and account switches always keep Music data isolated.
     */
    fun registerStores(context: Context) {
        if (initializedStores) return
        val app = context.applicationContext
        synchronized(lock) {
            if (initializedStores) return
            val musicFilesDir = File(app.filesDir, "music")
            geminiKeyStore = com.lumiere.app.music.MusicGeminiKeyStore(musicFilesDir)
            geminiPicksCache = com.lumiere.app.ui.music.MusicGeminiPicksCache(musicFilesDir)
            geminiOrganizationStore = com.lumiere.app.ui.music.MusicGeminiOrganizationStore(musicFilesDir)
            Accounts.onPurge { folder ->
                geminiPicksCache?.purge(folder)
                geminiOrganizationStore?.purge(folder)
            }
            sourcesStore = MusicSourcesStore(musicFilesDir)
            libraryStore = MusicLibraryStore(musicFilesDir)
            cloudSync = com.lumiere.app.music.MusicCloudSync(musicFilesDir, sourcesStore!!, libraryStore!!)
            playbackStore = MusicPlaybackStore(musicFilesDir)
            offlineStore = MusicOfflineStore(musicFilesDir)
            artworkCache = MusicArtworkCache(File(app.cacheDir, "music-artwork"))
            lyricsCache = MusicLyricsCache(File(app.cacheDir, "music-lyrics"))
            initializedStores = true
            App.backgroundScope.launch(Dispatchers.IO) { libraryStore?.currentSnapshot() }
        }
    }

    /** Tracks App Lock and Profile PIN privacy so Music MediaSession metadata never leaks while locked. */
    fun followPrivacy(context: Context, scope: CoroutineScope = App.backgroundScope) {
        val app = context.applicationContext
        val settings = SettingsStore(app)
        scope.launch {
            runCatching {
                combine(settings.appLock, ProfileUnlock.hidden()) { appLock, hidden ->
                    (appLock.pinSet && appLock.onOpen) || hidden
                }.collect { isPrivate ->
                    if (isPrivate == sessionPrivate) return@collect
                    sessionPrivate = isPrivate
                    controller?.refreshSessionMetadata()
                }
            }
        }
        scope.launch {
            runCatching {
                Accounts.activeFolder.drop(1).collect {
                    cancelScan()
                }
            }
        }
    }

    fun discoveryRepository(context: Context): MusicDiscoveryRepository {
        registerStores(context)
        discoveryRepository?.let { return it }
        return synchronized(lock) {
            discoveryRepository ?: MusicDiscoveryRepository(sourcesStore!!).also {
                discoveryRepository = it
            }
        }
    }

    fun libraryStore(context: Context): MusicLibraryStore {
        registerStores(context)
        return libraryStore!!
    }

    fun sourcesStore(context: Context): MusicSourcesStore {
        registerStores(context)
        return sourcesStore!!
    }

    fun offlineStore(context: Context): MusicOfflineStore {
        registerStores(context)
        return offlineStore!!
    }

    fun artworkCache(context: Context): MusicArtworkCache {
        registerStores(context)
        return artworkCache!!
    }

    fun metadataCacheSizes(context: Context, owner: AccountStamp): Pair<Long, Long> {
        registerStores(context)
        if (owner != Accounts.stamp) return 0L to 0L
        return artworkCache!!.totalBytes(owner) to lyricsCache!!.totalBytes(owner)
    }

    fun clearMetadataCaches(context: Context, owner: AccountStamp = Accounts.stamp) {
        registerStores(context)
        if (owner != Accounts.stamp) return
        artworkCache?.purgeProfile(owner.folder)
        lyricsCache?.purgeProfile(owner.folder)
        libraryStore?.clearArtworkReferences(owner)
        com.lumiere.app.ui.music.MusicArtworkBitmapMemory.clear()
    }

    fun artworkCoordinator(context: Context): MusicArtworkCoordinator {
        registerStores(context)
        artworkCoordinator?.let { return it }
        val app = context.applicationContext
        return synchronized(lock) {
            artworkCoordinator ?: MusicArtworkCoordinator(
                libraryStore = libraryStore!!,
                cache = artworkCache!!,
                providers = listOf(MusicBrainzArtworkProvider(BuildConfig.VERSION_NAME)),
                embeddedArtworkExtractor = { track, owner -> extractEmbeddedArtworkBytes(app, track, owner) },
            ).also { artworkCoordinator = it }
        }
    }

    private suspend fun extractEmbeddedArtworkBytes(
        appContext: Context,
        track: MusicLibraryTrack,
        owner: AccountStamp,
    ): ByteArray? = kotlinx.coroutines.withContext(Dispatchers.IO) {
        if (owner != Accounts.stamp) return@withContext null
        val offlineEntry = offlineStore?.snapshotIfCurrent(owner)?.entriesById?.get(track.stableId)
        val offlinePath = offlineEntry
            ?.takeIf { it.stage == com.lumiere.app.music.MusicDownloadStage.Completed }
            ?.localPath
            ?.takeIf { it.isNotBlank() }
        if (offlinePath != null) {
            extractPictureFromLocalAudio(appContext, offlinePath)?.let { return@withContext it }
        }
        if (track.cachedFileId > 0) {
            val localPath = runCatching {
                com.lumiere.app.data.TdMusicDownloadBackend(discoveryRepository(appContext))
                    .completedLocalPath(track.cachedFileId, owner)
            }.getOrNull()
            if (!localPath.isNullOrBlank()) {
                extractPictureFromLocalAudio(appContext, localPath)?.let { return@withContext it }
            }
        }
        null
    }

    private fun extractPictureFromLocalAudio(appContext: Context, localPath: String): ByteArray? {
        val retriever = android.media.MediaMetadataRetriever()
        return try {
            if (localPath.startsWith("content://")) {
                retriever.setDataSource(appContext, android.net.Uri.parse(localPath))
            } else {
                val file = java.io.File(localPath)
                if (!file.isFile || file.length() <= 0L) return null
                retriever.setDataSource(file.absolutePath)
            }
            retriever.embeddedPicture
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { retriever.release() }
        }
    }

    fun lyricsCoordinator(context: Context): MusicLyricsCoordinator {
        registerStores(context)
        lyricsCoordinator?.let { return it }
        return synchronized(lock) {
            lyricsCoordinator ?: MusicLyricsCoordinator(
                cache = lyricsCache!!,
                providers = listOf(LrclibLyricsProvider(BuildConfig.VERSION_NAME)),
            ).also { lyricsCoordinator = it }
        }
    }

    fun storageDestination(context: Context): AndroidMusicStorageDestination {
        storageDestination?.let { return it }
        val app = context.applicationContext
        return synchronized(lock) {
            storageDestination ?: AndroidMusicStorageDestination(app).also { storageDestination = it }
        }
    }

    fun libraryRepository(context: Context): MusicLibraryRepository {
        registerStores(context)
        libraryRepository?.let { return it }
        return synchronized(lock) {
            libraryRepository ?: MusicLibraryRepository(libraryStore!!, discoveryRepository(context)).also {
                libraryRepository = it
            }
        }
    }

    fun offlineManager(context: Context): MusicOfflineManager {
        registerStores(context)
        offlineManager?.let { return it }
        val app = context.applicationContext
        return synchronized(lock) {
            offlineManager ?: run {
                val disc = discoveryRepository(app)
                MusicOfflineManager(
                    context = app,
                    store = offlineStore!!,
                    settings = SettingsStore(app),
                    backend = TdMusicDownloadBackend(disc, App.backgroundScope),
                    scope = App.backgroundScope,
                    destination = AndroidMusicStorageDestination(app),
                ).also { offlineManager = it }
            }
        }
    }

    fun hasOfflineWork(): Boolean = offlineManager?.hasActiveForegroundWork() == true

    fun activeOfflineNotificationTrack(): MusicOfflineEntry? = offlineManager?.activeNotificationTrack()

    fun offlineSnapshotFlow(): Flow<MusicOfflineStore.Snapshot> =
        offlineStore?.state ?: emptyFlow()

    fun pauseOfflineDownloads() {
        offlineManager?.pauseAllForStop()
    }

    fun cancelAllOfflineDownloads(context: Context) {
        val mgr = offlineManager(context)
        App.backgroundScope.launch(Dispatchers.IO) {
            mgr.cancelAll()
        }
    }

    fun startScanAllSources(context: Context) {
        launchScan(context, key = null, forceFullRescan = false)
    }

    fun startScanSource(
        context: Context,
        key: MusicSourceKey,
        forceFullRescan: Boolean = false,
    ) {
        launchScan(context, key = key, forceFullRescan = forceFullRescan)
    }

    fun cancelScan() {
        val job: Job?
        synchronized(lock) {
            job = scanJob
            scanJob = null
            _scanState.value = MusicScanUiState()
        }
        job?.cancel()
    }

    private fun launchScan(
        context: Context,
        key: MusicSourceKey?,
        forceFullRescan: Boolean,
    ) {
        val app = context.applicationContext
        val owner = Accounts.stamp
        val initialSources = sourcesStore(app).currentSnapshot().sources
        val initialTitle = key?.let { target -> initialSources.firstOrNull { it.key == target }?.title }
        lateinit var startedJob: Job
        synchronized(lock) {
            if (scanJob?.isActive == true) return
            _scanState.value = MusicScanUiState(
                isScanning = true,
                activeSourceKey = key,
                sourceTitle = initialTitle,
                pagesScanned = 0,
                discoveredCount = 0,
            )
            startedJob = App.backgroundScope.launch(Dispatchers.IO) {
                try {
                    val libRepo = libraryRepository(app)
                    val sourcesByKey = sourcesStore(app).currentSnapshot().sources.associateBy { it.key }
                    val onProgress: (MusicScanProgress) -> Unit = { progress ->
                        if (owner == Accounts.stamp) {
                            val title = sourcesByKey[progress.sourceKey]?.title
                                ?: sourcesStore(app).currentSnapshot().sources
                                    .firstOrNull { it.key == progress.sourceKey }?.title
                            _scanState.value = MusicScanUiState(
                                isScanning = true,
                                activeSourceKey = progress.sourceKey,
                                sourceTitle = title,
                                pagesScanned = progress.pagesScanned,
                                discoveredCount = progress.totalDiscovered,
                            )
                        }
                    }
                    if (key == null) {
                        libRepo.syncAllSources(onProgress = onProgress, owner = owner)
                    } else {
                        libRepo.syncSource(
                            key = key,
                            forceFullRescan = forceFullRescan,
                            onProgress = onProgress,
                            owner = owner,
                        )
                    }
                } catch (c: CancellationException) {
                    throw c
                } catch (t: Throwable) {
                    Logger.w("MusicRuntime", "Music library scan failed", t)
                } finally {
                    synchronized(lock) {
                        if (scanJob === startedJob) {
                            scanJob = null
                            _scanState.value = MusicScanUiState()
                        }
                    }
                }
            }
            scanJob = startedJob
        }
    }

    @OptIn(UnstableApi::class)
    fun playbackController(context: Context): MusicPlaybackController {
        registerStores(context)
        controller?.let { return it }
        val app = context.applicationContext
        return synchronized(lock) {
            controller ?: run {
                val disc = discoveryRepository(app)
                val libRepo = libraryRepository(app)
                val offMgr = offlineManager(app)
                val refResolver = TdMusicDataSource.discoveryRefResolver(disc)
                val onRefreshed: (DiscoveredMusicTrack, AccountStamp) -> Unit = { fresh, owner ->
                    App.backgroundScope.launch {
                        val existing = libraryStore?.snapshotIfCurrent(owner)?.tracksById?.get(fresh.stableId)
                        if (existing != null) {
                            val merged = MusicMetadataNormalizer.normalize(
                                discovered = fresh,
                                existing = existing,
                                nowMs = System.currentTimeMillis(),
                            )
                            if (merged != existing) {
                                libraryStore?.upsertTrack(merged, owner = owner)
                            }
                        }
                    }
                }
                val routingDataSourceFactory = MusicRoutingDataSourceFactory(
                    defaultFactory = DefaultDataSource.Factory(app),
                    streamFactory = TdMusicDataSource.Factory(
                        refResolver = refResolver,
                        onResolvedFileId = { id, freshFileId, owner ->
                            App.backgroundScope.launch {
                                libraryStore?.snapshotIfCurrent(owner)?.tracksById?.get(id)?.let { current ->
                                    if (current.cachedFileId != freshFileId) {
                                        libraryStore?.upsertTrack(current.copy(cachedFileId = freshFileId), owner = owner)
                                    }
                                }
                            }
                        },
                    ),
                )
                MusicPlaybackController(
                    context = app,
                    store = playbackStore!!,
                    libraryRepository = libRepo,
                    artworkCache = artworkCache,
                    sourceResolver = HybridMusicMediaSourceResolver(
                        offlineManager = offMgr,
                        refResolver = refResolver,
                        localAvailability = { fid, owner -> tdLocalFileAvailability(fid, owner, timeoutMs = 2_000L) },
                        onTrackRefreshed = onRefreshed,
                    ),
                    playerFactory = { ctx ->
                        SharedPlaybackCoordinator.buildSharedMusicPlayer(ctx, routingDataSourceFactory)
                    },
                    scope = App.backgroundScope,
                    sessionPrivateProvider = { sessionPrivate },
                ).also { controller = it }
            }
        }
    }
}
