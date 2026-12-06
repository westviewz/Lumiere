package com.lumiere.app.desktop

import com.lumiere.app.desktop.os.OsInfo
import com.lumiere.app.platform.AesGcmSecretCodec
import com.lumiere.app.platform.Logger
import com.lumiere.app.platform.SecretCodec
import com.lumiere.app.platform.SecretCodecException
import com.lumiere.app.platform.SecretFiles
import com.sun.jna.platform.win32.Crypt32Util
import java.io.File
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.TimeUnit
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec

/**
 * Desktop secret wrapper protecting a per-install 256-bit AES master key:
 * - **Windows:** Protected with Windows DPAPI (`CryptProtectData`), never downgraded to plaintext.
 * - **macOS:** Stored in macOS Keychain (`keychain:v1:` marker on disk) when available.
 * - **Linux:** Stored in Freedesktop Secret Service (`secret-service:v1:` marker on disk) when available.
 *
 * Security limitation: On headless/minimal Linux or macOS setups lacking Secret Service or Keychain,
 * initial setup falls back to `raw:v1:` with owner-only (`0600`) file and `0700` directory
 * permissions. Because the master key sits in the same user data directory as `.db.key` without
 * OS-keyring wrapping in that fallback mode, any process or backup running with access to that user
 * directory can recover the wrapped keys.
 *
 * Existing corrupted or unreadable `.master.key` files are NEVER overwritten so encrypted secrets
 * and TDLib databases remain recoverable once the OS keyring/DPAPI session is restored.
 */
object DesktopSecretCodec {
    internal const val MASTER_FILE = ".master.key"
    internal const val DPAPI_PREFIX = "dpapi:v1:"
    internal const val RAW_PREFIX = "raw:v1:"
    internal const val KEYCHAIN_MARKER = "keychain:v1:"
    internal const val SECRET_SERVICE_MARKER = "secret-service:v1:"
    private const val KEY_BYTES = 32
    private const val TAG = "DesktopSecretCodec"
    private const val SERVICE_NAME = "com.lumiere.app.master-key"
    private const val ACCOUNT_NAME = "lumiere-master"
    private val random = SecureRandom()

    internal interface Backend {
        val isWindows: Boolean
        val isMac: Boolean
        val isLinux: Boolean
        fun dpapiProtect(raw: ByteArray): ByteArray
        fun dpapiUnprotect(sealed: ByteArray): ByteArray
        fun keychainStore(encodedKey: String): Boolean
        fun keychainLoad(): String?
        fun secretServiceStore(encodedKey: String): Boolean
        fun secretServiceLoad(): String?
    }

    internal object SystemBackend : Backend {
        override val isWindows: Boolean get() = OsInfo.isWindows
        override val isMac: Boolean get() = OsInfo.isMac
        override val isLinux: Boolean get() = OsInfo.isLinux

        override fun dpapiProtect(raw: ByteArray): ByteArray = Crypt32Util.cryptProtectData(raw)
        override fun dpapiUnprotect(sealed: ByteArray): ByteArray = Crypt32Util.cryptUnprotectData(sealed)

        override fun keychainStore(encodedKey: String): Boolean {
            if (!File("/usr/bin/security").canExecute()) return false
            val cmd = "add-generic-password -U -a \"$ACCOUNT_NAME\" -s \"$SERVICE_NAME\" -w \"${encodedKey.replace("\"", "")}\"\n"
            return runProcess(listOf("/usr/bin/security", "-i"), stdin = cmd) != null
        }

        override fun keychainLoad(): String? {
            if (!File("/usr/bin/security").canExecute()) return null
            return runProcess(
                listOf("/usr/bin/security", "find-generic-password", "-w", "-a", ACCOUNT_NAME, "-s", SERVICE_NAME),
            )?.trim()?.takeIf { it.isNotEmpty() }
        }

        override fun secretServiceStore(encodedKey: String): Boolean {
            if (System.getenv("DBUS_SESSION_BUS_ADDRESS").isNullOrBlank()) return false
            if (!OsInfo.onPath("secret-tool")) return false
            return runProcess(
                listOf(
                    "secret-tool",
                    "store",
                    "--label=Lumiere Local Encryption Key",
                    "service",
                    SERVICE_NAME,
                    "account",
                    ACCOUNT_NAME,
                ),
                stdin = encodedKey,
            ) != null
        }

        override fun secretServiceLoad(): String? {
            if (System.getenv("DBUS_SESSION_BUS_ADDRESS").isNullOrBlank()) return null
            if (!OsInfo.onPath("secret-tool")) return null
            return runProcess(
                listOf("secret-tool", "lookup", "service", SERVICE_NAME, "account", ACCOUNT_NAME),
            )?.trim()?.takeIf { it.isNotEmpty() }
        }

        private fun runProcess(command: List<String>, stdin: String? = null): String? = runCatching {
            val process = ProcessBuilder(command).redirectErrorStream(true).start()
            if (stdin != null) {
                process.outputStream.bufferedWriter(Charsets.UTF_8).use { writer ->
                    writer.write(stdin)
                    writer.flush()
                }
            } else {
                process.outputStream.close()
            }
            val output = process.inputStream.bufferedReader(Charsets.UTF_8).readText()
            if (!process.waitFor(5, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                return null
            }
            if (process.exitValue() == 0) output else null
        }.getOrNull()
    }

    internal sealed interface MasterKeyStatus {
        data class Ready(val key: SecretKey) : MasterKeyStatus
        data object Missing : MasterKeyStatus
        data class Unreadable(val reason: String, val cause: Throwable? = null) : MasterKeyStatus
    }

    fun create(dataDir: File): SecretCodec = create(dataDir, SystemBackend)

    internal fun create(dataDir: File, backend: Backend): SecretCodec {
        val file = File(dataDir, MASTER_FILE)
        val lock = Any()
        return AesGcmSecretCodec {
            synchronized(lock) {
                getOrCreateKey(file, backend)
            }
        }
    }

    internal fun inspectStatus(dataDir: File, backend: Backend = SystemBackend): MasterKeyStatus {
        val file = File(dataDir, MASTER_FILE)
        return readKey(file, backend)
    }

    @Synchronized
    private fun getOrCreateKey(file: File, backend: Backend): SecretKey {
        if (file.exists()) {
            return when (val status = readKey(file, backend)) {
                is MasterKeyStatus.Ready -> status.key
                is MasterKeyStatus.Missing -> {
                    throw SecretCodecException("Master key disappeared during read; refusing overwrite")
                }
                is MasterKeyStatus.Unreadable -> {
                    Logger.w(TAG, "Refusing to overwrite existing unreadable .master.key: ${status.reason}")
                    throw SecretCodecException(
                        "Existing master key is corrupted or cannot be unlocked (${status.reason}). Preserving existing file for recovery.",
                        status.cause,
                    )
                }
            }
        }

        val raw = ByteArray(KEY_BYTES).also(random::nextBytes)
        val b64 = Base64.getEncoder().encodeToString(raw)
        val sealed = when {
            backend.isWindows -> {
                val protected = try {
                    backend.dpapiProtect(raw)
                } catch (error: Throwable) {
                    Logger.w(TAG, "Windows DPAPI protection failed: ${error.javaClass.simpleName}")
                    throw SecretCodecException("Windows DPAPI master-key protection failed", error)
                }
                DPAPI_PREFIX + Base64.getEncoder().encodeToString(protected)
            }
            backend.isMac -> {
                if (backend.keychainStore(b64)) {
                    KEYCHAIN_MARKER
                } else {
                    Logger.w(TAG, "macOS Keychain unavailable; falling back to 0600 file-only master key")
                    RAW_PREFIX + b64
                }
            }
            backend.isLinux -> {
                if (backend.secretServiceStore(b64)) {
                    SECRET_SERVICE_MARKER
                } else {
                    Logger.w(TAG, "Linux Secret Service unavailable; falling back to 0600 file-only master key")
                    RAW_PREFIX + b64
                }
            }
            else -> RAW_PREFIX + b64
        }

        SecretFiles.writeAtomic(file, sealed)
        return SecretKeySpec(raw, "AES")
    }

    private fun readKey(file: File, backend: Backend): MasterKeyStatus {
        if (!file.exists()) return MasterKeyStatus.Missing
        if (!file.isFile) return MasterKeyStatus.Unreadable("Master key path is not a regular file")
        val text = try {
            file.readText(Charsets.UTF_8).trim()
        } catch (error: Throwable) {
            return MasterKeyStatus.Unreadable("Could not read master key file", error)
        }
        if (text.isEmpty()) return MasterKeyStatus.Unreadable("Master key file is empty")

        return when {
            text.startsWith(DPAPI_PREFIX) -> {
                if (!backend.isWindows) {
                    MasterKeyStatus.Unreadable("DPAPI master key cannot be unlocked on non-Windows host")
                } else {
                    val raw = try {
                        val payload = Base64.getDecoder().decode(text.removePrefix(DPAPI_PREFIX))
                        backend.dpapiUnprotect(payload)
                    } catch (error: Throwable) {
                        Logger.w(TAG, "DPAPI unprotect failed: ${error.javaClass.simpleName}")
                        return MasterKeyStatus.Unreadable("Windows DPAPI unprotect failed", error)
                    }
                    decodeRawKey(raw)
                }
            }
            text == KEYCHAIN_MARKER -> {
                val encoded = backend.keychainLoad()
                    ?: return MasterKeyStatus.Unreadable("macOS Keychain entry could not be unlocked or is missing")
                decodeEncodedKey(encoded)
            }
            text == SECRET_SERVICE_MARKER -> {
                val encoded = backend.secretServiceLoad()
                    ?: return MasterKeyStatus.Unreadable("Linux Secret Service entry could not be unlocked or is missing")
                decodeEncodedKey(encoded)
            }
            text.startsWith(RAW_PREFIX) -> {
                decodeEncodedKey(text.removePrefix(RAW_PREFIX))
            }
            else -> MasterKeyStatus.Unreadable("Unrecognized master key format")
        }
    }

    private fun decodeEncodedKey(encoded: String): MasterKeyStatus = try {
        decodeRawKey(Base64.getDecoder().decode(encoded))
    } catch (error: Throwable) {
        MasterKeyStatus.Unreadable("Invalid master key encoding", error)
    }

    private fun decodeRawKey(raw: ByteArray): MasterKeyStatus =
        if (raw.size == KEY_BYTES) {
            MasterKeyStatus.Ready(SecretKeySpec(raw, "AES"))
        } else {
            MasterKeyStatus.Unreadable("Unexpected master key length (${raw.size})")
        }
}
