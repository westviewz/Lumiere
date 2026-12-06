package com.lumiere.app.desktop.os

import com.lumiere.app.platform.Logger
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.jetbrains.skiko.SystemTheme
import org.jetbrains.skiko.currentSystemTheme
import java.util.concurrent.TimeUnit

/**
 * Whether Windows is in its dark appearance, for the "System" theme, kept current while the app
 * runs so a change in the OS reaches the window without a restart.
 */
object SystemAppearance {

    private val state = MutableStateFlow(true)
    private var started = false

    /** True while the OS asks for dark, or says nothing. */
    val dark: StateFlow<Boolean>
        get() {
            start()
            return state.asStateFlow()
        }

    @Synchronized
    private fun start() {
        if (started) return
        started = true
        state.value = read() ?: true
        Thread({
            while (true) {
                runCatching { TimeUnit.MILLISECONDS.sleep(POLL_MS) }.onFailure { return@Thread }
                val now = runCatching { read() }.getOrNull() ?: continue
                if (now != state.value) {
                    Logger.i(TAG, "system appearance is now ${if (now) "dark" else "light"}")
                    state.value = now
                }
            }
        }, "system-appearance").apply { isDaemon = true }.start()
    }

    /** Dark, light, or null when the OS says nothing. */
    private fun read(): Boolean? = when (currentSystemTheme) {
        SystemTheme.DARK -> true
        SystemTheme.LIGHT -> false
        else -> null
    }

    private const val POLL_MS = 2_000L
    private const val TAG = "SystemAppearance"
}
