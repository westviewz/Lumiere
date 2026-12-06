package com.lumiere.app.platform

import dev.g000sha256.tdl.TdlClient
import dev.g000sha256.tdl.TdlResult
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermissions
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Seals local credentials and database keys at rest. Values already stored without the codec's
 * prefix pass through [unprotect] unchanged so upgrades migrate cleanly without losing sign-ins.
 */
interface SecretCodec {
    fun protect(plain: String): String
    fun unprotect(stored: String): String

    object Plain : SecretCodec {
        override fun protect(plain: String): String = plain
        override fun unprotect(stored: String): String = stored
    }

    companion object {
        const val PREFIX = "enc:v1:"
    }
}

/** Process-wide codec installed by each platform entry point before stores or TDLib open. */
object PlatformSecrets {
    @Volatile
    var codec: SecretCodec = SecretCodec.Plain
}

/**
 * AES-256-GCM envelope shared by Android Keystore and Desktop key wrappers.
 */
class AesGcmSecretCodec(
    private val keyProvider: () -> SecretKey?,
) : SecretCodec {

    override fun protect(plain: String): String {
        if (plain.isEmpty()) return ""
        val key = keyProvider() ?: return plain
        return runCatching {
            val iv = ByteArray(IV_BYTES).also(random::nextBytes)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(TAG_BITS, iv))
            val ciphertext = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
            val enc = Base64.getEncoder()
            "${SecretCodec.PREFIX}${enc.encodeToString(iv)}:${enc.encodeToString(ciphertext)}"
        }.getOrElse { error ->
            Logger.w(TAG, "Could not protect local secret: ${error.javaClass.simpleName}")
            plain
        }
    }

    override fun unprotect(stored: String): String {
        if (!stored.startsWith(SecretCodec.PREFIX)) return stored
        val body = stored.removePrefix(SecretCodec.PREFIX)
        val sep = body.indexOf(':')
        if (sep <= 0 || sep >= body.length - 1) return ""
        val key = keyProvider() ?: return ""
        return runCatching {
            val dec = Base64.getDecoder()
            val iv = dec.decode(body.substring(0, sep))
            val ciphertext = dec.decode(body.substring(sep + 1))
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, iv))
            String(cipher.doFinal(ciphertext), Charsets.UTF_8)
        }.getOrElse { error ->
            Logger.w(TAG, "Could not unprotect local secret: ${error.javaClass.simpleName}")
            ""
        }
    }

    private companion object {
        const val TAG = "SecretCodec"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val IV_BYTES = 12
        const val TAG_BITS = 128
        val random = SecureRandom()
    }
}

/** Restricts sensitive files and directories to the owner where supported by the OS. */
object SecretFiles {
    fun setOwnerOnly(file: File) {
        runCatching {
            val path = file.toPath()
            if (Files.getFileAttributeView(path, PosixFileAttributeView::class.java) != null) {
                Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rw-------"))
            } else {
                file.setReadable(false, false)
                file.setReadable(true, true)
                file.setWritable(false, false)
                file.setWritable(true, true)
            }
        }
    }

    fun setOwnerOnlyDir(dir: File) {
        runCatching {
            val path = dir.toPath()
            if (Files.getFileAttributeView(path, PosixFileAttributeView::class.java) != null) {
                Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rwx------"))
            }
        }
    }

    fun writeAtomic(file: File, text: String) {
        file.parentFile?.let { parent ->
            if (!parent.isDirectory) parent.mkdirs()
            setOwnerOnlyDir(parent)
        }
        val temp = File(file.parentFile, file.name + ".tmp")
        temp.writeText(text, Charsets.UTF_8)
        setOwnerOnly(temp)
        if (!temp.renameTo(file)) {
            file.delete()
            temp.renameTo(file)
        }
        setOwnerOnly(file)
    }
}

/**
 * Per-profile TDLib database encryption key stored sealed inside that profile's database folder.
 *
 * Fresh databases receive a 32-byte random key immediately before `setTdlibParameters`. Existing
 * unencrypted legacy databases open with an empty key and are re-keyed via
 * `setDatabaseEncryptionKey` once ready.
 */
object TdDatabaseKey {
    const val KEY_FILE = ".db.key"
    const val PENDING_FILE = ".db.key.pending"
    private const val KEY_BYTES = 32
    private const val TAG = "TdDatabaseKey"
    private val random = SecureRandom()

    data class StartKey(val key: ByteArray, val usedPending: Boolean)

    fun resolveForStart(
        databaseDir: File,
        legacyDbExists: Boolean,
        codec: SecretCodec = PlatformSecrets.codec,
    ): StartKey {
        val keyFile = File(databaseDir, KEY_FILE)
        val pendingFile = File(databaseDir, PENDING_FILE)
        readKey(keyFile, codec)?.let { key ->
            if (pendingFile.isFile) runCatching { pendingFile.delete() }
            return StartKey(key, usedPending = false)
        }
        readKey(pendingFile, codec)?.let { key ->
            return StartKey(key, usedPending = true)
        }
        if (legacyDbExists) {
            return StartKey(ByteArray(0), usedPending = false)
        }
        val fresh = newRandomKey()
        saveKey(keyFile, fresh, codec)
        return StartKey(fresh, usedPending = false)
    }

    fun confirmPending(databaseDir: File) {
        val keyFile = File(databaseDir, KEY_FILE)
        val pendingFile = File(databaseDir, PENDING_FILE)
        if (!pendingFile.isFile) return
        if (!pendingFile.renameTo(keyFile)) {
            runCatching {
                pendingFile.copyTo(keyFile, overwrite = true)
                SecretFiles.setOwnerOnly(keyFile)
                pendingFile.delete()
            }
        } else {
            SecretFiles.setOwnerOnly(keyFile)
        }
    }

    fun discardPending(databaseDir: File) {
        runCatching { File(databaseDir, PENDING_FILE).delete() }
    }

    suspend fun migrateIfNeeded(
        databaseDir: File,
        td: TdlClient,
        codec: SecretCodec = PlatformSecrets.codec,
    ) {
        val keyFile = File(databaseDir, KEY_FILE)
        if (keyFile.isFile) {
            discardPending(databaseDir)
            return
        }
        val fresh = newRandomKey()
        val pendingFile = File(databaseDir, PENDING_FILE)
        saveKey(pendingFile, fresh, codec)
        when (val res = td.setDatabaseEncryptionKey(fresh)) {
            is TdlResult.Success -> {
                confirmPending(databaseDir)
                Logger.i(TAG, "TDLib database encryption enabled")
            }
            is TdlResult.Failure -> {
                discardPending(databaseDir)
                Logger.w(TAG, "Could not encrypt TDLib database: ${res.message}")
            }
        }
    }

    private fun newRandomKey(): ByteArray = ByteArray(KEY_BYTES).also(random::nextBytes)

    private fun readKey(file: File, codec: SecretCodec): ByteArray? {
        if (!file.isFile) return null
        val text = runCatching { file.readText(Charsets.UTF_8).trim() }.getOrNull()?.takeIf { it.isNotEmpty() } ?: return null
        val plain = codec.unprotect(text).takeIf { it.isNotEmpty() } ?: return null
        return runCatching { Base64.getDecoder().decode(plain) }.getOrNull()?.takeIf { it.size == KEY_BYTES }
    }

    private fun saveKey(file: File, key: ByteArray, codec: SecretCodec) {
        val encoded = Base64.getEncoder().encodeToString(key)
        runCatching {
            SecretFiles.writeAtomic(file, codec.protect(encoded))
        }.onFailure { Logger.w(TAG, "Could not write TDLib key: ${it.message}") }
    }
}
