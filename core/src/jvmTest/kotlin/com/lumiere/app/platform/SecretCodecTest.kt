package com.lumiere.app.platform

import com.lumiere.app.online.MetaSettings
import com.lumiere.app.online.OnlineMetadata
import com.lumiere.app.online.OnlineSubtitlesStore
import com.lumiere.app.online.MetadataStore
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.AclFileAttributeView
import java.util.Properties
import java.util.concurrent.atomic.AtomicBoolean
import javax.crypto.KeyGenerator

class SecretCodecTest {

    private fun testCodec(): SecretCodec {
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        return AesGcmSecretCodec { key }
    }

    @Test
    fun `seals and unseals non-empty strings while leaving plaintext readable for upgrades`() {
        val codec = testCodec()
        assertEquals("", codec.protect(""))
        assertEquals("legacy-plain", codec.unprotect("legacy-plain"))

        val sealed = codec.protect("super-secret-token")
        assertTrue(sealed.startsWith(SecretCodec.PREFIX))
        assertFalse("super-secret-token" in sealed)
        assertEquals("super-secret-token", codec.unprotect(sealed))
    }

    @Test
    fun `corrupted ciphertext fails closed to empty string`() {
        val codec = testCodec()
        assertEquals("", codec.unprotect("${SecretCodec.PREFIX}notbase64:notbase64"))
        assertEquals("", codec.unprotect("${SecretCodec.PREFIX}onlyonepart"))
    }

    @Test
    fun `metadata and online subtitle stores seal keys on write and migrate legacy plaintext`() {
        val dir = Files.createTempDirectory("secret-stores").toFile()
        try {
            val codec = testCodec()
            val metaFile = File(dir, "metadata.properties")
            Properties().apply {
                this["own_key"] = "tmdb-plain"
                this["omdb_key"] = "omdb-plain"
                metaFile.outputStream().use { store(it, null) }
            }
            val metaStore = MetadataStore(metaFile, codec)
            assertEquals("tmdb-plain", metaStore.now.ownKey)
            assertEquals("omdb-plain", metaStore.now.omdbKey)
            val savedMeta = metaFile.readText()
            assertFalse("tmdb-plain" in savedMeta)
            assertFalse("omdb-plain" in savedMeta)
            val persistedMeta = Properties().apply { metaFile.inputStream().use(::load) }
            assertTrue(persistedMeta.getProperty("own_key").orEmpty().startsWith(SecretCodec.PREFIX))

            metaStore.update { MetaSettings(ownKey = "new-tmdb", omdbKey = "new-omdb") }
            val reloadedMeta = MetadataStore(metaFile, codec)
            assertEquals("new-tmdb", reloadedMeta.now.ownKey)
            assertEquals("new-omdb", reloadedMeta.now.omdbKey)

            val subFile = File(dir, "online.properties")
            Properties().apply {
                this["token"] = "os-token"
                this["subdl_key"] = "subdl-secret"
                this["submaker_base"] = "https://submaker.example/abc123token"
                subFile.outputStream().use { store(it, null) }
            }
            val subStore = OnlineSubtitlesStore(subFile, codec)
            assertEquals("os-token", subStore.now.token)
            assertEquals("subdl-secret", subStore.now.subdlKey)
            assertEquals("https://submaker.example/abc123token", subStore.now.submakerBase)
            val savedSub = subFile.readText()
            assertFalse("os-token" in savedSub)
            assertFalse("subdl-secret" in savedSub)
            assertFalse("abc123token" in savedSub)
            val persistedSub = Properties().apply { subFile.inputStream().use(::load) }
            assertTrue(persistedSub.getProperty("token").orEmpty().startsWith(SecretCodec.PREFIX))
            assertTrue(persistedSub.getProperty("submaker_base").orEmpty().startsWith(SecretCodec.PREFIX))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `tdlib key generates sealed 32-byte key for fresh db and preserves empty key for legacy db until migrated`() {
        val dir = Files.createTempDirectory("td-key").toFile()
        try {
            val codec = testCodec()
            val freshDir = File(dir, "fresh").apply { mkdirs() }
            val startFresh = TdDatabaseKey.resolveForStart(freshDir, legacyDbExists = false, codec = codec)
                as TdDatabaseKey.StartKeyResult.Ready
            assertEquals(32, startFresh.key.size)
            assertFalse(startFresh.usedPending)
            val keyFile = File(freshDir, TdDatabaseKey.KEY_FILE)
            assertTrue(keyFile.isFile)
            assertTrue(keyFile.readText().startsWith(SecretCodec.PREFIX))
            val reopened = TdDatabaseKey.resolveForStart(freshDir, legacyDbExists = true, codec = codec)
                as TdDatabaseKey.StartKeyResult.Ready
            assertArrayEquals(startFresh.key, reopened.key)

            val legacyDir = File(dir, "legacy").apply { mkdirs() }
            val startLegacy = TdDatabaseKey.resolveForStart(legacyDir, legacyDbExists = true, codec = codec)
                as TdDatabaseKey.StartKeyResult.Ready
            assertEquals(0, startLegacy.key.size)
            assertFalse(File(legacyDir, TdDatabaseKey.KEY_FILE).isFile)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `aes gcm codec fails closed when encryption key is unavailable`() {
        val unavailable = AesGcmSecretCodec { null }
        try {
            unavailable.protect("top-secret")
            fail("expected SecretCodecException when keyProvider returns null")
        } catch (_: SecretCodecException) {
        }
        val throwing = AesGcmSecretCodec { error("keystore locked") }
        try {
            throwing.protect("top-secret")
            fail("expected SecretCodecException when keyProvider throws")
        } catch (_: SecretCodecException) {
        }
    }

    @Test
    fun `production stores refuse plaintext codec and fail closed on write failure`() {
        val dir = Files.createTempDirectory("fail-closed-stores").toFile()
        try {
            try {
                MetadataStore(File(dir, "meta.properties"), codec = SecretCodec.Plain, requireEncrypted = true)
                fail("expected MetadataStore to reject SecretCodec.Plain when requireEncrypted=true")
            } catch (_: SecretCodecException) {
            }
            try {
                OnlineSubtitlesStore(File(dir, "sub.properties"), codec = SecretCodec.Plain, requireEncrypted = true)
                fail("expected OnlineSubtitlesStore to reject SecretCodec.Plain when requireEncrypted=true")
            } catch (_: SecretCodecException) {
            }

            val lockedCodec = AesGcmSecretCodec { null }
            val meta = MetadataStore(File(dir, "meta2.properties"), codec = lockedCodec, requireEncrypted = true)
            try {
                meta.update { it.copy(ownKey = "new-secret-key") }
                fail("expected update with locked key to fail closed")
            } catch (_: SecretCodecException) {
            }
            assertEquals("", meta.now.ownKey)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `transient decryption failure preserves encrypted credentials across unrelated updates and clears only on explicit action`() {
        val dir = Files.createTempDirectory("preserve-creds").toFile()
        try {
            val realKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
            val keyAvailable = AtomicBoolean(true)
            val togglingCodec = AesGcmSecretCodec { if (keyAvailable.get()) realKey else null }

            val metaFile = File(dir, "metadata.properties")
            val subFile = File(dir, "account.properties")

            val initialMeta = MetadataStore(metaFile, togglingCodec, requireEncrypted = true)
            initialMeta.update { it.copy(ownKey = "tmdb-secret-123", omdbKey = "omdb-secret-456") }

            val initialSub = OnlineSubtitlesStore(subFile, togglingCodec, requireEncrypted = true)
            initialSub.update {
                it.copy(
                    username = "viewer",
                    token = "os-secret-token",
                    subdlKey = "subdl-secret-789",
                    submakerBase = "https://submaker.example/mysecret",
                )
            }

            // Simulate transient Keystore / DPAPI unavailability on next startup.
            keyAvailable.set(false)
            val lockedMeta = MetadataStore(metaFile, togglingCodec, requireEncrypted = true)
            assertTrue(lockedMeta.decryptionFailed.value)
            assertEquals("", lockedMeta.now.ownKey)
            assertEquals("", lockedMeta.now.omdbKey)

            // Unrelated preference update must preserve the sealed tokens verbatim on disk.
            val onlineMeta = OnlineMetadata(buildKey = "", store = lockedMeta, cache = DummyMetaCache(), appVersion = "1.0")
            onlineMeta.setSkipTimes(false)
            assertFalse(lockedMeta.now.skipTimes)
            assertTrue(lockedMeta.decryptionFailed.value)

            val lockedSub = OnlineSubtitlesStore(subFile, togglingCodec, requireEncrypted = true)
            assertTrue(lockedSub.decryptionFailed.value)
            assertEquals("", lockedSub.now.token)
            lockedSub.update { it.copy(suggest = true) }

            // Restore key availability and verify every secret survived untouched!
            keyAvailable.set(true)
            val recoveredMeta = MetadataStore(metaFile, togglingCodec, requireEncrypted = true)
            assertFalse(recoveredMeta.decryptionFailed.value)
            assertEquals("tmdb-secret-123", recoveredMeta.now.ownKey)
            assertEquals("omdb-secret-456", recoveredMeta.now.omdbKey)
            assertFalse(recoveredMeta.now.skipTimes)

            val recoveredSub = OnlineSubtitlesStore(subFile, togglingCodec, requireEncrypted = true)
            assertFalse(recoveredSub.decryptionFailed.value)
            assertEquals("os-secret-token", recoveredSub.now.token)
            assertEquals("subdl-secret-789", recoveredSub.now.subdlKey)
            assertEquals("https://submaker.example/mysecret", recoveredSub.now.submakerBase)
            assertTrue(recoveredSub.now.suggest)

            // Explicit clear removes the credential even while decryption failed.
            keyAvailable.set(false)
            val clearingMeta = MetadataStore(metaFile, togglingCodec, requireEncrypted = true)
            OnlineMetadata(buildKey = "", store = clearingMeta, cache = DummyMetaCache(), appVersion = "1.0").setOwnKey("")
            keyAvailable.set(true)
            val afterClearMeta = MetadataStore(metaFile, togglingCodec, requireEncrypted = true)
            assertEquals("", afterClearMeta.now.ownKey)
            assertEquals("omdb-secret-456", afterClearMeta.now.omdbKey)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `tdlib key never falls back to empty key when db key exists but cannot be decrypted`() {
        val dir = Files.createTempDirectory("td-unreadable-key").toFile()
        try {
            val codec1 = testCodec()
            val codec2 = testCodec() // Different key -> decryption fails (AEADBadTagException).
            val dbDir = File(dir, "tdlib").apply { mkdirs() }

            val fresh = TdDatabaseKey.resolveForStart(dbDir, legacyDbExists = false, codec = codec1, requireSealed = true)
            assertTrue(fresh is TdDatabaseKey.StartKeyResult.Ready)
            File(dbDir, "td.binlog").writeText("encrypted-db")

            val result = TdDatabaseKey.resolveForStart(dbDir, legacyDbExists = true, codec = codec2, requireSealed = true)
            assertTrue("Expected UnreadableKey instead of legacy ByteArray(0) fallback", result is TdDatabaseKey.StartKeyResult.UnreadableKey)
            assertTrue(File(dbDir, TdDatabaseKey.KEY_FILE).isFile)

            // Failing key creation on fresh db must return UnreadableKey and not leave partial key.
            val freshNoKeyDir = File(dir, "fresh-locked").apply { mkdirs() }
            val lockedResult = TdDatabaseKey.resolveForStart(
                freshNoKeyDir,
                legacyDbExists = false,
                codec = AesGcmSecretCodec { null },
                requireSealed = true,
            )
            assertTrue(lockedResult is TdDatabaseKey.StartKeyResult.UnreadableKey)
            assertFalse(File(freshNoKeyDir, TdDatabaseKey.KEY_FILE).exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `tdlib pending key crash recovery promotes on success and preserves pending on ambiguous failures`() = runBlocking {
        val dir = Files.createTempDirectory("td-pending-recovery").toFile()
        try {
            val codec = testCodec()

            // 1. Crash after re-keying completed: pending key succeeds -> promoted to .db.key.
            val dbAfter = File(dir, "after").apply { mkdirs() }
            val keyAfter = ByteArray(32) { 1 }
            SecretFiles.writeAtomic(
                File(dbAfter, TdDatabaseKey.PENDING_FILE),
                codec.protect(java.util.Base64.getEncoder().encodeToString(keyAfter)),
            )
            val startAfter = TdDatabaseKey.resolveForStart(dbAfter, legacyDbExists = true, codec = codec)
                as TdDatabaseKey.StartKeyResult.Ready
            assertTrue(startAfter.usedPending)
            val resAfter = TdDatabaseKey.applyPendingRecoveryWithResult(dbAfter, startAfter) { true }
            assertTrue(resAfter)
            assertTrue(File(dbAfter, TdDatabaseKey.KEY_FILE).isFile)
            assertFalse(File(dbAfter, TdDatabaseKey.PENDING_FILE).exists())

            // 2. Crash before re-keying started: pending fails, empty key succeeds -> pending discarded.
            val dbBefore = File(dir, "before").apply { mkdirs() }
            SecretFiles.writeAtomic(
                File(dbBefore, TdDatabaseKey.PENDING_FILE),
                codec.protect(java.util.Base64.getEncoder().encodeToString(keyAfter)),
            )
            val startBefore = TdDatabaseKey.resolveForStart(dbBefore, legacyDbExists = true, codec = codec)
                as TdDatabaseKey.StartKeyResult.Ready
            val resBefore = TdDatabaseKey.applyPendingRecoveryWithResult(dbBefore, startBefore) { k -> k.isEmpty() }
            assertTrue(resBefore)
            assertFalse(File(dbBefore, TdDatabaseKey.PENDING_FILE).exists())
            assertFalse(File(dbBefore, TdDatabaseKey.KEY_FILE).exists())

            // 3. Transient failure (both pending and empty key fail): pending key MUST be preserved!
            val dbTransient = File(dir, "transient").apply { mkdirs() }
            SecretFiles.writeAtomic(
                File(dbTransient, TdDatabaseKey.PENDING_FILE),
                codec.protect(java.util.Base64.getEncoder().encodeToString(keyAfter)),
            )
            val startTransient = TdDatabaseKey.resolveForStart(dbTransient, legacyDbExists = true, codec = codec)
                as TdDatabaseKey.StartKeyResult.Ready
            val resTransient = TdDatabaseKey.applyPendingRecoveryWithResult(dbTransient, startTransient) { false }
            assertFalse(resTransient)
            assertTrue("Pending key must be preserved on transient failure", File(dbTransient, TdDatabaseKey.PENDING_FILE).isFile)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `concurrent directory starts serialize cleanly across profile switches`() = runBlocking {
        val dir = Files.createTempDirectory("td-concurrency").toFile()
        try {
            val codec = testCodec()
            val dbA = File(dir, "tdlib").apply { mkdirs() }
            val dbB = File(dir, "tdlib-p2").apply { mkdirs() }

            val results = (0 until 12).map { idx ->
                val target = if (idx % 2 == 0) dbA else dbB
                async {
                    TdDatabaseKey.withDirLock(target) {
                        TdDatabaseKey.resolveForStart(target, legacyDbExists = false, codec = codec, requireSealed = true)
                    }
                }
            }.awaitAll()

            assertTrue(results.all { it is TdDatabaseKey.StartKeyResult.Ready })
            val aKeys = results.filterIndexed { idx, _ -> idx % 2 == 0 }
                .map { (it as TdDatabaseKey.StartKeyResult.Ready).key.toList() }
                .distinct()
            val bKeys = results.filterIndexed { idx, _ -> idx % 2 == 1 }
                .map { (it as TdDatabaseKey.StartKeyResult.Ready).key.toList() }
                .distinct()
            assertEquals(1, aKeys.size)
            assertEquals(1, bKeys.size)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `secret files enforce owner-only permissions or windows acl`() {
        val dir = Files.createTempDirectory("secret-acl").toFile()
        try {
            val secret = File(dir, "nested/secret.key")
            SecretFiles.writeAtomic(secret, "enc:v1:test")
            assertTrue(secret.isFile)
            val aclView = Files.getFileAttributeView(secret.toPath(), AclFileAttributeView::class.java)
            if (aclView != null) {
                assertEquals(1, aclView.acl.size)
                assertEquals(aclView.owner, aclView.acl.single().principal())
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `provider-iv codec seals without caller iv and upgrades unsealed db key in place`() {
        val dir = Files.createTempDirectory("provider-iv").toFile()
        try {
            val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
            val codec = AesGcmSecretCodec(useProviderIv = true) { key }
            val callerIvCodec = AesGcmSecretCodec(useProviderIv = false) { key }
            val dbDir = File(dir, "tdlib").apply { mkdirs() }
            val rawKey = ByteArray(32) { it.toByte() }
            val encoded = java.util.Base64.getEncoder().encodeToString(rawKey)
            SecretFiles.writeAtomic(File(dbDir, TdDatabaseKey.KEY_FILE), encoded)

            val res = TdDatabaseKey.resolveForStart(dbDir, legacyDbExists = true, codec = codec, requireSealed = true)
                as TdDatabaseKey.StartKeyResult.Ready
            assertArrayEquals(rawKey, res.key)
            val migratedText = File(dbDir, TdDatabaseKey.KEY_FILE).readText()
            assertTrue("Plaintext .db.key should upgrade in place to enc:v1:", migratedText.startsWith(SecretCodec.PREFIX))
            assertEquals(encoded, codec.unprotect(migratedText))

            // Cross-mode backward compatibility: secrets sealed with caller-supplied 12-byte IV remain decryptable.
            val legacySealed = callerIvCodec.protect("legacy-token-value")
            assertEquals("legacy-token-value", codec.unprotect(legacySealed))
            val providerSealed = codec.protect("provider-token-value")
            assertEquals("provider-token-value", callerIvCodec.unprotect(providerSealed))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `aes gcm codec enforces 12-byte iv and 128-bit authentication tag on encrypt and decrypt`() {
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val codec = AesGcmSecretCodec(useProviderIv = true) { key }
        val dec = java.util.Base64.getDecoder()
        val enc = java.util.Base64.getEncoder()

        val sealed = codec.protect("payload")
        val parts = sealed.removePrefix(SecretCodec.PREFIX).split(':')
        assertEquals(2, parts.size)
        val iv = dec.decode(parts[0])
        val ciphertext = dec.decode(parts[1])
        assertEquals(12, iv.size)
        assertEquals("Expected 128-bit (16-byte) GCM tag overhead", "payload".toByteArray(Charsets.UTF_8).size + 16, ciphertext.size)

        // Reject valid ciphertext re-encrypted under a non-12-byte IV (8 bytes and 16 bytes).
        for (badLen in listOf(8, 16)) {
            val badIv = ByteArray(badLen) { 7 }
            val cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(javax.crypto.Cipher.ENCRYPT_MODE, key, javax.crypto.spec.GCMParameterSpec(128, badIv))
            val badCt = cipher.doFinal("payload".toByteArray(Charsets.UTF_8))
            val forged = "${SecretCodec.PREFIX}${enc.encodeToString(badIv)}:${enc.encodeToString(badCt)}"
            assertTrue("Non-12-byte IV ($badLen) must be rejected", codec.unprotectResult(forged) is UnprotectResult.Failed)
            assertEquals("", codec.unprotect(forged))
        }

        // Reject truncated ciphertext shorter than 128-bit tag.
        val truncated = "${SecretCodec.PREFIX}${parts[0]}:${enc.encodeToString(ByteArray(12))}"
        assertTrue(codec.unprotectResult(truncated) is UnprotectResult.Failed)

        // Reject tampered authentication tag byte.
        val tampered = ciphertext.copyOf().also { it[it.lastIndex] = (it[it.lastIndex].toInt() xor 0xFF).toByte() }
        val tamperedToken = "${SecretCodec.PREFIX}${parts[0]}:${enc.encodeToString(tampered)}"
        assertTrue(codec.unprotectResult(tamperedToken) is UnprotectResult.Failed)
        assertEquals("", codec.unprotect(tamperedToken))
    }

    @Test
    fun `legacy unsealed db key migration fails closed and preserves original key when sealing fails`() {
        val dir = Files.createTempDirectory("legacy-unsealed-fail").toFile()
        try {
            val dbDir = File(dir, "tdlib").apply { mkdirs() }
            val rawKey = ByteArray(32) { (it + 3).toByte() }
            val encoded = java.util.Base64.getEncoder().encodeToString(rawKey)
            val keyFile = File(dbDir, TdDatabaseKey.KEY_FILE)
            SecretFiles.writeAtomic(keyFile, encoded)

            // Locking codec fails protect(); requireSealed=true must fail closed AND keep original .db.key intact.
            val locked = AesGcmSecretCodec(useProviderIv = true) { null }
            val blocked = TdDatabaseKey.resolveForStart(dbDir, legacyDbExists = true, codec = locked, requireSealed = true)
            assertTrue("Expected UnreadableKey when sealing unsealed .db.key fails", blocked is TdDatabaseKey.StartKeyResult.UnreadableKey)
            assertTrue(keyFile.isFile)
            assertEquals(encoded, keyFile.readText().trim())

            // Plain codec must also fail closed when requireSealed=true, leaving original .db.key untouched.
            val blockedPlain = TdDatabaseKey.resolveForStart(dbDir, legacyDbExists = true, codec = SecretCodec.Plain, requireSealed = true)
            assertTrue(blockedPlain is TdDatabaseKey.StartKeyResult.UnreadableKey)
            assertEquals(encoded, keyFile.readText().trim())

            // Once Keystore/codec recovers, the preserved original key migrates cleanly to enc:v1:.
            val working = testCodec()
            val recovered = TdDatabaseKey.resolveForStart(dbDir, legacyDbExists = true, codec = working, requireSealed = true)
                as TdDatabaseKey.StartKeyResult.Ready
            assertArrayEquals(rawKey, recovered.key)
            assertTrue(keyFile.readText().startsWith(SecretCodec.PREFIX))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `atomic replacement falls back safely without deleting original key when moves fail`() {
        val dir = Files.createTempDirectory("secret-replace-fallback").toFile()
        try {
            val target = File(dir, TdDatabaseKey.KEY_FILE)
            val tmp = File(dir, "${TdDatabaseKey.KEY_FILE}.tmp")
            val bak = File(dir, "${TdDatabaseKey.KEY_FILE}.bak")
            SecretFiles.writeAtomic(target, "original-sealed-key")

            // 1. Atomic move unsupported -> falls back cleanly to standardMove.
            SecretFiles.writeAtomicBytes(
                target,
                "standard-move-key".toByteArray(Charsets.UTF_8),
                object : SecretFiles.ReplacementOps {
                    override fun atomicMove(source: java.nio.file.Path, target: java.nio.file.Path) {
                        throw java.io.IOException("ATOMIC_MOVE unsupported")
                    }

                    override fun standardMove(source: java.nio.file.Path, target: java.nio.file.Path) {
                        Files.move(source, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
                    }

                    override fun renameTo(source: File, target: File): Boolean = false
                    override fun writeInPlace(target: File, bytes: ByteArray) = fail("unexpected writeInPlace")
                },
            )
            assertEquals("standard-move-key", target.readText())
            assertFalse(tmp.exists())
            assertFalse(bak.exists())

            // 2. All move/rename primitives fail -> uses verified backup + in-place write.
            SecretFiles.writeAtomicBytes(
                target,
                "backup-swap-key".toByteArray(Charsets.UTF_8),
                object : SecretFiles.ReplacementOps {
                    override fun atomicMove(source: java.nio.file.Path, target: java.nio.file.Path) {
                        throw java.io.IOException("atomic blocked")
                    }

                    override fun standardMove(source: java.nio.file.Path, target: java.nio.file.Path) {
                        throw java.io.IOException("move blocked")
                    }

                    override fun renameTo(source: File, target: File): Boolean = false

                    override fun writeInPlace(target: File, bytes: ByteArray) {
                        // Backup file must already exist and hold previous content before overwriting.
                        assertTrue("Backup file must exist before in-place overwrite", bak.isFile)
                        assertEquals("standard-move-key", bak.readText())
                        target.writeBytes(bytes)
                    }
                },
            )
            assertEquals("backup-swap-key", target.readText())
            assertFalse(tmp.exists())
            assertFalse(bak.exists())

            // 3. Partial mid-write failure during fallback restores original key from backup and cleans up.
            try {
                SecretFiles.writeAtomicBytes(
                    target,
                    "corrupted-replacement".toByteArray(Charsets.UTF_8),
                    object : SecretFiles.ReplacementOps {
                        override fun atomicMove(source: java.nio.file.Path, target: java.nio.file.Path) {
                            throw java.io.IOException("atomic blocked")
                        }

                        override fun standardMove(source: java.nio.file.Path, target: java.nio.file.Path) {
                            throw java.io.IOException("move blocked")
                        }

                        override fun renameTo(source: File, target: File): Boolean = false

                        override fun writeInPlace(target: File, bytes: ByteArray) {
                            // Simulate truncated/corrupted write followed by I/O error.
                            target.writeText("partial-")
                            throw java.io.IOException("disk error mid-write")
                        }
                    },
                )
                fail("Expected IOException when every replacement strategy fails")
            } catch (_: java.io.IOException) {
            }
            assertEquals("Original key must be restored verbatim after replacement failure", "backup-swap-key", target.readText())
            assertFalse(".tmp must be cleaned up on failure", tmp.exists())
            assertFalse(".bak must be cleaned up once original key is restored", bak.exists())
        } finally {
            dir.deleteRecursively()
        }
    }
}

private class DummyMetaCache : com.lumiere.app.online.MetaCacheStore {
    override fun skipTimes(key: String) = null
    override fun putSkipTimes(key: String, segments: List<com.lumiere.app.online.SkipSegment>) = Unit
    override fun answer(key: String) = null
    override fun putAnswer(key: String, result: com.lumiere.app.online.MetaResult) = Unit
    override fun extras(key: String) = null
    override fun putExtras(key: String, value: com.lumiere.app.online.MetaExtras) = Unit
    override fun logo(key: String) = null
    override fun putLogo(key: String, answer: com.lumiere.app.online.LogoAnswer) = Unit
    override fun season(key: String) = null
    override fun putSeason(key: String, episodes: List<com.lumiere.app.online.MetaEpisode>) = Unit
    override fun image(url: String) = null
    override fun putImage(url: String, bytes: ByteArray) = null
    override fun prune() = Unit
    override fun bytes() = 0L
    override fun imageBytes() = 0L
    override fun purgeImages() = Unit
    override fun purge() = Unit
}
