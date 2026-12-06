package com.lumiere.app.player

import android.view.ViewGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Switch
import com.lumiere.app.ui.components.pressScale
import com.lumiere.app.ui.icons.TmIcons
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.unit.dp
import androidx.fragment.app.FragmentActivity
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.lumiere.app.data.Bookmark
import com.lumiere.app.data.MediaItem
import com.lumiere.app.data.VideoCopies
import com.lumiere.app.ui.browse.copyDetail
import com.lumiere.app.ui.browse.copyHeading
import com.lumiere.app.i18n.Translator
import com.lumiere.app.ui.components.ChoiceLine
import com.lumiere.app.ui.components.ChoiceLazyList
import com.lumiere.app.ui.components.ChoiceList
import com.lumiere.app.ui.components.ChoiceSheet
import com.lumiere.app.ui.components.FocusOnOpen
import com.lumiere.app.ui.components.TvConfirm
import com.lumiere.app.ui.components.isTouch
import com.lumiere.app.ui.components.pageKeys
import com.lumiere.app.ui.components.pageTile
import com.lumiere.app.ui.components.rememberPageTiles
import com.lumiere.app.ui.i18n.LocalStrings
import com.lumiere.app.ui.theme.Corner
import com.lumiere.app.ui.theme.LumiereTheme
import com.lumiere.app.ui.theme.Tone

/**
 * The player's speed, picture shape, sleep timer and playback details, drawn as the language picker's modal
 * ([ChoiceSheet]) over the dimmed video, as the subtitle and audio pickers are.
 *
 * More options shows the same pickers as pages of its own panel ([PlayerMorePanel]), so Back
 * steps back to its list; this host opens them on their own, from the row's buttons (speed) and
 * the player's questions. It is a [ComposeView] laid over the player that
 * draws nothing in the player's window: each sheet is a dialog window of its own, which takes the
 * remote's keys and the touches away from the player while it is up.
 */
class PlayerSheets(
    activity: FragmentActivity,
    root: ViewGroup,
    private val onClosed: () -> Unit,
) {
    /** Whether the device is driven by touch, read once: the bookmark list's Add asks for a note only there. */
    private val isTouchHost = !com.lumiere.app.data.FormFactor.isTv(activity)

    private sealed interface Sheet {
        class Speed(
            val current: Float,
            val onPick: (Float) -> Unit,
            val skipSilence: Boolean,
            val onSkipSilence: (Boolean) -> Unit,
            val onFine: (Float) -> Unit,
        ) : Sheet
        class Shape(val current: VideoScale, val onPick: (VideoScale) -> Unit) : Sheet
        class Sleep(val running: String?, val chosen: Int?, val onPick: (Int?) -> Unit) : Sheet
        class Details(val title: String, val lines: List<String>) : Sheet
        class Bookmarks(val actions: BookmarkSheetActions) : Sheet
        class BookmarkActions(val mark: Bookmark, val actions: BookmarkSheetActions) : Sheet

        /** A note for a new bookmark at [positionMs] ([editing] null), or for [editing]. */
        class Note(val positionMs: Long, val editing: Bookmark?, val actions: BookmarkSheetActions, val fromList: Boolean) : Sheet

        /** The video does not fit, but would in Low storage mode: switch to it, or not. */
        class LowStorageOffer(val onAnswer: (Boolean) -> Unit) : Sheet

        /**
         * The only copy here is too heavy for this device (HX2): play Telegram's lighter copy
         * ([lighter], its quality, when there is one) or play anyway, with "Don't ask again".
         */
        class HeavyAsk(
            val codec: String,
            val device: String,
            val lighter: String?,
            val onAnswer: (useLighter: Boolean?, dontAsk: Boolean) -> Unit,
        ) : Sheet

        /** The copies of the video playing, [playing] ticked. */
        class Copies(
            val copies: List<MediaItem>,
            val playing: String,
            val chatOf: (MediaItem) -> String,
            val onPick: (MediaItem) -> Unit,
            val qualities: List<com.lumiere.app.data.TelegramQuality> = emptyList(),
            val playingQuality: Int = 0,
            val onQuality: (Int) -> Unit = {},
        ) : Sheet
    }

    private val sheet = mutableStateOf<Sheet?>(null)

    val isOpen: Boolean get() = sheet.value != null

    init {
        val view = ComposeView(activity).apply {
            // Not named Content: inside apply that resolves to ComposeView.Content (see PlayerMorePanel).
            setContent { LumiereTheme { SheetContent() } }
        }
        root.addView(view, ViewGroup.LayoutParams(0, 0))
    }

    /**
     * The speeds, the fine control and the skip silence switch under them. A preset closes the
     * sheet; a fine step ([onFine]) and the switch act at once and leave it open.
     */
    fun showSpeed(
        current: Float,
        onPick: (Float) -> Unit,
        skipSilence: Boolean = false,
        onSkipSilence: (Boolean) -> Unit = {},
        onFine: (Float) -> Unit = onPick,
    ) {
        sheet.value = Sheet.Speed(current, onPick, skipSilence, onSkipSilence, onFine)
    }

    fun showShape(current: VideoScale, onPick: (VideoScale) -> Unit) {
        sheet.value = Sheet.Shape(current, onPick)
    }

    /** [running] is the running timer's detail, [chosen] the length it was started with. */
    fun showSleep(running: String?, chosen: Int?, onPick: (Int?) -> Unit) {
        sheet.value = Sheet.Sleep(running, chosen, onPick)
    }

    fun showDetails(title: String, lines: List<String>) {
        sheet.value = Sheet.Details(title, lines)
    }

    /** The video's bookmarks; the list follows [BookmarkSheetActions.bookmarks] while it is up. */
    fun showBookmarks(actions: BookmarkSheetActions) {
        sheet.value = Sheet.Bookmarks(actions)
    }

    /** The note for a new bookmark at [positionMs], straight from the overflow. */
    fun showNewBookmark(positionMs: Long, actions: BookmarkSheetActions) {
        sheet.value = Sheet.Note(positionMs, editing = null, actions = actions, fromList = false)
    }

    /**
     * Asks whether to switch to Low storage mode for a video that only fits that way. [onAnswer]
     * gets true for "Switch and play" and false for "Not now", Back included.
     */
    fun showLowStorageOffer(onAnswer: (Boolean) -> Unit) {
        sheet.value = Sheet.LowStorageOffer(onAnswer)
    }

    /**
     * "This video may stutter on this TV": [onAnswer] gets true for Telegram's lighter copy, false
     * for Play anyway, null for Back (leave the video), and whether "Don't ask again" was ticked.
     */
    fun showHeavyAsk(codec: String, device: String, lighter: String?, onAnswer: (Boolean?, Boolean) -> Unit) {
        sheet.value = Sheet.HeavyAsk(codec, device, lighter, onAnswer)
    }

    /** Every copy of the video playing; choosing another plays it from the same moment. */
    fun showCopies(
        copies: List<MediaItem>,
        playing: String,
        chatOf: (MediaItem) -> String,
        onPick: (MediaItem) -> Unit,
        qualities: List<com.lumiere.app.data.TelegramQuality> = emptyList(),
        playingQuality: Int = 0,
        onQuality: (Int) -> Unit = {},
    ) {
        sheet.value = Sheet.Copies(copies, playing, chatOf, onPick, qualities, playingQuality, onQuality)
    }

    private fun close() {
        if (sheet.value == null) return
        sheet.value = null
        onClosed()
    }

    @Composable
    private fun SheetContent() {
        when (val shown = sheet.value) {
            null -> Unit
            is Sheet.Speed -> {
                var skipping by remember(shown) { mutableStateOf(shown.skipSilence) }
                var speed by remember(shown) { mutableStateOf(shown.current) }
                SpeedSheet(
                    current = speed,
                    onFine = { next ->
                        speed = next
                        shown.onFine(next)
                    },
                    onPick = { close(); shown.onPick(it) },
                    onDismiss = ::close,
                    onClose = ::close,
                    skipSilence = skipping,
                    onSkipSilence = { on ->
                        skipping = on
                        shown.onSkipSilence(on)
                    },
                )
            }
            is Sheet.Shape -> ShapeSheet(
                current = shown.current,
                onPick = { close(); shown.onPick(it) },
                onDismiss = ::close,
                onClose = ::close,
            )
            is Sheet.Sleep -> SleepSheet(
                running = shown.running,
                chosen = shown.chosen,
                onPick = { close(); shown.onPick(it) },
                onDismiss = ::close,
                onClose = ::close,
            )
            is Sheet.Details -> PlaybackDetailsSheet(shown.title, shown.lines, onClose = ::close)
            is Sheet.Copies -> CopiesSheet(
                copies = shown.copies,
                playing = shown.playing,
                chatOf = shown.chatOf,
                onPick = { close(); shown.onPick(it) },
                onClose = ::close,
                qualities = shown.qualities,
                playingQuality = shown.playingQuality,
                onQuality = { close(); shown.onQuality(it) },
            )
            is Sheet.LowStorageOffer -> {
                val s = LocalStrings.current
                // Focus on "Switch and play": it is the answer that does what the viewer pressed.
                TvConfirm(
                    title = s.settingsStreamSwitchTitle,
                    message = s.mainStreamAskPlay,
                    detail = s.settingsStreamSaveDetail,
                    confirmLabel = s.mainLowStorageSwitchPlay,
                    cancelLabel = s.mainLowStorageNotNow,
                    destructive = false,
                    focusConfirm = true,
                    onConfirm = { close(); shown.onAnswer(true) },
                    onDismiss = { close(); shown.onAnswer(false) },
                )
            }
            is Sheet.HeavyAsk -> {
                val s = LocalStrings.current
                var dontAsk by remember(shown) { mutableStateOf(false) }
                val lighter = shown.lighter
                // With a lighter copy the question is which to play, the lighter first; without
                // one it is whether to play at all, Play anyway first (Back leaves the video).
                TvConfirm(
                    title = s.playerHeavyAskTitle,
                    message = s.playerHeavyAsk(device = shown.device, codec = shown.codec),
                    confirmLabel = if (lighter != null) s.playerHeavyAskLighter(lighter) else s.playerHeavyAskPlay,
                    cancelLabel = if (lighter != null) s.playerHeavyAskPlay else s.commonCancel,
                    destructive = false,
                    focusConfirm = true,
                    extra = { com.lumiere.app.ui.settings.TickRow(s.playerHeavyAskSkip, dontAsk) { dontAsk = !dontAsk } },
                    onConfirm = { close(); shown.onAnswer(lighter != null, dontAsk) },
                    onDismiss = { close(); shown.onAnswer(if (lighter != null) false else null, dontAsk) },
                )
            }
            is Sheet.Bookmarks -> {
                val actions = shown.actions
                val list by actions.bookmarks.collectAsState()
                BookmarksSheet(
                    bookmarks = list,
                    onAdd = {
                        // The television saves at once, without the keyboard; the phone asks for a note.
                        val at = actions.position()
                        if (isTouchHost) {
                            sheet.value = Sheet.Note(at, editing = null, actions = actions, fromList = true)
                        } else {
                            actions.add(at, "")
                        }
                    },
                    onPick = { sheet.value = Sheet.BookmarkActions(it, actions) },
                    onDismiss = ::close,
                    onClose = ::close,
                )
            }
            is Sheet.BookmarkActions -> {
                val actions = shown.actions
                val back = { sheet.value = Sheet.Bookmarks(actions) }
                BookmarkActionsSheet(
                    mark = shown.mark,
                    onPlay = { close(); actions.jump(shown.mark) },
                    onNote = { sheet.value = Sheet.Note(shown.mark.positionMs, shown.mark, actions, fromList = true) },
                    onDelete = { actions.delete(shown.mark); back() },
                    onDismiss = back,
                    onClose = ::close,
                )
            }
            is Sheet.Note -> {
                val actions = shown.actions
                val back = { if (shown.fromList) sheet.value = Sheet.Bookmarks(actions) else close() }
                val s = LocalStrings.current
                BookmarkNoteSheet(
                    title = s.playerBookmarkNoteTitle(Translator.messages.formatter.clock(shown.positionMs)),
                    initial = shown.editing?.note.orEmpty(),
                    saveLabel = if (shown.editing != null) s.playerBookmarkSaveNote else s.playerBookmarkSave,
                    onSave = { note ->
                        val editing = shown.editing
                        if (editing != null) actions.rename(editing, note) else actions.add(shown.positionMs, note)
                        back()
                    },
                    onDismiss = back,
                    onClose = ::close,
                )
            }
        }
    }
}

/**
 * The playback speeds, one ticked: the one playing. Back is [onDismiss] (a page of the More menu
 * steps back with it), Close is [onClose]. The remote starts on the speed in force, or on Faster
 * when the speed in force is a fine one.
 *
 * Full screen on a phone they are a grid of tiles instead of a list, all seven in one row on a
 * landscape phone and four to a row upright, so every speed is one tap with nothing to scroll.
 *
 * Under the presets, the fine control: [PlaybackSpeed.FINE_STEP] at a time from
 * [PlaybackSpeed.MIN] to [PlaybackSpeed.MAX], as the desktop's ] and [ keys step. A phone has
 * minus and plus either side of the figure; a television has Slower and Faster lines under it,
 * which OK presses as often as it likes. Each step plays at once through [onFine] and leaves the
 * sheet open; the figure rolls up or down with the step, and only fades with less motion asked for.
 *
 * Skip silence sits under the speeds, a switch rather than a speed: [skipSilence] is whether it
 * is on, and choosing the line flips it through [onSkipSilence] with the sheet left open.
 */
@Composable
internal fun SpeedSheet(
    current: Float,
    onPick: (Float) -> Unit,
    onDismiss: () -> Unit,
    onClose: () -> Unit,
    skipSilence: Boolean = false,
    onSkipSilence: (Boolean) -> Unit = {},
    onFine: (Float) -> Unit = onPick,
) {
    val s = LocalStrings.current
    val touch = isTouch()
    val focus = remember { FocusRequester() }
    val preset = PlaybackSpeed.CHOICES.firstOrNull { kotlin.math.abs(it - current) < 0.001f }
    ChoiceSheet(title = s.playerPlaybackSpeed, onDismiss = onDismiss, onClose = onClose, ignoreRelease = !touch, compact = true) {
        if (touch) {
            CompactSpeedControls(
                current = current,
                onFine = onFine,
                skipSilence = skipSilence,
                onSkipSilence = onSkipSilence,
            )
            return@ChoiceSheet
        }
        ChoiceList {
            PlaybackSpeed.CHOICES.forEach { choice ->
                val selected = choice == preset
                ChoiceLine(
                    title = PlaybackSpeed.label(choice),
                    detail = if (selected) s.playerSpeedCurrent else null,
                    selected = selected,
                    modifier = if (choice == preset) Modifier.focusRequester(focus) else Modifier,
                ) { onPick(choice) }
            }
            FineSpeedLines(current, onFine, if (preset == null) focus else null)
            SkipSilenceLine(skipSilence, onSkipSilence)
        }
        FocusOnOpen(focus)
    }
}

/** "0.05x a press, from 0.25x to 4x": what the fine control does, under its heading. */
@Composable
private fun fineDetail(): String {
    val s = LocalStrings.current
    return s.playerSpeedFineDetail(
        step = PlaybackSpeed.label(PlaybackSpeed.FINE_STEP),
        min = PlaybackSpeed.label(PlaybackSpeed.MIN),
        max = PlaybackSpeed.label(PlaybackSpeed.MAX),
    )
}

/**
 * The speed in force, large, rolling up when it rose and down when it fell. Only a fade with
 * less motion asked for.
 */
@Composable
private fun SpeedFigure(speed: Float, modifier: Modifier = Modifier) {
    val still = com.lumiere.app.ui.components.rememberLessMotion()
    androidx.compose.animation.AnimatedContent(
        targetState = speed,
        modifier = modifier,
        transitionSpec = {
            val up = targetState > initialState
            val fadeIn = androidx.compose.animation.fadeIn(androidx.compose.animation.core.tween(com.lumiere.app.ui.theme.Motion.Fast))
            val fadeOut = androidx.compose.animation.fadeOut(androidx.compose.animation.core.tween(com.lumiere.app.ui.theme.Motion.Fast))
            if (still) {
                fadeIn togetherWith fadeOut
            } else {
                val spec = androidx.compose.animation.core.tween<androidx.compose.ui.unit.IntOffset>(com.lumiere.app.ui.theme.Motion.Fast)
                (androidx.compose.animation.slideInVertically(spec) { h -> if (up) h / 2 else -h / 2 } + fadeIn) togetherWith
                    (androidx.compose.animation.slideOutVertically(spec) { h -> if (up) -h / 2 else h / 2 } + fadeOut)
            }
        },
        contentAlignment = Alignment.Center,
        label = "fineSpeed",
    ) { shown ->
        FitText(PlaybackSpeed.label(shown), MaterialTheme.typography.headlineSmall, color = Tone.text)
    }
}

@Composable
private fun ColumnScope.CompactSpeedControls(
    current: Float,
    onFine: (Float) -> Unit,
    skipSilence: Boolean,
    onSkipSilence: (Boolean) -> Unit,
) {
    val s = LocalStrings.current
    val stepTick = com.lumiere.app.ui.components.rememberStepTick()
    val switchTick = com.lumiere.app.ui.components.rememberToggleTick()
    Column(
        Modifier
            .weight(1f, fill = false)
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            Modifier.fillMaxWidth().padding(vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center,
        ) {
            FineButton(TmIcons.Remove, s.playerSpeedSlower, enabled = PlaybackSpeed.canStepPreset(current, up = false)) {
                stepTick()
                onFine(PlaybackSpeed.presetStep(current, up = false))
            }
            androidx.compose.foundation.layout.Box(Modifier.width(104.dp), contentAlignment = Alignment.Center) {
                SpeedFigure(current)
            }
            FineButton(TmIcons.Add, s.playerSpeedFaster, enabled = PlaybackSpeed.canStepPreset(current, up = true)) {
                stepTick()
                onFine(PlaybackSpeed.presetStep(current, up = true))
            }
        }
        HorizontalDivider(color = Tone.outline)
        Row(
            Modifier
                .fillMaxWidth()
                .heightIn(min = 38.dp)
                .clip(RoundedCornerShape(Corner.Medium))
                .toggleable(value = skipSilence, role = Role.Switch) { on ->
                    switchTick(on)
                    onSkipSilence(on)
                }
                .padding(horizontal = 4.dp, vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f).padding(end = 12.dp)) {
                Text(s.playerSkipSilence, style = MaterialTheme.typography.bodyMedium, color = Tone.text)
                Text(s.playerSkipSilenceDetail, style = MaterialTheme.typography.bodySmall, color = Tone.muted)
            }
            Switch(checked = skipSilence, onCheckedChange = null)
        }
    }
}

@Composable
private fun FineButton(icon: androidx.compose.ui.graphics.vector.ImageVector, label: String, enabled: Boolean, onClick: () -> Unit) {
    val interactions = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
    com.lumiere.app.ui.components.IconTip(label) {
        androidx.compose.material3.FilledTonalIconButton(
            onClick = onClick,
            enabled = enabled,
            interactionSource = interactions,
            modifier = Modifier.size(38.dp).pressScale(interactions),
        ) {
            androidx.compose.material3.Icon(icon, contentDescription = label)
        }
    }
}

/**
 * The television's fine control: the figure under the heading, then Slower and Faster as lines
 * the remote stands on and presses as often as it likes. [focus], when given, is hung on Faster:
 * the speed in force is a fine one, so no preset line is there to start on.
 */
@Composable
private fun ColumnScope.FineSpeedLines(current: Float, onFine: (Float) -> Unit, focus: FocusRequester?) {
    val s = LocalStrings.current
    com.lumiere.app.ui.components.ChoiceSection(s.playerSpeedFine)
    Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(fineDetail(), style = MaterialTheme.typography.bodyMedium, color = Tone.muted, modifier = Modifier.weight(1f))
        SpeedFigure(current)
    }
    val now = s.playerSpeedFineNow(PlaybackSpeed.label(current))
    ChoiceLine(
        title = s.playerSpeedSlower,
        detail = now,
        icon = TmIcons.Remove,
        enabled = PlaybackSpeed.canStep(current, up = false),
    ) { onFine(PlaybackSpeed.fine(current, up = false)) }
    ChoiceLine(
        title = s.playerSpeedFaster,
        detail = now,
        icon = TmIcons.Add,
        enabled = PlaybackSpeed.canStep(current, up = true),
        modifier = if (focus != null) Modifier.focusRequester(focus) else Modifier,
    ) { onFine(PlaybackSpeed.fine(current, up = true)) }
}

/**
 * The skip silence switch, ticked while it is on, in the tick's column so it lines up with the
 * speeds above it.
 */
@Composable
private fun ColumnScope.SkipSilenceLine(on: Boolean, onToggle: (Boolean) -> Unit) {
    val s = LocalStrings.current
    ChoiceLine(
        title = s.playerSkipSilence,
        detail = s.playerSkipSilenceDetail,
        selected = on,
    ) { onToggle(!on) }
}

/**
 * The picture shapes, one ticked: fit, crop and stretch, as the pickers' panel draws a choice of
 * one of a few. The pinch on a phone stays as the shortcut; this is the route that can be found.
 */
@Composable
internal fun ShapeSheet(current: VideoScale, onPick: (VideoScale) -> Unit, onDismiss: () -> Unit, onClose: () -> Unit) {
    val s = LocalStrings.current
    val touch = isTouch()
    val focus = remember { FocusRequester() }
    ChoiceSheet(title = s.playerPictureShape, onDismiss = onDismiss, onClose = onClose, ignoreRelease = !touch, compact = true) {
        ChoiceList {
            VideoScale.entries.forEach { choice ->
                ChoiceLine(
                    title = choice.label,
                    selected = choice == current,
                    modifier = if (choice == current) Modifier.focusRequester(focus) else Modifier,
                ) { onPick(choice) }
            }
        }
        FocusOnOpen(focus)
    }
}

/** A turn's name on its line: "Not rotated", "A quarter turn clockwise", "Upside down"... */
@Composable
internal fun rotationLabel(degrees: Int): String {
    val s = LocalStrings.current
    return when (PictureRotation.normalise(degrees)) {
        90 -> s.playerRotatePictureRight
        180 -> s.playerRotatePictureHalf
        270 -> s.playerRotatePictureLeft
        else -> s.playerRotatePictureNone
    }
}

/** The More panel line's detail: "90°" for a turn, Off for none. */
@Composable
internal fun rotationDetail(degrees: Int): String {
    val s = LocalStrings.current
    val turn = PictureRotation.normalise(degrees)
    return if (turn == PictureRotation.NONE) s.commonOff else s.playerRotatePictureDegrees(Translator.messages.formatter.number(turn))
}

/**
 * Rotate picture's page (#34): the four turns, the one in force ticked, as the shapes' page draws
 * its choices. A turn takes effect at once and the page stays, beside the picture it turns, so
 * the remote can try the next one. [refused] is why the last turn could not be made (an HDR video,
 * the app's own decoder, the VLC engine), said where the note was.
 *
 * Named and noted as the picture's turn, not the screen's: the phone row's Rotate button turns
 * the screen, and this page never touches it.
 */
@Composable
internal fun RotationSheet(
    current: Int,
    refused: String?,
    onPick: (Int) -> Unit,
    onDismiss: () -> Unit,
    onClose: () -> Unit,
) {
    val s = LocalStrings.current
    val touch = isTouch()
    val focus = remember { FocusRequester() }
    val turn = PictureRotation.normalise(current)
    ChoiceSheet(title = s.playerRotatePicture, note = refused ?: s.playerRotatePictureNote, onDismiss = onDismiss, onClose = onClose, ignoreRelease = !touch, compact = true) {
        ChoiceList {
            PictureRotation.CHOICES.forEach { degrees ->
                ChoiceLine(
                    title = rotationLabel(degrees),
                    detail = s.playerRotatePictureDegrees(Translator.messages.formatter.number(degrees)),
                    selected = degrees == turn,
                    modifier = if (degrees == turn) Modifier.focusRequester(focus) else Modifier,
                ) { onPick(degrees) }
            }
        }
        FocusOnOpen(focus)
    }
}

/**
 * Left and Right as one step of Player volume each, down and up, held to repeat (the remote's
 * own key repeat). Right to left the arrows swap, as a slider's do. Both the press and the
 * release are taken, so neither moves the focus or reaches the player behind.
 */
internal fun Modifier.volumeStepKeys(onStep: (up: Boolean) -> Unit): Modifier = composed {
    val rtl = androidx.compose.ui.platform.LocalLayoutDirection.current == androidx.compose.ui.unit.LayoutDirection.Rtl
    onPreviewKeyEvent { event ->
        val left = event.key == androidx.compose.ui.input.key.Key.DirectionLeft
        val right = event.key == androidx.compose.ui.input.key.Key.DirectionRight
        if (!left && !right) return@onPreviewKeyEvent false
        if (event.type == androidx.compose.ui.input.key.KeyEventType.KeyDown) onStep(right != rtl)
        true
    }
}

/** The figure Player volume is at, large, as the fine speed's is drawn. */
@Composable
private fun VolumeFigure(percent: Int, modifier: Modifier = Modifier) {
    androidx.compose.foundation.layout.Box(modifier, contentAlignment = Alignment.Center) {
        FitText(Translator.messages.formatter.scalePercent(percent), MaterialTheme.typography.headlineSmall, color = Tone.text)
    }
}

/**
 * Player volume's page (#33): the figure, then Quieter and Louder a per cent a press, and Back
 * to 100%. On a phone Quieter and Louder are minus and plus either side of the figure; on a
 * television they are lines OK presses as often as it likes, and Left and Right step from any
 * line of the page, held to repeat. Each step plays at once through [onChange] and the page
 * stays. The remote lands on Quieter: the page is mostly opened to go below the device's
 * quietest step.
 */
@Composable
internal fun VolumeSheet(
    current: Int,
    onChange: (Int) -> Unit,
    onDismiss: () -> Unit,
    onClose: () -> Unit,
) {
    val s = LocalStrings.current
    val touch = isTouch()
    val tick = com.lumiere.app.ui.components.rememberStepTick()
    val focus = remember { FocusRequester() }
    val percent = current.coerceIn(PlayerVolume.MIN, PlayerVolume.FULL)
    val format = Translator.messages.formatter::scalePercent
    val step = { up: Boolean ->
        if (PlayerVolume.canStep(percent, up)) {
            tick()
            onChange(PlayerVolume.step(percent, up))
        }
    }
    val detail = s.playerSpeedFineDetail(step = format(PlayerVolume.STEP), min = format(PlayerVolume.MIN), max = format(PlayerVolume.FULL))
    ChoiceSheet(title = s.playerVolumeLevel, note = s.playerVolumeLevelNote, onDismiss = onDismiss, onClose = onClose, ignoreRelease = !touch, compact = true) {
        ChoiceList {
            if (touch) {
                Text(detail, style = MaterialTheme.typography.bodySmall, color = Tone.muted, modifier = Modifier.padding(horizontal = 16.dp))
                Row(
                    Modifier.fillMaxWidth().padding(vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.Center,
                ) {
                    FineButton(TmIcons.Remove, s.playerVolumeLevelQuieter, enabled = PlayerVolume.canStep(percent, up = false)) { step(false) }
                    VolumeFigure(percent, Modifier.width(108.dp))
                    FineButton(TmIcons.Add, s.playerVolumeLevelLouder, enabled = PlayerVolume.canStep(percent, up = true)) { step(true) }
                }
            } else {
                Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(detail, style = MaterialTheme.typography.bodyMedium, color = Tone.muted, modifier = Modifier.weight(1f))
                    VolumeFigure(percent)
                }
                val now = s.playerSpeedFineNow(format(percent))
                val keys = Modifier.volumeStepKeys { up -> step(up) }
                ChoiceLine(
                    title = s.playerVolumeLevelQuieter,
                    detail = now,
                    icon = TmIcons.Remove,
                    enabled = PlayerVolume.canStep(percent, up = false),
                    modifier = keys.focusRequester(focus),
                ) { step(false) }
                ChoiceLine(
                    title = s.playerVolumeLevelLouder,
                    detail = now,
                    icon = TmIcons.Add,
                    enabled = PlayerVolume.canStep(percent, up = true),
                    modifier = keys,
                ) { step(true) }
            }
            ChoiceLine(
                title = s.playerVolumeLevelFull(format(PlayerVolume.FULL)),
                selected = percent == PlayerVolume.FULL,
                modifier = if (touch) Modifier else Modifier.volumeStepKeys { up -> step(up) },
            ) { if (percent != PlayerVolume.FULL) onChange(PlayerVolume.FULL) }
        }
        if (!touch) FocusOnOpen(focus)
    }
}

/**
 * Brightness (WP-27), a phone's page: Dimmer and Brighter in steps of 10 per cent, and Follow the system,
 * which releases the window's level. TalkBack hears the level through the buttons' own names.
 */
@Composable
internal fun BrightnessSheet(
    current: Int,
    onChange: (Int) -> Unit,
    onDismiss: () -> Unit,
    onClose: () -> Unit,
) {
    val s = LocalStrings.current
    val tick = com.lumiere.app.ui.components.rememberStepTick()
    val system = current < TouchPrefs.BRIGHTNESS_MIN
    val format = Translator.messages.formatter::scalePercent
    val step = { up: Boolean ->
        tick()
        onChange(TouchPrefs.stepBrightness(current, up))
    }
    ChoiceSheet(title = s.playerBrightness, onDismiss = onDismiss, onClose = onClose, ignoreRelease = false, compact = true) {
        ChoiceList {
            Row(
                Modifier.fillMaxWidth().padding(vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Center,
            ) {
                FineButton(TmIcons.Remove, s.playerBrightnessDimmer, enabled = system || current > TouchPrefs.BRIGHTNESS_STEP) { step(false) }
                Text(
                    if (system) s.playerBrightnessSystem else format(current),
                    style = MaterialTheme.typography.titleLarge,
                    color = Tone.text,
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                    modifier = Modifier.width(108.dp),
                )
                FineButton(TmIcons.Add, s.playerBrightnessBrighter, enabled = system || current < 100) { step(true) }
            }
            ChoiceLine(title = s.playerBrightnessSystem, selected = system) {
                if (!system) onChange(TouchPrefs.BRIGHTNESS_SYSTEM)
            }
        }
    }
}

/**
 * The sleep timer's lengths, with Off first: Off is ticked while no timer runs, the length a
 * running timer was started with otherwise, and the time it has left is the note under the title.
 * [onPick] gets minutes, [SleepTimer.END_OF_VIDEO], or null for off.
 */
@Composable
internal fun SleepSheet(
    running: String?,
    chosen: Int?,
    onPick: (Int?) -> Unit,
    onDismiss: () -> Unit,
    onClose: () -> Unit,
) {
    val s = LocalStrings.current
    val touch = isTouch()
    val focus = remember { FocusRequester() }
    val ticked = if (running == null) null else chosen
    val focusOn: Int? = ticked?.takeIf { it in SleepTimer.CHOICES }
    ChoiceSheet(title = s.playerSleepTimer, note = running, onDismiss = onDismiss, onClose = onClose, ignoreRelease = !touch, compact = true) {
        ChoiceList {
            ChoiceLine(
                title = s.commonOff,
                detail = if (running != null) s.playerKeepPlaying else null,
                selected = running == null,
                modifier = if (focusOn == null) Modifier.focusRequester(focus) else Modifier,
            ) { if (running == null) onClose() else onPick(null) }
            SleepTimer.CHOICES.forEach { minutes ->
                ChoiceLine(
                    title = SleepTimer.label(minutes),
                    selected = running != null && minutes == ticked,
                    modifier = if (minutes == focusOn) Modifier.focusRequester(focus) else Modifier,
                ) { onPick(minutes) }
            }
        }
        FocusOnOpen(focus)
    }
}

/**
 * The copies of the video playing, as the pickers' panel lists a choice of one: each by its
 * quality and codec, with its size, length, date and (where the copies span chats) its chat under
 * that, the one playing ticked and focused. Choosing another plays it from the same moment.
 */
@Composable
internal fun CopiesSheet(
    copies: List<MediaItem>,
    playing: String,
    chatOf: (MediaItem) -> String,
    onPick: (MediaItem) -> Unit,
    onClose: () -> Unit,
    /** Telegram's lighter copies of the upload playing (CP80), listed under it. */
    qualities: List<com.lumiere.app.data.TelegramQuality> = emptyList(),
    playingQuality: Int = 0,
    onQuality: (Int) -> Unit = {},
) {
    val s = LocalStrings.current
    val touch = isTouch()
    val focus = remember { FocusRequester() }
    val spans = remember(copies) { VideoCopies.spansChats(copies) }
    ChoiceSheet(title = s.playerCopies, note = s.playerCopiesNote, onDismiss = onClose, onClose = onClose, ignoreRelease = !touch, compact = true) {
        ChoiceList {
            copies.forEach { copy ->
                val here = copy.id == playing
                // The upload is ticked only while no Telegram copy stands in for it.
                val ticked = here && playingQuality == 0
                ChoiceLine(
                    title = if (here && qualities.isNotEmpty()) "${copyHeading(copy)}  ·  ${s.detailUploadQuality}" else copyHeading(copy),
                    detail = copyDetail(copy, s, chatOf(copy).takeIf { spans }, among = copies),
                    selected = ticked,
                    modifier = if (ticked) Modifier.focusRequester(focus) else Modifier,
                ) {
                    when {
                        ticked -> onClose()
                        here -> onQuality(0)
                        else -> onPick(copy)
                    }
                }
                if (here) {
                    qualities.forEach { q ->
                        val on = q.height == playingQuality
                        ChoiceLine(
                            title = s.detailTelegramQuality(com.lumiere.app.data.TelegramQualities.label(q.height)),
                            detail = listOfNotNull(
                                s.detailTelegramQualityDetail,
                                q.sizeBytes.takeIf { it > 0 }?.let { s.formatter.size(it) },
                            ).joinToString("  ·  "),
                            selected = on,
                            modifier = if (on) Modifier.focusRequester(focus) else Modifier,
                        ) { if (on) onClose() else onQuality(q.height) }
                    }
                }
            }
        }
        FocusOnOpen(focus)
    }
}

/**
 * What is actually playing, a line a figure, in the pickers' panel. Nothing in it is chosen, so
 * the remote starts on Close, and Back or Close shuts it.
 */
@Composable
internal fun PlaybackDetailsSheet(title: String, lines: List<String>, onClose: () -> Unit) {
    val touch = isTouch()
    val closeFocus = remember { FocusRequester() }
    ChoiceSheet(title = title, onDismiss = onClose, onClose = onClose, closeFocus = closeFocus, ignoreRelease = !touch, compact = true) {
        ChoiceList {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                lines.forEach { line ->
                    Text(line, style = MaterialTheme.typography.bodyLarge, color = Tone.text)
                }
            }
        }
        FocusOnOpen(closeFocus)
    }
}

/**
 * The file's chapters (WP-26), each with its name and where it starts, the one playing ticked and
 * focused. A chapter chosen plays from its start ([onPick]). Lazy, so a file with hundreds of marks
 * composes the screenful; on a television Page Up and Page Down move a screenful (the same keys as
 * every long list). Times stay left to right in a right-to-left language.
 */
@Composable
internal fun ChaptersSheet(
    rows: List<ChapterRow>,
    onPick: (ChapterRow) -> Unit,
    onDismiss: () -> Unit,
    onClose: () -> Unit,
) {
    val s = LocalStrings.current
    val touch = isTouch()
    val focus = remember { FocusRequester() }
    val playing = rows.indexOfFirst { it.current }.coerceAtLeast(0)
    // Starts one line above the chapter playing, so it is in view with the one before it.
    val state = rememberLazyListState(initialFirstVisibleItemIndex = (playing - 1).coerceAtLeast(0))
    val tiles = rememberPageTiles()
    val clock = Translator.messages.formatter::clock
    ChoiceSheet(title = s.playerChapters, onDismiss = onDismiss, onClose = onClose, ignoreRelease = !touch, compact = true) {
        Column(Modifier.weight(1f, fill = false).pageKeys(state, tiles)) {
            ChoiceLazyList(state) {
                itemsIndexed(rows, key = { _, row -> row.index }) { index, row ->
                    ChoiceLine(
                        title = row.title,
                        // The time is a figure: left to right inside a right-to-left line.
                        detail = "\u2066" + clock(row.startMs) + "\u2069",
                        selected = row.current,
                        modifier = Modifier.pageTile(tiles, row.index).then(if (index == playing) Modifier.focusRequester(focus) else Modifier),
                    ) { onPick(row) }
                }
            }
        }
        FocusOnOpen(focus)
    }
}
