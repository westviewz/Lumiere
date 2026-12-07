package com.lumiere.app.platform

import dev.g000sha256.tdl.TdlClient
import dev.g000sha256.tdl.TdlResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.AclEntry
import java.nio.file.attribute.AclEntryFlag
import java.nio.file.attribute.AclEntryPermission
import java.nio.file.attribute.AclEntryType
import java.nio.file.attribute.AclFileAttributeView
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermissions
import java.security.GeneralSecurityException
import java.security.SecureRandom
import java.util.Base64
import java.util.EnumSet
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Thrown when local secret encryption, decryption, or atomic persistence cannot proceed safely. */
class SecretCodecException(message: String, cause: Throwable? = null) : IOException(message, cause)

/** Result of attempting to unseal a stored credential or key. */
sealed interface UnprotectResult {
    data class Ok(val value: String, val encrypted: Boolean) : UnprotectResult
    data class Failed(val rawStored: String, val keyUnavailable: Boolean) : UnprotectResult
}

/**
 * Seals local credentials and database keys at rest. Values already stored without the codec's
 * prefix pass through [unprotect] unchanged so upgrades migrate cleanly without losing sign-ins.
 */
interface SecretCodec {
    fun protect(plain: String): String
    fun unprotect(stored: String): String

    fun unprotectResult(stored: String): UnprotectResult =
        if (!stored.startsWith(PREFIX)) {
            UnprotectResult.Ok(stored, encrypted = false)
        } else {
            val decoded = unprotect(stored)
            if (decoded.isNotEmpty()) {
                UnprotectResult.Ok(decoded, encrypted = true)
            } else {
                UnprotectResult.Failed(stored, keyUnavailable = false)
            }
        }

    object Plain : SecretCodec {
        override fun protect(plain: String): String = plain
        override fun unprotect(stored: String): String = stored
        override fun unprotectResult(stored: String): UnprotectResult =
            UnprotectResult.Ok(stored, encrypted = false)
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
 *
 * When [useProviderIv] is true (AndroidKeyStore with `randomizedEncryptionRequired = true`),
 * `Cipher.init(ENCRYPT_MODE, key)` lets the Keystore provider generate the random 12-byte IV
 * instead of passing a caller-supplied `GCMParameterSpec`, which AndroidKeyStore rejects with
 * `InvalidAlgorithmParameterException`.
 *
 * Never downgrades to plaintext when [keyProvider] is unavailable or encryption fails.
 */
class AesGcmSecretCodec(
    private val useProviderIv: Boolean = false,
    private val keyProvider: () -> SecretKey?,
) : SecretCodec {

    override fun protect(plain: String): String {
        if (plain.isEmpty()) return ""
        val key = try {
            keyProvider()
        } catch (error: SecretCodecException) {
            throw error
        } catch (error: Throwable) {
            Logger.w(TAG, "Local encryption key unavailable: ${error.javaClass.simpleName}")
            throw SecretCodecException("Local encryption key unavailable", error)
        } ?: throw SecretCodecException("Local encryption key unavailable")

        return try {
            val plainBytes = plain.toByteArray(Charsets.UTF_8)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            val iv = if (useProviderIv) {
                cipher.init(Cipher.ENCRYPT_MODE, key)
                cipher.iv?.takeIf { it.size == IV_BYTES }
                    ?: throw SecretCodecException("Provider did not generate valid 12-byte GCM IV")
            } else {
                ByteArray(IV_BYTES).also(random::nextBytes).also { generated ->
                    cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(TAG_BITS, generated))
                }
            }
            val tagBits = runCatching {
                cipher.parameters?.getParameterSpec(GCMParameterSpec::class.java)?.tLen
            }.getOrNull()
            if (tagBits != null && tagBits != TAG_BITS) {
                throw SecretCodecException("Unexpected GCM tag length: $tagBits")
            }
            val ciphertext = cipher.doFinal(plainBytes)
            if (ciphertext.size != plainBytes.size + TAG_BYTES) {
                throw SecretCodecException("Unexpected GCM ciphertext length")
            }
            val enc = Base64.getEncoder()
            "${SecretCodec.PREFIX}${enc.encodeToString(iv)}:${enc.encodeToString(ciphertext)}"
        } catch (error: SecretCodecException) {
            throw error
        } catch (error: Throwable) {
            Logger.w(TAG, "Could not protect local secret: ${error.javaClass.simpleName}")
            throw SecretCodecException("Could not protect local secret", error)
        }
    }

    override fun unprotectResult(stored: String): UnprotectResult {
        if (!stored.startsWith(SecretCodec.PREFIX)) {
            return UnprotectResult.Ok(stored, encrypted = false)
        }
        val body = stored.removePrefix(SecretCodec.PREFIX)
        val sep = body.indexOf(':')
        if (sep <= 0 || sep >= body.length - 1) {
            return UnprotectResult.Failed(stored, keyUnavailable = false)
        }
        val key = try {
            keyProvider()
        } catch (error: Throwable) {
            Logger.w(TAG, "Local decryption key unavailable: ${error.javaClass.simpleName}")
            return UnprotectResult.Failed(stored, keyUnavailable = true)
        } ?: return UnprotectResult.Failed(stored, keyUnavailable = true)

        return try {
            val dec = Base64.getDecoder()
            val iv = dec.decode(body.substring(0, sep))
            if (iv.size != IV_BYTES) {
                return UnprotectResult.Failed(stored, keyUnavailable = false)
            }
            val ciphertext = dec.decode(body.substring(sep + 1))
            if (ciphertext.size < TAG_BYTES) {
                return UnprotectResult.Failed(stored, keyUnavailable = false)
            }
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, iv))
            UnprotectResult.Ok(String(cipher.doFinal(ciphertext), Charsets.UTF_8), encrypted = true)
        } catch (error: GeneralSecurityException) {
            Logger.w(TAG, "Could not unprotect local secret: ${error.javaClass.simpleName}")
            UnprotectResult.Failed(stored, keyUnavailable = false)
        } catch (error: IllegalArgumentException) {
            Logger.w(TAG, "Could not unprotect local secret: ${error.javaClass.simpleName}")
            UnprotectResult.Failed(stored, keyUnavailable = false)
        } catch (error: Throwable) {
            Logger.w(TAG, "Local decryption failed unexpectedly: ${error.javaClass.simpleName}")
            UnprotectResult.Failed(stored, keyUnavailable = true)
        }
    }

    override fun unprotect(stored: String): String =
        (unprotectResult(stored) as? UnprotectResult.Ok)?.value ?: ""

    private companion object {
        const val TAG = "SecretCodec"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val IV_BYTES = 12
        const val TAG_BITS = 128
        const val TAG_BYTES = TAG_BITS / 8
        val random = SecureRandom()
    }
}

/** Restricts sensitive files and directories to the owner where supported by the OS. */
object SecretFiles {
    private const val TAG = "SecretFiles"

    fun setOwnerOnly(file: File): Boolean = runCatching {
        val path = file.toPath()
        when {
            Files.getFileAttributeView(path, PosixFileAttributeView::class.java) != null -> {
                Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rw-------"))
                true
            }
            Files.getFileAttributeView(path, AclFileAttributeView::class.java) != null -> {
                applyOwnerOnlyAcl(path, isDirectory = false)
            }
            else -> {
                file.setReadable(false, false)
                val r = file.setReadable(true, true)
                file.setWritable(false, false)
                val w = file.setWritable(true, true)
                r && w
            }
        }
    }.getOrDefault(false)

    fun setOwnerOnlyDir(dir: File): Boolean = runCatching {
        val path = dir.toPath()
        when {
            Files.getFileAttributeView(path, PosixFileAttributeView::class.java) != null -> {
                Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rwx------"))
                true
            }
            Files.getFileAttributeView(path, AclFileAttributeView::class.java) != null -> {
                applyOwnerOnlyAcl(path, isDirectory = true)
            }
            else -> false
        }
    }.getOrDefault(false)

    private fun applyOwnerOnlyAcl(path: java.nio.file.Path, isDirectory: Boolean): Boolean {
        val aclView = Files.getFileAttributeView(path, AclFileAttributeView::class.java) ?: return false
        val owner = aclView.owner ?: return false
        val permissions = EnumSet.allOf(AclEntryPermission::class.java)
        val builder = AclEntry.newBuilder()
            .setType(AclEntryType.ALLOW)
            .setPrincipal(owner)
            .setPermissions(permissions)
        if (isDirectory) {
            builder.setFlags(
                AclEntryFlag.FILE_INHERIT,
                AclEntryFlag.DIRECTORY_INHERIT,
            )
        }
        aclView.acl = listOf(builder.build())
        return true
    }

    internal interface ReplacementOps {
        fun atomicMove(source: Path, target: Path)
        fun standardMove(source: Path, target: Path)
        fun renameTo(source: File, target: File): Boolean
        fun writeInPlace(target: File, bytes: ByteArray)
    }

    private object DefaultReplacementOps : ReplacementOps {
        override fun atomicMove(source: Path, target: Path) {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        }

        override fun standardMove(source: Path, target: Path) {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING)
        }

        override fun renameTo(source: File, target: File): Boolean = source.renameTo(target)

        override fun writeInPlace(target: File, bytes: ByteArray) {
            writeSyncedBytes(target.toPath(), bytes, truncateExisting = true)
        }
    }

    fun writeAtomic(file: File, text: String) {
        writeAtomicBytes(file, text.toByteArray(Charsets.UTF_8))
    }

    fun writeAtomicBytes(file: File, bytes: ByteArray) {
        writeAtomicBytes(file, bytes, DefaultReplacementOps)
    }

    internal fun writeAtomicBytes(file: File, bytes: ByteArray, ops: ReplacementOps) {
        val parent = file.parentFile
        if (parent != null) {
            if (!parent.isDirectory && !parent.mkdirs() && !parent.isDirectory) {
                throw IOException("Could not create parent directory for ${file.name}")
            }
            setOwnerOnlyDir(parent)
        }
        val temp = File(parent, file.name + ".tmp")
        val backup = File(parent, file.name + ".bak")
        val tempPath = temp.toPath()
        val targetPath = file.toPath()
        val backupPath = backup.toPath()
        val dirPath = (parent ?: File(".")).toPath()
        runCatching { Files.deleteIfExists(tempPath) }
        try {
            val isPosix = runCatching {
                Files.getFileAttributeView(dirPath, PosixFileAttributeView::class.java) != null
            }.getOrDefault(false)
            createRestrictedFile(temp, isPosix)
            writeSyncedBytes(tempPath, bytes, truncateExisting = false)
            setOwnerOnly(temp)
            if (!Files.isRegularFile(tempPath) || !Files.readAllBytes(tempPath).contentEquals(bytes)) {
                throw IOException("Temporary secret file verification failed for ${file.name}")
            }

            replaceVerifiedTemp(file, temp, backup, targetPath, tempPath, backupPath, bytes, isPosix, ops)
            setOwnerOnly(file)
        } catch (error: Throwable) {
            runCatching { Files.deleteIfExists(tempPath) }
            if (error is IOException) throw error
            throw IOException("Failed writing ${file.name}", error)
        }
    }

    private fun replaceVerifiedTemp(
        file: File,
        temp: File,
        backup: File,
        targetPath: Path,
        tempPath: Path,
        backupPath: Path,
        bytes: ByteArray,
        isPosix: Boolean,
        ops: ReplacementOps,
    ) {
        if (runCatching { ops.atomicMove(tempPath, targetPath) }.isSuccess) {
            return
        }
        if (runCatching { ops.standardMove(tempPath, targetPath) }.isSuccess) {
            return
        }
        if (runCatching { ops.renameTo(temp, file) }.getOrDefault(false)) {
            if (Files.isRegularFile(targetPath) && Files.readAllBytes(targetPath).contentEquals(bytes)) {
                return
            }
        }
        if (!file.exists()) {
            throw IOException("Could not place new secret file ${file.name}")
        }

        // Safe non-atomic fallback: verify a restricted backup copy before overwriting in place.
        val originalBytes = Files.readAllBytes(targetPath)
        runCatching { Files.deleteIfExists(backupPath) }
        var keepBackup = false
        try {
            createRestrictedFile(backup, isPosix)
            writeSyncedBytes(backupPath, originalBytes, truncateExisting = false)
            setOwnerOnly(backup)
            if (!Files.isRegularFile(backupPath) || !Files.readAllBytes(backupPath).contentEquals(originalBytes)) {
                throw IOException("Could not verify backup copy for ${file.name}")
            }

            try {
                ops.writeInPlace(file, bytes)
                if (!Files.isRegularFile(targetPath) || !Files.readAllBytes(targetPath).contentEquals(bytes)) {
                    throw IOException("Replacement verification failed for ${file.name}")
                }
            } catch (writeError: Throwable) {
                val restored = runCatching {
                    writeSyncedBytes(targetPath, originalBytes, truncateExisting = true)
                    setOwnerOnly(file)
                    Files.isRegularFile(targetPath) && Files.readAllBytes(targetPath).contentEquals(originalBytes)
                }.getOrDefault(false)
                if (!restored) {
                    keepBackup = true
                    Logger.w(TAG, "Failed restoring ${file.name}; preserving backup copy")
                }
                throw IOException("Could not replace ${file.name}", writeError)
            }
        } finally {
            if (!keepBackup) {
                runCatching { Files.deleteIfExists(backupPath) }
            }
            runCatching { Files.deleteIfExists(tempPath) }
        }
    }

    private fun createRestrictedFile(file: File, isPosix: Boolean) {
        val path = file.toPath()
        if (isPosix) {
            val attrs = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))
            Files.createFile(path, attrs)
        } else {
            Files.createFile(path)
            setOwnerOnly(file)
        }
    }

    private fun writeSyncedBytes(path: Path, bytes: ByteArray, truncateExisting: Boolean) {
        val options = if (truncateExisting) {
            arrayOf(StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)
        } else {
            arrayOf(StandardOpenOption.WRITE)
        }
        FileChannel.open(path, *options).use { channel ->
            val buf = ByteBuffer.wrap(bytes)
            while (buf.hasRemaining()) {
                channel.write(buf)
            }
            channel.force(true)
        }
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
    private val dirSyncLocks = ConcurrentHashMap<String, Any>()
    private val dirMigrationMutexes = ConcurrentHashMap<String, Mutex>()

    private fun dirKey(databaseDir: File): String =
        runCatching { databaseDir.canonicalPath }.getOrElse { databaseDir.absolutePath }

    private fun dirLock(databaseDir: File): Any =
        dirSyncLocks.computeIfAbsent(dirKey(databaseDir)) { Any() }

    private fun migrationMutex(databaseDir: File): Mutex =
        dirMigrationMutexes.computeIfAbsent(dirKey(databaseDir)) { Mutex() }

    /** Suspends while holding the per-directory lock used by both startup and migration. */
    suspend fun <T> withDirLock(databaseDir: File, block: suspend () -> T): T =
        migrationMutex(databaseDir).withLock { block() }

    sealed interface StartKeyResult {
        data class Ready(val key: ByteArray, val usedPending: Boolean) : StartKeyResult
        data class UnreadableKey(val reason: String, val keyUnavailable: Boolean) : StartKeyResult
    }

    private sealed interface KeyReadResult {
        data class Ok(val key: ByteArray, val wasEncrypted: Boolean) : KeyReadResult
        data object Missing : KeyReadResult
        data class Invalid(val keyUnavailable: Boolean) : KeyReadResult
    }

    fun resolveForStart(
        databaseDir: File,
        legacyDbExists: Boolean,
        codec: SecretCodec = PlatformSecrets.codec,
        requireSealed: Boolean = false,
    ): StartKeyResult = synchronized(dirLock(databaseDir)) {
        val keyFile = File(databaseDir, KEY_FILE)
        val pendingFile = File(databaseDir, PENDING_FILE)

        when (val existing = readKeyResult(keyFile, codec)) {
            is KeyReadResult.Ok -> {
                upgradeUnsealedKey(keyFile, existing, codec, requireSealed)?.let { return@synchronized it }
                if (pendingFile.isFile) runCatching { pendingFile.delete() }
                return@synchronized StartKeyResult.Ready(existing.key, usedPending = false)
            }
            is KeyReadResult.Invalid -> {
                return@synchronized StartKeyResult.UnreadableKey(
                    reason = "Existing database encryption key could not be decrypted or is corrupted.",
                    keyUnavailable = existing.keyUnavailable,
                )
            }
            KeyReadResult.Missing -> Unit
        }

        when (val pending = readKeyResult(pendingFile, codec)) {
            is KeyReadResult.Ok -> {
                upgradeUnsealedKey(pendingFile, pending, codec, requireSealed)?.let { return@synchronized it }
                return@synchronized StartKeyResult.Ready(pending.key, usedPending = true)
            }
            is KeyReadResult.Invalid -> {
                return@synchronized StartKeyResult.UnreadableKey(
                    reason = "Pending database encryption key could not be decrypted or is corrupted.",
                    keyUnavailable = pending.keyUnavailable,
                )
            }
            KeyReadResult.Missing -> Unit
        }

        if (legacyDbExists) {
            return@synchronized StartKeyResult.Ready(ByteArray(0), usedPending = false)
        }

        if (requireSealed && codec === SecretCodec.Plain) {
            return@synchronized StartKeyResult.UnreadableKey(
                reason = "Secure key storage is unavailable for encrypting the database.",
                keyUnavailable = true,
            )
        }

        val fresh = newRandomKey()
        val persisted = saveKey(keyFile, fresh, codec, requireSealed)
        if (!persisted) {
            runCatching { keyFile.delete() }
            return@synchronized StartKeyResult.UnreadableKey(
                reason = "Could not persist database encryption key.",
                keyUnavailable = true,
            )
        }
        return@synchronized StartKeyResult.Ready(fresh, usedPending = false)
    }

    fun confirmPending(databaseDir: File): Boolean = synchronized(dirLock(databaseDir)) {
        val keyFile = File(databaseDir, KEY_FILE)
        val pendingFile = File(databaseDir, PENDING_FILE)
        if (!pendingFile.isFile) return@synchronized keyFile.isFile
        return@synchronized runCatching {
            try {
                Files.move(
                    pendingFile.toPath(),
                    keyFile.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE,
                )
            } catch (_: Throwable) {
                if (runCatching {
                        Files.move(pendingFile.toPath(), keyFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
                    }.isFailure && !pendingFile.renameTo(keyFile)
                ) {
                    SecretFiles.writeAtomicBytes(keyFile, pendingFile.readBytes())
                    runCatching { Files.deleteIfExists(pendingFile.toPath()) }
                }
            }
            SecretFiles.setOwnerOnly(keyFile)
            keyFile.isFile
        }.onFailure { error ->
            Logger.w(TAG, "Could not confirm pending TDLib key: ${error.javaClass.simpleName}")
        }.getOrDefault(false)
    }

    fun discardPending(databaseDir: File) {
        synchronized(dirLock(databaseDir)) {
            runCatching { File(databaseDir, PENDING_FILE).delete() }
        }
    }

    /**
     * Runs [applyKey] with [startKey], handling `.db.key.pending` crash recovery safely:
     * - If `startKey.usedPending` succeeds, promotes `.db.key.pending` to `.db.key`.
     * - If `startKey.usedPending` fails, probes `ByteArray(0)`: `.db.key.pending` is discarded ONLY
     *   if opening with an empty key succeeds (proving the DB was still unencrypted).
     */
    suspend fun <T> applyPendingRecovery(
        databaseDir: File,
        startKey: StartKeyResult.Ready,
        applyKey: suspend (ByteArray) -> TdlResult<T>,
    ): TdlResult<T> {
        var lastResult: TdlResult<T>? = null
        applyPendingRecoveryWithResult(databaseDir, startKey) { key ->
            val res = applyKey(key)
            lastResult = res
            res is TdlResult.Success
        }
        return lastResult!!
    }

    internal suspend fun applyPendingRecoveryWithResult(
        databaseDir: File,
        startKey: StartKeyResult.Ready,
        applyKey: suspend (ByteArray) -> Boolean,
    ): Boolean {
        val ok = applyKey(startKey.key)
        if (!startKey.usedPending) return ok
        if (ok) {
            if (!confirmPending(databaseDir)) {
                Logger.w(TAG, "Failed to promote .db.key.pending to .db.key; pending key preserved")
            }
            return true
        }
        val emptyOk = applyKey(ByteArray(0))
        if (emptyOk) {
            discardPending(databaseDir)
        } else {
            Logger.w(TAG, "Preserving .db.key.pending after failed pending and empty-key attempts")
        }
        return emptyOk
    }

    suspend fun migrateIfNeeded(
        databaseDir: File,
        td: TdlClient,
        codec: SecretCodec = PlatformSecrets.codec,
        requireSealed: Boolean = false,
        canProceed: () -> Boolean = { true },
    ) {
        migrationMutex(databaseDir).withLock {
            if (!canProceed()) return@withLock
            val keyFile = File(databaseDir, KEY_FILE)
            val pendingFile = File(databaseDir, PENDING_FILE)
            val fresh = synchronized(dirLock(databaseDir)) {
                if (keyFile.isFile) {
                    if (readKeyResult(keyFile, codec) is KeyReadResult.Ok) {
                        runCatching { pendingFile.delete() }
                    }
                    return@withLock
                }
                if (requireSealed && codec === SecretCodec.Plain) {
                    Logger.w(TAG, "Skipping TDLib database migration: secure codec unavailable")
                    return@withLock
                }
                val candidate = newRandomKey()
                if (!saveKey(pendingFile, candidate, codec, requireSealed)) {
                    runCatching { pendingFile.delete() }
                    return@withLock
                }
                candidate
            }

            try {
                when (val res = td.setDatabaseEncryptionKey(fresh)) {
                    is TdlResult.Success -> {
                        if (confirmPending(databaseDir)) {
                            Logger.i(TAG, "TDLib database encryption enabled")
                        } else {
                            Logger.w(TAG, "TDLib database encrypted but confirming .db.key failed")
                        }
                    }
                    is TdlResult.Failure -> {
                        discardPending(databaseDir)
                        Logger.w(TAG, "Could not encrypt TDLib database: ${res.message}")
                    }
                }
            } catch (cancelled: CancellationException) {
                // Keep .db.key.pending so startup crash recovery can test whether TDLib completed re-keying.
                throw cancelled
            }
        }
    }

    private fun newRandomKey(): ByteArray = ByteArray(KEY_BYTES).also(random::nextBytes)

    private fun readKeyResult(file: File, codec: SecretCodec): KeyReadResult {
        if (!file.isFile) return KeyReadResult.Missing
        val text = runCatching { file.readText(Charsets.UTF_8).trim() }.getOrNull()
            ?.takeIf { it.isNotEmpty() } ?: return KeyReadResult.Invalid(keyUnavailable = false)
        return when (val unsealed = codec.unprotectResult(text)) {
            is UnprotectResult.Failed -> KeyReadResult.Invalid(keyUnavailable = unsealed.keyUnavailable)
            is UnprotectResult.Ok -> {
                val bytes = runCatching { Base64.getDecoder().decode(unsealed.value) }.getOrNull()
                    ?.takeIf { it.size == KEY_BYTES }
                    ?: return KeyReadResult.Invalid(keyUnavailable = false)
                KeyReadResult.Ok(bytes, wasEncrypted = unsealed.encrypted)
            }
        }
    }

    private fun upgradeUnsealedKey(
        file: File,
        entry: KeyReadResult.Ok,
        codec: SecretCodec,
        requireSealed: Boolean,
    ): StartKeyResult.UnreadableKey? {
        if (entry.wasEncrypted) return null
        if (codec === SecretCodec.Plain) {
            return if (requireSealed) {
                StartKeyResult.UnreadableKey(
                    reason = "Secure key storage is unavailable for sealing ${file.name}.",
                    keyUnavailable = true,
                )
            } else {
                null
            }
        }
        if (!saveKey(file, entry.key, codec, requireSealed) && requireSealed) {
            return StartKeyResult.UnreadableKey(
                reason = "Could not persist sealed ${file.name}.",
                keyUnavailable = true,
            )
        }
        return null
    }

    private fun saveKey(file: File, key: ByteArray, codec: SecretCodec, requireSealed: Boolean): Boolean {
        val encoded = Base64.getEncoder().encodeToString(key)
        return runCatching {
            val sealed = codec.protect(encoded)
            if (requireSealed && !sealed.startsWith(SecretCodec.PREFIX)) {
                throw SecretCodecException("Refused unencrypted database key persistence")
            }
            SecretFiles.writeAtomic(file, sealed)
            true
        }.onFailure { error ->
            Logger.w(TAG, "Could not write TDLib key: ${error.javaClass.simpleName}")
        }.getOrDefault(false)
    }
}
