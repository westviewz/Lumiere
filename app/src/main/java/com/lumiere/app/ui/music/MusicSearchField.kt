package com.lumiere.app.ui.music

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.lumiere.app.ui.components.ClearButton
import com.lumiere.app.ui.components.TvSearchField
import com.lumiere.app.ui.i18n.LocalStrings
import com.lumiere.app.ui.icons.TmIcons
import com.lumiere.app.ui.theme.FloatingTone
import com.lumiere.app.ui.theme.Tone
import com.lumiere.app.ui.theme.floatingBorder

internal const val MUSIC_SEARCH_INPUT_TAG = "music-search-input"

/**
 * Shared search input matching Lumiere's native floating pill on touch devices and D-pad
 * press-to-edit [TvSearchField] on Android TV.
 */
@Composable
internal fun MusicSearchBar(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    tv: Boolean,
    modifier: Modifier = Modifier,
    onSubmit: () -> Unit = {},
) {
    if (tv) {
        TvSearchField(
            value = value,
            onValueChange = onValueChange,
            placeholder = placeholder,
            onSubmit = onSubmit,
            modifier = modifier
                .fillMaxWidth()
                .testTag(MUSIC_SEARCH_INPUT_TAG),
        )
        return
    }

    val s = LocalStrings.current
    var focused by remember { mutableStateOf(false) }
    val borderColor by animateColorAsState(
        targetValue = if (focused) Tone.accent else Tone.outline.copy(alpha = 0.55f),
        label = "musicSearchBorder",
    )
    val glassColor by animateColorAsState(
        targetValue = if (focused) Tone.accent else Tone.muted,
        label = "musicSearchIcon",
    )

    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(52.dp)
            .clip(CircleShape)
            .background(FloatingTone.menu)
            .border(floatingBorder(), CircleShape)
            .border(1.dp, borderColor, CircleShape)
            .onFocusChanged { focused = it.hasFocus }
            .padding(start = 16.dp, end = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = TmIcons.Search,
            contentDescription = null,
            tint = glassColor,
            modifier = Modifier.size(20.dp),
        )
        Spacer(Modifier.width(10.dp))
        BasicTextField(
            value = value,
            onValueChange = onValueChange,
            singleLine = true,
            textStyle = MaterialTheme.typography.bodyMedium.copy(color = Tone.text),
            cursorBrush = SolidColor(Tone.accent),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { onSubmit() }),
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight()
                .testTag(MUSIC_SEARCH_INPUT_TAG),
            decorationBox = { inner ->
                Box(
                    modifier = Modifier.fillMaxWidth().fillMaxHeight(),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    if (value.isEmpty()) {
                        Text(
                            text = placeholder,
                            style = MaterialTheme.typography.bodyMedium,
                            color = Tone.muted,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    inner()
                }
            },
        )
        if (value.isNotEmpty()) {
            ClearButton(
                label = s.browseClearSearch,
                onClick = { onValueChange("") },
            )
        }
    }
}
