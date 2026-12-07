package com.lumiere.app.data

import android.security.keystore.KeyInfo
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.lumiere.app.online.MetaSettings
import com.lumiere.app.online.MetadataStore
import com.lumiere.app.online.OnlineSubtitlesStore
import com.lumiere.app.platform.SecretCodec
import com.lumiere.app.platform.SecretCodecException
import com.lumiere.app.platform.SecretFiles
import com.lumiere.app.platform.TdDatabaseKey
import com.lumiere.app.platform.UnprotectResult
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.security.InvalidAlgorithmParameterException
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec

/**
 * Instrumentation tests exercising the real AndroidKeyStore provider on an Android device/emulator.
 * Uses actual AndroidKeyStore keys rather than JVM software mocks for all Keystore operations.
 */
@RunWith(AndroidJUnit4::class)
class AndroidSecretCodecInstrumentationTest {

    @Test
    fun realAndroidKeystoreRejectsCallerIvAndGeneratesFresh12ByteIvsWith128BitTag() {
        val key = AndroidSecretCodec.getOrCreateKey()
        assertNotNull("AndroidKeyStore key must be created/loaded", key)
        key!!

        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        assertTrue(ks.containsAlias("lumiere_local_secrets_v1"))

        val keyFactory = SecretKeyFactory.getInstance(key.algorithm, "AndroidKeyStore")
        val keyInfo = keyFactory.getKeySpec(key, KeyInfo::class.java) as KeyInfo
        assertEquals(256, keyInfo.keySize)

        // Actual AndroidKeyStore key must reject caller-supplied IVs (randomizedEncryptionRequired).
        val callerCipher = Cipher.getInstance("AES/GCM/NoPadding")
        try {
            callerCipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, ByteArray(12) { 1 }))
            fail("Expected AndroidKeyStore key to reject caller-supplied GCM IV")
        } catch (_: InvalidAlgorithmParameterException) {
        }

        val codec = AndroidSecretCodec.create()
        val dec = Base64.getDecoder()
        val enc = Base64.getEncoder()
        val plaintext = "tg-session-secret-token"
        val ivs = mutableSetOf<String>()
        val ciphertexts = (1..10).map { codec.protect(plaintext) }
        for (sealed in ciphertexts) {
            assertTrue(sealed.startsWith(SecretCodec.PREFIX))
            val parts = sealed.removePrefix(SecretCodec.PREFIX).split(':')
            assertEquals(2, parts.size)
            val iv = dec.decode(parts[0])
            val ct = dec.decode(parts[1])
            assertEquals("AndroidKeyStore must generate 12-byte IV", 12, iv.size)
            assertEquals(
                "AES-GCM ciphertext must carry 128-bit (16-byte) auth tag",
                plaintext.toByteArray(Charsets.UTF_8).size + 16,
                ct.size,
            )
            ivs += parts[0]

            // Fresh codec instance loading the persisted Keystore alias decrypts identically.
            assertEquals(plaintext, AndroidSecretCodec.create().unprotect(sealed))
        }
        assertEquals("Every AndroidKeyStore encryption must emit a fresh IV", 10, ivs.size)

        // Existing encrypted-secret compatibility: payload sealed directly with Keystore cipher and enc:v1: format.
        val directCipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(Cipher.ENCRYPT_MODE, key)
        }
        val directCt = directCipher.doFinal("existing-v1-secret".toByteArray(Charsets.UTF_8))
        val legacyFormatToken = "${SecretCodec.PREFIX}${enc.encodeToString(directCipher.iv)}:${enc.encodeToString(directCt)}"
        assertEquals("existing-v1-secret", codec.unprotect(legacyFormatToken))

        // Authentication-tag tampering (flip bit in trailing 16-byte GCM tag).
        val firstParts = ciphertexts.first().removePrefix(SecretCodec.PREFIX).split(':')
        val tamperedTagCt = dec.decode(firstParts[1]).also {
            it[it.lastIndex] = (it[it.lastIndex].toInt() xor 0x01).toByte()
        }
        val tamperedToken = "${SecretCodec.PREFIX}${firstParts[0]}:${enc.encodeToString(tamperedTagCt)}"
        assertTrue(codec.unprotectResult(tamperedToken) is UnprotectResult.Failed)
        assertEquals("", codec.unprotect(tamperedToken))

        // Truncated ciphertext (< 16-byte GCM tag, plus empty).
        for (truncLen in listOf(0, 8, 15)) {
            val truncated = "${SecretCodec.PREFIX}${firstParts[0]}:${enc.encodeToString(ByteArray(truncLen))}"
            assertTrue("Truncated ciphertext ($truncLen) must fail", codec.unprotectResult(truncated) is UnprotectResult.Failed)
            assertEquals("", codec.unprotect(truncated))
        }

        // Invalid IV lengths (0, 1, 8, 16 bytes) must all be rejected cleanly.
        val validCtB64 = firstParts[1]
        for (badIvLen in listOf(0, 1, 8, 16)) {
            val badIvToken = "${SecretCodec.PREFIX}${enc.encodeToString(ByteArray(badIvLen) { 5 })}:$validCtB64"
            assertTrue("Invalid IV length ($badIvLen) must fail", codec.unprotectResult(badIvToken) is UnprotectResult.Failed)
            assertEquals("", codec.unprotect(badIvToken))
        }
    }

    @Test
    fun tdDatabaseKeyAndCredentialStoresMigrateRoundTripAndHandleKeystoreLoss() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val root = File(ctx.filesDir, "keystore-instr-test").apply {
            deleteRecursively()
            mkdirs()
        }
        try {
            val realCodec = AndroidSecretCodec.create()

            // 1. Fresh TDLib key seals under AndroidKeyStore and reloads identically.
            val freshDir = File(root, "fresh-db").apply { mkdirs() }
            val started = TdDatabaseKey.resolveForStart(
                freshDir,
                legacyDbExists = false,
                codec = realCodec,
                requireSealed = true,
            ) as TdDatabaseKey.StartKeyResult.Ready
            assertEquals(32, started.key.size)
            assertTrue(File(freshDir, TdDatabaseKey.KEY_FILE).readText().startsWith(SecretCodec.PREFIX))

            val reopened = TdDatabaseKey.resolveForStart(
                freshDir,
                legacyDbExists = true,
                codec = AndroidSecretCodec.create(),
                requireSealed = true,
            ) as TdDatabaseKey.StartKeyResult.Ready
            assertArrayEquals(started.key, reopened.key)

            // 2. Unsealed legacy .db.key upgrades in place under real AndroidKeyStore; failure preserves original.
            val upgradeDir = File(root, "legacy-key").apply { mkdirs() }
            val legacyBytes = ByteArray(32) { (it + 11).toByte() }
            val legacyEncoded = Base64.getEncoder().encodeToString(legacyBytes)
            val upgradeKeyFile = File(upgradeDir, TdDatabaseKey.KEY_FILE)
            SecretFiles.writeAtomic(upgradeKeyFile, legacyEncoded)

            // Missing keystore provider returns null and fails closed with original key preserved.
            assertNull(AndroidSecretCodec.getOrCreateKey(provider = "MissingAndroidKeyStore"))
            val unavailable = AndroidSecretCodec.create { AndroidSecretCodec.getOrCreateKey(provider = "MissingAndroidKeyStore") }
            val blocked = TdDatabaseKey.resolveForStart(
                upgradeDir,
                legacyDbExists = true,
                codec = unavailable,
                requireSealed = true,
            )
            assertTrue(blocked is TdDatabaseKey.StartKeyResult.UnreadableKey)
            assertEquals(legacyEncoded, upgradeKeyFile.readText().trim())

            // Once Keystore is available, legacy .db.key migrates in place cleanly.
            val upgraded = TdDatabaseKey.resolveForStart(
                upgradeDir,
                legacyDbExists = true,
                codec = realCodec,
                requireSealed = true,
            ) as TdDatabaseKey.StartKeyResult.Ready
            assertArrayEquals(legacyBytes, upgraded.key)
            val sealedDbKeyText = upgradeKeyFile.readText()
            assertTrue(sealedDbKeyText.startsWith(SecretCodec.PREFIX))

            // 3. Credential stores seal secrets under real AndroidKeyStore and fail closed when unavailable.
            val metaFile = File(root, "metadata.properties")
            val meta = MetadataStore(metaFile, codec = realCodec, requireEncrypted = true)
            meta.update { MetaSettings(ownKey = "tmdb-real-key") }
            val rawMetaAfterWrite = metaFile.readText()
            assertFalse("tmdb-real-key" in rawMetaAfterWrite)
            assertEquals("tmdb-real-key", MetadataStore(metaFile, codec = AndroidSecretCodec.create(), requireEncrypted = true).now.ownKey)

            val subFile = File(root, "account.properties")
            val sub = OnlineSubtitlesStore(subFile, codec = realCodec, requireEncrypted = true)
            sub.update { it.copy(token = "os-real-token") }
            assertFalse("os-real-token" in subFile.readText())
            assertEquals("os-real-token", OnlineSubtitlesStore(subFile, codec = AndroidSecretCodec.create(), requireEncrypted = true).now.token)

            val lockedMeta = MetadataStore(File(root, "locked.properties"), codec = unavailable, requireEncrypted = true)
            try {
                lockedMeta.update { it.copy(ownKey = "must-fail") }
                fail("Expected SecretCodecException when Keystore is unavailable")
            } catch (_: SecretCodecException) {
            }

            // 4. Simulate Keystore key invalidation/removal: delete alias so AndroidKeyStore generates a new key.
            val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            ks.deleteEntry("lumiere_local_secrets_v1")
            val rotatedCodec = AndroidSecretCodec.create()

            // Existing sealed .db.key must fail closed (never fall back to ByteArray(0) or overwrite key).
            val invalidatedDb = TdDatabaseKey.resolveForStart(
                upgradeDir,
                legacyDbExists = true,
                codec = rotatedCodec,
                requireSealed = true,
            )
            assertTrue(invalidatedDb is TdDatabaseKey.StartKeyResult.UnreadableKey)
            assertEquals(sealedDbKeyText, upgradeKeyFile.readText())

            // Existing sealed credentials preserve ciphertext across unrelated preference updates.
            val postInvalidationMeta = MetadataStore(metaFile, codec = rotatedCodec, requireEncrypted = true)
            assertTrue(postInvalidationMeta.decryptionFailed.value)
            assertEquals("", postInvalidationMeta.now.ownKey)
            postInvalidationMeta.update { it.copy(skipTimes = false) }
            assertTrue(metaFile.readText().contains("enc\\:v1\\:") || metaFile.readText().contains("enc:v1:"))

            // Fresh writes with the regenerated Keystore key succeed and round-trip cleanly.
            val freshAfterRotation = rotatedCodec.protect("new-secret-after-rotation")
            assertEquals("new-secret-after-rotation", rotatedCodec.unprotect(freshAfterRotation))
        } finally {
            root.deleteRecursively()
        }
    }
}
