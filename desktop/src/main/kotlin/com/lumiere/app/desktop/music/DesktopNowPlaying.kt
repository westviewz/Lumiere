package com.lumiere.app.desktop.music

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.lumiere.app.music.*
import com.lumiere.app.ui.i18n.LocalStrings
import com.lumiere.app.ui.icons.TmIcons
import com.lumiere.app.ui.theme.Tone

@Composable
internal fun DesktopNowPlaying(item: MusicQueueItem, track: MusicLibraryTrack?, playback: MusicQueueState,
    lyrics: MusicLyricsDocument?, session: DesktopMusicSession, onCollapse: () -> Unit, onQueue: () -> Unit, onLyrics: () -> Unit) {
    val s = LocalStrings.current
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onCollapse) { Icon(TmIcons.ChevronDown, s.commonBack) }
            Text(s.musicNowPlayingTitle, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(28.dp)) {
            Column(Modifier.weight(0.47f), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                DesktopMusicArt(track, Modifier.fillMaxWidth().aspectRatio(1f))
                val line = lyrics?.stateAt(playback.positionMs)
                if (line?.activeLine != null && !line.isInInstrumentalGap) {
                    Text(line.activeLine!!.text, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                }
            }
            Column(Modifier.weight(0.53f), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(item.title, style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
                Text(item.artist, style = MaterialTheme.typography.titleMedium, color = Tone.muted)
                if (item.album.isNotBlank()) Text(item.album, color = Tone.muted)
                if (playback.phase == MusicPlaybackPhase.Buffering) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                    Text(s.musicNowBuffering, color = Tone.muted)
                }
                playback.error?.let { Text(it.message, color = Tone.muted); TextButton(onClick = session::toggle) { Text(s.musicActionRetry) } }
                val duration = playback.effectiveDurationMs.coerceAtLeast(1L)
                var seeking by remember(item.stableId) { mutableStateOf<Float?>(null) }
                Slider(value = seeking ?: (playback.positionMs.toFloat()/duration).coerceIn(0f,1f),
                    onValueChange = { seeking = it },
                    onValueChangeFinished = { seeking?.let { session.seek((it * duration).toLong()) }; seeking = null })
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(formatDuration(playback.positionMs), color = Tone.muted)
                    Text(formatDuration(duration), color = Tone.muted)
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = session::shuffle) { Icon(TmIcons.Shuffle, s.musicActionShuffleAll, tint = if(playback.shuffleEnabled) Tone.accent else Tone.muted) }
                    IconButton(onClick = session::previous) { Icon(TmIcons.SkipPrevious, s.musicNowSkipPrevious) }
                    FilledIconButton(onClick = session::toggle, modifier = Modifier.size(60.dp)) {
                        Icon(if (playback.playWhenReady) TmIcons.PauseSolid else TmIcons.PlaySolid, s.musicNowPlay)
                    }
                    IconButton(onClick = session::next) { Icon(TmIcons.SkipNext, s.musicNowSkipNext) }
                    IconButton(onClick = session::repeat) { Icon(TmIcons.Repeat, playback.repeatMode.name, tint = if(playback.repeatMode == MusicRepeatMode.Off) Tone.muted else Tone.accent) }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(s.musicQueueTitle, modifier = Modifier.weight(1f))
                    OutlinedButton(onClick = onQueue) { Text(s.musicQueueTitle + " (" + playback.items.size + ")") }
                }
                var volume by remember { mutableFloatStateOf(1f) }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(TmIcons.Audio, null, modifier = Modifier.size(20.dp))
                    Slider(volume, { volume = it; session.volume((it*100).toInt()) })
                }
                if (lyrics != null && (lyrics.hasSynced || lyrics.hasPlain)) {
                    val lyricState = lyrics.stateAt(playback.positionMs)
                    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(Tone.surfaceHigh).padding(20.dp),
                        verticalArrangement = Arrangement.spacedBy(14.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(s.musicLyricsTitle, style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
                            IconButton(onClick = onLyrics) { Icon(TmIcons.Fullscreen, s.musicLyricsTitle) }
                        }
                        if (lyrics.hasSynced) {
                            val start = (lyricState.activeIndex + if(lyricState.isInInstrumentalGap) 1 else 0).coerceIn(0, lyrics.syncedLines.lastIndex)
                            for(index in start..minOf(start+2,lyrics.syncedLines.lastIndex)) {
                                val line = lyrics.syncedLines[index]
                                val active = index == lyricState.activeIndex && !lyricState.isInInstrumentalGap
                                Text(line.text, color = if(active) Tone.text else Tone.muted, fontWeight = FontWeight.Bold,
                                    style = MaterialTheme.typography.headlineSmall,
                                    modifier = Modifier.fillMaxWidth().clickable { session.seek(line.timeMs) })
                            }
                        } else lyrics.plainLines.filter { it.isNotBlank() }.take(3).forEach {
                            Text(it, style = MaterialTheme.typography.titleLarge)
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun DesktopFullLyrics(document: MusicLyricsDocument, positionMs: Long, onSeek: (Long) -> Unit, onClose: () -> Unit) {
    val s = LocalStrings.current
    val index = document.activeLineIndex(positionMs)
    val state = rememberLazyListState()
    LaunchedEffect(index) { if(index >= 0) state.scrollToItem((index-1).coerceAtLeast(0)) }
    AlertDialog(onDismissRequest = onClose, title = { Text(s.musicLyricsTitle) }, text = {
        LazyColumn(state = state, modifier = Modifier.heightIn(max = 520.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            if(document.hasSynced) itemsIndexed(document.syncedLines) { i, line ->
                Text(line.text, color = if(i == index) Tone.accent else Tone.text, style = MaterialTheme.typography.titleLarge,
                    fontWeight = if(i == index) FontWeight.Bold else FontWeight.Medium,
                    modifier = Modifier.fillMaxWidth().clickable { onSeek(line.timeMs) }.padding(8.dp))
            } else itemsIndexed(document.plainLines) { _, line -> Text(line, style = MaterialTheme.typography.titleLarge) }
        }
    }, confirmButton = { TextButton(onClick = onClose) { Text(s.commonClose) } })
}
