package com.lumiere.app.ui.onboarding

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import com.lumiere.app.data.DeviceFit
import com.lumiere.app.data.DeviceFitOverride
import com.lumiere.app.data.DeviceFitRules
import com.lumiere.app.data.DeviceProbe
import com.lumiere.app.data.DiskInfo
import java.io.File

/**
 * The desktop reads free disk only: a computer's memory is not this app's to judge, and the
 * player's buffers and pictures are already sized for the window. The volume measured is the home
 * folder's, where the app keeps its data unless told otherwise.
 */
object DeviceProbes {
    fun read(home: File = File(System.getProperty("user.home") ?: ".")): DeviceProbe =
        DeviceProbe(freeStorageBytes = DiskInfo.of(home).freeBytes.takeIf { it > 0 })

    fun fit(): DeviceFit = DeviceFitOverride.forced ?: DeviceFitRules.assess(read())
}

@Composable
fun rememberDeviceFit(): DeviceFit = remember { DeviceProbes.fit() }

/** The desktop has no Thumbnails while seeking setting. */
@Composable
fun rememberSeekThumbnailsShown(): Boolean = false

/** Nor the Lighter pictures and Reduce motion rows: only Low storage mode is offered there. */
val hasPictureSettings: Boolean = false

/** A computer has no wallpaper palette for the app to take, so the appearance step never asks. */
internal val wallpaperColoursOffered: Boolean get() = false
