package com.lumiere.app.desktop.os

import kotlin.system.exitProcess

/**
 * Ends the process once the window is gone.
 */
object AppExit {

    private const val HALT_AFTER_MS = 5_000L

    fun now(code: Int = 0): Nothing {
        runCatching { SingleInstance.close() }
        Thread {
            Thread.sleep(HALT_AFTER_MS)
            Runtime.getRuntime().halt(code)
        }.apply { isDaemon = true }.start()
        exitProcess(code)
    }
}
