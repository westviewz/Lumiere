package com.lumiere.app.ui.music

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import com.lumiere.app.music.MusicMessageId

/** Primary navigation destinations inside Music Mode, independent of Video Mode. */
enum class MusicTab {
    Home,
    Library,
    Search,
    Downloads,
}

/** Sub-views inside the Music Library browser. */
enum class MusicLibrarySection {
    AllSongs,
    RecentlyAdded,
    RecentlyPlayed,
    Albums,
    Artists,
    Playlists,
}

/** Secondary and full-screen overlays navigated inside Music Mode. */
sealed interface MusicDestination {
    data object Sources : MusicDestination
    data class ArtistDetail(val artistKey: String, val displayName: String) : MusicDestination
    data class AlbumDetail(val albumKey: String, val displayName: String) : MusicDestination
    data class PlaylistDetail(val playlistId: String) : MusicDestination
    data class SourceDetail(val chatId: Long, val topicId: Int = 0, val displayName: String) : MusicDestination
    data object Settings : MusicDestination
    data object NowPlaying : MusicDestination
    data object Lyrics : MusicDestination
    data object Queue : MusicDestination
    data class ManualAddInChat(val chatId: Long, val chatTitle: String, val topicId: Int = 0) : MusicDestination
}

/**
 * Independent saveable navigation controller for Music Mode so switching between Video and Music
 * (or configuration changes / Settings visits) restores the viewer's Music place intact.
 */
@Stable
class MusicNavState internal constructor(
    initialTab: MusicTab = MusicTab.Home,
    initialLibrarySection: MusicLibrarySection = MusicLibrarySection.AllSongs,
    initialStack: List<MusicDestination> = emptyList(),
) {
    var tab by mutableStateOf(initialTab)
        internal set

    var librarySection by mutableStateOf(initialLibrarySection)
        internal set

    val backStack = mutableStateListOf<MusicDestination>().apply {
        addAll(initialStack)
    }

    /** Library sort/filter search query preserved across detail drill-downs. */
    var libraryQuery by mutableStateOf("")
    var searchQuery by mutableStateOf("")
    var searchCategoryId by mutableStateOf<String?>(null)

    fun openCategory(id: String) {
        selectTab(MusicTab.Search)
        searchQuery = ""
        searchCategoryId = id
    }

    val currentDestination: MusicDestination?
        get() = backStack.lastOrNull()

    val isFullPlayerSurface: Boolean
        get() = when (currentDestination) {
            MusicDestination.NowPlaying,
            MusicDestination.Lyrics,
            MusicDestination.Queue,
            -> true
            else -> false
        }

    val canGoBack: Boolean
        get() = backStack.isNotEmpty() || tab != MusicTab.Home

    fun selectTab(next: MusicTab) {
        tab = next
        backStack.clear()
    }

    fun openLibrary(section: MusicLibrarySection = MusicLibrarySection.AllSongs) {
        tab = MusicTab.Library
        librarySection = section
        backStack.clear()
    }

    fun openSources() {
        pushUniqueTop(MusicDestination.Sources)
    }

    fun openSettings() {
        pushUniqueTop(MusicDestination.Settings)
    }

    fun openManualChatTracks(chatId: Long, chatTitle: String, topicId: Int = 0) {
        val target = MusicDestination.ManualAddInChat(chatId, chatTitle, topicId)
        if (currentDestination != target) backStack.add(target)
    }

    fun openArtist(artistKey: String, displayName: String) {
        val target = MusicDestination.ArtistDetail(artistKey, displayName)
        if (currentDestination != target) backStack.add(target)
    }

    fun openAlbum(albumKey: String, displayName: String) {
        val target = MusicDestination.AlbumDetail(albumKey, displayName)
        if (currentDestination != target) backStack.add(target)
    }

    fun openPlaylist(playlistId: String) {
        val target = MusicDestination.PlaylistDetail(playlistId)
        if (currentDestination != target) backStack.add(target)
    }

    fun openSource(chatId: Long, topicId: Int, displayName: String) {
        val target = MusicDestination.SourceDetail(chatId, topicId, displayName)
        if (currentDestination != target) backStack.add(target)
    }

    fun openNowPlaying() {
        val top = currentDestination
        if (top == MusicDestination.Lyrics || top == MusicDestination.Queue) {
            while (backStack.isNotEmpty() && backStack.last() != MusicDestination.NowPlaying) {
                backStack.removeAt(backStack.lastIndex)
            }
            if (backStack.lastOrNull() != MusicDestination.NowPlaying) {
                backStack.add(MusicDestination.NowPlaying)
            }
            return
        }
        if (top != MusicDestination.NowPlaying) {
            backStack.add(MusicDestination.NowPlaying)
        }
    }

    fun openLyrics() {
        if (currentDestination != MusicDestination.Lyrics) {
            backStack.add(MusicDestination.Lyrics)
        }
    }

    fun openQueue() {
        if (currentDestination != MusicDestination.Queue) {
            backStack.add(MusicDestination.Queue)
        }
    }

    fun popBack(): Boolean {
        if (backStack.isEmpty() && tab == MusicTab.Search && searchCategoryId != null) {
            searchCategoryId = null
            return true
        }
        if (backStack.isNotEmpty()) {
            backStack.removeAt(backStack.lastIndex)
            return true
        }
        if (tab != MusicTab.Home) {
            tab = MusicTab.Home
            return true
        }
        return false
    }

    private fun pushUniqueTop(destination: MusicDestination) {
        if (currentDestination != destination) backStack.add(destination)
    }

    companion object {
        private fun encodeDestination(dest: MusicDestination): String = when (dest) {
            MusicDestination.Sources -> "S"
            MusicDestination.Settings -> "G"
            is MusicDestination.ArtistDetail -> "A|${dest.artistKey}|${dest.displayName}"
            is MusicDestination.AlbumDetail -> "B2|${dest.albumKey.length}|${dest.albumKey}|${dest.displayName}"
            is MusicDestination.PlaylistDetail -> "P|${dest.playlistId}"
            is MusicDestination.SourceDetail -> "D|${dest.chatId}|${dest.topicId}|${dest.displayName}"
            MusicDestination.NowPlaying -> "N"
            MusicDestination.Lyrics -> "L"
            MusicDestination.Queue -> "Q"
            is MusicDestination.ManualAddInChat -> "M|${dest.chatId}|${dest.topicId}|${dest.chatTitle}"
        }

        private fun decodeDestination(raw: String): MusicDestination? = when {
            raw == "S" -> MusicDestination.Sources
            raw == "G" -> MusicDestination.Settings
            raw == "N" -> MusicDestination.NowPlaying
            raw == "L" -> MusicDestination.Lyrics
            raw == "Q" -> MusicDestination.Queue
            raw.startsWith("A|") -> {
                val rest = raw.drop(2)
                val sep = rest.indexOf('|')
                if (sep > 0) MusicDestination.ArtistDetail(rest.substring(0, sep), rest.substring(sep + 1)) else null
            }
            raw.startsWith("B2|") -> {
                val rest = raw.drop(3)
                val firstSep = rest.indexOf('|')
                val keyLen = if (firstSep > 0) rest.substring(0, firstSep).toIntOrNull() else null
                val afterLen = if (firstSep > 0) rest.substring(firstSep + 1) else ""
                if (keyLen != null && keyLen in 1..afterLen.length) {
                    val key = afterLen.substring(0, keyLen)
                    val remainder = afterLen.substring(keyLen)
                    val title = if (remainder.startsWith('|')) remainder.drop(1) else remainder
                    MusicDestination.AlbumDetail(key, title)
                } else null
            }
            raw.startsWith("B|") -> {
                val rest = raw.drop(2)
                val sep = rest.lastIndexOf('|')
                if (sep > 0) MusicDestination.AlbumDetail(rest.substring(0, sep), rest.substring(sep + 1)) else null
            }
            raw.startsWith("P|") -> MusicDestination.PlaylistDetail(raw.drop(2))
            raw.startsWith("D|") -> {
                val parts = raw.split('|', limit = 4)
                val chatId = parts.getOrNull(1)?.toLongOrNull()
                val topicId = parts.getOrNull(2)?.toIntOrNull() ?: 0
                val title = parts.getOrNull(3).orEmpty()
                if (chatId != null) MusicDestination.SourceDetail(chatId, topicId, title) else null
            }
            raw.startsWith("M|") -> {
                val parts = raw.split('|', limit = 4)
                val chatId = parts.getOrNull(1)?.toLongOrNull()
                val topicId = parts.getOrNull(2)?.toIntOrNull() ?: 0
                val title = parts.getOrNull(3).orEmpty()
                if (chatId != null) MusicDestination.ManualAddInChat(chatId, title, topicId) else null
            }
            else -> null
        }

        val Saver = listSaver<MusicNavState, String>(
            save = { state ->
                buildList {
                    add(state.tab.name)
                    add(state.librarySection.name)
                    add(state.libraryQuery)
                    add(state.searchQuery)
                    state.searchCategoryId?.let { add("C|" + it) }
                    state.backStack.forEach { add(encodeDestination(it)) }
                }
            },
            restore = { saved ->
                val tab = saved.getOrNull(0)?.let { runCatching { MusicTab.valueOf(it) }.getOrNull() } ?: MusicTab.Home
                val section = saved.getOrNull(1)?.let { runCatching { MusicLibrarySection.valueOf(it) }.getOrNull() } ?: MusicLibrarySection.AllSongs
                val stack = saved.drop(4).mapNotNull(::decodeDestination)
                MusicNavState(tab, section, stack).apply {
                    libraryQuery = saved.getOrNull(2).orEmpty()
                    searchQuery = saved.getOrNull(3).orEmpty()
                    searchCategoryId = saved.drop(4).firstOrNull { it.startsWith("C|") }?.drop(2)
                }
            },
        )
    }
}

@Composable
fun rememberMusicNavState(): MusicNavState =
    rememberSaveable(saver = MusicNavState.Saver) { MusicNavState() }

/** Pending track menu request for adding a song to an existing or newly created playlist. */
internal data class MusicPlaylistPickerTarget(
    val trackId: MusicMessageId,
    val trackTitle: String,
)
