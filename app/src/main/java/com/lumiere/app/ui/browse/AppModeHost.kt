package com.lumiere.app.ui.browse

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import com.lumiere.app.data.AppMode
import com.lumiere.app.ui.components.AppLogo
import com.lumiere.app.ui.components.AppModeSwitch
import com.lumiere.app.ui.components.BRAND_NAME
import com.lumiere.app.ui.components.BrandLayout
import com.lumiere.app.ui.components.BrandLockup
import com.lumiere.app.ui.components.BrandSize
import com.lumiere.app.ui.components.TILE_CORNER
import com.lumiere.app.ui.theme.Tone

/**
 * Shell-level mode coordination passed down from `MainActivity` so Phone Home, the Music root,
 * and `TvTopBar` stay in sync without breaking preview/test signatures that don't host modes.
 */
@Immutable
data class AppModeController(
    val mode: AppMode,
    val onSelect: (AppMode) -> Unit,
    val tvFocusReturn: AppMode? = null,
    val onConsumeTvFocusReturn: () -> Unit = {},
)

val LocalAppModeController = staticCompositionLocalOf<AppModeController?> { null }

/**
 * Horizontal clearance kept on the trailing edge of the Phone header so [PhoneBrandModeHeader]
 * never collides with [AccountButton] (`FloatingChrome.PageButton` at `10.dp` from the edge).
 */
internal val PHONE_ACCOUNT_CLEARANCE = 68.dp

/**
 * Phone top brand row placing [BrandLockup] at the start and [AppModeSwitch] cleanly between the
 * brand and the trailing profile avatar. Falls back to mark-only if the window is ultra-narrow or
 * font scale would push `"Lumiere"` into the switch.
 */
@Composable
internal fun PhoneBrandModeHeader(
    modifier: Modifier,
    onArt: Boolean,
    controller: AppModeController,
    fade: () -> Float = { 1f },
) {
    val brandColor = if (onArt) Tone.onArt else Tone.text
    Layout(
        contents = listOf(
            {
                BrandLockup(
                    layout = BrandLayout.Row,
                    color = brandColor,
                )
            },
            {
                Image(
                    AppLogo.Mark,
                    contentDescription = null,
                    modifier = Modifier
                        .size(BrandSize.Small.mark)
                        .clip(RoundedCornerShape(BrandSize.Small.mark * TILE_CORNER))
                        .clearAndSetSemantics { contentDescription = BRAND_NAME },
                )
            },
            {
                AppModeSwitch(
                    mode = controller.mode,
                    onSelect = controller.onSelect,
                    tv = false,
                )
            },
        ),
        modifier = modifier
            .fillMaxWidth()
            .padding(end = PHONE_ACCOUNT_CLEARANCE)
            .graphicsLayer { alpha = fade() },
    ) { (brandM, markM, switchM), constraints ->
        val loose = Constraints()
        val switchP = switchM.single().measure(loose)
        val brandFullP = brandM.single().measure(loose)
        val gapPx = 8.dp.roundToPx()
        val wideThresholdPx = 360.dp.roundToPx()
        val maxW = if (constraints.hasBoundedWidth) constraints.maxWidth else (brandFullP.width + gapPx + switchP.width)
        val fitsFullBrand = brandFullP.width + gapPx + switchP.width <= maxW
        if (fitsFullBrand) {
            val h = maxOf(brandFullP.height, switchP.height)
            val freeAfterBrand = (maxW - brandFullP.width - switchP.width).coerceAtLeast(gapPx)
            val switchX = if (maxW - brandFullP.width <= wideThresholdPx) {
                (brandFullP.width + freeAfterBrand / 2).coerceAtLeast(brandFullP.width + gapPx)
            } else {
                (maxW - switchP.width).coerceAtLeast(brandFullP.width + gapPx)
            }
            layout(maxW, h) {
                brandFullP.placeRelative(0, (h - brandFullP.height) / 2)
                switchP.placeRelative(switchX, (h - switchP.height) / 2)
            }
        } else {
            val markP = markM.single().measure(loose)
            val h = maxOf(markP.height, switchP.height)
            val switchX = (maxW - switchP.width).coerceAtLeast(markP.width + gapPx)
            val width = maxOf(maxW, switchX + switchP.width)
            layout(width, h) {
                markP.placeRelative(0, (h - markP.height) / 2)
                switchP.placeRelative(switchX, (h - switchP.height) / 2)
            }
        }
    }
}
