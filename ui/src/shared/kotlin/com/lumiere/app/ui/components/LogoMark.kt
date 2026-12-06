package com.lumiere.app.ui.components

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp

/**
 * The app's mark, shared across start-up, onboarding, and update views.
 */
@Composable
fun LogoMark(size: Dp, modifier: Modifier = Modifier, progress: () -> Float = { RESTING }) {
    progress()
    Image(
        AppLogo.Mark,
        contentDescription = null,
        modifier = modifier
            .size(size)
            .clip(RoundedCornerShape(size * TILE_CORNER))
            .semantics { contentDescription = BRAND_NAME },
    )
}

/** Default resting progress position kept for caller compatibility. */
const val RESTING = 0.66f

/** The tile's corner as a share of its side: the lockup's (`MARK_CORNER`) and [AppMark]'s. */
const val TILE_CORNER = 0.22f
