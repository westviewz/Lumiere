package com.lumiere.app.desktop.music

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.lumiere.app.data.Accounts
import com.lumiere.app.data.BeforeSwitch
import com.lumiere.app.data.ChatSummary
import com.lumiere.app.data.SettingsStore
import com.lumiere.app.music.*
import com.lumiere.app.ui.components.MediaArt
import com.lumiere.app.ui.i18n.LocalStrings
import com.lumiere.app.ui.icons.TmIcons
import com.lumiere.app.ui.theme.Tone
import kotlinx.coroutines.*
import org.jetbrains.skia.Image as SkiaImage

private enum class MusicPage { Home, Library, Search, Offline, Sources, Settings }
private enum class LibraryView { Songs, Artists, Albums, Playlists }

@Composable
internal fun DesktopMusicScreen(settings: SettingsStore, onVideo: () -> Unit) {
    val s = LocalStrings.current
    val folder by Accounts.activeFolder.collectAsState()
    val owner = remember(folder) { Accounts.stamp }
    val runtime = DesktopMusicRuntime
    val scope = rememberCoroutineScope()
    val session = remember(owner) { DesktopMusicSession(owner) }
    val playback by session.state.collectAsState()
    val snapshot by runtime.library.observedLibraryState.collectAsState()
    val sources by runtime.sources.state.collectAsState()
    val offline by runtime.offline.state.collectAsState()
    val lookupArt by settings.musicLookupArtwork.collectAsState(initial = true)
    val lookupLyrics by settings.musicLookupLyrics.collectAsState(initial = true)
    var page by remember(owner) { mutableStateOf(MusicPage.Home) }
    var libraryView by remember(owner) { mutableStateOf(LibraryView.Songs) }
    var query by remember(owner) { mutableStateOf("") }
    var searchScope by remember(owner) { mutableStateOf(MusicSearchScope.All) }
    var categoryId by remember(owner) { mutableStateOf<String?>(null) }
    var selectedGroup by remember(owner) { mutableStateOf<String?>(null) }
    var showPlayer by remember(owner) { mutableStateOf(false) }
    var showQueue by remember(owner) { mutableStateOf(false) }
    var showFullLyrics by remember(owner) { mutableStateOf(false) }
    var scanning by remember(owner) { mutableStateOf(false) }
    var scanJob by remember(owner) { mutableStateOf<Job?>(null) }
    var notice by remember(owner) { mutableStateOf("") }
    var playlistTarget by remember(owner) { mutableStateOf<MusicLibraryTrack?>(null) }
    var createPlaylist by remember(owner) { mutableStateOf(false) }
    var renamePlaylist by remember(owner) { mutableStateOf<MusicPlaylist?>(null) }
    var downloadJobs by remember(owner) { mutableStateOf<Map<MusicMessageId, Job>>(emptyMap()) }
    var configured by remember(owner) { mutableStateOf(false) }
    var geminiPending by remember(owner) { mutableStateOf(false) }
    var picks by remember(owner) { mutableStateOf<List<MusicMessageId>>(emptyList()) }
    var geminiError by remember(owner) { mutableStateOf(false) }
    var categories by remember(owner) { mutableStateOf<List<MusicBrowseCategory>>(emptyList()) }
    var results by remember(owner, query, searchScope, categoryId, selectedGroup, page, libraryView, snapshot.catalogRevision, snapshot.playlists) {
        mutableStateOf<List<MusicLibraryTrack>?>(null)
    }
    var artistResults by remember(owner, query, snapshot.catalogRevision) { mutableStateOf<List<MusicArtistGroup>>(emptyList()) }
    var albumResults by remember(owner, query, snapshot.catalogRevision) { mutableStateOf<List<MusicAlbumGroup>>(emptyList()) }
    val playing = playback.activeTrack
    val playingTrack = playing?.let { snapshot.tracksById[it.stableId] }
    var lyrics by remember(owner, playing?.stableId) { mutableStateOf<MusicLyricsDocument?>(null) }

    LaunchedEffect(owner) {
        withContext(Dispatchers.IO) {
            runtime.libraryStore.currentSnapshot()
            runtime.library.prepareSearch()
        }
        session.restore()
        val config = withContext(Dispatchers.IO) {
            val hasKey = runCatching { runtime.geminiKey.read(owner) != null }.getOrDefault(false)
            hasKey to if (hasKey) runCatching { runtime.loadPicks(owner) }.getOrDefault(emptyList()) else emptyList()
        }
        if (owner == Accounts.stamp) { configured = config.first; picks = config.second }
    }
    DisposableEffect(session) {
        val hook: suspend () -> Unit = { withContext(Dispatchers.Main) { session.close() } }
        BeforeSwitch.addPlayer(hook) { if (session.state.value.activeTrack != null) s.musicNowPlayingTitle else null }
        onDispose { BeforeSwitch.removePlayer(hook); session.close() }
    }
    LaunchedEffect(owner, snapshot.catalogRevision, sources.sources) {
        categories = withContext(Dispatchers.Default) {
            val job = currentCoroutineContext()
            val all = MusicBrowseCategories.build(snapshot.tracksById.values, sources.sources) { job.ensureActive() }
            val years = all.filter { it.id.startsWith("year:") }
            years.take(2) + all.filter { !it.id.startsWith("year:") && it.id != "language:other" } +
                years.drop(2) + all.filter { it.id == "language:other" }
        }
    }
    LaunchedEffect(owner, query, searchScope, categoryId, selectedGroup, page, libraryView, snapshot.catalogRevision, categories, snapshot.playlists) {
        if (page != MusicPage.Library && page != MusicPage.Search && page != MusicPage.Offline) return@LaunchedEffect
        if (query.isNotBlank()) delay(50)
        val loaded = withContext(Dispatchers.Default) {
            when {
                page == MusicPage.Offline -> offline.completedEntries.mapNotNull { entry -> snapshot.tracksById[entry.stableId] ?: entry.asTrack() }
                categoryId != null -> categories.firstOrNull { it.id == categoryId }?.trackIds.orEmpty()
                    .mapNotNull(snapshot.tracksById::get).filter { it.isActiveInLibrary }
                selectedGroup != null && libraryView == LibraryView.Artists -> runtime.library.tracksByArtist(selectedGroup!!)
                selectedGroup != null && libraryView == LibraryView.Albums -> runtime.library.tracksByAlbum(selectedGroup!!)
                selectedGroup != null && libraryView == LibraryView.Playlists -> runtime.library.playlistTracks(selectedGroup!!)
                else -> runtime.library.tracks(MusicLibraryQuery(query = query, searchScope = searchScope,
                    sort = MusicLibrarySort.TitleAsc, rankByRelevance = query.isNotBlank()))
            }
        }
        results = loaded
        if (page == MusicPage.Search || libraryView == LibraryView.Artists || libraryView == LibraryView.Albums) {
            val groups = withContext(Dispatchers.Default) { runtime.library.artists(query) to runtime.library.albums(query) }
            artistResults = groups.first
            albumResults = groups.second
        }
    }
    LaunchedEffect(page, offline.entriesById, snapshot.catalogRevision) {
        if (page == MusicPage.Offline) results = offline.completedEntries.map { snapshot.tracksById[it.stableId] ?: it.asTrack() }
    }
    LaunchedEffect(owner, playing?.stableId, playingTrack?.title, playingTrack?.artist, lookupLyrics) {
        val track = playingTrack ?: playing?.let { MusicLibraryTrack(it.chatId, it.messageId, title = it.title, artist = it.artist,
            album = it.album, durationSec = it.durationSec) }
        if (track != null) {
            val outcome = withContext(Dispatchers.IO) {
                runtime.lyrics.lyricsForTrack(track, owner = owner, allowRemoteLookup = lookupLyrics)
            }
            lyrics = (outcome as? TrackLyricsOutcome.Available)?.document
        }
    }
    LaunchedEffect(owner, playingTrack?.stableId, lookupArt) {
        if (playingTrack != null && lookupArt && playingTrack.artworkCacheKey.isBlank() &&
            playingTrack.thumbnailFileId <= 0) withContext(Dispatchers.IO) {
            runtime.artwork.enrichTrack(playingTrack.stableId, owner = owner)
        }
    }

    fun navigate(next: MusicPage) {
        page = next; query = ""; categoryId = null; selectedGroup = null; showPlayer = false
    }
    fun playTracks(tracks: List<MusicLibraryTrack>, index: Int = 0) = session.play(tracks, index)
    fun scan(full: Boolean = false) {
        if (scanning) return
        scanJob = scope.launch {
            scanning = true
            try {
                val result = runtime.library.syncAllSources(forceFullRescan = full, owner = owner)
                notice = s.musicCountSongs(count = result.upsertedCount)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { notice = e.message ?: s.musicLibraryEmptyTitle }
            finally { scanning = false }
        }
    }
    fun download(track: MusicLibraryTrack) {
        if (downloadJobs[track.stableId]?.isActive == true) return
        val job = scope.launch { runtime.download(track, owner) }
        downloadJobs = downloadJobs + (track.stableId to job)
    }
    fun recommend() {
        if (!configured || geminiPending) return
        geminiPending = true; geminiError = false
        scope.launch {
            try {
                val key = withContext(Dispatchers.IO) { runtime.geminiKey.read(owner) }
                check(!key.isNullOrBlank())
                val next = MusicGemini.recommend(key, snapshot.tracksById.values).map { it.stableId }
                if (next.isEmpty()) geminiError = true
                else if (owner == Accounts.stamp) {
                    val saved = withContext(Dispatchers.IO) {
                        if (runtime.geminiKey.read(owner) != key) false
                        else { runtime.savePicks(owner, next); true }
                    }
                    if (saved && owner == Accounts.stamp && configured) picks = next
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { geminiError = true }
            finally { geminiPending = false }
        }
    }
    val pickedTracks = remember(picks, snapshot.tracksById) { picks.mapNotNull(snapshot.tracksById::get).filter { it.isActiveInLibrary } }

    Column(Modifier.fillMaxSize().background(Tone.background).padding(18.dp)) {
        Row(Modifier.fillMaxWidth().padding(end = 110.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(TmIcons.MusicMode, null, tint = Tone.accent, modifier = Modifier.size(28.dp))
            Spacer(Modifier.width(10.dp))
            Text(s.musicHomeTitle, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold,
                color = Tone.text, modifier = Modifier.weight(1f))
            OutlinedButton(onClick = onVideo) { Icon(TmIcons.VideoMode, null); Spacer(Modifier.width(8.dp)); Text(s.musicModeVideo) }
        }
        Spacer(Modifier.height(15.dp))
        Row(Modifier.weight(1f).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            Column(Modifier.width(174.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                for ((tab, label) in listOf(
                    MusicPage.Home to s.musicNavHome, MusicPage.Library to s.musicNavLibrary,
                    MusicPage.Search to s.musicNavSearch, MusicPage.Offline to s.musicNavOffline,
                    MusicPage.Sources to s.musicNavSources, MusicPage.Settings to s.musicSettingsTitle,
                )) {
                    NavigationDrawerItem(label = { Text(label) }, selected = page == tab && !showPlayer,
                        onClick = { navigate(tab) }, modifier = Modifier.fillMaxWidth())
                }
                if (scanning) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                    Text(s.musicHomePullRefresh, color = Tone.muted, style = MaterialTheme.typography.bodySmall)
                    TextButton(onClick = { scanJob?.cancel() }) { Text(s.commonCancel) }
                }
                if (notice.isNotBlank()) Text(notice, color = Tone.muted, style = MaterialTheme.typography.bodySmall)
            }

            Column(Modifier.weight(1f).fillMaxHeight()) {
                if (showPlayer && playing != null) {
                    DesktopNowPlaying(playing, playingTrack, playback, lyrics, session,
                        onCollapse = { showPlayer = false }, onQueue = { showQueue = true },
                        onLyrics = { showFullLyrics = true })
                } else when (page) {
                    MusicPage.Sources -> DesktopMusicSources(sources.sources, scanning, onScan = { scan() },
                        onFullScan = { scan(true) }, onNotice = { notice = it })
                    MusicPage.Settings -> DesktopMusicSettings(settings, configured, lookupArt, lookupLyrics,
                        onSaved = { configured = it; if (!it) picks = emptyList() }, onNotice = { notice = it })
                    else -> {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            if (page == MusicPage.Library || page == MusicPage.Search) {
                                OutlinedTextField(query, { query = it; categoryId = null; selectedGroup = null },
                                    label = { Text(s.musicSearchHint) }, modifier = Modifier.weight(1f), singleLine = true)
                            } else Text(if (page == MusicPage.Home) s.musicNavHome else s.musicDownloadsTitle,
                                style = MaterialTheme.typography.headlineMedium, modifier = Modifier.weight(1f))
                            if (page == MusicPage.Home) {
                                Button(onClick = { scope.launch {
                                    val tracks = withContext(Dispatchers.Default) { runtime.library.tracks(MusicLibraryQuery(sort = MusicLibrarySort.TitleAsc)) }
                                    playTracks(tracks)
                                } },
                                    enabled = snapshot.activeTrackCount > 0) { Text(s.musicActionPlayAll) }
                                OutlinedButton(onClick = { session.play(snapshot.tracksById.values.filter { it.isActiveInLibrary }, shuffle = true) },
                                    enabled = snapshot.activeTrackCount > 0) { Text(s.musicActionShuffleAll) }
                            }
                        }
                        if (page == MusicPage.Library) {
                            Row(Modifier.padding(vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                for ((view, label) in listOf(LibraryView.Songs to s.musicLibraryAllSongs,
                                    LibraryView.Artists to s.musicLibraryArtists, LibraryView.Albums to s.musicLibraryAlbums,
                                    LibraryView.Playlists to s.musicLibraryPlaylists)) {
                                    FilterChip(selected = libraryView == view && selectedGroup == null,
                                        onClick = { libraryView = view; selectedGroup = null; categoryId = null }, label = { Text(label) })
                                }
                            }
                        }
                        if (page == MusicPage.Search && query.isNotBlank()) {
                            Row(Modifier.padding(vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                for ((filter, label) in listOf(MusicSearchScope.All to s.musicSearchScopeAll,
                                    MusicSearchScope.Title to s.musicSearchScopeTitle, MusicSearchScope.Artist to s.musicSearchScopeArtist,
                                    MusicSearchScope.Album to s.musicSearchScopeAlbum, MusicSearchScope.Source to s.musicSearchScopeSource)) {
                                    FilterChip(selected = searchScope == filter, onClick = { searchScope = filter }, label = { Text(label) })
                                }
                            }
                        }
                        if (categoryId != null || selectedGroup != null) {
                            val label = categories.firstOrNull { it.id == categoryId }?.label
                                ?: snapshot.artists.firstOrNull { it.key == selectedGroup }?.displayName
                                ?: snapshot.albums.firstOrNull { it.key == selectedGroup }?.displayName
                                ?: snapshot.playlists.firstOrNull { it.id == selectedGroup }?.name.orEmpty()
                            TextButton(onClick = { categoryId = null; selectedGroup = null }) { Text("←  " + label) }
                        }
                        LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(10.dp),
                            contentPadding = PaddingValues(vertical = 10.dp)) {
                            if (snapshot.activeTrackCount == 0 && page != MusicPage.Offline) {
                                item {
                                    Text(s.musicHomeEmptyTitle, style = MaterialTheme.typography.headlineSmall)
                                    Text(s.musicHomeEmptyBody, color = Tone.muted)
                                    Button(onClick = { navigate(MusicPage.Sources) }) { Text(s.musicHomeEmptyCta) }
                                }
                            }
                            if (page == MusicPage.Home && configured && snapshot.activeTrackCount > 0) {
                                item {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Text(s.musicGeminiTitle, style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
                                        Button(onClick = ::recommend, enabled = !geminiPending) {
                                            Text(if (geminiPending) s.musicGeminiWorking else s.musicGeminiGetPicks)
                                        }
                                    }
                                    if (geminiError) Text(s.musicGeminiError, color = Tone.muted)
                                    if (pickedTracks.isNotEmpty()) {
                                        TextButton(onClick = { playTracks(pickedTracks) }) { Text(s.musicGeminiPlayPicks) }
                                        SongRail(pickedTracks, ::playTracks)
                                    }
                                }
                            }
                            if ((page == MusicPage.Home || page == MusicPage.Search || page == MusicPage.Library && libraryView == LibraryView.Songs) &&
                                query.isBlank() && categoryId == null && selectedGroup == null && categories.isNotEmpty()) {
                                item { Text(s.musicBrowseCategories, style = MaterialTheme.typography.titleLarge) }
                                val shown = if (page == MusicPage.Search) categories else categories.take(9)
                                items(shown.chunked(3), key = { it.first().id }) { row ->
                                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                        for (category in row) {
                                            CategoryTile(category, category.trackIds.firstNotNullOfOrNull(snapshot.tracksById::get),
                                                Modifier.weight(1f)) {
                                                navigate(MusicPage.Search); categoryId = category.id
                                            }
                                        }
                                        repeat(3 - row.size) { Spacer(Modifier.weight(1f)) }
                                    }
                                }
                                if (page != MusicPage.Search && shown.size < categories.size) item {
                                    TextButton(onClick = { navigate(MusicPage.Search) }) { Text(s.musicActionSeeAll) }
                                }
                            }
                            if (page == MusicPage.Home) {
                                val recents = snapshot.cachedRecentlyPlayed.orEmpty()
                                val added = snapshot.cachedRecentlyAdded.orEmpty()
                                if (recents.isNotEmpty()) item { Text(s.musicLibraryRecentlyPlayed, style = MaterialTheme.typography.titleLarge); SongRail(recents.take(20), ::playTracks) }
                                if (added.isNotEmpty()) item { Text(s.musicLibraryRecentlyAdded, style = MaterialTheme.typography.titleLarge); SongRail(added.take(20), ::playTracks) }
                            }
                            val showGroups = page == MusicPage.Library && selectedGroup == null
                            if (showGroups && libraryView == LibraryView.Artists || page == MusicPage.Search && query.isNotBlank() && searchScope in listOf(MusicSearchScope.All, MusicSearchScope.Artist)) {
                                val artists = if (page == MusicPage.Library && query.isBlank()) snapshot.artists else artistResults
                                items(if (page == MusicPage.Search) artists.take(8) else artists, key = { "artist-" + it.key }) { artist ->
                                    GroupRow(artist.displayName, s.musicCountSongs(count = artist.trackCount)) {
                                        libraryView = LibraryView.Artists; selectedGroup = artist.key; page = MusicPage.Library
                                    }
                                }
                            }
                            if (showGroups && libraryView == LibraryView.Albums || page == MusicPage.Search && query.isNotBlank() && searchScope in listOf(MusicSearchScope.All, MusicSearchScope.Album)) {
                                val albums = if (page == MusicPage.Library && query.isBlank()) snapshot.albums else albumResults
                                items(if (page == MusicPage.Search) albums.take(8) else albums, key = { "album-" + it.key }) { album ->
                                    GroupRow(album.displayName, album.artistDisplayName) {
                                        libraryView = LibraryView.Albums; selectedGroup = album.key; page = MusicPage.Library
                                    }
                                }
                            }
                            if (showGroups && libraryView == LibraryView.Playlists) {
                                item { Button(onClick = { createPlaylist = true }) { Text(s.musicPlaylistCreate) } }
                                items(snapshot.playlists, key = { "playlist-" + it.id }) { playlist ->
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Box(Modifier.weight(1f)) { GroupRow(playlist.name, s.musicCountSongs(count = playlist.trackIds.size)) { selectedGroup = playlist.id } }
                                        TextButton(onClick = { renamePlaylist = playlist }) { Text(s.musicPlaylistRename) }
                                    }
                                }
                            }
                            if (page == MusicPage.Offline) {
                                val inProgress = offline.entries.filter { !it.isOfflineReady }
                                items(inProgress, key = { "dl-" + it.stableId.storageKey }) { entry ->
                                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                        Column(Modifier.weight(1f)) {
                                            Text(entry.title); Text(entry.stage.name, color = Tone.muted)
                                            entry.failureMessage?.let { Text(it, color = Tone.muted) }
                                        }
                                        TextButton(onClick = {
                                            val job = downloadJobs[entry.stableId]
                                            if (job?.isActive == true) job.cancel()
                                            else download(snapshot.tracksById[entry.stableId] ?: entry.asTrack())
                                        }) { Text(if (downloadJobs[entry.stableId]?.isActive == true) s.commonCancel else s.musicActionResume) }
                                    }
                                }
                            }
                            val showSongs = page == MusicPage.Offline || page == MusicPage.Search && (query.isNotBlank() || categoryId != null) ||
                                page == MusicPage.Library && (libraryView == LibraryView.Songs || selectedGroup != null)
                            if (showSongs) {
                                val songs = results
                                if (songs == null) item { Text(s.musicSearching, color = Tone.muted) }
                                else {
                                    if (songs.isNotEmpty()) item {
                                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                            Text(s.musicCountSongs(count = songs.size), color = Tone.muted, modifier = Modifier.weight(1f))
                                            Button(onClick = { playTracks(songs) }) { Text(s.musicActionPlayAll) }
                                            OutlinedButton(onClick = { session.play(songs, shuffle = true) }) { Text(s.musicActionShuffleAll) }
                                        }
                                    }
                                    if (songs.isEmpty()) item { Text(s.musicLibraryEmptyTitle, color = Tone.muted) }
                                    itemsIndexed(songs, key = { _, track -> "song-" + track.stableId.storageKey }) { index, track ->
                                        val current = snapshot.tracksById[track.stableId] ?: track
                                        DesktopSongRow(current, playing?.stableId == track.stableId,
                                            onPlay = { playTracks(songs, index) },
                                            onNext = { session.enqueue(current, true) },
                                            onQueue = { session.enqueue(current, false) },
                                            onPlaylist = { playlistTarget = current },
                                            onOffline = {
                                                if (offline.entriesById[current.stableId]?.isOfflineReady == true) scope.launch(Dispatchers.IO) {
                                                    runtime.removeOffline(current.stableId, owner)
                                                } else download(current)
                                            },
                                            offlineReady = offline.entriesById[current.stableId]?.isOfflineReady == true)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        if (!showPlayer && playing != null) {
            HorizontalDivider()
            Row(Modifier.fillMaxWidth().padding(top = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                Row(Modifier.weight(1f).clickable { showPlayer = true }, verticalAlignment = Alignment.CenterVertically) {
                    DesktopMusicArt(playingTrack, Modifier.size(54.dp))
                    Spacer(Modifier.width(12.dp))
                    Column {
                        Text(playing.title, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(playing.artist, color = Tone.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
                IconButton(onClick = session::previous) { Icon(TmIcons.SkipPrevious, s.musicNowSkipPrevious) }
                IconButton(onClick = session::toggle) { Icon(if (playback.playWhenReady) TmIcons.PauseSolid else TmIcons.PlaySolid, s.musicNowPlay) }
                IconButton(onClick = session::next) { Icon(TmIcons.SkipNext, s.musicNowSkipNext) }
                IconButton(onClick = { showPlayer = true }) { Icon(TmIcons.Fullscreen, s.musicMiniBarOpen) }
            }
        }
    }
    if (showQueue) AlertDialog(onDismissRequest = { showQueue = false }, title = { Text(s.musicQueueTitle) },
        text = {
            LazyColumn(Modifier.heightIn(max = 480.dp)) {
                itemsIndexed(playback.items) { index, item ->
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(item.title, color = if (index == playback.currentIndex) Tone.accent else Tone.text,
                            modifier = Modifier.weight(1f).clickable { session.jump(index) }.padding(8.dp))
                        TextButton(onClick = { session.remove(index) }) { Text(s.commonRemove) }
                    }
                }
            }
        }, confirmButton = { TextButton(onClick = { showQueue = false }) { Text(s.commonClose) } },
        dismissButton = { TextButton(onClick = { session.clear(); showQueue = false }) { Text(s.musicQueueClear) } })
    if (showFullLyrics) lyrics?.let { doc ->
        DesktopFullLyrics(doc, playback.positionMs, session::seek) { showFullLyrics = false }
    }
    playlistTarget?.let { track ->
        AlertDialog(onDismissRequest = { playlistTarget = null }, title = { Text(s.musicActionAddPlaylist) },
            text = { Column {
                for (playlist in snapshot.playlists) TextButton(onClick = {
                    scope.launch(Dispatchers.IO) { runtime.library.addTrackToPlaylist(playlist.id, track.stableId, owner) }
                    playlistTarget = null
                }) { Text(playlist.name) }
                TextButton(onClick = { createPlaylist = true }) { Text(s.musicPlaylistCreate) }
            } },
            confirmButton = { TextButton(onClick = { playlistTarget = null }) { Text(s.commonCancel) } })
    }
    if (createPlaylist || renamePlaylist != null) {
        var name by remember(renamePlaylist, createPlaylist) { mutableStateOf(renamePlaylist?.name.orEmpty()) }
        AlertDialog(onDismissRequest = { createPlaylist = false; renamePlaylist = null }, title = { Text(if (createPlaylist) s.musicPlaylistCreate else s.musicPlaylistRename) },
            text = { OutlinedTextField(name, { name = it }, label = { Text(s.musicPlaylistNameHint) }, singleLine = true) },
            confirmButton = { Button(enabled = name.isNotBlank(), onClick = {
                val target = playlistTarget?.stableId
                val rename = renamePlaylist
                scope.launch(Dispatchers.IO) {
                    if (rename != null) runtime.library.renamePlaylist(rename.id, name, owner)
                    else runtime.library.createPlaylist(name, listOfNotNull(target), owner)
                }
                createPlaylist = false; renamePlaylist = null; playlistTarget = null
            }) { Text(s.commonDone) } },
            dismissButton = { TextButton(onClick = { createPlaylist = false; renamePlaylist = null }) { Text(s.commonCancel) } })
    }
}

private fun MusicOfflineEntry.asTrack() = MusicLibraryTrack(chatId, messageId, title = title,
    artist = artist, album = album, durationSec = durationSec, fileName = fileName, mimeType = mimeType, sizeBytes = sizeBytes)

@Composable
private fun DesktopMusicSources(selected: List<MusicSourceSpec>, scanning: Boolean, onScan: () -> Unit,
    onFullScan: () -> Unit, onNotice: (String) -> Unit) {
    val s = LocalStrings.current
    val owner = Accounts.stamp
    val runtime = DesktopMusicRuntime
    val scope = rememberCoroutineScope()
    var chats by remember(owner) { mutableStateOf<List<ChatSummary>>(emptyList()) }
    var loading by remember(owner) { mutableStateOf(true) }
    var query by remember { mutableStateOf("") }
    var manual by remember { mutableStateOf("") }
    var selectedChat by remember { mutableStateOf<ChatSummary?>(null) }
    var topics by remember { mutableStateOf<List<MusicTopicSummary>>(emptyList()) }
    LaunchedEffect(owner) {
        try {
            chats = runtime.discovery.availableChats(false, owner).chats
            chats = runtime.discovery.availableChats(true, owner).chats
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { onNotice(e.message ?: s.musicLibraryEmptyTitle) }
        finally { loading = false }
    }
    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(s.musicNavSources, style = MaterialTheme.typography.headlineMedium, modifier = Modifier.weight(1f))
            Button(onClick = onScan, enabled = selected.any { it.enabled } && !scanning) { Text(s.musicActionScanNow) }
            OutlinedButton(onClick = onFullScan, enabled = selected.any { it.enabled } && !scanning) { Text(s.musicSourcesFullRescan) }
        }
        OutlinedTextField(query, { query = it }, label = { Text(s.commonSearch) }, modifier = Modifier.fillMaxWidth(), singleLine = true)
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(manual, { manual = it }, label = { Text(s.musicSourcesManualHint) }, modifier = Modifier.weight(1f), singleLine = true)
            OutlinedButton(onClick = {
                val id = MusicMessageReferenceParser.parse(manual)
                if (id == null) onNotice(s.musicSourcesManualInvalid)
                else scope.launch {
                    val outcome = runtime.library.addManualTrack(id.chatId, id.messageId, owner)
                    onNotice(if (outcome is MusicMessageResolution.Available) "Song added" else s.musicSourcesManualUnavailable)
                    if (outcome is MusicMessageResolution.Available) manual = ""
                }
            }, enabled = manual.isNotBlank()) { Text(s.musicSourcesManualAdd) }
        }
        LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            if (selected.isNotEmpty()) item { Text(s.musicCountSources(count = selected.size), style = MaterialTheme.typography.titleLarge) }
            items(selected, key = { "selected-" + it.key.storageKey }) { source ->
                Row(Modifier.fillMaxWidth().padding(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(source.topicName ?: source.title, modifier = Modifier.weight(1f))
                    Switch(checked = source.enabled, onCheckedChange = { enabled -> scope.launch { runtime.library.setSourceEnabled(source.key, enabled, owner) } })
                    TextButton(onClick = { scope.launch { runtime.library.removeSource(source.key, owner = owner) } }) { Text(s.commonRemove) }
                }
            }
            item { Text(s.musicSourcesAvailableHeader, style = MaterialTheme.typography.titleLarge) }
            if (loading) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
            val available = chats.filter { MusicMetadataNormalizer.matchesSearchQuery(query, it.title) }
            items(available, key = { "chat-" + it.id }) { chat ->
                Row(Modifier.fillMaxWidth().padding(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(chat.title, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (selected.none { it.chatId == chat.id && it.topicId == 0 }) TextButton(onClick = {
                        scope.launch { runtime.discovery.selectSource(chat, owner = owner) }
                    }) { Text(s.musicSourcesAddButton) }
                    TextButton(onClick = {
                        selectedChat = chat; topics = emptyList()
                        scope.launch { topics = runtime.discovery.chatTopics(chat.id, owner) }
                    }) { Text("Topics") }
                }
            }
        }
    }
    selectedChat?.let { chat ->
        AlertDialog(onDismissRequest = { selectedChat = null }, title = { Text(chat.title) },
            text = { LazyColumn(Modifier.heightIn(max = 400.dp)) {
                item { TextButton(onClick = { scope.launch { runtime.discovery.selectSource(chat, owner = owner) }; selectedChat = null }) { Text(s.musicSourcesAllTopics) } }
                items(topics) { topic ->
                    TextButton(onClick = { scope.launch { runtime.discovery.selectSource(chat, topic, owner = owner) }; selectedChat = null }) { Text(topic.name) }
                }
            } }, confirmButton = { TextButton(onClick = { selectedChat = null }) { Text(s.commonClose) } })
    }
}

@Composable
private fun DesktopMusicSettings(settings: SettingsStore, configured: Boolean, lookupArt: Boolean, lookupLyrics: Boolean,
    onSaved: (Boolean) -> Unit, onNotice: (String) -> Unit) {
    val s = LocalStrings.current
    val owner = Accounts.stamp
    val scope = rememberCoroutineScope()
    var key by remember(owner) { mutableStateOf("") }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Text(s.musicSettingsTitle, style = MaterialTheme.typography.headlineMedium)
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) { Text(s.musicSettingsLookupArtwork); Text(s.musicSettingsLookupArtworkSummary, color = Tone.muted) }
            Switch(lookupArt, { scope.launch { settings.setMusicLookupArtwork(it) } })
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) { Text(s.musicSettingsLookupLyrics); Text(s.musicSettingsLookupLyricsSummary, color = Tone.muted) }
            Switch(lookupLyrics, { scope.launch { settings.setMusicLookupLyrics(it) } })
        }
        HorizontalDivider()
        Text(s.musicGeminiTitle, style = MaterialTheme.typography.titleLarge)
        Text(s.musicGeminiPrivacy, color = Tone.muted)
        OutlinedTextField(key, { key = it.take(512) }, label = { Text(s.musicGeminiKeyLabel) },
            visualTransformation = PasswordVisualTransformation(), singleLine = true, modifier = Modifier.fillMaxWidth())
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Button(enabled = key.trim().length >= 8, onClick = {
                scope.launch {
                    val success = withContext(Dispatchers.IO) { runCatching { DesktopMusicRuntime.geminiKey.save(owner, key.trim()) }.isSuccess }
                    if (success) { key = ""; onSaved(true); onNotice(s.musicGeminiKeySaved) }
                    else onNotice(s.musicGeminiKeyError)
                }
            }) { Text(s.musicGeminiSaveKey) }
            if (configured) OutlinedButton(onClick = {
                scope.launch {
                    val success = withContext(Dispatchers.IO) { runCatching {
                        DesktopMusicRuntime.geminiKey.remove(owner); DesktopMusicRuntime.clearPicks(owner)
                    }.isSuccess }
                    if (success) onSaved(false)
                    onNotice(if (success) s.musicGeminiRemoveDone else s.musicGeminiKeyError)
                }
            }) { Text(s.musicGeminiRemoveKey) }
        }
    }
}

@Composable
private fun CategoryTile(category: MusicBrowseCategory, track: MusicLibraryTrack?, modifier: Modifier, onOpen: () -> Unit) {
    val s = LocalStrings.current
    Row(modifier.height(100.dp).clip(RoundedCornerShape(14.dp)).background(Tone.surface)
        .border(1.dp, Tone.outline, RoundedCornerShape(14.dp)).clickable(onClick = onOpen).padding(12.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(category.label, fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleMedium, maxLines = 2)
            Text(s.musicCountSongs(count = category.trackIds.size), color = Tone.muted)
        }
        DesktopMusicArt(track, Modifier.size(62.dp))
    }
}

@Composable
private fun SongRail(tracks: List<MusicLibraryTrack>, onPlay: (List<MusicLibraryTrack>, Int) -> Unit) {
    LazyRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        itemsIndexed(tracks, key = { _, track -> track.stableId.storageKey }) { index, track ->
            Column(Modifier.width(144.dp).clip(RoundedCornerShape(12.dp)).background(Tone.surface)
                .clickable { onPlay(tracks, index) }.padding(8.dp)) {
                DesktopMusicArt(track, Modifier.fillMaxWidth().aspectRatio(1f))
                Spacer(Modifier.height(8.dp))
                Text(track.title, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(track.artist, color = Tone.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

@Composable
private fun GroupRow(title: String, subtitle: String, onOpen: () -> Unit) {
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(Tone.surface).clickable(onClick = onOpen).padding(12.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Icon(TmIcons.MusicMode, null, tint = Tone.accent)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) { Text(title, fontWeight = FontWeight.SemiBold); Text(subtitle, color = Tone.muted) }
        Icon(TmIcons.ChevronRight, null)
    }
}

@Composable
private fun DesktopSongRow(track: MusicLibraryTrack, active: Boolean, onPlay: () -> Unit, onNext: () -> Unit,
    onQueue: () -> Unit, onPlaylist: () -> Unit, onOffline: () -> Unit, offlineReady: Boolean) {
    val s = LocalStrings.current
    var menu by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp))
        .background(if (active) Tone.accent.copy(alpha = 0.12f) else Tone.surface).clickable(onClick = onPlay)
        .padding(horizontal = 10.dp, vertical = 7.dp), verticalAlignment = Alignment.CenterVertically) {
        DesktopMusicArt(track, Modifier.size(48.dp))
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(track.title, fontWeight = FontWeight.SemiBold, color = if (active) Tone.accent else Tone.text,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(listOf(track.artist, track.album).filter { it.isNotBlank() }.joinToString(" · "),
                color = Tone.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Text(formatDuration(track.durationSec * 1000L), color = Tone.muted)
        Box {
            IconButton(onClick = { menu = true }) { Icon(TmIcons.Menu, s.commonMore) }
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                DropdownMenuItem(text = { Text(s.musicActionPlayNext) }, onClick = { menu = false; onNext() })
                DropdownMenuItem(text = { Text(s.musicActionQueueAdd) }, onClick = { menu = false; onQueue() })
                DropdownMenuItem(text = { Text(s.musicActionAddPlaylist) }, onClick = { menu = false; onPlaylist() })
                if (track.canBeSaved) DropdownMenuItem(text = { Text(if (offlineReady) s.musicActionRemoveOffline else s.musicActionDownloadOffline) },
                    onClick = { menu = false; onOffline() })
            }
        }
    }
}

@Composable
internal fun DesktopMusicArt(track: MusicLibraryTrack?, modifier: Modifier) {
    var bitmap by remember(track?.artworkCacheKey) { mutableStateOf<ImageBitmap?>(null) }
    LaunchedEffect(track?.artworkCacheKey) {
        bitmap = withContext(Dispatchers.IO) {
            if (track == null || track.artworkCacheKey.isBlank()) null
            else runCatching {
                val file = DesktopMusicRuntime.artworkCache.imageByKey(track.artworkCacheKey) ?: return@runCatching null
                SkiaImage.makeFromEncoded(file.readBytes()).toComposeImageBitmap()
            }.getOrNull()
        }
    }
    Box(modifier.clip(RoundedCornerShape(10.dp)).background(Tone.surfaceHigh), contentAlignment = Alignment.Center) {
        if (bitmap != null) Image(bitmap!!, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        else MediaArt(track?.miniThumbnail, track?.thumbnailFileId ?: 0, Modifier.fillMaxSize(),
            fallback = { Icon(TmIcons.MusicMode, null, tint = Tone.muted, modifier = Modifier.size(28.dp)) })
    }
}

internal fun formatDuration(ms: Long): String {
    val seconds = ms.coerceAtLeast(0) / 1000
    return (seconds / 60).toString() + ":" + (seconds % 60).toString().padStart(2, '0')
}
