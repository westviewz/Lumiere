package com.lumiere.app.platform

import com.lumiere.app.online.MetaSettings
import com.lumiere.app.online.OnlineSubtitlesStore
import com.lumiere.app.online.MetadataStore
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.Properties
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
            assertEquals(32, startFresh.key.size)
            assertFalse(startFresh.usedPending)
            val keyFile = File(freshDir, TdDatabaseKey.KEY_FILE)
            assertTrue(keyFile.isFile)
            assertTrue(keyFile.readText().startsWith(SecretCodec.PREFIX))
            val reopened = TdDatabaseKey.resolveForStart(freshDir, legacyDbExists = true, codec = codec)
            assertArrayEquals(startFresh.key, reopened.key)

            val legacyDir = File(dir, "legacy").apply { mkdirs() }
            val startLegacy = TdDatabaseKey.resolveForStart(legacyDir, legacyDbExists = true, codec = codec)
            assertEquals(0, startLegacy.key.size)
            assertFalse(File(legacyDir, TdDatabaseKey.KEY_FILE).isFile)
        } finally {
            dir.deleteRecursively()
        }
    }
}
