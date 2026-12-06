package com.lumiere.app.desktop.os

import com.lumiere.app.platform.TransferNotifier.Kind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TransferNotificationTextTest {

    private val gb = 1024L * 1024 * 1024

    @Test
    fun progressBodySaysPercentSizesAndSpeed() {
        val body = TransferNotificationText.progressBody(done = gb, total = 2 * gb, bytesPerSecond = 3L * 1024 * 1024)
        assertTrue(body, body.startsWith("50 %, "))
        assertTrue(body, body.contains(" of "))
        assertEquals(3, body.split(", ").size)
    }

    @Test
    fun progressBodyWithoutSizeIsJustBytes() {
        val body = TransferNotificationText.progressBody(done = gb, total = null, bytesPerSecond = null)
        assertFalse(body.contains("%"))
        assertNull(TransferNotificationText.percent(5, 0))
        assertEquals(100, TransferNotificationText.percent(9, 5))
    }

    @Test
    fun summariesNameTheKind() {
        assertEquals("Downloading Film", TransferNotificationText.summary(Kind.Download, "Film"))
        assertEquals("Moving Film into Downloads", TransferNotificationText.summary(Kind.MoveToDownloads, "Film"))
        assertEquals("Moving 12 downloads", TransferNotificationText.summary(Kind.Migrate, "Moving 12 downloads"))
    }
}
