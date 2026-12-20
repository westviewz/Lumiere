package com.lumiere.app.ui.music

import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import com.lumiere.app.data.FormFactor
import com.lumiere.app.music.MusicBrowseCategory
import com.lumiere.app.music.MusicClassification
import com.lumiere.app.music.MusicBrowseCategories
import com.lumiere.app.music.MusicLibraryStore
import com.lumiere.app.music.MusicLibraryTrack
import com.lumiere.app.music.MusicOfflineStore
import com.lumiere.app.ui.DrainMainLooperRule
import com.lumiere.app.ui.theme.LumiereTheme
import com.lumiere.app.ui.theme.Motion
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class MusicCategoryUiTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val drain = DrainMainLooperRule()

    @After fun cleanup() {
        FormFactor.override(false)
        Motion.reduced = false
    }

    @Test
    @Config(sdk = [35], qualifiers = "w411dp-h891dp-port-night-xhdpi")
    fun browseCategoryOpensOnlyItsSongs() {
        FormFactor.override(false)
        Motion.reduced = true
        val tamil = MusicLibraryTrack(1L, 1L, title = "Tamil melody", year = 2026)
        val malayalam = MusicLibraryTrack(1L, 2L, title = "Malayalam melody", year = 2025)
        val songs = listOf(tamil, malayalam)
        val snapshot = MusicLibraryStore.Snapshot(tracksById = songs.associateBy { it.stableId })
        val analysis = mapOf(malayalam.stableId to MusicClassification(language = "Malayalam", mood = "Romantic", year = 2025))
        val categories = listOf(MusicBrowseCategory(GEMINI_ANALYZED_CATEGORY, "Analyzed songs", listOf(malayalam.stableId))) + MusicBrowseCategories.build(songs, emptyList())
        val selected = mutableStateOf<String?>(null)
        rule.setContent {
            LumiereTheme {
                MusicSearchScreen(
                    query = "",
                    librarySnapshot = snapshot,
                    offlineSnapshot = MusicOfflineStore.Snapshot(),
                    artworkCache = null,
                    activeTrackId = null,
                    bottomClearance = 24.dp,
                    tv = false,
                    firstFocus = null,
                    queryTracks = { emptyList() },
                    queryArtists = { emptyList() },
                    queryAlbums = { emptyList() },
                    onQueryChange = {},
                    onPlayTracks = { _, _ -> },
                    onPlayNext = {},
                    onAddToQueue = {},
                    onAddToPlaylist = {},
                    onToggleOffline = {},
                    onOpenArtist = {},
                    onOpenAlbum = {},
                    onOpenLibrarySection = {},
                    onOpenSources = {},
                    categories = categories,
                    classifications = analysis,
                    selectedCategoryId = selected.value,
                    onCategoryChange = { selected.value = it },
                )
            }
        }
        rule.onNodeWithText("Tamil").assertIsDisplayed().performClick()
        rule.onNodeWithText("Tamil melody").assertIsDisplayed()
        rule.onNodeWithText("Malayalam melody").assertDoesNotExist()
        rule.onNodeWithText("Tamil").performClick()
        rule.onNodeWithText("Analyzed songs").assertIsDisplayed().performClick()
        rule.onNodeWithText("Malayalam melody").assertIsDisplayed()
        rule.onNodeWithText("Malayalam · Romantic · 2025").assertIsDisplayed()
        rule.onNodeWithText("Tamil melody").assertDoesNotExist()
    }
}
