package com.lumiere.app.ui.components

import androidx.compose.foundation.Image
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lumiere.app.ui.theme.Tone

/**
 * The player mark as a vector, in its own colours: the same five paths as Android's
 * `res/drawable/ic_logo.xml`, for the places that have no Android resources (the desktop's window
 * icon and its sign in pane). Drawn with `Image`, never `Icon`, which would tint it flat.
 */
object AppLogo {

    val Mark: ImageVector by lazy {
        ImageVector.Builder(
            name = "AppLogo",
            defaultWidth = 192.dp,
            defaultHeight = 192.dp,
            viewportWidth = 1024f,
            viewportHeight = 1024f,
        ).apply {
            layer(0xFF000000, TILE)
            layer(0xFFFFFFFF, PLAY_OUTLINE)
            layer(0xFF9BC7EF, PLANE_LIGHT)
            layer(0xFF6EA2D8, PLANE_SHADOW)
        }.build()
    }

    private fun ImageVector.Builder.layer(argb: Long, data: String) {
        addPath(PathParser().parsePathString(data).toNodes(), fill = SolidColor(Color(argb)))
    }

    private const val TILE = "M0 0h1024v1024H0z"
    private const val PLAY_OUTLINE =
        "M278.0 621.0L275.0 620.0L271.0 314.0L281.0 278.0L291.0 264.0L308.0 249.0L338.0 237.0" +
            "L366.0 237.0L382.0 241.0L482.0 291.0L655.0 386.0L652.0 389.0L586.0 399.0L568.0 399.0" +
            "L404.0 309.0L382.0 309.0L374.0 313.0L361.0 326.0L357.0 336.0L357.0 590.0L336.0 601.0Z " +
            "M358.0 809.0L328.0 809.0L316.0 805.0L298.0 793.0L287.0 780.0L277.0 754.0L278.0 689.0" +
            "L356.0 667.0L357.0 718.0L363.0 730.0L374.0 739.0L394.0 741.0L628.0 629.0L724.0 573.0" +
            "L744.0 571.0L757.0 582.0L761.0 594.0L759.0 610.0L753.0 622.0L734.0 639.0L588.0 703.0L422.0 783.0Z"
    private const val PLANE_LIGHT =
        "M568.0 617.0L563.0 616.0L553.0 590.0L540.0 567.0L482.0 601.0L470.0 607.0L464.0 607.0" +
            "L461.0 604.0L467.0 578.0L469.0 538.0L471.0 536.0L469.0 512.0L462.0 501.0L420.0 477.0" +
            "L414.0 471.0L396.0 463.0L393.0 456.0L404.0 451.0L452.0 443.0L498.0 431.0L510.0 431.0" +
            "L540.0 423.0L550.0 423.0L560.0 419.0L572.0 419.0L580.0 415.0L616.0 411.0L624.0 407.0" +
            "L694.0 395.0L708.0 395.0L740.0 387.0L784.0 383.0L785.0 386.0L771.0 402.0Z"
    private const val PLANE_SHADOW =
        "M466.0 607.0L463.0 602.0L469.0 584.0L467.0 572.0L471.0 554.0L473.0 516.0L468.0 501.0" +
            "L680.0 421.0L736.0 401.0L741.0 402.0L652.0 447.0L514.0 525.0L531.0 546.0L539.0 560.0" +
            "L539.0 566.0L532.0 567.0L528.0 573.0L518.0 575.0L514.0 581.0L512.0 579.0L510.0 583.0" +
            "L488.0 593.0L486.0 597.0L484.0 595.0L482.0 599.0L476.0 599.0L470.0 605.0L468.0 603.0Z"
}

/**
 * A word set beside the logo where this build is a preview: "Beta" in the browser build, nothing
 * in the apps. Each place that draws the logo draws [BrandBadge] beside it.
 */
val LocalBrandBadge = staticCompositionLocalOf<String?> { null }

/** [LocalBrandBadge] as a small outlined label in the accent, or nothing when the build has none. */
@Composable
fun BrandBadge(modifier: Modifier = Modifier) {
    val text = LocalBrandBadge.current ?: return
    Text(
        text,
        style = MaterialTheme.typography.labelSmall,
        color = Tone.accent,
        maxLines = 1,
        modifier = modifier
            .border(1.dp, Tone.accent.copy(alpha = 0.6f), RoundedCornerShape(6.dp))
            .padding(horizontal = 6.dp, vertical = 1.dp),
    )
}

/** The app's name beside its mark. A brand, never translated. */
const val BRAND_NAME = "Lumiere"

/**
 * How large a [BrandLockup] is drawn: the mark's side, the name's type to go with it, and the
 * room between them. [Small] for bars and corners, [Medium] for sign in, the lock and setup,
 * [Large] for About and the start-up loader, [Desktop] for the computer's Home corner.
 */
class BrandSize(val mark: Dp, val name: TextUnit, val gap: Dp) {
    companion object {
        val Small = BrandSize(26.dp, 18.sp, 10.dp)
        val Medium = BrandSize(44.dp, 26.sp, 14.dp)
        val Large = BrandSize(64.dp, 36.sp, 18.dp)

        /**
         * The desktop's corner lockup over Home: a step above [Small] (which read smaller than the
         * row headings on a computer screen, 2026-11-01) and well under the 40 dp, 28 sp it was
         * drawn at, which was too big (HX60), most of all at 150% and 200% scale where a small
         * window has few dp to give.
         */
        val Desktop = BrandSize(32.dp, 22.sp, 12.dp)
    }
}

/** Whether a [BrandLockup] sets the name beside the mark, under it, or whichever fits. */
enum class BrandLayout { Auto, Row, Stacked }

/**
 * The mark and the name "TMPlayer" together, so whoever is looking knows which app this is
 * (user, 2026-10-22): side by side when the row fits in the width given, otherwise the name
 * centred under the mark. [BrandBadge] ("Beta" in the browser) follows the name, under it when
 * even that line has no room. The name is never cut short.
 *
 * Read out once, as the name: the mark is the name's picture. [mark] replaces the drawn mark
 * (the start-up loader's [LogoMark]); it gets the side to draw at. [color] is the name's, for a
 * lockup over a picture ([com.lumiere.app.ui.theme.Tone.onArt]).
 */
@Composable
fun BrandLockup(
    modifier: Modifier = Modifier,
    size: BrandSize = BrandSize.Small,
    layout: BrandLayout = BrandLayout.Auto,
    color: Color = com.lumiere.app.ui.theme.Tone.text,
    badge: Boolean = true,
    mark: (@Composable (Dp) -> Unit)? = null,
) {
    val badgeText = if (badge) LocalBrandBadge.current else null
    Layout(
        contents = listOf(
            {
                if (mark != null) {
                    mark(size.mark)
                } else {
                    Image(
                        AppLogo.Mark,
                        contentDescription = null,
                        modifier = Modifier.size(size.mark).clip(RoundedCornerShape(size.mark * MARK_CORNER)),
                    )
                }
            },
            {
                Text(
                    BRAND_NAME,
                    style = MaterialTheme.typography.titleLarge.copy(
                        fontSize = size.name,
                        lineHeight = size.name * 1.2f,
                        fontWeight = FontWeight.SemiBold,
                    ),
                    color = color,
                    maxLines = 1,
                    softWrap = false,
                )
            },
            { if (badge) BrandBadge() },
        ),
        modifier = modifier.clearAndSetSemantics {
            contentDescription = listOfNotNull(BRAND_NAME, badgeText).joinToString(" ")
        },
    ) { (markM, nameM, badgeM), constraints ->
        // Measured at their own widths: the name never wraps or shortens.
        val loose = Constraints()
        val markP = markM.single().measure(loose)
        val nameP = nameM.single().measure(loose)
        val badgeP = badgeM.firstOrNull()?.measure(loose)
        val gap = size.gap.roundToPx()
        val badgeGap = (size.gap * 0.7f).roundToPx()
        val badgeW = badgeP?.let { it.width + badgeGap } ?: 0
        val rowW = markP.width + gap + nameP.width + badgeW
        val asRow = when (layout) {
            BrandLayout.Row -> true
            BrandLayout.Stacked -> false
            BrandLayout.Auto -> !constraints.hasBoundedWidth || rowW <= constraints.maxWidth
        }
        if (asRow) {
            val h = maxOf(markP.height, nameP.height, badgeP?.height ?: 0)
            layout(rowW.coerceAtLeast(constraints.minWidth), h.coerceAtLeast(constraints.minHeight)) {
                markP.placeRelative(0, (h - markP.height) / 2)
                val nameX = markP.width + gap
                nameP.placeRelative(nameX, (h - nameP.height) / 2)
                badgeP?.placeRelative(nameX + nameP.width + badgeGap, (h - badgeP.height) / 2)
            }
        } else {
            val under = (size.gap * 0.6f).roundToPx()
            val nameLine = nameP.width + badgeW
            // The badge stays on the name's line while that fits, else it takes a line of its own.
            val badgeBeside = badgeP != null && (!constraints.hasBoundedWidth || nameLine <= constraints.maxWidth)
            val badgeBelow = badgeP != null && !badgeBeside
            val lineW = if (badgeBeside) nameLine else nameP.width
            val lineH = maxOf(nameP.height, if (badgeBeside) badgeP!!.height else 0)
            val w = maxOf(markP.width, lineW, if (badgeBelow) badgeP!!.width else 0)
                .coerceAtLeast(constraints.minWidth)
            val h = markP.height + under + lineH + (if (badgeBelow) badgeGap + badgeP!!.height else 0)
            layout(w, h.coerceAtLeast(constraints.minHeight)) {
                markP.placeRelative((w - markP.width) / 2, 0)
                val lineY = markP.height + under
                val lineX = (w - lineW) / 2
                nameP.placeRelative(lineX, lineY + (lineH - nameP.height) / 2)
                if (badgeP != null) {
                    if (badgeBeside) {
                        badgeP.placeRelative(lineX + nameP.width + badgeGap, lineY + (lineH - badgeP.height) / 2)
                    } else {
                        badgeP.placeRelative((w - badgeP.width) / 2, lineY + lineH + badgeGap)
                    }
                }
            }
        }
    }
}

/** The mark's corner as a share of its side, as the desktop has always clipped it. */
private const val MARK_CORNER = TILE_CORNER
