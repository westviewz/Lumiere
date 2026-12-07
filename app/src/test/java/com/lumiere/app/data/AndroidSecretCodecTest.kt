package com.lumiere.app.data

import com.lumiere.app.platform.SecretCodec
import com.lumiere.app.platform.SecretCodecException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import javax.crypto.KeyGenerator

class AndroidSecretCodecTest {

    @Test
    fun `android codec fails closed when keystore key is unavailable and seals with provider-generated iv when available`() {
        val failingCodec = AndroidSecretCodec.create { null }
        try {
            failingCodec.protect("api-token")
            fail("expected SecretCodecException when AndroidKeyStore key is unavailable")
        } catch (_: SecretCodecException) {
        }

        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val workingCodec = AndroidSecretCodec.create { key }
        val sealed1 = workingCodec.protect("api-token")
        val sealed2 = workingCodec.protect("api-token")
        assertTrue(sealed1.startsWith(SecretCodec.PREFIX))
        assertTrue(sealed2.startsWith(SecretCodec.PREFIX))
        assertNotEquals("Provider-generated IVs must differ across calls", sealed1, sealed2)
        assertEquals("api-token", workingCodec.unprotect(sealed1))
        assertEquals("api-token", workingCodec.unprotect(sealed2))
    }
}
