package com.lumiere.app.ui.music

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.lumiere.app.music.MusicArtworkCache
import com.lumiere.app.music.MusicBrowseCategory
import com.lumiere.app.music.MusicLibraryTrack
import com.lumiere.app.music.MusicMessageId
import com.lumiere.app.ui.i18n.LocalStrings
import com.lumiere.app.ui.theme.Corner
import com.lumiere.app.ui.theme.Tone
import com.lumiere.app.ui.theme.focusRing

internal fun LazyListScope.musicBrowseCards(
    categories: List<MusicBrowseCategory>,
    tracks: Map<MusicMessageId, MusicLibraryTrack>,
    artworkCache: MusicArtworkCache?,
    tv: Boolean,
    onSelect: (String) -> Unit,
) {
    val columns = if (tv) 4 else 2
    if (categories.isEmpty()) return
    item(key = "genre-browse-heading") {
        MusicSectionHeader(title = LocalStrings.current.musicBrowseCategories)
    }
    items(categories.chunked(columns), key = { "category-row:" + it.first().id }) { row ->
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            for (category in row) {
                val representative = remember(category, tracks) {
                    category.trackIds.take(50).asSequence().mapNotNull(tracks::get)
                        .firstOrNull { it.artworkCacheKey.isNotBlank() || it.thumbnailFileId > 0 || it.miniThumbnail != null }
                        ?: category.trackIds.firstOrNull()?.let(tracks::get)
                }
                CategoryCard(category, representative, artworkCache, Modifier.weight(1f)) { onSelect(category.id) }
            }
            repeat(columns - row.size) { Spacer(Modifier.weight(1f)) }
        }
    }
}

@Composable
private fun CategoryCard(
    category: MusicBrowseCategory,
    representative: MusicLibraryTrack?,
    artworkCache: MusicArtworkCache?,
    modifier: Modifier,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val shape = RoundedCornerShape(Corner.Medium)
    val colors = listOf(Color(0xFF7855AA), Color(0xFF298278), Color(0xFFB36D37),
        Color(0xFF416C9F), Color(0xFF995268), Color(0xFF507B4C))
    val tint = colors[(category.id.hashCode() and Int.MAX_VALUE) % colors.size]
    Box(
        modifier.height(118.dp).clip(shape)
            .background(Brush.linearGradient(listOf(Tone.surfaceHigh, tint.copy(alpha = 0.32f))))
            .border(1.dp, if (focused) Tone.accent else Tone.outline.copy(alpha = 0.6f), shape)
            .focusRing(focused = focused, shape = shape, filled = false, rest = Tone.surface)
            .clickable(interactionSource = interaction, indication = null, onClick = onClick)
            .padding(12.dp),
    ) {
        Column(Modifier.align(Alignment.TopStart).fillMaxWidth(0.73f)) {
            Text(category.label, color = Tone.text, style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Spacer(Modifier.height(5.dp))
            Text(LocalStrings.current.musicCountSongs(count = category.trackIds.size),
                style = MaterialTheme.typography.labelMedium, color = Tone.muted, maxLines = 1)
        }
        MusicArtworkThumb(
            artworkCache = artworkCache,
            artworkCacheKey = representative?.artworkCacheKey.orEmpty(),
            thumbnailFileId = representative?.thumbnailFileId ?: 0,
            miniThumbnail = representative?.miniThumbnail,
            trackId = representative?.stableId,
            title = category.label,
            modifier = Modifier.align(Alignment.BottomEnd).size(48.dp),
            cornerRadius = Corner.Small,
        )
    }
}
