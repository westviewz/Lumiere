package com.lumiere.app.desktop.player

import com.lumiere.app.player.VideoScale

/**
 * Maps [VideoScale] to mpv's `video-aspect-override`, `keepaspect`, and `panscan` properties:
 * a fixed ratio overrides aspect directly, while Original, Fill, and Stretch keep the file's
 * own aspect and control fitting via `panscan` and `keepaspect`.
 */
internal object VideoAspect {

    /** mpv's word for "the file's own aspect". */
    const val NONE = "no"

    /** What to give `video-aspect-override` for [scale]. */
    fun override(scale: VideoScale): String = scale.ratio?.let(::format) ?: NONE

    /** mpv's keepaspect and panscan for a shape: Fill crops by panscan, Stretch drops the aspect. */
    data class Fill(val keepAspect: Boolean, val panscan: Double)

    fun fill(scale: VideoScale): Fill = when (scale) {
        VideoScale.Crop -> Fill(keepAspect = true, panscan = 1.0)
        VideoScale.Stretch -> Fill(keepAspect = false, panscan = 0.0)
        else -> Fill(keepAspect = true, panscan = 0.0)
    }

    private fun format(aspect: Double): String = String.format(java.util.Locale.ROOT, "%.6f", aspect)
}
