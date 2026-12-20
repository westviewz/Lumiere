package com.lumiere.app.ui.music

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.TextButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.lumiere.app.data.Accounts
import com.lumiere.app.data.AccountStamp
import com.lumiere.app.player.MusicRuntime
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.delay
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.lumiere.app.ui.i18n.LocalStrings
import com.lumiere.app.ui.icons.TmIcons
import com.lumiere.app.ui.theme.Corner
import com.lumiere.app.ui.theme.Success
import com.lumiere.app.ui.theme.Tone
import com.lumiere.app.ui.theme.Tv
import com.lumiere.app.ui.theme.focusRing

internal data class MusicCloudSyncUi(
    val enabled: Boolean = false,
    val running: Boolean = false,
    val failed: Boolean = false,
    val synced: Boolean = false,
    val onToggle: (Boolean) -> Unit = {},
    val onSync: () -> Unit = {},
)

internal const val MUSIC_SETTINGS_SCREEN_TAG = "music-settings-screen"

/**
 * Dedicated settings surface for Lumiere Music Mode (opened from Music Profile Sheet), keeping
 * audio preferences (sources, MusicBrainz artwork, LRCLIB lyrics, offline Wi-Fi & caches) clean
 * and separate from Video Mode settings while providing a direct jump to all Lumiere settings.
 */
@Composable
internal fun MusicSettingsScreen(
    activeSourcesCount: Int,
    offlineCount: Int,
    storageLabel: String?,
    lookupArtwork: Boolean,
    lookupLyrics: Boolean,
    wifiOnlyDownloads: Boolean,
    isScanning: Boolean,
    bottomClearance: Dp,
    tv: Boolean,
    onToggleLookupArtwork: (Boolean) -> Unit,
    onToggleLookupLyrics: (Boolean) -> Unit,
    onToggleWifiOnly: (Boolean) -> Unit,
    onOpenSources: () -> Unit,
    onScanSourcesNow: () -> Unit,
    onOpenDownloads: () -> Unit,
    onClearMetadataCaches: suspend (AccountStamp) -> Unit,
    autoSync: Boolean = true,
    onToggleAutoSync: (Boolean) -> Unit = {},
    organization: MusicOrganizationUi = MusicOrganizationUi(),
    onOpenAnalyzed: () -> Unit = {},
    cloudSyncUi: MusicCloudSyncUi = MusicCloudSyncUi(),
    onOpenGeneralSettings: () -> Unit,
    onSaveLogs: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val s = LocalStrings.current
    val horizontalPad = if (tv) Tv.SafeH else 16.dp
    val context = LocalContext.current.applicationContext
    val folder by Accounts.activeFolder.collectAsStateWithLifecycle()
    val owner = remember(folder) { Accounts.stamp }
    val scope = rememberCoroutineScope()
    var sizes by remember(owner) { mutableStateOf<Pair<Long, Long>?>(null) }
    var confirmClear by remember(owner) { mutableStateOf(false) }
    var clearing by remember(owner) { mutableStateOf(false) }
    var cachesClearedNotice by remember(owner) { mutableStateOf(false) }
    LaunchedEffect(owner, clearing) {
        if (clearing) return@LaunchedEffect
        while (true) {
            sizes = withContext(Dispatchers.IO) { MusicRuntime.metadataCacheSizes(context, owner) }
            delay(5_000L)
        }
    }
    if (confirmClear) {
        AlertDialog(onDismissRequest = { confirmClear = false },
            title = { Text(s.musicSettingsClearCachesTitle) },
            text = { Text(s.musicSettingsClearCachesWarning(size = s.formatter.size((sizes?.first ?: 0L) + (sizes?.second ?: 0L)))) },
            confirmButton = { TextButton(onClick = {
                confirmClear = false
                clearing = true
                scope.launch {
                    try {
                        onClearMetadataCaches(owner)
                        sizes = withContext(Dispatchers.IO) { MusicRuntime.metadataCacheSizes(context, owner) }
                        cachesClearedNotice = sizes?.let { it.first + it.second == 0L } == true
                    } finally { clearing = false }
                }
            }) { Text(s.commonClear) } },
            dismissButton = { TextButton(onClick = { confirmClear = false }) { Text(s.commonCancel) } })
    }

    LazyColumn(
        modifier = modifier
            .fillMaxSize()
            .testTag(MUSIC_SETTINGS_SCREEN_TAG),
        contentPadding = PaddingValues(
            start = horizontalPad,
            end = horizontalPad,
            top = 8.dp,
            bottom = bottomClearance,
        ),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        item(key = "sources_group") {
            MusicSettingsSection(title = s.musicNavChooseChats) {
                MusicSettingsActionRow(
                    icon = TmIcons.Channel,
                    title = s.musicNavChooseChats,
                    subtitle = if (activeSourcesCount > 0) {
                        s.musicTileActiveSources(count = activeSourcesCount)
                    } else {
                        s.musicTileSourcesNone
                    },
                    onClick = onOpenSources,
                )
                MusicSettingsDivider()
                MusicSettingsToggleRow(icon = TmIcons.Refresh, title = s.musicSettingsAutoSync,
                    subtitle = s.musicSettingsAutoSyncSummary, checked = autoSync, onCheckedChange = onToggleAutoSync)
                MusicSettingsDivider()
                MusicSettingsToggleRow(icon = TmIcons.Refresh, title = s.musicSettingsCloudSync,
                    subtitle = s.musicSettingsCloudSyncSummary, checked = cloudSyncUi.enabled, onCheckedChange = cloudSyncUi.onToggle)
                if (cloudSyncUi.enabled) {
                    MusicSettingsDivider()
                    MusicSettingsActionRow(icon = TmIcons.Refresh, title = s.musicSettingsCloudSyncNow,
                        subtitle = when {
                            cloudSyncUi.running -> s.musicSettingsCloudSyncRunning
                            cloudSyncUi.failed -> s.musicSettingsCloudSyncError
                            cloudSyncUi.synced -> s.musicSettingsCloudSyncDone
                            else -> s.musicSettingsCloudSyncWaiting
                        }, enabled = !cloudSyncUi.running, onClick = cloudSyncUi.onSync)
                }
                MusicSettingsDivider()
                MusicSettingsActionRow(
                    icon = TmIcons.Refresh,
                    title = s.musicSourcesScanAll,
                    subtitle = s.musicSourcesEmpty,
                    enabled = activeSourcesCount > 0 && !isScanning,
                    onClick = onScanSourcesNow,
                )
            }
        }

        item(key = "metadata_group") {
            MusicSettingsSection(title = s.musicSettingsSubtitle) {
                MusicSettingsToggleRow(
                    icon = TmIcons.Audio,
                    title = s.musicSettingsLookupArtwork,
                    subtitle = s.musicSettingsLookupArtworkSummary,
                    checked = lookupArtwork,
                    onCheckedChange = onToggleLookupArtwork,
                )
                MusicSettingsDivider()
                MusicSettingsToggleRow(
                    icon = TmIcons.Subtitles,
                    title = s.musicSettingsLookupLyrics,
                    subtitle = s.musicSettingsLookupLyricsSummary,
                    checked = lookupLyrics,
                    onCheckedChange = onToggleLookupLyrics,
                )
            }
        }

        item(key = "gemini_music_settings") {
            MusicSettingsSection(title = s.musicGeminiTitle) { MusicGeminiSettings(organization, onOpenAnalyzed) }
        }

        item(key = "offline_group") {
            MusicSettingsSection(title = s.musicDownloadsTitle) {
                MusicSettingsToggleRow(
                    icon = TmIcons.Download,
                    title = s.musicSettingsWifiOnly,
                    subtitle = s.musicSettingsWifiOnlySummary,
                    checked = wifiOnlyDownloads,
                    onCheckedChange = onToggleWifiOnly,
                )
                MusicSettingsDivider()
                val storageSummary = buildList {
                    add(
                        if (offlineCount > 0) {
                            s.musicTileOfflineSaved(count = offlineCount)
                        } else {
                            s.musicTileOfflineNone
                        },
                    )
                    storageLabel?.takeIf { it.isNotBlank() }?.let(::add)
                }.joinToString(" | ")
                MusicSettingsActionRow(
                    icon = TmIcons.Folder,
                    title = s.musicDownloadsTitle,
                    subtitle = storageSummary,
                    onClick = onOpenDownloads,
                )
                MusicSettingsDivider()
                MusicSettingsActionRow(
                    icon = TmIcons.Delete,
                    title = s.musicSettingsClearCaches,
                    subtitle = sizes?.let { s.musicSettingsCacheSizes(artwork = s.formatter.size(it.first), lyrics = s.formatter.size(it.second)) }
                        ?: s.musicSettingsClearCachesSummary,
                    subtitleColor = if (cachesClearedNotice) Success else Tone.muted,
                    enabled = !clearing && sizes != null,
                    onClick = { confirmClear = true },
                )
            }
        }

        item(key = "general_group") {
            MusicSettingsSection(title = s.navSettings) {
                if (onSaveLogs != null) {
                    MusicSettingsActionRow(
                        icon = TmIcons.Logs,
                        title = s.logsSave,
                        subtitle = s.logsSaveDetail,
                        onClick = onSaveLogs,
                    )
                    MusicSettingsDivider()
                }
                MusicSettingsActionRow(
                    icon = TmIcons.Settings,
                    title = s.musicSettingsGeneralApp,
                    subtitle = s.musicSettingsGeneralAppSummary,
                    onClick = onOpenGeneralSettings,
                )
            }
        }
    }
}

@Composable
private fun MusicSettingsSection(
    title: String,
    content: @Composable ColumnScope.() -> Unit,
) {
    val shape = RoundedCornerShape(Corner.Large)
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            text = title,
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.SemiBold,
            color = Tone.accent,
            modifier = Modifier.padding(horizontal = 4.dp),
        )
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(shape)
                .background(Tone.surface)
                .border(1.dp, Tone.outline.copy(alpha = 0.55f), shape),
            content = content,
        )
    }
}

@Composable
private fun MusicSettingsDivider() {
    HorizontalDivider(
        modifier = Modifier.padding(horizontal = 14.dp),
        color = Tone.outline.copy(alpha = 0.25f),
    )
}

@Composable
private fun MusicSettingsActionRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
    onClick: () -> Unit,
    enabled: Boolean = true,
    subtitleColor: Color = Tone.muted,
) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val shape = RoundedCornerShape(Corner.Small)
    val fg = if (focused) Tone.onFocusFill else if (enabled) Tone.text else Tone.muted
    val sub = if (focused) Tone.onFocusFill.copy(alpha = 0.85f) else subtitleColor

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(if (focused) Tone.focusFill else Color.Transparent)
            .focusRing(focused = focused, shape = shape, filled = true, rest = Tone.surface)
            .clickable(
                interactionSource = interaction,
                indication = null,
                enabled = enabled,
                role = Role.Button,
                onClick = onClick,
            )
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = if (focused) fg else Tone.accent,
            modifier = Modifier.size(20.dp),
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.Medium,
                color = fg,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (subtitle.isNotBlank()) {
                Spacer(Modifier.height(2.dp))
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = sub,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Icon(
            imageVector = TmIcons.ChevronRight,
            contentDescription = null,
            tint = sub,
            modifier = Modifier.size(18.dp),
        )
    }
}

@Composable
private fun MusicSettingsToggleRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val shape = RoundedCornerShape(Corner.Small)
    val fg = if (focused) Tone.onFocusFill else Tone.text
    val sub = if (focused) Tone.onFocusFill.copy(alpha = 0.85f) else Tone.muted

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(if (focused) Tone.focusFill else Color.Transparent)
            .focusRing(focused = focused, shape = shape, filled = true, rest = Tone.surface)
            .clickable(
                interactionSource = interaction,
                indication = null,
                role = Role.Switch,
                onClick = { onCheckedChange(!checked) },
            )
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = if (focused) fg else Tone.accent,
            modifier = Modifier.size(20.dp),
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.Medium,
                color = fg,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(2.dp))
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = sub,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = SwitchDefaults.colors(
                checkedThumbColor = Tone.onAccent,
                checkedTrackColor = Tone.accent,
                uncheckedThumbColor = Tone.text,
                uncheckedTrackColor = Tone.surfaceHigh,
                uncheckedBorderColor = Tone.outline.copy(alpha = 0.55f),
            ),
        )
    }
}
