package com.lumiere.app.ui.browse

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTouchInput
import com.lumiere.app.data.ChatKind
import com.lumiere.app.data.ChatSummary
import com.lumiere.app.data.FormFactor
import com.lumiere.app.ui.DrainMainLooperRule
import com.lumiere.app.ui.theme.LumiereTheme
import com.lumiere.app.ui.theme.Motion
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
@Config(sdk = [35], qualifiers = "w411dp-h891dp-port-night-xxhdpi")
class ChatReorderAndHoldTest {

    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    @get:Rule
    val drain = DrainMainLooperRule()

    @After
    fun tearDown() {
        Motion.reduced = false
        FormFactor.override(false)
    }

    private fun sampleChats(n: Int = 4): List<ChatSummary> =
        (1..n).map {
            ChatSummary(
                id = it.toLong(),
                title = "Chat $it",
                miniThumbnail = null,
                photoFileId = 0,
                kind = ChatKind.Channel,
            )
        }

    private fun mountChats(
        chats: List<ChatSummary>,
        onOpen: (ChatSummary) -> Unit = {},
        onHold: (ChatSummary) -> Unit = {},
        onReorder: (List<Long>) -> Unit = {},
    ) {
        Motion.reduced = true
        FormFactor.override(false)
        rule.setContent {
            LumiereTheme {
                Box(Modifier.fillMaxSize()) {
                    ChatSection(
                        chats = chats,
                        favorites = emptySet(),
                        recentChats = emptyList(),
                        insets = TouchInsets,
                        autoFocus = false,
                        onOpenChat = onOpen,
                        onHold = onHold,
                        launchChatId = 0,
                        onReorderChats = onReorder,
                    )
                }
            }
        }
        rule.waitForIdle()
    }

    @Test
    fun `tap opens the chat without holding or reordering`() {
        val opened = mutableListOf<Long>()
        val held = mutableListOf<Long>()
        val reorders = mutableListOf<List<Long>>()
        mountChats(
            sampleChats(),
            onOpen = { opened += it.id },
            onHold = { held += it.id },
            onReorder = { reorders += it },
        )

        rule.onNodeWithText("Chat 2").performTouchInput { click() }
        rule.waitForIdle()

        assertEquals(listOf(2L), opened)
        assertTrue(held.isEmpty())
        assertTrue(reorders.isEmpty())
    }

    @Test
    fun `long press and release opens menu and never opens the chat`() {
        val opened = mutableListOf<Long>()
        val held = mutableListOf<Long>()
        val reorders = mutableListOf<List<Long>>()
        mountChats(
            sampleChats(),
            onOpen = { opened += it.id },
            onHold = { held += it.id },
            onReorder = { reorders += it },
        )

        rule.onNodeWithText("Chat 2").performTouchInput { longClick() }
        rule.waitForIdle()

        assertEquals(listOf(2L), held)
        assertTrue("long press must consume up so clickable does not open chat", opened.isEmpty())
        assertTrue(reorders.isEmpty())
    }

    @Test
    fun `stationary long press opens menu before finger lifts and release does not click`() {
        val opened = mutableListOf<Long>()
        val held = mutableListOf<Long>()
        mountChats(
            sampleChats(),
            onOpen = { opened += it.id },
            onHold = { held += it.id },
        )

        rule.onNodeWithText("Chat 2").performTouchInput {
            down(center)
        }
        rule.mainClock.advanceTimeBy(1_000L)
        rule.waitForIdle()

        assertEquals("holding steady opens the favourite menu without releasing", listOf(2L), held)
        assertTrue(opened.isEmpty())

        rule.onNodeWithText("Chat 2").performTouchInput { up() }
        rule.waitForIdle()

        assertEquals(listOf(2L), held)
        assertTrue(opened.isEmpty())
    }

    @Test
    fun `long press then vertical drag reorders and holds order without snap-back`() {
        val opened = mutableListOf<Long>()
        val held = mutableListOf<Long>()
        val reorders = mutableListOf<List<Long>>()
        mountChats(
            sampleChats(3),
            onOpen = { opened += it.id },
            onHold = { held += it.id },
            onReorder = { reorders += it },
        )

        val row1Bounds = rule.onNodeWithText("Chat 1").fetchSemanticsNode().boundsInRoot
        val row2Bounds = rule.onNodeWithText("Chat 2").fetchSemanticsNode().boundsInRoot
        val stepDy = row2Bounds.center.y - row1Bounds.center.y

        rule.onNodeWithText("Chat 1").performTouchInput {
            down(center)
            advanceEventTime(viewConfiguration.longPressTimeoutMillis + 50L)
            repeat(6) {
                moveBy(Offset(0f, stepDy / 4f), delayMillis = 16L)
            }
            up()
        }
        rule.waitForIdle()

        assertEquals(listOf(listOf(2L, 1L, 3L)), reorders)
        assertTrue(opened.isEmpty())
        assertTrue(held.isEmpty())

        val after1Top = rule.onNodeWithText("Chat 1").fetchSemanticsNode().boundsInRoot.top
        val after2Top = rule.onNodeWithText("Chat 2").fetchSemanticsNode().boundsInRoot.top
        rule.onNodeWithText("Chat 1").assertIsDisplayed()
        assertTrue("Chat 2 should remain above Chat 1 while save settles", after2Top < after1Top)
    }
}
