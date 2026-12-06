package com.lumiere.app.desktop.player

import com.lumiere.app.player.VideoScale
import org.junit.Assert.assertEquals
import org.junit.Test

/** Maps [VideoScale] to mpv's `video-aspect-override`, `keepaspect`, and `panscan`. */
class VideoAspectTest {

    @Test
    fun `Original, Fill or Stretch keeps the file's own aspect`() {
        for (scale in listOf(VideoScale.Fit, VideoScale.Crop, VideoScale.Stretch)) {
            assertEquals(VideoAspect.NONE, VideoAspect.override(scale))
        }
    }

    @Test
    fun `a fixed shape sets its ratio`() {
        assertEquals("1.777778", VideoAspect.override(VideoScale.Ratio16x9))
        assertEquals("1.333333", VideoAspect.override(VideoScale.Ratio4x3))
        assertEquals("2.333333", VideoAspect.override(VideoScale.Ratio21x9))
        assertEquals("2.350000", VideoAspect.override(VideoScale.Ratio235))
        assertEquals("1.000000", VideoAspect.override(VideoScale.Square))
    }

    @Test
    fun `fill sets keepaspect and panscan for every shape`() {
        for (scale in VideoScale.entries) {
            val fill = VideoAspect.fill(scale)
            assertEquals(scale == VideoScale.Stretch, !fill.keepAspect)
            assertEquals(if (scale == VideoScale.Crop) 1.0 else 0.0, fill.panscan, 0.0)
        }
    }
}
