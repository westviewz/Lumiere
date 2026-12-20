package com.lumiere.app.ui.music

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.ui.Alignment
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.lumiere.app.data.Accounts
import com.lumiere.app.data.AccountStamp
import com.lumiere.app.music.MusicArtworkCache
import com.lumiere.app.music.MusicMessageId
import com.lumiere.app.music.MusicMessageReferenceParser
import com.lumiere.app.platform.SecretFiles
import com.lumiere.app.ui.icons.TmIcons
import java.io.File
import com.lumiere.app.music.MusicGemini
import com.lumiere.app.music.MusicLibraryStore
import com.lumiere.app.music.MusicLibraryTrack
import com.lumiere.app.player.MusicRuntime
import com.lumiere.app.ui.components.TmButton
import com.lumiere.app.ui.components.TmSecondaryButton
import com.lumiere.app.ui.i18n.LocalStrings
import com.lumiere.app.ui.theme.Tone
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun MusicGeminiSettings(organization: MusicOrganizationUi = MusicOrganizationUi(), onOpenAnalyzed: () -> Unit = {}) {
    val context = LocalContext.current
    val folder by Accounts.activeFolder.collectAsStateWithLifecycle()
    val owner = remember(folder) { Accounts.stamp }
    val store = remember(context) { MusicRuntime.geminiKeyStore(context) }
    val scope = rememberCoroutineScope()
    val s = LocalStrings.current
    var configured by remember(owner) { mutableStateOf(false) }
    var key by remember(owner) { mutableStateOf("") }
    var message by remember(owner) { mutableStateOf("") }
    var saving by remember(owner) { mutableStateOf(false) }
    LaunchedEffect(owner) {
        configured = withContext(Dispatchers.IO) { runCatching { store.read(owner) != null }.getOrDefault(false) }
    }
    Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(s.musicGeminiPrivacy, style = MaterialTheme.typography.bodySmall, color = Tone.muted)
        OutlinedTextField(value = key, onValueChange = { key = it.take(512) }, singleLine = true,
            modifier = Modifier.fillMaxWidth(), label = { Text(s.musicGeminiKeyLabel) },
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false))
        TmButton(enabled = key.trim().length >= 8 && !saving, onClick = {
            val entered = key.trim()
            saving = true
            scope.launch {
                val success = withContext(Dispatchers.IO) { runCatching { store.save(owner, entered) }.isSuccess }
                saving = false
                if (success) {
                    key = ""
                    configured = true
                    message = s.musicGeminiKeySaved
                } else message = s.musicGeminiKeyError
            }
        }) { Text(s.musicGeminiSaveKey) }
        if (configured) {
            Text(s.musicGeminiKeySaved, style = MaterialTheme.typography.bodySmall, color = Tone.muted)
            TmSecondaryButton(onClick = {
                scope.launch {
                    organization.setEnabled(false)
                    val success = withContext(Dispatchers.IO) {
                        runCatching {
                            store.remove(owner)
                            MusicRuntime.geminiPicksCache(context).clear(owner)
                        }.isSuccess
                    }
                    if (success) {
                        configured = false
                        key = ""
                        message = s.musicGeminiRemoveDone
                    } else message = s.musicGeminiKeyError
                }
            }) { Text(s.musicGeminiRemoveKey) }
        }
        if (configured) {
            Text(s.musicGeminiOrganizeTitle, style = MaterialTheme.typography.titleMedium, color = Tone.text)
            Text(s.musicGeminiOrganizeSummary, style = MaterialTheme.typography.bodySmall, color = Tone.muted)
            Text(s.musicGeminiOrganizeProgress(done = organization.analyzed, total = organization.total),
                style = MaterialTheme.typography.bodySmall, color = Tone.muted)
            if (organization.total > 0) androidx.compose.material3.LinearProgressIndicator(
                progress = { (organization.analyzed.toFloat() / organization.total).coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
            if (organization.failed) Text(when (organization.errorStatus) {
                429 -> s.musicGeminiQuotaExceeded
                401, 403 -> s.musicGeminiKeyRejected
                else -> s.musicGeminiOrganizeError
            }, style = MaterialTheme.typography.bodySmall, color = Tone.muted)
            if (!organization.enabled || organization.failed) TmButton(onClick = { organization.setEnabled(true) },
                modifier = Modifier.fillMaxWidth()) {
                Text(if (organization.failed || organization.analyzed > 0) s.musicGeminiOrganizeResume else s.musicGeminiOrganizeStart)
            }
            if (organization.enabled) TmSecondaryButton(onClick = { organization.setEnabled(false) }, modifier = Modifier.fillMaxWidth()) {
                Text(s.musicGeminiOrganizePause)
            }
        }
        if (organization.analyzed > 0) TmSecondaryButton(onClick = onOpenAnalyzed, modifier = Modifier.fillMaxWidth()) {
            Text(s.musicGeminiViewAnalyzed(count = organization.analyzed))
        }
        if (message.isNotEmpty()) Text(message, style = MaterialTheme.typography.bodySmall, color = Tone.text)
    }
}

/**
 * Recommendation identities belong to one profile and survive scrolling, navigation and restart.
 * Only local Telegram identities are persisted here. The Gemini request still contains music tags.
 */
internal class MusicGeminiPicksCache(baseDir: File) {
    private val base = File(baseDir, "gemini-picks.txt")

    fun read(owner: AccountStamp): List<MusicMessageId> {
        if (owner != Accounts.stamp) return emptyList()
        val file = Accounts.scopedFile(base, owner)
        if (!file.isFile || file.length() > 16384) return emptyList()
        val picks = file.readLines().mapNotNull(MusicMessageReferenceParser::parse).distinct().take(100)
        return picks.takeIf { owner == Accounts.stamp }.orEmpty()
    }

    fun save(owner: AccountStamp, picks: List<MusicMessageId>) {
        if (owner != Accounts.stamp || picks.isEmpty()) return
        SecretFiles.writeAtomic(Accounts.scopedFile(base, owner),
            picks.distinct().take(100).joinToString("\n") { it.storageKey })
    }

    fun clear(owner: AccountStamp) {
        if (owner == Accounts.stamp) purge(owner.folder)
    }

    fun purge(folder: String?) {
        val file = Accounts.scopedFile(base, folder)
        file.delete()
        File(file.path + ".tmp").delete()
        File(file.path + ".bak").delete()
    }
}

internal data class MusicGeminiPicksUi(
    val configured: Boolean = false,
    val pending: Boolean = false,
    val failed: Boolean = false,
    val picks: List<MusicMessageId> = emptyList(),
    val refresh: () -> Unit = {},
)

/** Owned by the music root, never by an individual lazy-list item or tab. */
@Composable
internal fun rememberMusicGeminiPicks(
    snapshot: MusicLibraryStore.Snapshot,
    settingsOpen: Boolean,
    classifications: Map<MusicMessageId, com.lumiere.app.music.MusicClassification> = emptyMap(),
): MusicGeminiPicksUi {
    val context = LocalContext.current
    val folder by Accounts.activeFolder.collectAsStateWithLifecycle()
    val owner = remember(folder) { Accounts.stamp }
    val store = remember(context) { MusicRuntime.geminiKeyStore(context) }
    val cache = remember(context) { MusicRuntime.geminiPicksCache(context) }
    val scope = rememberCoroutineScope()
    var configured by remember(owner) { mutableStateOf(false) }
    var pending by remember(owner) { mutableStateOf(false) }
    var failed by remember(owner) { mutableStateOf(false) }
    var ids by remember(owner) { mutableStateOf<List<MusicMessageId>>(emptyList()) }

    LaunchedEffect(owner, settingsOpen) {
        val (available, saved) = withContext(Dispatchers.IO) {
            val hasKey = runCatching { store.read(owner) != null }.getOrDefault(false)
            hasKey to if (hasKey) runCatching { cache.read(owner) }.getOrDefault(emptyList()) else emptyList()
        }
        if (owner == Accounts.stamp) {
            configured = available
            if (!pending || !available) ids = saved
            if (!available) failed = false
        }
    }

    return MusicGeminiPicksUi(configured, pending, failed, ids) {
        if (!pending && configured && owner == Accounts.stamp) {
            pending = true
            failed = false
            scope.launch {
                try {
                    val key = withContext(Dispatchers.IO) { store.read(owner) }
                    check(!key.isNullOrBlank() && owner == Accounts.stamp)
                    val result = MusicGemini.recommend(key, snapshot.tracksById.values, maximum = 60, classifications = classifications).map { it.stableId }
                    if (owner == Accounts.stamp) {
                        if (result.isEmpty()) {
                            failed = true
                        } else {
                            // The profile may have switched or its key been removed during the call.
                            val stillAllowed = withContext(Dispatchers.IO) {
                                if (owner != Accounts.stamp || store.read(owner) != key) false
                                else {
                                    cache.save(owner, result)
                                    true
                                }
                            }
                            if (stillAllowed && owner == Accounts.stamp) ids = result
                        }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    if (owner == Accounts.stamp) failed = true
                } finally {
                    pending = false
                }
            }
        }
    }
}

/** An artwork rail that plays the ordered recommendation mix and preserves it across browsing. */
@Composable
internal fun MusicGeminiRecommendations(
    state: MusicGeminiPicksUi,
    snapshot: MusicLibraryStore.Snapshot,
    artworkCache: MusicArtworkCache?,
    activeTrackId: MusicMessageId?,
    onPlayTracks: (List<MusicLibraryTrack>, Int) -> Unit,
    isOffline: Boolean,
    onRequestArtworkEnrich: ((MusicLibraryTrack) -> Unit)? = null,
) {
    val s = LocalStrings.current
    if (!state.configured || snapshot.activeTrackCount == 0) return
    val playable = remember(snapshot, state.picks) {
        state.picks.mapNotNull { snapshot.tracksById[it]?.takeIf { track -> track.isActiveInLibrary } }
    }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            MusicSectionHeader(s.musicGeminiTitle, modifier = Modifier.weight(1f))
            if (state.pending) {
                CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp, color = Tone.accent)
            } else if (playable.isNotEmpty()) {
                IconButton(onClick = state.refresh, enabled = !isOffline) {
                    Icon(TmIcons.Refresh, contentDescription = s.musicGeminiGetPicks, tint = Tone.accent)
                }
            }
        }
        if (playable.isEmpty()) {
            TmSecondaryButton(onClick = state.refresh, enabled = !state.pending && !isOffline) {
                Text(if (state.pending) s.musicGeminiWorking else s.musicGeminiGetPicks)
            }
        } else {
            MusicPillAction(label = s.musicGeminiPlayPicks, icon = TmIcons.PlaySolid,
                onClick = { onPlayTracks(playable, 0) })
            LazyRow(horizontalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.fillMaxWidth()) {
                itemsIndexed(playable, key = { _, track -> track.stableId.storageKey }) { index, track ->
                    MusicSquareCard(
                        title = track.title,
                        subtitle = track.artist.ifBlank { s.musicUnknownArtist },
                        artworkCache = artworkCache,
                        artworkCacheKey = track.artworkCacheKey,
                        thumbnailFileId = track.thumbnailFileId,
                        miniThumbnail = track.miniThumbnail,
                        isActive = track.stableId == activeTrackId,
                        onClick = { onPlayTracks(playable, index) },
                        track = track,
                        onRequestArtworkEnrich = onRequestArtworkEnrich,
                    )
                }
            }
        }
        if (state.failed) Text(s.musicGeminiError, style = MaterialTheme.typography.bodySmall, color = Tone.muted)
    }
}
