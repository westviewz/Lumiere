package com.lumiere.app.ui.music

import androidx.activity.ComponentActivity
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import com.lumiere.app.data.Accounts
import com.lumiere.app.data.FormFactor
import com.lumiere.app.music.MusicLibraryStore
import com.lumiere.app.music.MusicLibraryTrack
import com.lumiere.app.music.MusicMessageId
import com.lumiere.app.ui.DrainMainLooperRule
import com.lumiere.app.ui.theme.LumiereTheme
import com.lumiere.app.ui.theme.Motion
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class MusicGeminiRailUiTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val drain = DrainMainLooperRule()

    @After fun cleanup() {
        FormFactor.override(false)
        Motion.reduced = false
    }

    @Test
    @Config(sdk = [35], qualifiers = "w411dp-h891dp-port-night-xhdpi")
    fun recommendationsSurviveLazyListDisposalAndPlayInOrder() {
        FormFactor.override(false)
        Motion.reduced = true
        val first = MusicLibraryTrack(1L, 1L, title = "Gemini first", artist = "Artist")
        val second = MusicLibraryTrack(1L, 2L, title = "Gemini second", artist = "Artist")
        val tracks = listOf(first, second)
        val snapshot = MusicLibraryStore.Snapshot(tracksById = tracks.associateBy { it.stableId })
        val state = MusicGeminiPicksUi(configured = true, picks = tracks.map { it.stableId })
        var played = emptyList<MusicMessageId>()
        var playIndex = -1
        rule.setContent {
            LumiereTheme {
                LazyColumn(Modifier.testTag("gemini-test-list")) {
                    item {
                        MusicGeminiRecommendations(state, snapshot, null, null, { items, index ->
                            played = items.map { it.stableId }
                            playIndex = index
                        }, false)
                    }
                    items((1..200).toList()) { Text("Another row " + it) }
                }
            }
        }
        rule.onNodeWithText("Gemini first").assertIsDisplayed()
        rule.onNodeWithTag("gemini-test-list").performScrollToIndex(199)
        rule.onNodeWithTag("gemini-test-list").performScrollToIndex(0)
        rule.onNodeWithText("Gemini second").assertIsDisplayed().performClick()
        assertEquals(tracks.map { it.stableId }, played)
        assertEquals(1, playIndex)
    }

    @Test
    fun savedPicksCanBeRestoredFromANewCacheInstance() {
        val dir = kotlin.io.path.createTempDirectory("gemini-picks-test").toFile()
        try {
            val owner = Accounts.stamp
            val ids = listOf(MusicMessageId(1L, 2L), MusicMessageId(-1003L, 5L))
            MusicGeminiPicksCache(dir).save(owner, ids)
            val restored = MusicGeminiPicksCache(dir)
            assertEquals(ids, restored.read(owner))
            restored.clear(owner)
            assertEquals(emptyList<MusicMessageId>(), restored.read(owner))
        } finally {
            dir.deleteRecursively()
        }
    }
}
