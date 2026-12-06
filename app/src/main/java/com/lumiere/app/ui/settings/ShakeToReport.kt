package com.lumiere.app.ui.settings

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import com.lumiere.app.data.FormFactor
import kotlin.math.sqrt

/** Tracks whether a Report a problem window is already open, so shaking does not stack another. */
internal object ShakeToReportGate {
    private var openCount by mutableIntStateOf(0)

    val isOpen: Boolean get() = openCount > 0

    fun enter() {
        openCount++
    }

    fun exit() {
        if (openCount > 0) openCount--
    }
}

/**
 * Pure two-peak shake detector over accelerometer g-force readings.
 * Requires [REQUIRED_SHAKES] peaks >= [THRESHOLD_G] separated by [MIN_PEAK_GAP_NS] within
 * [WINDOW_NS], followed by a [COOLDOWN_NS] quiet period so one shake fires once.
 */
internal class ShakeWindow {
    private var count = 0
    private var windowStartNs = 0L
    private var lastPeakNs = 0L
    private var lastTriggerNs = 0L

    fun onAcceleration(x: Float, y: Float, z: Float, timestampNs: Long): Boolean {
        val gX = x / SensorManager.GRAVITY_EARTH
        val gY = y / SensorManager.GRAVITY_EARTH
        val gZ = z / SensorManager.GRAVITY_EARTH
        val gForce = sqrt(gX * gX + gY * gY + gZ * gZ)
        if (gForce < THRESHOLD_G) return false

        if (lastTriggerNs != 0L && timestampNs - lastTriggerNs < COOLDOWN_NS) return false
        if (lastPeakNs != 0L && timestampNs - lastPeakNs < MIN_PEAK_GAP_NS) return false

        if (count == 0 || timestampNs - windowStartNs > WINDOW_NS) {
            count = 1
            windowStartNs = timestampNs
        } else {
            count++
        }
        lastPeakNs = timestampNs

        if (count >= REQUIRED_SHAKES) {
            count = 0
            windowStartNs = 0L
            lastTriggerNs = timestampNs
            return true
        }
        return false
    }

    fun reset() {
        count = 0
        windowStartNs = 0L
        lastPeakNs = 0L
    }

    companion object {
        private const val THRESHOLD_G = 2.3f
        private const val REQUIRED_SHAKES = 2
        private const val WINDOW_NS = 600_000_000L
        private const val MIN_PEAK_GAP_NS = 120_000_000L
        private const val COOLDOWN_NS = 1_500_000_000L
    }
}

/** Listens for a device shake while [enabled] and the activity is resumed on a handheld device. */
@Composable
internal fun ShakeToReportEffect(enabled: Boolean, onShake: () -> Unit) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val lifecycleState by lifecycleOwner.lifecycle.currentStateAsState()
    val haptic = LocalHapticFeedback.current
    val currentOnShake by rememberUpdatedState(onShake)
    val currentHaptic by rememberUpdatedState(haptic)

    val sensorManager = remember(context) {
        context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
    }
    val accelerometer = remember(sensorManager) {
        sensorManager?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
    }
    val active = enabled &&
        !FormFactor.isTv(context) &&
        lifecycleState.isAtLeast(Lifecycle.State.RESUMED) &&
        sensorManager != null &&
        accelerometer != null

    val detector = remember { ShakeWindow() }

    DisposableEffect(active, sensorManager, accelerometer) {
        if (!active || sensorManager == null || accelerometer == null) {
            detector.reset()
            return@DisposableEffect onDispose {}
        }
        val listener = object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent) {
                if (event.values.size < 3) return
                if (detector.onAcceleration(event.values[0], event.values[1], event.values[2], event.timestamp)) {
                    currentHaptic.performHapticFeedback(HapticFeedbackType.LongPress)
                    currentOnShake()
                }
            }

            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
        }
        sensorManager.registerListener(listener, accelerometer, SensorManager.SENSOR_DELAY_UI)
        onDispose {
            sensorManager.unregisterListener(listener)
            detector.reset()
        }
    }
}
