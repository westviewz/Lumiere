package com.lumiere.app.ui.browse

import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.lumiere.app.data.Account
import com.lumiere.app.data.AppMode
import com.lumiere.app.data.FormFactor
import com.lumiere.app.data.SettingsStore
import com.lumiere.app.i18n.L
import com.lumiere.app.ui.DrainMainLooperRule
import com.lumiere.app.ui.components.APP_MODE_MUSIC_TAG
import com.lumiere.app.ui.components.APP_MODE_SWITCH_TAG
import com.lumiere.app.ui.components.APP_MODE_VIDEO_TAG
import com.lumiere.app.ui.music.MUSIC_ROOT_TAG
import com.lumiere.app.ui.music.MusicRootScreen
import com.lumiere.app.ui.theme.LumiereTheme
import com.lumiere.app.ui.theme.Motion
import com.lumiere.app.ui.theme.Tone
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AppModeSwitchRenderTest {

    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    @get:Rule
    val drain = DrainMainLooperRule()

    @After
    fun tearDown() {
        FormFactor.override(false)
        Motion.reduced = false
    }

    private fun testNav() = TouchNav(
        account = Account(name = "Asha Rao", username = "asha", miniThumbnail = null, photoFileId = 0),
        favoriteCount = 0, downloadCount = 0, watchingCount = 0, watchedCount = 0, updateVersion = null,
        onHome = {}, onChats = {}, onSearch = {}, onSettings = {},
        onFavourites = {}, onDownloads = {}, onHistory = {}, onUpdate = {},
    )

    @Test
    @Config(sdk = [35], qualifiers = "w320dp-h640dp-port-night-xhdpi")
    fun `narrow phone keeps mode switch clear of profile button even at large font scale`() {
        FormFactor.override(false)
        Motion.reduced = true
        kotlinx.coroutines.runBlocking {
            SettingsStore(rule.activity).markHintSeen(com.lumiere.app.data.HintIds.NAV_ACCOUNT_MOVED)
        }
        val chrome = TouchChrome()
        val nav = testNav()
        rule.setContent {
            val base = LocalDensity.current
            var mode by remember { mutableStateOf(AppMode.Video) }
            val controller = remember(mode) { AppModeController(mode = mode, onSelect = { mode = it }) }
            CompositionLocalProvider(
                LocalDensity provides Density(base.density, fontScale = 1.6f),
                LocalAppModeController provides controller,
            ) {
                LumiereTheme {
                    TouchNavHost(nav = nav, chrome = chrome, pageKey = "home") {
                        CompositionLocalProvider(LocalTouchPageKey provides "home") {
                            TouchPage(TouchPageSpec(current = TouchDestination.Home))
                            Box(Modifier.fillMaxSize().background(Tone.background)) {
                                PhoneHomeCorner(start = 16.dp, under = 24.dp, onArt = false)
                            }
                        }
                    }
                }
            }
        }
        rule.waitForIdle()

        val switchBounds = rule.onNodeWithTag(APP_MODE_SWITCH_TAG).getUnclippedBoundsInRoot()
        val avatarBounds = rule.onNodeWithTag(ACCOUNT_BUTTON_TAG).getUnclippedBoundsInRoot()
        assertTrue(
            "Switch right (${switchBounds.right}) must stay clear of avatar left (${avatarBounds.left})",
            switchBounds.right <= avatarBounds.left - 4.dp,
        )

        rule.onNodeWithTag(APP_MODE_VIDEO_TAG).assertIsSelected()
        rule.onNodeWithTag(APP_MODE_MUSIC_TAG).assertIsNotSelected()
        rule.onNodeWithTag(APP_MODE_MUSIC_TAG).performClick()
        rule.onNodeWithTag(APP_MODE_MUSIC_TAG).assertIsSelected()
        rule.onNodeWithTag(APP_MODE_VIDEO_TAG).assertIsNotSelected()
    }

    @Test
    @Config(sdk = [35], qualifiers = "w411dp-h891dp-port-night-xhdpi")
    fun `phone music placeholder hides video bottom bar while keeping profile button`() {
        FormFactor.override(false)
        Motion.reduced = true
        kotlinx.coroutines.runBlocking {
            SettingsStore(rule.activity).markHintSeen(com.lumiere.app.data.HintIds.NAV_ACCOUNT_MOVED)
        }
        val chrome = TouchChrome()
        val nav = testNav()
        var currentMode by mutableStateOf(AppMode.Music)
        rule.setContent {
            val controller = remember(currentMode) {
                AppModeController(mode = currentMode, onSelect = { currentMode = it })
            }
            CompositionLocalProvider(LocalAppModeController provides controller) {
                LumiereTheme {
                    TouchNavHost(nav = nav, chrome = chrome, pageKey = "music") {
                        CompositionLocalProvider(LocalTouchPageKey provides "music") {
                            MusicRootScreen(controller = controller, tv = false)
                        }
                    }
                }
            }
        }
        rule.waitForIdle()

        rule.onNodeWithTag(MUSIC_ROOT_TAG).assertIsDisplayed()
        rule.onNodeWithTag(APP_MODE_MUSIC_TAG).assertIsSelected()
        rule.onNodeWithTag(ACCOUNT_BUTTON_TAG).assertIsDisplayed()
        // Video bottom navigation Search/Chats tabs are hidden in Music Mode.
        assertEquals(0, rule.onAllNodesWithTag(BAR_SEARCH_TAG).fetchSemanticsNodes().size)

        rule.onNodeWithText(L.musicHomeEmptyCta).assertIsDisplayed()
        rule.onNodeWithTag(APP_MODE_VIDEO_TAG).performClick()
        assertEquals(AppMode.Video, currentMode)
    }

    @Test
    @Config(sdk = [35], qualifiers = "w960dp-h540dp-land-television-night-xhdpi")
    fun `tv top bar renders mode switch and hides video tabs in music mode`() {
        FormFactor.override(true)
        Motion.reduced = true
        val nav = testNav()
        var mode by mutableStateOf(AppMode.Video)
        rule.setContent {
            val controller = remember(mode) { AppModeController(mode = mode, onSelect = { mode = it }) }
            val currentFocus = remember { FocusRequester() }
            val contentFocus = remember { FocusRequester() }
            LumiereTheme {
                TvTopBar(
                    nav = nav,
                    current = if (mode == AppMode.Video) TvBarTab.Home else null,
                    inProfile = false,
                    searchOpen = false,
                    showTabs = mode == AppMode.Video,
                    modeController = controller,
                    onHome = {},
                    onChats = {},
                    onSearch = {},
                    onRefresh = null,
                    currentFocus = currentFocus,
                    contentFocus = contentFocus,
                    overArt = false,
                )
            }
        }

        rule.onNodeWithTag(APP_MODE_SWITCH_TAG).assertIsDisplayed()
        rule.onNodeWithText(L.browseTabHome).assertIsDisplayed()
        rule.onNodeWithTag(APP_MODE_VIDEO_TAG).assertIsSelected()

        rule.onNodeWithTag(APP_MODE_MUSIC_TAG).performClick()
        rule.waitForIdle()

        assertEquals(AppMode.Music, mode)
        rule.onNodeWithTag(APP_MODE_MUSIC_TAG).assertIsSelected()
        assertEquals(0, rule.onAllNodesWithText(L.browseTabHome).fetchSemanticsNodes().size)
    }
}
