package com.lumiere.app.data

import com.lumiere.app.platform.SecretCodec
import com.lumiere.app.platform.SecretCodecException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import javax.crypto.KeyGenerator

class AndroidSecretCodecTest {

    @Test
    fun `android codec fails closed when keystore key is unavailable and seals with 256-bit aes when available`() {
        val failingCodec = AndroidSecretCodec.create { null }
        try {
            failingCodec.protect("api-token")
            fail("expected SecretCodecException when AndroidKeyStore key is unavailable")
        } catch (_: SecretCodecException) {
        }

        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val workingCodec = AndroidSecretCodec.create { key }
        val sealed = workingCodec.protect("api-token")
        assertTrue(sealed.startsWith(SecretCodec.PREFIX))
        assertEquals("api-token", workingCodec.unprotect(sealed))
    }
}
