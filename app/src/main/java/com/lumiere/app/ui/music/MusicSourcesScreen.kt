package com.lumiere.app.ui.music

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshDefaults
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import com.lumiere.app.data.ChatFolderSummary
import com.lumiere.app.data.ChatKind
import com.lumiere.app.data.ChatSummary
import com.lumiere.app.data.ChatSync
import com.lumiere.app.data.FolderMembership
import com.lumiere.app.music.AudioClassification
import com.lumiere.app.music.DiscoveredMusicTrack
import com.lumiere.app.music.MusicChatAudioPage
import com.lumiere.app.music.MusicMessageId
import com.lumiere.app.music.MusicMessageResolution
import com.lumiere.app.music.MusicMetadataNormalizer
import com.lumiere.app.music.MusicSourceKey
import com.lumiere.app.music.MusicSourceSpec
import com.lumiere.app.music.MusicSourceUnavailableReason
import com.lumiere.app.music.MusicSourcesStore
import com.lumiere.app.music.MusicTopicSummary
import com.lumiere.app.ui.components.TouchPullRefresh
import com.lumiere.app.ui.components.TmButton
import com.lumiere.app.ui.components.TmDropdownMenu
import com.lumiere.app.ui.components.TmSecondaryButton
import com.lumiere.app.ui.i18n.LocalStrings
import com.lumiere.app.ui.icons.TmIcons
import com.lumiere.app.ui.theme.Caution
import com.lumiere.app.ui.theme.Corner
import com.lumiere.app.ui.theme.Floating
import com.lumiere.app.ui.theme.FloatingTone
import com.lumiere.app.ui.theme.Success
import com.lumiere.app.ui.theme.Tone
import com.lumiere.app.ui.theme.Tv
import com.lumiere.app.ui.theme.floatingBorder
import com.lumiere.app.ui.theme.focusRing
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal const val MUSIC_SOURCES_SCREEN_TAG = "music-sources-screen"
internal const val MUSIC_CHAT_PICKER_SCREEN_TAG = "music-chat-picker-screen"
internal const val MUSIC_SCAN_ALL_BTN_TAG = "music-scan-all-btn"
internal const val MUSIC_CANCEL_SCAN_BTN_TAG = "music-sources-cancel-scan-btn"

private enum class SourceChatFilter { All, Saved, Channels, Groups, Direct }

/**
 * Telegram Choose Chats & Music Source Manager screen:
 * - Manage explicitly selected chats/channels/forum topics (toggle, remove, scan one or all)
 * - Browse available Telegram chats/folders in a clean Video-Mode Choose Chats layout
 * Never selects all chats automatically and never scans unselected sources.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
internal fun MusicSourcesScreen(
    sourcesSnapshot: MusicSourcesStore.Snapshot,
    chatSync: ChatSync,
    folders: List<ChatFolderSummary>,
    folderMembership: FolderMembership,
    isLoadingChats: Boolean,
    isScanning: Boolean,
    scanStatusLabel: String?,
    bottomClearance: Dp,
    tv: Boolean,
    firstFocus: FocusRequester?,
    onRefreshChats: () -> Unit,
    onScanAll: () -> Unit,
    onScanSource: (MusicSourceKey) -> Unit,
    onSetSourceEnabled: (MusicSourceKey, Boolean) -> Unit,
    onRemoveSource: (MusicSourceKey) -> Unit,
    onSelectChatSource: (ChatSummary, MusicTopicSummary?) -> Unit,
    onLoadTopics: suspend (Long) -> List<MusicTopicSummary>,
    onAddManualTrack: suspend (Long, Long) -> MusicMessageResolution,
    onOpenManualChatPicker: (ChatSummary, Int) -> Unit,
    onFullRescanSource: (MusicSourceKey) -> Unit = onScanSource,
    onCancelScan: () -> Unit = {},
    isOffline: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val s = LocalStrings.current
    val scope = rememberCoroutineScope()
    var chatFilter by remember { mutableStateOf(SourceChatFilter.All) }
    var selectedFolderId by remember { mutableStateOf<Int?>(null) }
    var chatSearch by remember { mutableStateOf("") }

    var topicDialogChat by remember { mutableStateOf<ChatSummary?>(null) }
    var topicsLoading by remember { mutableStateOf(false) }
    var loadedTopics by remember { mutableStateOf<List<MusicTopicSummary>>(emptyList()) }

    val selectedKeys = remember(sourcesSnapshot.sources) {
        sourcesSnapshot.sources.mapTo(HashSet()) { it.key }
    }
    val filteredChats = remember(chatSync.chats, chatFilter, selectedFolderId, folderMembership, chatSearch) {
        chatSync.chats.filter { chat ->
            val kindOk = when (chatFilter) {
                SourceChatFilter.All -> true
                SourceChatFilter.Saved -> chat.kind == ChatKind.Saved
                SourceChatFilter.Channels -> chat.kind == ChatKind.Channel
                SourceChatFilter.Groups -> chat.kind == ChatKind.Group
                SourceChatFilter.Direct -> chat.kind == ChatKind.Direct
            }
            val folderOk = selectedFolderId == null ||
                selectedFolderId in chat.folderIds ||
                selectedFolderId in folderMembership.byChat[chat.id].orEmpty()
            val queryOk = MusicMetadataNormalizer.matchesSearchQuery(chatSearch, chat.title, chat.kind.label)
            kindOk && folderOk && queryOk
        }
    }

    val horizontalPad = if (tv) Tv.SafeH else 16.dp
    val listBody: @Composable () -> Unit = {
        LazyColumn(
            modifier = modifier
                .fillMaxSize()
                .testTag(MUSIC_SOURCES_SCREEN_TAG),
            contentPadding = PaddingValues(start = horizontalPad, end = horizontalPad, top = 8.dp, bottom = bottomClearance),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item(key = "sources_header") {
                SourcesTopBanner(
                    enabledCount = sourcesSnapshot.sources.count { it.enabled },
                    totalSelected = sourcesSnapshot.sources.size,
                    isScanning = isScanning,
                    scanStatusLabel = scanStatusLabel,
                    firstFocus = firstFocus,
                    isOffline = isOffline,
                    onScanAll = onScanAll,
                    onCancelScan = onCancelScan,
                    onRefreshChats = onRefreshChats,
                )
            }

            if (sourcesSnapshot.sources.isNotEmpty()) {
                item(key = "selected_header") {
                    MusicSectionHeader(title = "${s.musicSourcesSelectedHeader} (${sourcesSnapshot.sources.size})")
                }
                items(sourcesSnapshot.sources, key = { "sel:${it.chatId}:${it.topicId}" }) { source ->
                    val cursor = sourcesSnapshot.cursors[source.key]
                    val chatForSource = chatSync.chats.firstOrNull { it.id == source.chatId }
                        ?: ChatSummary(source.chatId, source.title, null, 0, source.kind)
                    SelectedSourceRow(
                        source = source,
                        discoveredCount = cursor?.discoveredCount ?: 0,
                        unavailableReason = cursor?.unavailableReason,
                        isScanning = isScanning,
                        isOffline = isOffline,
                        onToggleEnabled = { enabled -> onSetSourceEnabled(source.key, enabled) },
                        onScan = { onScanSource(source.key) },
                        onFullRescan = { onFullRescanSource(source.key) },
                        onPickFiles = { onOpenManualChatPicker(chatForSource, source.topicId) },
                        onRemove = { onRemoveSource(source.key) },
                    )
                }
            }

            item(key = "chats_browser_header") {
                MusicSectionHeader(title = s.musicSourcesAvailableHeader)
            }

            item(key = "chat_search_box") {
                MusicSearchBar(
                    value = chatSearch,
                    onValueChange = { chatSearch = it },
                    placeholder = s.musicSourcesSearchHint,
                    tv = tv,
                )
            }

            item(key = "chat_filters") {
                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    val filters = listOf(
                        SourceChatFilter.All to s.musicSourcesChatAll,
                        SourceChatFilter.Saved to s.chatsSavedMessages,
                        SourceChatFilter.Channels to s.chatsKindChannels,
                        SourceChatFilter.Groups to s.chatsKindGroups,
                        SourceChatFilter.Direct to s.chatsKindPeople,
                    )
                    items(filters, key = { "cf:${it.first.name}" }) { (filter, label) ->
                        MusicPillAction(
                            label = label,
                            selected = chatFilter == filter && selectedFolderId == null,
                            onClick = {
                                chatFilter = filter
                                selectedFolderId = null
                            },
                        )
                    }
                    items(folders, key = { "fld:${it.id}" }) { folder ->
                        MusicPillAction(
                            label = folder.title,
                            selected = selectedFolderId == folder.id,
                            icon = TmIcons.Folder,
                            onClick = {
                                selectedFolderId = if (selectedFolderId == folder.id) null else folder.id
                            },
                        )
                    }
                }
            }

            if (isLoadingChats && chatSync.chats.isEmpty()) {
                item(key = "chats_loading") {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(16.dp),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        CircularProgressIndicator(modifier = Modifier.size(20.dp), color = Tone.accent, strokeWidth = 2.dp)
                    }
                }
            } else if (filteredChats.isEmpty()) {
                item(key = "chats_empty") {
                    MusicEmptyCard(
                        title = s.musicLibraryEmptyTitle,
                        body = chatSync.failure ?: s.musicSourcesEmpty,
                        icon = TmIcons.Chats,
                        actionLabel = s.commonRefresh,
                        onAction = onRefreshChats,
                    )
                }
            } else {
                items(filteredChats, key = { "chat:${it.id}" }) { chat ->
                    val chatKey = MusicSourceKey(chatId = chat.id, topicId = 0)
                    val isSelected = chatKey in selectedKeys
                    AvailableChatRow(
                        chat = chat,
                        isWholeChatSelected = isSelected,
                        onToggleWholeChat = {
                            if (isSelected) onRemoveSource(chatKey) else onSelectChatSource(chat, null)
                        },
                        onOpenTopics = {
                            topicDialogChat = chat
                            topicsLoading = true
                            loadedTopics = emptyList()
                            scope.launch {
                                try {
                                    loadedTopics = onLoadTopics(chat.id)
                                } finally {
                                    topicsLoading = false
                                }
                            }
                        },
                        onPickFiles = { onOpenManualChatPicker(chat, 0) },
                    )
                }
            }
        }
    }
    if (!tv) {
            val pull = rememberPullToRefreshState()
            TouchPullRefresh(
                isRefreshing = isLoadingChats,
                onRefresh = onRefreshChats,
                modifier = Modifier.fillMaxSize(),
                state = pull,
                indicator = {
                    PullToRefreshDefaults.Indicator(
                        state = pull,
                        isRefreshing = isLoadingChats,
                        modifier = Modifier.align(Alignment.TopCenter),
                    )
                },
            ) {
                listBody()
            }
        } else {
            listBody()
        }

    topicDialogChat?.let { chat ->
        TopicPickerDialog(
            chat = chat,
            loading = topicsLoading,
            topics = loadedTopics,
            selectedKeys = selectedKeys,
            onSelectAllTopics = {
                onSelectChatSource(chat, null)
                topicDialogChat = null
            },
            onToggleTopic = { topic ->
                val key = MusicSourceKey(chat.id, topic.id)
                if (key in selectedKeys) onRemoveSource(key) else onSelectChatSource(chat, topic)
            },
            onPickFilesInTopic = { topic ->
                topicDialogChat = null
                onOpenManualChatPicker(chat, topic.id)
            },
            onDismiss = { topicDialogChat = null },
        )
    }
}

/** Single-chat non-mutating file picker allowing users to manually add individual songs. */
@Composable
internal fun MusicChatAudioPickerScreen(
    chatId: Long,
    topicId: Int,
    manualIds: Set<MusicMessageId>,
    libraryTrackIds: Set<MusicMessageId>,
    bottomClearance: Dp,
    tv: Boolean,
    onLoadPage: suspend (audioCursor: Long, docCursor: Long, query: String) -> MusicChatAudioPage,
    onAddManualTrack: suspend (Long, Long) -> MusicMessageResolution,
    onRemoveManualTrack: suspend (MusicMessageId) -> Unit,
    indexedTracks: List<DiscoveredMusicTrack> = emptyList(),
    modifier: Modifier = Modifier,
) {
    val s = LocalStrings.current
    val scope = rememberCoroutineScope()
    var query by remember(chatId, topicId) { mutableStateOf("") }
    var debouncedQuery by remember(chatId, topicId) { mutableStateOf("") }
    var items by remember(chatId, topicId) { mutableStateOf<List<DiscoveredMusicTrack>>(emptyList()) }
    var audioCursor by remember(chatId, topicId) { mutableStateOf(0L) }
    var docCursor by remember(chatId, topicId) { mutableStateOf(0L) }
    var hasMore by remember(chatId, topicId) { mutableStateOf(false) }
    var loading by remember(chatId, topicId) { mutableStateOf(true) }
    var loadingMore by remember(chatId, topicId) { mutableStateOf(false) }
    var errorReason by remember(chatId, topicId) { mutableStateOf<MusicSourceUnavailableReason?>(null) }

    LaunchedEffect(chatId, topicId, query) {
        if (query.isNotEmpty()) delay(280)
        debouncedQuery = query.trim()
    }

    LaunchedEffect(chatId, topicId, debouncedQuery) {
        loading = true
        val page = onLoadPage(0L, 0L, debouncedQuery)
        items = page.tracks
        audioCursor = page.nextAudioMessageId
        docCursor = page.nextDocumentMessageId
        hasMore = page.hasMore
        errorReason = page.unavailableReason
        loading = false
    }

    val visibleItems = remember(items, indexedTracks, query) {
        val merged = if (indexedTracks.isEmpty()) {
            items
        } else {
            AudioClassification.deduplicateTracks(items, indexedTracks)
                .sortedByDescending { it.messageId }
        }
        if (query.isBlank()) {
            merged
        } else {
            merged.filter { candidate ->
                MusicMetadataNormalizer.matchesSearchQuery(
                    query,
                    candidate.title,
                    candidate.artist,
                    candidate.fileName,
                    candidate.caption,
                )
            }
        }
    }

    val horizontalPad = if (tv) Tv.SafeH else 16.dp
    LazyColumn(
        modifier = modifier
            .fillMaxSize()
            .testTag(MUSIC_CHAT_PICKER_SCREEN_TAG),
        contentPadding = PaddingValues(start = horizontalPad, end = horizontalPad, top = 8.dp, bottom = bottomClearance),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item(key = "picker_search") {
            MusicSearchBar(
                value = query,
                onValueChange = { query = it },
                placeholder = s.musicSourcesPickSearchHint,
                tv = tv,
            )
        }
        if (loading && visibleItems.isEmpty()) {
            item(key = "picker_loading") {
                Box(modifier = Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(color = Tone.accent)
                }
            }
        } else if (visibleItems.isEmpty()) {
            item(key = "picker_empty") {
                MusicEmptyCard(
                    title = s.musicLibraryEmptyTitle,
                    body = if (errorReason != null) s.musicSourcesManualUnavailable else s.musicSourcesEmpty,
                    icon = TmIcons.Audio,
                )
            }
        } else {
            items(visibleItems, key = { "pick:${it.stableId.storageKey}" }) { candidate ->
                val isAdded = candidate.stableId in manualIds || candidate.stableId in libraryTrackIds
                ManualCandidateRow(
                    track = candidate,
                    isAdded = isAdded,
                    onToggleAdd = {
                        scope.launch {
                            if (candidate.stableId in manualIds) {
                                onRemoveManualTrack(candidate.stableId)
                            } else {
                                onAddManualTrack(candidate.chatId, candidate.messageId)
                            }
                        }
                    },
                )
            }
        }
        if (hasMore && !loading) {
            item(key = "picker_more") {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
                    TmSecondaryButton(
                        enabled = !loadingMore,
                        onClick = {
                            if (loadingMore) return@TmSecondaryButton
                            loadingMore = true
                            scope.launch {
                                try {
                                    val page = onLoadPage(audioCursor, docCursor, debouncedQuery)
                                    val existingIds = items.mapTo(HashSet()) { it.stableId }
                                    items = items + page.tracks.filterNot { it.stableId in existingIds }
                                    audioCursor = page.nextAudioMessageId
                                    docCursor = page.nextDocumentMessageId
                                    hasMore = page.hasMore
                                    errorReason = page.unavailableReason
                                } finally {
                                    loadingMore = false
                                }
                            }
                        },
                    ) {
                        if (loadingMore) {
                            CircularProgressIndicator(modifier = Modifier.size(16.dp), color = Tone.accent, strokeWidth = 2.dp)
                            Spacer(Modifier.width(8.dp))
                        }
                        Text(s.musicSourcesLoadMore)
                    }
                }
            }
        }
    }
}

@Composable
private fun SourcesTopBanner(
    enabledCount: Int,
    totalSelected: Int,
    isScanning: Boolean,
    scanStatusLabel: String?,
    firstFocus: FocusRequester?,
    isOffline: Boolean,
    onScanAll: () -> Unit,
    onCancelScan: () -> Unit,
    onRefreshChats: () -> Unit,
) {
    val s = LocalStrings.current
    val shape = RoundedCornerShape(Corner.Large)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(Tone.surface)
            .border(1.dp, Tone.outline.copy(alpha = 0.55f), shape)
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = if (totalSelected == 0) s.musicHomeSourcesZero else s.musicCountSources(count = totalSelected),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                color = Tone.text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (!scanStatusLabel.isNullOrBlank() || isOffline || totalSelected == 0) {
                Text(
                    text = when {
                        !scanStatusLabel.isNullOrBlank() -> scanStatusLabel
                        isOffline -> s.musicSourcesOfflineHint
                        else -> s.musicSourcesEmpty
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = when {
                        isScanning -> Tone.accent
                        isOffline -> Caution
                        else -> Tone.muted
                    },
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        TmButton(
            onClick = onScanAll,
            enabled = enabledCount > 0 && !isScanning && !isOffline,
            modifier = Modifier.testTag(MUSIC_SCAN_ALL_BTN_TAG),
        ) {
            Icon(TmIcons.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(6.dp))
            Text(s.musicSourcesScanOne)
        }
        if (isScanning) {
            MusicPillAction(
                label = s.commonCancel,
                selected = false,
                icon = TmIcons.Close,
                onClick = onCancelScan,
                modifier = Modifier.testTag(MUSIC_CANCEL_SCAN_BTN_TAG),
            )
        } else {
            IconButton(
                onClick = onRefreshChats,
                modifier = if (firstFocus != null) Modifier.focusRequester(firstFocus) else Modifier,
            ) {
                Icon(TmIcons.Refresh, contentDescription = s.commonRefresh, tint = Tone.text)
            }
        }
    }
}

@Composable
private fun SelectedSourceRow(
    source: MusicSourceSpec,
    discoveredCount: Int,
    unavailableReason: MusicSourceUnavailableReason?,
    isScanning: Boolean,
    isOffline: Boolean,
    onToggleEnabled: (Boolean) -> Unit,
    onScan: () -> Unit,
    onFullRescan: () -> Unit,
    onPickFiles: () -> Unit,
    onRemove: () -> Unit,
) {
    val s = LocalStrings.current
    val shape = RoundedCornerShape(Corner.Medium)
    var menuOpen by remember(source.key) { mutableStateOf(false) }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(Tone.surface)
            .border(1.dp, if (unavailableReason != null) Caution.copy(alpha = 0.5f) else Tone.outline.copy(alpha = 0.55f), shape)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Icon(
            imageVector = if (source.topicId != 0) TmIcons.Folder else TmIcons.Channel,
            contentDescription = null,
            tint = if (source.enabled) Tone.accent else Tone.muted,
            modifier = Modifier.size(18.dp),
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = source.title,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
                color = if (source.enabled) Tone.text else Tone.muted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            val meta = buildString {
                if (source.topicId != 0 && !source.topicName.isNullOrBlank()) {
                    append(source.topicName)
                    append(" · ")
                }
                append(s.musicCountSongs(count = discoveredCount))
                if (unavailableReason != null) append(" · ${unavailableReason.name}")
            }
            Text(
                text = meta,
                style = MaterialTheme.typography.bodySmall,
                color = if (unavailableReason != null) Caution else Tone.muted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Switch(
            checked = source.enabled,
            onCheckedChange = onToggleEnabled,
            colors = SwitchDefaults.colors(
                checkedThumbColor = Tone.onAccent,
                checkedTrackColor = Tone.accent,
                uncheckedThumbColor = Tone.text,
                uncheckedTrackColor = Tone.surfaceHigh,
                uncheckedBorderColor = Tone.outline.copy(alpha = 0.55f),
            ),
        )
        Box {
            IconButton(onClick = { menuOpen = true }) {
                Icon(TmIcons.MoreVert, contentDescription = source.title, tint = Tone.muted)
            }
            TmDropdownMenu(
                expanded = menuOpen,
                onDismissRequest = { menuOpen = false },
            ) {
                if (!isOffline) {
                    if (source.enabled) {
                        DropdownMenuItem(
                            text = { Text(s.musicSourcesScanOne, color = Tone.text) },
                            onClick = {
                                menuOpen = false
                                if (!isScanning) onScan()
                            },
                        )
                    }
                    DropdownMenuItem(
                        text = { Text(s.musicSourcesFullRescan, color = Tone.text) },
                        onClick = {
                            menuOpen = false
                            if (!isScanning) onFullRescan()
                        },
                    )
                    DropdownMenuItem(
                        text = { Text(s.musicSourcesPickFiles, color = Tone.text) },
                        onClick = {
                            menuOpen = false
                            onPickFiles()
                        },
                    )
                }
                DropdownMenuItem(
                    text = { Text(s.commonRemove, color = Tone.text) },
                    onClick = {
                        menuOpen = false
                        onRemove()
                    },
                )
            }
        }
    }
}

@Composable
private fun AvailableChatRow(
    chat: ChatSummary,
    isWholeChatSelected: Boolean,
    onToggleWholeChat: () -> Unit,
    onOpenTopics: () -> Unit,
    onPickFiles: () -> Unit,
) {
    val s = LocalStrings.current
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val shape = RoundedCornerShape(Corner.Medium)
    var menuOpen by remember(chat.id) { mutableStateOf(false) }
    val bg = when {
        focused -> Tone.focusFill
        isWholeChatSelected -> Tone.accent.copy(alpha = 0.10f)
        else -> Tone.surface
    }
    val fg = if (focused) Tone.onFocusFill else Tone.text
    val sub = if (focused) Tone.onFocusFill.copy(alpha = 0.8f) else Tone.muted

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(bg)
            .border(1.dp, if (isWholeChatSelected) Tone.accent else Tone.outline.copy(alpha = 0.55f), shape)
            .focusRing(focused = focused, shape = shape, filled = true, rest = bg)
            .clickable(
                interactionSource = interaction,
                indication = null,
                role = Role.Checkbox,
                onClick = onToggleWholeChat,
            )
            .padding(start = 12.dp, end = 6.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(
            imageVector = when (chat.kind) {
                ChatKind.Channel -> TmIcons.Channel
                else -> TmIcons.Chats
            },
            contentDescription = null,
            tint = if (focused) fg else Tone.accent,
            modifier = Modifier.size(20.dp),
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = chat.title,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
                color = fg,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = chat.kind.label,
                style = MaterialTheme.typography.bodySmall,
                color = sub,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (chat.kind == ChatKind.Group) {
            MusicPillAction(
                label = s.gridTopicsLabel,
                selected = false,
                icon = TmIcons.Folder,
                onClick = onOpenTopics,
            )
        }
        Box {
            IconButton(onClick = { menuOpen = true }) {
                Icon(TmIcons.MoreVert, contentDescription = s.musicSourcesPickFiles, tint = sub)
            }
            TmDropdownMenu(
                expanded = menuOpen,
                onDismissRequest = { menuOpen = false },
            ) {
                DropdownMenuItem(
                    text = { Text(s.musicSourcesPickFiles, color = Tone.text) },
                    onClick = {
                        menuOpen = false
                        onPickFiles()
                    },
                )
            }
        }
        Checkbox(
            checked = isWholeChatSelected,
            onCheckedChange = null,
            colors = CheckboxDefaults.colors(
                checkedColor = Tone.accent,
                uncheckedColor = sub,
                checkmarkColor = Tone.onAccent,
            ),
        )
    }
}

@Composable
private fun ManualCandidateRow(
    track: DiscoveredMusicTrack,
    isAdded: Boolean,
    onToggleAdd: () -> Unit,
) {
    val s = LocalStrings.current
    val shape = RoundedCornerShape(Corner.Medium)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(Tone.surface)
            .border(1.dp, if (isAdded) Tone.accent else Tone.outline.copy(alpha = 0.55f), shape)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        MusicArtworkThumb(
            artworkCache = null,
            artworkCacheKey = "",
            thumbnailFileId = track.thumbnailFileId,
            miniThumbnail = track.miniThumbnail,
            trackId = track.stableId,
            title = track.title.ifBlank { track.fileName },
            modifier = Modifier.size(44.dp),
            isActive = isAdded,
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = track.title.ifBlank { track.fileName.ifBlank { s.musicUntitledTrack } },
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
                color = Tone.text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            val meta = listOfNotNull(
                track.artist.ifBlank { s.musicUnknownArtist },
                formatMusicDuration(track.durationSec).takeIf { it.isNotEmpty() },
            ).joinToString(" · ")
            Text(
                text = meta,
                style = MaterialTheme.typography.bodySmall,
                color = Tone.muted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        IconButton(onClick = onToggleAdd) {
            Icon(
                imageVector = if (isAdded) TmIcons.CheckCircle else TmIcons.Add,
                contentDescription = if (isAdded) s.musicActionRemoveManual else s.musicSourcesAddButton,
                tint = if (isAdded) Success else Tone.accent,
            )
        }
    }
}

@Composable
private fun TopicPickerDialog(
    chat: ChatSummary,
    loading: Boolean,
    topics: List<MusicTopicSummary>,
    selectedKeys: Set<MusicSourceKey>,
    onSelectAllTopics: () -> Unit,
    onToggleTopic: (MusicTopicSummary) -> Unit,
    onPickFilesInTopic: (MusicTopicSummary) -> Unit,
    onDismiss: () -> Unit,
) {
    val s = LocalStrings.current
    Dialog(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(Floating.DialogShape)
                .background(FloatingTone.dialog)
                .border(floatingBorder(), Floating.DialogShape)
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = "${chat.title} · ${s.musicSourcesTopics}",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                color = Tone.text,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            TmButton(onClick = onSelectAllTopics, modifier = Modifier.fillMaxWidth()) {
                Text(s.musicSourcesAllTopics)
            }
            if (loading) {
                Box(modifier = Modifier.fillMaxWidth().padding(16.dp), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(color = Tone.accent, modifier = Modifier.size(22.dp))
                }
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxWidth().height(240.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(topics, key = { it.id }) { topic ->
                        val active = MusicSourceKey(chat.id, topic.id) in selectedKeys
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(Corner.Small))
                                .background(Tone.surface)
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = topic.name,
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.Medium,
                                color = Tone.text,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                MusicPillAction(
                                    label = s.musicSourcesPickFiles,
                                    selected = false,
                                    onClick = { onPickFilesInTopic(topic) },
                                )
                                MusicPillAction(
                                    label = if (active) s.musicSourcesSelected else s.musicSourcesSelect,
                                    selected = active,
                                    onClick = { onToggleTopic(topic) },
                                )
                            }
                        }
                    }
                }
            }
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TmSecondaryButton(onClick = onDismiss) {
                    Text(s.commonCancel)
                }
            }
        }
    }
}
