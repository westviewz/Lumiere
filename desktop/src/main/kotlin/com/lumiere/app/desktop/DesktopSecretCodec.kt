package com.lumiere.app.desktop

import com.lumiere.app.desktop.os.OsInfo
import com.lumiere.app.platform.AesGcmSecretCodec
import com.lumiere.app.platform.Logger
import com.lumiere.app.platform.SecretCodec
import com.lumiere.app.platform.SecretFiles
import com.sun.jna.platform.win32.Crypt32Util
import java.io.File
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec

/**
 * Desktop secret wrapper: protects a per-install 256-bit AES master key with Windows DPAPI on
 * Windows, or owner-only (`0600`) storage on POSIX systems.
 */
object DesktopSecretCodec {
    private const val MASTER_FILE = ".master.key"
    private const val DPAPI_PREFIX = "dpapi:v1:"
    private const val RAW_PREFIX = "raw:v1:"
    private const val KEY_BYTES = 32
    private const val TAG = "DesktopSecretCodec"
    private val random = SecureRandom()

    fun create(dataDir: File): SecretCodec {
        val file = File(dataDir, MASTER_FILE)
        return AesGcmSecretCodec { getOrCreateKey(file) }
    }

    @Synchronized
    private fun getOrCreateKey(file: File): SecretKey? = runCatching {
        readKey(file)?.let { return@runCatching SecretKeySpec(it, "AES") }
        val raw = ByteArray(KEY_BYTES).also(random::nextBytes)
        val sealed = if (OsInfo.isWindows) {
            runCatching {
                DPAPI_PREFIX + Base64.getEncoder().encodeToString(Crypt32Util.cryptProtectData(raw))
            }.getOrElse {
                RAW_PREFIX + Base64.getEncoder().encodeToString(raw)
            }
        } else {
            RAW_PREFIX + Base64.getEncoder().encodeToString(raw)
        }
        SecretFiles.writeAtomic(file, sealed)
        SecretKeySpec(raw, "AES")
    }.onFailure { error ->
        Logger.w(TAG, "Desktop master key unavailable: ${error.javaClass.simpleName}")
    }.getOrNull()

    private fun readKey(file: File): ByteArray? {
        if (!file.isFile) return null
        val text = runCatching { file.readText(Charsets.UTF_8).trim() }.getOrNull() ?: return null
        val raw = when {
            text.startsWith(DPAPI_PREFIX) && OsInfo.isWindows -> runCatching {
                Crypt32Util.cryptUnprotectData(Base64.getDecoder().decode(text.removePrefix(DPAPI_PREFIX)))
            }.getOrNull()
            text.startsWith(RAW_PREFIX) -> runCatching {
                Base64.getDecoder().decode(text.removePrefix(RAW_PREFIX))
            }.getOrNull()
            else -> null
        }
        return raw?.takeIf { it.size == KEY_BYTES }
    }
}
