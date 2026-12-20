package com.lumiere.app.ui.music

import android.content.ComponentCallbacks2
import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.compose.foundation.Image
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
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.runtime.key
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.lumiere.app.data.AccountStamp
import com.lumiere.app.data.Accounts
import com.lumiere.app.data.Td
import com.lumiere.app.data.valueOrNull
import com.lumiere.app.music.MusicMapper
import com.lumiere.app.music.MusicMessageId
import com.lumiere.app.music.MusicArtworkCache
import com.lumiere.app.music.MusicDownloadStage
import com.lumiere.app.music.MusicLibraryTrack
import com.lumiere.app.music.MusicOfflineEntry
import com.lumiere.app.ui.components.MediaArt
import com.lumiere.app.ui.components.TmButton
import com.lumiere.app.ui.components.TmDropdownMenu
import com.lumiere.app.ui.i18n.LocalStrings
import com.lumiere.app.ui.icons.TmIcons
import com.lumiere.app.ui.theme.Caution
import com.lumiere.app.ui.theme.Corner
import com.lumiere.app.ui.theme.Danger
import com.lumiere.app.ui.theme.Tone
import com.lumiere.app.ui.theme.focusRing
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.CancellationException
import java.io.File

internal const val MUSIC_OFFLINE_HERO_TAG = "music-offline-hero"
internal const val MUSIC_OFFLINE_PLAY_BTN_TAG = "music-offline-play-btn"
internal const val MUSIC_OFFLINE_DOWNLOADS_BTN_TAG = "music-offline-downloads-btn"
internal const val MUSIC_OFFLINE_RETRY_BTN_TAG = "music-offline-retry-btn"
internal const val MUSIC_OFFLINE_STRIP_TAG = "music-offline-strip"

internal fun formatMusicDuration(durationSec: Int): String {
    if (durationSec <= 0) return "--:--"
    val total = durationSec.coerceAtLeast(0)
    val h = total / 3600
    val m = (total % 3600) / 60
    val s = total % 60
    return if (h > 0) {
        "%d:%02d:%02d".format(h, m, s)
    } else {
        "%d:%02d".format(m, s)
    }
}

internal fun formatMusicDurationMs(positionMs: Long): String {
    val safeMs = positionMs.coerceAtLeast(0L)
    val sec = (safeMs / 1000L).toInt()
    val h = sec / 3600
    val m = (sec % 3600) / 60
    val s = sec % 60
    return if (h > 0) {
        "%d:%02d:%02d".format(h, m, s)
    } else {
        "%d:%02d".format(m, s)
    }
}

/**
 * Bounded in-memory LRU cache and downsampled decoder for Music artwork files so scrolling large
 * albums/lists never repeatedly hits disk, exhausts heap with full-res bitmaps, or floods IO.
 */
internal object MusicArtworkBitmapMemory {

    private const val MIN_BUDGET_BYTES = 4 * 1024 * 1024
    private const val MAX_BUDGET_BYTES = 20 * 1024 * 1024
    private const val DEFAULT_BUDGET_BYTES = 8 * 1024 * 1024

    @Volatile
    private var cache: LruCache<String, ImageBitmap> = newCache(DEFAULT_BUDGET_BYTES)

    @OptIn(ExperimentalCoroutinesApi::class)
    private val decodeDispatcher = Dispatchers.IO.limitedParallelism(3)

    private fun newCache(budgetBytes: Int): LruCache<String, ImageBitmap> =
        object : LruCache<String, ImageBitmap>(budgetBytes.coerceAtLeast(MIN_BUDGET_BYTES)) {
            override fun sizeOf(key: String, value: ImageBitmap): Int =
                (value.width.toLong() * value.height.toLong() * 4L)
                    .coerceIn(1L, Int.MAX_VALUE.toLong())
                    .toInt()
        }

    fun sizeFor(memoryClassMb: Int) {
        if (memoryClassMb <= 0) return
        val budget = (memoryClassMb.toLong() * 1024L * 1024L / 16L)
            .coerceIn(MIN_BUDGET_BYTES.toLong(), MAX_BUDGET_BYTES.toLong())
            .toInt()
        cache = newCache(budget)
    }

    @Suppress("DEPRECATION")
    fun trim(level: Int, lowEnd: Boolean) {
        val current = cache
        if (level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND ||
            (lowEnd && level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW)
        ) {
            current.evictAll()
        } else if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE) {
            current.trimToSize(current.size() / 2)
        }
    }

    fun clear() {
        cache.evictAll()
    }

    fun key(owner: AccountStamp, artworkCacheKey: String, maxPx: Int): String =
        "${owner.folder.orEmpty()}|$artworkCacheKey|$maxPx"

    fun peek(owner: AccountStamp, artworkCacheKey: String, maxPx: Int): ImageBitmap? {
        if (artworkCacheKey.isBlank()) return null
        return cache.get(key(owner, artworkCacheKey, maxPx))
    }

    suspend fun loadSampled(
        artworkCache: MusicArtworkCache,
        artworkCacheKey: String,
        owner: AccountStamp,
        maxPx: Int,
    ): ImageBitmap? {
        if (artworkCacheKey.isBlank()) return null
        peek(owner, artworkCacheKey, maxPx)?.let { return it }
        return withContext(decodeDispatcher) {
            peek(owner, artworkCacheKey, maxPx)?.let { return@withContext it }
            val file: File = runCatching { artworkCache.imageByKey(artworkCacheKey, owner) }.getOrNull()
                ?: return@withContext null
            if (!file.isFile) return@withContext null
            val decoded = decodeSampledFile(file.absolutePath, maxPx) ?: return@withContext null
            cache.put(key(owner, artworkCacheKey, maxPx), decoded)
            decoded
        }
    }

    private val telegramSlots = Semaphore(3)

    /** A TDLib file ID is temporary. Fetch the thumbnail from the song message on the same session,
     * then cache the actual image by stable song identity, never by a reused Telegram file ID. */
    suspend fun loadVerifiedTelegramCover(
        artworkCache: MusicArtworkCache,
        id: MusicMessageId,
        owner: AccountStamp,
        maxPx: Int,
        online: Boolean,
    ): ImageBitmap? = withContext(decodeDispatcher) {
        val identity = "lumiere-telegram-song-cover-v1:${id.storageKey}"
        val memoryKey = key(owner, identity, maxPx)
        if (owner != Accounts.stamp) return@withContext null
        cache.get(memoryKey)?.let { return@withContext it }
        artworkCache.imageForUrl(identity, owner)?.let { file ->
            decodeSampledFile(file.absolutePath, maxPx)?.let { bitmap ->
                if (owner == Accounts.stamp) { cache.put(memoryKey, bitmap); return@withContext bitmap }
            }
        }
        if (!online) return@withContext null
        telegramSlots.withPermit {
            try {
                cache.get(memoryKey)?.let { return@withPermit it }
                val session = Td.sessionFor(owner, 5_000L) ?: return@withPermit null
                val message = session.client.getMessage(id.chatId, id.messageId).valueOrNull ?: return@withPermit null
                if (!session.isCurrent() || message.chatId != id.chatId || message.id != id.messageId) return@withPermit null
                val track = MusicMapper.fromMessage(message, profileFolder = owner.folder) ?: return@withPermit null
                val thumbnail = track.thumbnailFileId.takeIf { it > 0 } ?: return@withPermit null
                val file = withTimeoutOrNull(12_000L) {
                    session.client.downloadFile(thumbnail, 1, 0, 0, true).valueOrNull
                } ?: return@withPermit null
                if (!session.isCurrent() || owner != Accounts.stamp || file.id != thumbnail || !file.local.isDownloadingCompleted) return@withPermit null
                val local = File(file.local.path)
                if (!local.isFile || local.length() !in 1L..8_000_000L) return@withPermit null
                val bitmap = decodeSampledFile(local.absolutePath, maxPx) ?: return@withPermit null
                if (!session.isCurrent() || owner != Accounts.stamp) return@withPermit null
                artworkCache.putImage(identity, local.readBytes(), owner)
                cache.put(memoryKey, bitmap)
                bitmap
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { null }
        }
    }

    private fun decodeSampledFile(path: String, maxPx: Int): ImageBitmap? = runCatching {
        val safeMax = maxPx.coerceIn(64, 1024)
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, bounds)
        val outW = bounds.outWidth
        val outH = bounds.outHeight
        if (outW <= 0 || outH <= 0) return@runCatching null
        var inSample = 1
        while ((outW / (inSample * 2)) >= safeMax || (outH / (inSample * 2)) >= safeMax) {
            inSample *= 2
        }
        val opts = BitmapFactory.Options().apply {
            inSampleSize = inSample.coerceAtLeast(1)
        }
        BitmapFactory.decodeFile(path, opts)?.asImageBitmap()
    }.getOrNull()
}

@Composable
internal fun MusicArtworkThumb(
    artworkCache: MusicArtworkCache?,
    artworkCacheKey: String,
    thumbnailFileId: Int,
    miniThumbnail: ByteArray?,
    title: String,
    modifier: Modifier = Modifier,
    cornerRadius: Dp = Corner.Small,
    isActive: Boolean = false,
    owner: AccountStamp = Accounts.stamp,
    maxDecodePx: Int = 192,
    placeholderIconSize: Dp = 22.dp,
    onThumbnailMissing: (() -> Unit)? = null,
    trackId: MusicMessageId? = null,
) {
    val shape = RoundedCornerShape(cornerRadius)
    var cachedBitmap by remember(artworkCache, artworkCacheKey, owner, maxDecodePx) {
        mutableStateOf(
            if (artworkCache != null && artworkCacheKey.isNotBlank()) {
                MusicArtworkBitmapMemory.peek(owner, artworkCacheKey, maxDecodePx)
            } else {
                null
            },
        )
    }
    LaunchedEffect(artworkCache, artworkCacheKey, owner, maxDecodePx) {
        if (cachedBitmap == null && artworkCache != null && artworkCacheKey.isNotBlank()) {
            cachedBitmap = MusicArtworkBitmapMemory.loadSampled(
                artworkCache = artworkCache,
                artworkCacheKey = artworkCacheKey,
                owner = owner,
                maxPx = maxDecodePx,
            )
        }
    }

    val connected by Td.connected.collectAsStateWithLifecycle()
    var verifiedBitmap by remember(artworkCache, trackId, owner, maxDecodePx) { mutableStateOf<ImageBitmap?>(null) }
    LaunchedEffect(artworkCache, trackId, owner, maxDecodePx, thumbnailFileId, connected, cachedBitmap) {
        if (cachedBitmap == null && verifiedBitmap == null && artworkCache != null && trackId != null && thumbnailFileId > 0) {
            verifiedBitmap = MusicArtworkBitmapMemory.loadVerifiedTelegramCover(artworkCache, trackId, owner, maxDecodePx, connected)
            if (connected && verifiedBitmap == null) onThumbnailMissing?.invoke()
        }
    }
    val shown = cachedBitmap ?: verifiedBitmap
    val borderColor = if (isActive) Tone.accent else Tone.outline.copy(alpha = 0.55f)
    Box(
        modifier = modifier
            .clip(shape)
            .background(Tone.surfaceHigh)
            .border(1.dp, borderColor, shape),
        contentAlignment = Alignment.Center,
    ) {
        when {
            shown != null -> Image(
                bitmap = shown,
                contentDescription = title,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
            miniThumbnail != null && miniThumbnail.isNotEmpty() -> key(trackId, miniThumbnail) {
                MediaArt(miniThumbnail = miniThumbnail, thumbnailFileId = 0, modifier = Modifier.fillMaxSize(),
                    fallback = { MusicArtworkPlaceholder(title = title, isActive = isActive, iconSize = placeholderIconSize) })
            }
            else -> MusicArtworkPlaceholder(title = title, isActive = isActive, iconSize = placeholderIconSize)
        }
    }
}

@Composable
private fun MusicArtworkPlaceholder(
    title: String,
    isActive: Boolean,
    iconSize: Dp = 22.dp,
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(if (isActive) Tone.accent.copy(alpha = 0.14f) else Tone.surfaceHigh),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = TmIcons.MusicMode,
            contentDescription = title,
            tint = if (isActive) Tone.accent else Tone.muted,
            modifier = Modifier.size(iconSize),
        )
    }
}

@Composable
internal fun MusicSectionHeader(
    title: String,
    modifier: Modifier = Modifier,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
) {
    Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
            color = Tone.text,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        if (actionLabel != null && onAction != null) {
            MusicPillAction(
                label = actionLabel,
                onClick = onAction,
            )
        }
    }
}

@Composable
internal fun MusicPillAction(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    selected: Boolean = false,
    focusRequester: FocusRequester? = null,
) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val bg = when {
        selected -> Tone.accent
        focused -> Tone.focusFill
        else -> Tone.surfaceHigh
    }
    val fg = when {
        selected -> Tone.onAccent
        focused -> Tone.onFocusFill
        else -> Tone.text
    }
    val shape = CircleShape
    Row(
        modifier = modifier
            .then(if (focusRequester != null) Modifier.focusRequester(focusRequester) else Modifier)
            .clip(shape)
            .background(bg)
            .border(1.dp, if (selected) Tone.accent else Tone.outline.copy(alpha = 0.55f), shape)
            .focusRing(focused = focused, shape = shape, filled = true, rest = bg)
            .clickable(
                interactionSource = interaction,
                indication = null,
                role = Role.Button,
                onClick = onClick,
            )
            .semantics { this.selected = selected }
            .padding(horizontal = 12.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (icon != null) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = fg,
                modifier = Modifier.size(16.dp),
            )
        }
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.Medium,
            color = fg,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun MusicOfflineHeroCard(
    offlineCount: Int,
    isRetrying: Boolean,
    retryFeedback: String?,
    onPlayOffline: () -> Unit,
    onOpenDownloads: () -> Unit,
    onRetry: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val s = LocalStrings.current
    val shape = RoundedCornerShape(Corner.Large)
    Column(
        modifier = modifier
            .fillMaxWidth()
            .testTag(MUSIC_OFFLINE_HERO_TAG)
            .clip(shape)
            .background(Tone.surface)
            .border(1.dp, Caution.copy(alpha = 0.45f), shape)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Icon(
                imageVector = TmIcons.WifiOff,
                contentDescription = null,
                tint = Caution,
                modifier = Modifier.size(20.dp),
            )
            Text(
                text = s.musicOfflineTitle,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                color = Tone.text,
                modifier = Modifier.weight(1f),
            )
            if (isRetrying) {
                CircularProgressIndicator(
                    modifier = Modifier.size(16.dp),
                    strokeWidth = 2.dp,
                    color = Tone.accent,
                )
            }
        }
        Text(
            text = when {
                !retryFeedback.isNullOrBlank() -> retryFeedback
                offlineCount > 0 -> s.musicOfflineBodySaved(count = offlineCount)
                else -> s.musicOfflineBodyEmpty
            },
            style = MaterialTheme.typography.bodySmall,
            color = if (!retryFeedback.isNullOrBlank()) Caution else Tone.muted,
        )
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (offlineCount > 0) {
                MusicPillAction(
                    label = s.musicOfflinePlay,
                    icon = TmIcons.PlaySolid,
                    selected = true,
                    onClick = onPlayOffline,
                    modifier = Modifier.testTag(MUSIC_OFFLINE_PLAY_BTN_TAG),
                )
            }
            MusicPillAction(
                label = s.musicOfflineDownloadsBtn,
                icon = TmIcons.Download,
                selected = false,
                onClick = onOpenDownloads,
                modifier = Modifier.testTag(MUSIC_OFFLINE_DOWNLOADS_BTN_TAG),
            )
            MusicPillAction(
                label = if (isRetrying) s.musicOfflineChecking else s.musicActionRetry,
                icon = TmIcons.Refresh,
                selected = false,
                onClick = onRetry,
                modifier = Modifier.testTag(MUSIC_OFFLINE_RETRY_BTN_TAG),
            )
        }
    }
}

@Composable
internal fun MusicOfflineStrip(
    isRetrying: Boolean,
    retryFeedback: String?,
    showDownloadsButton: Boolean,
    onOpenDownloads: () -> Unit,
    onRetry: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val s = LocalStrings.current
    val shape = RoundedCornerShape(Corner.Medium)
    Row(
        modifier = modifier
            .fillMaxWidth()
            .testTag(MUSIC_OFFLINE_STRIP_TAG)
            .clip(shape)
            .background(Tone.surface)
            .border(1.dp, Caution.copy(alpha = 0.4f), shape)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(
            imageVector = TmIcons.WifiOff,
            contentDescription = null,
            tint = Caution,
            modifier = Modifier.size(16.dp),
        )
        Text(
            text = retryFeedback?.takeIf { it.isNotBlank() } ?: s.musicOfflineTitle,
            style = MaterialTheme.typography.bodySmall,
            color = Tone.text,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        if (showDownloadsButton) {
            MusicPillAction(
                label = s.musicOfflineDownloadsBtn,
                icon = TmIcons.Download,
                onClick = onOpenDownloads,
            )
        }
        MusicPillAction(
            label = if (isRetrying) s.musicOfflineChecking else s.musicActionRetry,
            icon = TmIcons.Refresh,
            onClick = onRetry,
        )
    }
}

@Composable
internal fun MusicEmptyCard(
    title: String,
    body: String,
    icon: ImageVector,
    modifier: Modifier = Modifier,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
    focusRequester: FocusRequester? = null,
) {
    val shape = RoundedCornerShape(Corner.Large)
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(shape)
            .background(Tone.surface)
            .border(1.dp, Tone.outline, shape)
            .padding(horizontal = 20.dp, vertical = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(
            modifier = Modifier
                .size(52.dp)
                .clip(CircleShape)
                .background(Tone.accent.copy(alpha = 0.14f))
                .border(1.dp, Tone.accent.copy(alpha = 0.35f), CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = Tone.accent,
                modifier = Modifier.size(24.dp),
            )
        }
        Text(
            text = title,
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
            color = Tone.text,
            textAlign = TextAlign.Center,
        )
        Text(
            text = body,
            style = MaterialTheme.typography.bodyMedium,
            color = Tone.muted,
            textAlign = TextAlign.Center,
            modifier = Modifier.widthIn(max = 420.dp),
        )
        if (actionLabel != null && onAction != null) {
            Spacer(Modifier.height(4.dp))
            TmButton(
                onClick = onAction,
                modifier = if (focusRequester != null) Modifier.focusRequester(focusRequester) else Modifier,
            ) {
                Text(actionLabel)
            }
        }
    }
}

@Composable
internal fun MusicBackHeader(
    title: String,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    trailing: (@Composable RowScope.() -> Unit)? = null,
    backIcon: ImageVector = TmIcons.ArrowBack,
) {
    val s = LocalStrings.current
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(
            modifier = Modifier
                .size(40.dp)
                .clip(CircleShape)
                .background(if (focused) Tone.focusFill else Tone.surfaceHigh)
                .border(1.dp, Tone.outline.copy(alpha = 0.55f), CircleShape)
                .focusRing(focused = focused, shape = CircleShape, filled = true, rest = Tone.surfaceHigh)
                .clickable(
                    interactionSource = interaction,
                    indication = null,
                    role = Role.Button,
                    onClickLabel = s.commonBack,
                    onClick = onBack,
                ),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = backIcon,
                contentDescription = s.commonBack,
                tint = if (focused) Tone.onFocusFill else Tone.text,
                modifier = Modifier.size(20.dp),
            )
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold,
                color = Tone.text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (!subtitle.isNullOrBlank()) {
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = Tone.muted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (trailing != null) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                content = trailing,
            )
        }
    }
}

@Composable
internal fun MusicTrackRow(
    track: MusicLibraryTrack,
    artworkCache: MusicArtworkCache?,
    onPlay: () -> Unit,
    modifier: Modifier = Modifier,
    isCurrent: Boolean = false,
    offlineEntry: MusicOfflineEntry? = null,
    subtitleOverride: String? = null,
    onPlayNext: (() -> Unit)? = null,
    onAddToQueue: (() -> Unit)? = null,
    onAddToPlaylist: (() -> Unit)? = null,
    onToggleOffline: (() -> Unit)? = null,
    onCancelOffline: (() -> Unit)? = null,
    onRemoveManual: (() -> Unit)? = null,
    onRequestArtworkEnrich: ((MusicLibraryTrack) -> Unit)? = null,
    extraMenuContent: (@Composable (close: () -> Unit) -> Unit)? = null,
    onlineEpoch: Int = 0,
    dimmedOffline: Boolean = false,
    analysisLabel: String? = null,
) {
    val s = LocalStrings.current
    LaunchedEffect(track.stableId, track.artworkCacheKey, track.thumbnailFileId, onlineEpoch) {
        if (onRequestArtworkEnrich != null &&
            track.artworkCacheKey.isBlank() &&
            track.thumbnailFileId <= 0 &&
            track.isActiveInLibrary
        ) {
            onRequestArtworkEnrich(track)
        }
    }

    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    var menuOpen by remember { mutableStateOf(false) }
    val hasMenu = onPlayNext != null || onAddToQueue != null || onAddToPlaylist != null ||
        onToggleOffline != null || onCancelOffline != null || (track.manual && onRemoveManual != null) || extraMenuContent != null

    val rowShape = RoundedCornerShape(Corner.Medium)
    val bg = when {
        focused -> Tone.focusFill
        isCurrent -> Tone.accent.copy(alpha = 0.12f)
        else -> Tone.surface
    }
    val titleColor = when {
        focused -> Tone.onFocusFill
        isCurrent -> Tone.accent
        else -> Tone.text
    }
    val metaColor = if (focused) Tone.onFocusFill.copy(alpha = 0.85f) else Tone.muted
    val artistLabel = track.artist.ifBlank { s.musicUnknownArtist }
    val durationLabel = formatMusicDuration(track.durationSec)
    val metaText = subtitleOverride ?: buildString {
        append(artistLabel)
        if (track.album.isNotBlank()) {
            append(" | ")
            append(track.album)
        }
        if (track.format.isNotBlank()) {
            append(" | ")
            append(track.format)
        }
        append(" | ")
        append(durationLabel)
        if (dimmedOffline) {
            append(" | ")
            append(s.musicOfflineNeedsInternet)
        }
    }

    Row(
        modifier = modifier
            .fillMaxWidth()
            .then(if (dimmedOffline) Modifier.alpha(0.62f) else Modifier)
            .clip(rowShape)
            .background(bg)
            .border(
                width = 1.dp,
                color = if (isCurrent) Tone.accent.copy(alpha = 0.45f) else Tone.outline.copy(alpha = 0.55f),
                shape = rowShape,
            )
            .focusRing(focused = focused, shape = rowShape, filled = true, rest = bg)
            .clickable(
                interactionSource = interaction,
                indication = null,
                role = Role.Button,
                onClick = onPlay,
            )
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        MusicArtworkThumb(
            artworkCache = artworkCache,
            artworkCacheKey = track.artworkCacheKey,
            thumbnailFileId = track.thumbnailFileId,
            miniThumbnail = track.miniThumbnail,
            trackId = track.stableId,
            title = track.title,
            modifier = Modifier.size(48.dp),
            cornerRadius = Corner.Small,
            isActive = isCurrent,
            onThumbnailMissing = onRequestArtworkEnrich?.let { enrich -> { enrich(track) } },
        )

        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = track.title.ifBlank { s.musicUntitledTrack },
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = if (isCurrent) FontWeight.SemiBold else FontWeight.Medium,
                color = titleColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(2.dp))
            Text(
                text = metaText,
                style = MaterialTheme.typography.bodySmall,
                color = metaColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (!analysisLabel.isNullOrBlank()) Text(analysisLabel, style = MaterialTheme.typography.bodySmall,
                color = if (focused) Tone.onFocusFill else Tone.accent, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }

        OfflineStageGlyph(offlineEntry)

        if (hasMenu) {
            Box {
                IconButton(
                    onClick = { menuOpen = true },
                    modifier = Modifier.size(36.dp),
                ) {
                    Icon(
                        imageVector = TmIcons.MoreVert,
                        contentDescription = s.musicActionAddPlaylist,
                        tint = if (focused) Tone.onFocusFill else Tone.muted,
                        modifier = Modifier.size(18.dp),
                    )
                }
                TmDropdownMenu(
                    expanded = menuOpen,
                    onDismissRequest = { menuOpen = false },
                ) {
                    extraMenuContent?.invoke { menuOpen = false }
                    if (onPlayNext != null) {
                        DropdownMenuItem(
                            text = { Text(s.musicActionPlayNext, color = Tone.text) },
                            leadingIcon = { Icon(TmIcons.Play, contentDescription = null, tint = Tone.text, modifier = Modifier.size(18.dp)) },
                            onClick = { menuOpen = false; onPlayNext() },
                        )
                    }
                    if (onAddToQueue != null) {
                        DropdownMenuItem(
                            text = { Text(s.musicActionQueueAdd, color = Tone.text) },
                            leadingIcon = { Icon(TmIcons.List, contentDescription = null, tint = Tone.text, modifier = Modifier.size(18.dp)) },
                            onClick = { menuOpen = false; onAddToQueue() },
                        )
                    }
                    if (onAddToPlaylist != null) {
                        DropdownMenuItem(
                            text = { Text(s.musicActionAddPlaylist, color = Tone.text) },
                            leadingIcon = { Icon(TmIcons.Add, contentDescription = null, tint = Tone.text, modifier = Modifier.size(18.dp)) },
                            onClick = { menuOpen = false; onAddToPlaylist() },
                        )
                    }
                    if ((onToggleOffline != null || onCancelOffline != null) && track.canBeSaved) {
                        val stage = offlineEntry?.stage
                        val isCancelable = stage != null && (
                            stage.isActiveTransfer ||
                                stage == MusicDownloadStage.Paused ||
                                stage == MusicDownloadStage.Failed ||
                                stage == MusicDownloadStage.FileMissing
                            )
                        val isSaved = offlineEntry?.isOfflineReady == true
                        when {
                            isCancelable -> DropdownMenuItem(
                                text = { Text(s.musicActionCancelDownload, color = Danger) },
                                leadingIcon = {
                                    Icon(
                                        imageVector = TmIcons.Close,
                                        contentDescription = null,
                                        tint = Danger,
                                        modifier = Modifier.size(18.dp),
                                    )
                                },
                                onClick = {
                                    menuOpen = false
                                    (onCancelOffline ?: onToggleOffline)?.invoke()
                                },
                            )
                            isSaved && onToggleOffline != null -> DropdownMenuItem(
                                text = { Text(s.musicActionRemoveOffline, color = Tone.text) },
                                leadingIcon = {
                                    Icon(
                                        imageVector = TmIcons.Delete,
                                        contentDescription = null,
                                        tint = Danger,
                                        modifier = Modifier.size(18.dp),
                                    )
                                },
                                onClick = { menuOpen = false; onToggleOffline() },
                            )
                            onToggleOffline != null -> DropdownMenuItem(
                                text = { Text(s.musicActionDownloadOffline, color = Tone.text) },
                                leadingIcon = {
                                    Icon(
                                        imageVector = TmIcons.Download,
                                        contentDescription = null,
                                        tint = Tone.accent,
                                        modifier = Modifier.size(18.dp),
                                    )
                                },
                                onClick = { menuOpen = false; onToggleOffline() },
                            )
                        }
                    }
                    if (onRequestArtworkEnrich != null) {
                        DropdownMenuItem(
                            text = { Text(s.musicArtworkRefresh, color = Tone.text) },
                            leadingIcon = { Icon(TmIcons.Refresh, contentDescription = null, tint = Tone.text, modifier = Modifier.size(18.dp)) },
                            onClick = { menuOpen = false; onRequestArtworkEnrich(track) },
                        )
                    }
                    if (track.manual && onRemoveManual != null) {
                        DropdownMenuItem(
                            text = { Text(s.musicActionRemoveManual, color = Danger) },
                            leadingIcon = { Icon(TmIcons.Delete, contentDescription = null, tint = Danger, modifier = Modifier.size(18.dp)) },
                            onClick = { menuOpen = false; onRemoveManual() },
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun OfflineStageGlyph(entry: MusicOfflineEntry?) {
    if (entry == null) return
    when (entry.stage) {
        MusicDownloadStage.Completed -> Icon(
            imageVector = TmIcons.CheckCircle,
            contentDescription = LocalStrings.current.musicDownloadsSaved,
            tint = Tone.accent,
            modifier = Modifier.size(18.dp),
        )
        MusicDownloadStage.Queued,
        MusicDownloadStage.Running,
        MusicDownloadStage.Moving,
        -> CircularProgressIndicator(
            modifier = Modifier.size(16.dp),
            strokeWidth = 2.dp,
            color = Tone.accent,
        )
        MusicDownloadStage.Failed,
        MusicDownloadStage.FileMissing,
        -> Icon(
            imageVector = TmIcons.Warning,
            contentDescription = LocalStrings.current.musicDownloadsFailed,
            tint = Danger,
            modifier = Modifier.size(18.dp),
        )
        MusicDownloadStage.Paused,
        MusicDownloadStage.WaitingForNetwork,
        MusicDownloadStage.WaitingForWifi,
        -> Icon(
            imageVector = TmIcons.Download,
            contentDescription = LocalStrings.current.musicDownloadsPaused,
            tint = Tone.muted,
            modifier = Modifier.size(18.dp),
        )
    }
}
