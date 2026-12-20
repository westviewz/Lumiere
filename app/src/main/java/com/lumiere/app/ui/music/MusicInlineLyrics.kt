package com.lumiere.app.ui.music

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.lumiere.app.music.MusicLyricsDocument
import com.lumiere.app.music.MusicPlaybackPhase
import com.lumiere.app.music.MusicQueueState
import com.lumiere.app.ui.i18n.LocalStrings
import com.lumiere.app.ui.icons.TmIcons
import com.lumiere.app.ui.theme.Corner
import com.lumiere.app.ui.theme.Tone
import kotlinx.coroutines.flow.StateFlow

internal const val MUSIC_NOW_LYRIC_LINE_TAG = "music-now-lyric-line"
internal const val MUSIC_NOW_LYRICS_CARD_TAG = "music-now-lyrics-card"

private data class LyricCursor(val index: Int, val inGap: Boolean)

@Composable
private fun activeLyricCursor(
    document: MusicLyricsDocument,
    positionFlow: StateFlow<Long>,
    playbackState: MusicQueueState,
): LyricCursor {
    val position = if (playbackState.phase == MusicPlaybackPhase.Playing) {
        positionFlow.collectAsStateWithLifecycle()
    } else {
        remember(playbackState.positionMs) { mutableLongStateOf(playbackState.positionMs) }
    }
    val cursor by remember(document, position) {
        derivedStateOf {
            val state = document.stateAt(position.value)
            LyricCursor(state.activeIndex, state.isInInstrumentalGap)
        }
    }
    return cursor
}

/** Current synchronized line directly beneath the artwork. Plain lyrics never pretend to be timed. */
@Composable
internal fun NowPlayingLyricLine(
    document: MusicLyricsDocument?,
    positionFlow: StateFlow<Long>,
    playbackState: MusicQueueState,
) {
    if (document?.hasSynced != true) return
    val cursor = activeLyricCursor(document, positionFlow, playbackState)
    if (cursor.inGap) return
    val line = document.syncedLines.getOrNull(cursor.index)?.text.orEmpty()
    if (line.isBlank()) return
    Text(
        text = line,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 10.dp)
            .testTag(MUSIC_NOW_LYRIC_LINE_TAG),
        style = MaterialTheme.typography.titleLarge,
        fontWeight = FontWeight.SemiBold,
        color = Tone.text,
        maxLines = 3,
        overflow = TextOverflow.Ellipsis,
    )
}

/** Scrolling Now Playing shows the current lyric and upcoming verses in a dedicated card. */
@Composable
internal fun NowPlayingLyricsCard(
    document: MusicLyricsDocument?,
    positionFlow: StateFlow<Long>,
    playbackState: MusicQueueState,
    onSeekTo: (Long) -> Unit,
    onExpand: () -> Unit,
) {
    if (document == null || (!document.hasSynced && !document.hasPlain)) return
    val s = LocalStrings.current
    val cursor = activeLyricCursor(document, positionFlow, playbackState)
    val shape = RoundedCornerShape(Corner.ExtraLarge)
    Column(
        Modifier.fillMaxWidth()
            .clip(shape)
            .background(Brush.verticalGradient(listOf(Tone.surfaceHigh, Tone.accent.copy(alpha = 0.16f), Tone.surface)))
            .border(1.dp, Tone.outline.copy(alpha = 0.6f), shape)
            .padding(18.dp)
            .testTag(MUSIC_NOW_LYRICS_CARD_TAG),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(s.musicLyricsTitle, style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold, color = Tone.text, modifier = Modifier.weight(1f))
            IconButton(onClick = onExpand, modifier = Modifier.testTag(MUSIC_NOW_LYRICS_BTN_TAG)) {
                Icon(TmIcons.Fullscreen, contentDescription = s.musicLyricsTitle, tint = Tone.accent,
                    modifier = Modifier.size(23.dp))
            }
        }
        if (document.hasSynced) {
            val start = (cursor.index + if (cursor.inGap) 1 else 0).coerceIn(0, document.syncedLines.lastIndex)
            for (index in start..minOf(start + 2, document.syncedLines.lastIndex)) {
                val line = document.syncedLines[index]
                val active = index == cursor.index && !cursor.inGap
                if (line.text.isBlank()) continue
                Text(
                    line.text,
                    modifier = Modifier.fillMaxWidth().clickable { onSeekTo(line.timeMs) }.padding(vertical = 4.dp),
                    style = if (active) MaterialTheme.typography.headlineSmall else MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold,
                    color = if (active) Tone.text else Tone.muted,
                )
            }
        } else {
            for (line in document.plainLines.filter { it.isNotBlank() }.take(3)) {
                Text(line, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold,
                    color = Tone.text, modifier = Modifier.fillMaxWidth())
            }
        }
    }
}
