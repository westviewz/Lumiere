package com.lumiere.app.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.lumiere.app.data.AppMode
import com.lumiere.app.ui.i18n.LocalStrings
import com.lumiere.app.ui.icons.TmIcons
import com.lumiere.app.ui.theme.FloatingTone
import com.lumiere.app.ui.theme.Motion
import com.lumiere.app.ui.theme.Tone
import com.lumiere.app.ui.theme.collectIsFocusVisibleAsState
import com.lumiere.app.ui.theme.floatingBorder
import com.lumiere.app.ui.theme.focusRing
import com.lumiere.app.ui.theme.rememberReducedMotion

const val APP_MODE_SWITCH_TAG = "app-mode-switch"
const val APP_MODE_VIDEO_TAG = "app-mode-video"
const val APP_MODE_MUSIC_TAG = "app-mode-music"

/**
 * Compact global Video / Music mode toggle designed to sit cleanly between the Lumiere brand mark
 * and the profile avatar without enlarging the toolbar or relying on text labels.
 */
@Composable
fun AppModeSwitch(
    mode: AppMode,
    onSelect: (AppMode) -> Unit,
    modifier: Modifier = Modifier,
    tv: Boolean = false,
    videoFocus: FocusRequester? = null,
    musicFocus: FocusRequester? = null,
) {
    val s = LocalStrings.current
    val stepTick = rememberStepTick()
    val pillHeight = if (tv) 40.dp else 34.dp
    val segmentWidth = if (tv) 38.dp else 34.dp
    val segmentHeight = if (tv) 34.dp else 28.dp
    val iconSize = if (tv) 19.dp else 17.dp
    val pick: (AppMode) -> Unit = { chosen ->
        if (chosen != mode) stepTick()
        onSelect(chosen)
    }

    Row(
        modifier
            .then(if (tv) Modifier else Modifier.shadow(FloatingChrome.Shadow, CircleShape))
            .height(pillHeight)
            .clip(CircleShape)
            .background(FloatingTone.menu)
            .border(floatingBorder(), CircleShape)
            .padding(horizontal = 3.dp)
            .selectableGroup()
            .semantics { contentDescription = s.musicModeSwitchLabel }
            .testTag(APP_MODE_SWITCH_TAG),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        ModeOption(
            icon = TmIcons.VideoMode,
            label = s.musicModeVideo,
            selected = mode == AppMode.Video,
            tv = tv,
            segmentWidth = segmentWidth,
            segmentHeight = segmentHeight,
            iconSize = iconSize,
            onClick = { pick(AppMode.Video) },
            modifier = Modifier
                .then(if (videoFocus != null) Modifier.focusRequester(videoFocus) else Modifier)
                .testTag(APP_MODE_VIDEO_TAG),
        )
        ModeOption(
            icon = TmIcons.MusicMode,
            label = s.musicModeMusic,
            selected = mode == AppMode.Music,
            tv = tv,
            segmentWidth = segmentWidth,
            segmentHeight = segmentHeight,
            iconSize = iconSize,
            onClick = { pick(AppMode.Music) },
            modifier = Modifier
                .then(if (musicFocus != null) Modifier.focusRequester(musicFocus) else Modifier)
                .testTag(APP_MODE_MUSIC_TAG),
        )
    }
}

@Composable
private fun ModeOption(
    icon: ImageVector,
    label: String,
    selected: Boolean,
    tv: Boolean,
    segmentWidth: Dp,
    segmentHeight: Dp,
    iconSize: Dp,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val interactions = remember { MutableInteractionSource() }
    val focused by if (tv) interactions.collectIsFocusedAsState() else interactions.collectIsFocusVisibleAsState()
    val still = rememberReducedMotion() || Motion.reduced
    val duration = if (still) 0 else Motion.Fast
    val restColor = if (selected) Tone.accent else Color.Transparent
    val fill by animateColorAsState(
        targetValue = when {
            selected -> Tone.accent
            focused -> Tone.focusFill
            else -> Color.Transparent
        },
        animationSpec = Motion.standard(duration),
        label = "modeFill",
    )
    val tint by animateColorAsState(
        targetValue = when {
            selected -> Tone.onAccent
            focused -> Tone.onFocusFill
            else -> Tone.muted
        },
        animationSpec = Motion.standard(duration),
        label = "modeTint",
    )

    Box(
        modifier
            .width(segmentWidth)
            .height(segmentHeight)
            .clip(CircleShape)
            .background(fill)
            .focusRing(
                focused = focused,
                shape = CircleShape,
                filled = true,
                rest = if (selected) restColor else Color.Unspecified,
            )
            .clickable(
                interactionSource = interactions,
                indication = null,
                role = Role.Tab,
                onClick = onClick,
            )
            .semantics {
                role = Role.Tab
                this.selected = selected
                contentDescription = label
            },
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = tint,
            modifier = Modifier.size(iconSize),
        )
    }
}
