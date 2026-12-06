package com.lumiere.app.desktop

import com.lumiere.app.platform.SecretCodec
import com.lumiere.app.platform.SecretCodecException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.nio.file.Files

class DesktopSecretCodecTest {

    private class FakeBackend(
        override val isWindows: Boolean = false,
        override val isMac: Boolean = false,
        override val isLinux: Boolean = false,
    ) : DesktopSecretCodec.Backend {
        var failDpapiProtect = false
        var failDpapiUnprotect = false
        var keychainEnabled = true
        var secretServiceEnabled = true
        var keychainSecret: String? = null
        var secretServiceSecret: String? = null

        override fun dpapiProtect(raw: ByteArray): ByteArray {
            if (failDpapiProtect) error("dpapi protect error")
            return raw.reversedArray()
        }

        override fun dpapiUnprotect(sealed: ByteArray): ByteArray {
            if (failDpapiUnprotect) error("dpapi unprotect error")
            return sealed.reversedArray()
        }

        override fun keychainStore(encodedKey: String): Boolean {
            if (!keychainEnabled) return false
            keychainSecret = encodedKey
            return true
        }

        override fun keychainLoad(): String? = if (keychainEnabled) keychainSecret else null

        override fun secretServiceStore(encodedKey: String): Boolean {
            if (!secretServiceEnabled) return false
            secretServiceSecret = encodedKey
            return true
        }

        override fun secretServiceLoad(): String? = if (secretServiceEnabled) secretServiceSecret else null
    }

    @Test
    fun `windows dpapi failure fails closed and never downgrades to raw master key`() {
        val dir = Files.createTempDirectory("dpapi-fail").toFile()
        try {
            val backend = FakeBackend(isWindows = true).apply { failDpapiProtect = true }
            val codec = DesktopSecretCodec.create(dir, backend)
            try {
                codec.protect("secret-token")
                fail("expected SecretCodecException on Windows DPAPI failure")
            } catch (_: SecretCodecException) {
            }
            assertFalse(File(dir, DesktopSecretCodec.MASTER_FILE).exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `corrupted or unreadable master key is never overwritten and preserves encrypted state`() {
        val dir = Files.createTempDirectory("corrupt-master").toFile()
        try {
            val backend = FakeBackend(isWindows = true)
            val codec = DesktopSecretCodec.create(dir, backend)
            val sealed = codec.protect("telegram-db-key")
            assertTrue(sealed.startsWith(SecretCodec.PREFIX))
            val masterFile = File(dir, DesktopSecretCodec.MASTER_FILE)
            val originalMasterText = masterFile.readText()
            assertTrue(originalMasterText.startsWith(DesktopSecretCodec.DPAPI_PREFIX))

            // 1. Transient DPAPI failure: must not overwrite .master.key and must report Unreadable.
            backend.failDpapiUnprotect = true
            assertTrue(DesktopSecretCodec.inspectStatus(dir, backend) is DesktopSecretCodec.MasterKeyStatus.Unreadable)
            try {
                codec.protect("new-secret")
                fail("expected SecretCodecException when existing .master.key cannot be unlocked")
            } catch (_: SecretCodecException) {
            }
            assertEquals(originalMasterText, masterFile.readText())
            assertEquals("", codec.unprotect(sealed))

            // Recovering DPAPI restores original secret seamlessly.
            backend.failDpapiUnprotect = false
            assertEquals("telegram-db-key", codec.unprotect(sealed))

            // 2. Corrupted .master.key bytes on disk: must NOT overwrite corrupted file.
            masterFile.writeText("dpapi:v1:corrupted!@#")
            assertTrue(DesktopSecretCodec.inspectStatus(dir, backend) is DesktopSecretCodec.MasterKeyStatus.Unreadable)
            try {
                codec.protect("new-secret")
                fail("expected SecretCodecException when .master.key is corrupted")
            } catch (_: SecretCodecException) {
            }
            assertEquals("dpapi:v1:corrupted!@#", masterFile.readText())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `macos keychain and linux secret service keep master key off disk and preserve marker when locked`() {
        val macDir = Files.createTempDirectory("mac-keychain").toFile()
        val linuxDir = Files.createTempDirectory("linux-ss").toFile()
        try {
            val macBackend = FakeBackend(isMac = true)
            val macCodec = DesktopSecretCodec.create(macDir, macBackend)
            val macSealed = macCodec.protect("mac-secret")
            val macMarker = File(macDir, DesktopSecretCodec.MASTER_FILE)
            assertEquals(DesktopSecretCodec.KEYCHAIN_MARKER, macMarker.readText().trim())
            assertEquals("mac-secret", macCodec.unprotect(macSealed))

            // Locked keychain does NOT overwrite marker file!
            macBackend.keychainEnabled = false
            try {
                macCodec.protect("another")
                fail("expected SecretCodecException when Keychain is locked")
            } catch (_: SecretCodecException) {
            }
            assertEquals(DesktopSecretCodec.KEYCHAIN_MARKER, macMarker.readText().trim())
            macBackend.keychainEnabled = true
            assertEquals("mac-secret", macCodec.unprotect(macSealed))

            val linuxBackend = FakeBackend(isLinux = true)
            val linuxCodec = DesktopSecretCodec.create(linuxDir, linuxBackend)
            val linuxSealed = linuxCodec.protect("linux-secret")
            val linuxMarker = File(linuxDir, DesktopSecretCodec.MASTER_FILE)
            assertEquals(DesktopSecretCodec.SECRET_SERVICE_MARKER, linuxMarker.readText().trim())
            assertEquals("linux-secret", linuxCodec.unprotect(linuxSealed))

            // Headless Linux without Secret Service falls back cleanly to raw:v1:.
            val headlessDir = Files.createTempDirectory("linux-headless").toFile()
            try {
                val headlessBackend = FakeBackend(isLinux = true).apply { secretServiceEnabled = false }
                val headlessCodec = DesktopSecretCodec.create(headlessDir, headlessBackend)
                val s = headlessCodec.protect("headless-secret")
                assertTrue(File(headlessDir, DesktopSecretCodec.MASTER_FILE).readText().startsWith(DesktopSecretCodec.RAW_PREFIX))
                assertEquals("headless-secret", headlessCodec.unprotect(s))
            } finally {
                headlessDir.deleteRecursively()
            }
        } finally {
            macDir.deleteRecursively()
            linuxDir.deleteRecursively()
        }
    }
}
