package com.lumiere.app.player

import android.os.Looper
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.fragment.app.FragmentActivity
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.Player
import androidx.media3.common.SimpleBasePlayer
import androidx.media3.common.TrackGroup
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.lumiere.app.R
import com.lumiere.app.data.FormFactor
import com.lumiere.app.i18n.L
import com.lumiere.app.online.SubtitleTarget
import com.lumiere.app.ui.DrainMainLooperRule
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.time.Duration

/**
 * Verifies the Subtitles menu offers to load an external subtitle file even when a video has no
 * embedded subtitles, and refreshes live when an imported track attaches.
 */
@OptIn(ExperimentalTestApi::class, UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w891dp-h411dp-land-night-xhdpi")
class ExternalSubtitlePickerTest {

    @get:Rule
    val drain = DrainMainLooperRule()

    @get:Rule
    val rule = createEmptyComposeRule()

    @After
    fun tearDown() {
        FormFactor.override(false)
    }

    class Host : FragmentActivity(), TrackPickerHost {
        val stand = StandIn()
        var pickClicks = 0

        override val player: Player get() = stand
        override fun syncDelaysNow() = SyncDelays()
        override fun stepDelay(trackType: Int, direction: Int) = Unit
        override fun subtitleStyleNow() = SubtitleStyle()
        override fun changeSubtitleStyle(style: SubtitleStyle) = Unit
        override suspend fun onlineTarget(): SubtitleTarget? = null
        override fun attachOnlineSubtitle(file: File, label: String) = Unit
        override val pickSubtitleFile: (() -> Unit) = { pickClicks++ }
    }

    class StandIn : SimpleBasePlayer(Looper.getMainLooper()) {
        private var params = TrackSelectionParameters.DEFAULT
        private var currentTrackGroups: Tracks = Tracks.EMPTY

        fun attachExternalSubtitle(fileName: String) {
            val group = TrackGroup(
                "external",
                Format.Builder()
                    .setId("external-1")
                    .setSampleMimeType(MimeTypes.APPLICATION_SUBRIP)
                    .setLabel(fileName)
                    .build(),
            )
            currentTrackGroups = Tracks(
                listOf(
                    Tracks.Group(
                        group,
                        false,
                        intArrayOf(C.FORMAT_HANDLED),
                        booleanArrayOf(true),
                    ),
                ),
            )
            invalidateState()
        }

        override fun getState(): State = State.Builder()
            .setAvailableCommands(Player.Commands.Builder().addAllCommands().build())
            .setTrackSelectionParameters(params)
            .setPlaylist(
                listOf(
                    MediaItemData.Builder("v")
                        .setDurationUs(60_000_000L)
                        .setTracks(currentTrackGroups)
                        .build(),
                ),
            )
            .setPlaybackState(Player.STATE_READY)
            .build()

        override fun handleSetTrackSelectionParameters(parameters: TrackSelectionParameters): ListenableFuture<*> {
            params = parameters
            return Futures.immediateVoidFuture()
        }
    }

    private fun idle() {
        androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
        repeat(40) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(25)) }
        rule.waitForIdle()
    }

    @Test
    fun `empty subtitles menu offers external load and displays imported subtitle live`() {
        FormFactor.override(false)
        val controller = Robolectric.buildActivity(Host::class.java).create()
        val activity = controller.get()
        activity.setTheme(R.style.Theme_Lumiere_Player)
        activity.setContentView(R.layout.activity_player)
        controller.start().resume().visible()

        TrackPickerFragment.show(activity.supportFragmentManager, R.id.overlay_container, C.TRACK_TYPE_TEXT)
        idle()

        rule.onNodeWithText(L.tracksNoSubtitles).assertIsDisplayed()
        rule.onNodeWithText(L.playerLoadSubtitleFile).assertIsDisplayed()

        rule.onNodeWithText(L.playerLoadSubtitleFile).performClick()
        idle()
        assertEquals(1, activity.pickClicks)

        activity.stand.attachExternalSubtitle("movie.external.srt")
        idle()

        rule.onNodeWithText("movie.external.srt").assertIsDisplayed()
        rule.onNodeWithText(L.playerLoadSubtitleFile).assertIsDisplayed()
        rule.onNodeWithText(L.tracksNoSubtitles).assertDoesNotExist()
    }
}
