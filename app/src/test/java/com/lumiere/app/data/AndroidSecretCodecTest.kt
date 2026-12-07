package com.lumiere.app.data

import com.lumiere.app.platform.AesGcmSecretCodec
import com.lumiere.app.platform.SecretCodec
import com.lumiere.app.platform.SecretCodecException
import com.lumiere.app.platform.UnprotectResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.Base64
import javax.crypto.KeyGenerator

class AndroidSecretCodecTest {

    @Test
    fun `android codec fails closed when keystore key is unavailable and seals with fresh 12-byte iv and 128-bit tag`() {
        val failingCodec = AndroidSecretCodec.create { null }
        try {
            failingCodec.protect("api-token")
            fail("expected SecretCodecException when AndroidKeyStore key is unavailable")
        } catch (_: SecretCodecException) {
        }

        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val workingCodec = AndroidSecretCodec.create { key }
        val dec = Base64.getDecoder()
        val ivs = mutableSetOf<String>()
        val sealedValues = (1..10).map { workingCodec.protect("api-token") }
        for (sealed in sealedValues) {
            assertTrue(sealed.startsWith(SecretCodec.PREFIX))
            val parts = sealed.removePrefix(SecretCodec.PREFIX).split(':')
            assertEquals(2, parts.size)
            val iv = dec.decode(parts[0])
            val ct = dec.decode(parts[1])
            assertEquals("IV must be 12 bytes", 12, iv.size)
            assertEquals("Ciphertext must carry 128-bit (16-byte) GCM tag", "api-token".toByteArray(Charsets.UTF_8).size + 16, ct.size)
            ivs += parts[0]
            assertEquals("api-token", workingCodec.unprotect(sealed))
        }
        assertEquals("Repeated encryptions must produce distinct IVs", 10, ivs.size)

        // Legacy caller-supplied 12-byte IV format remains decryptable.
        val legacyCodec = AesGcmSecretCodec(useProviderIv = false) { key }
        val legacySealed = legacyCodec.protect("legacy-secret")
        assertEquals("legacy-secret", workingCodec.unprotect(legacySealed))

        // Tampered ciphertext fails closed.
        val parts = sealedValues.first().removePrefix(SecretCodec.PREFIX).split(':')
        val badCt = dec.decode(parts[1]).also { it[it.lastIndex] = (it[it.lastIndex].toInt() xor 1).toByte() }
        val tampered = "${SecretCodec.PREFIX}${parts[0]}:${Base64.getEncoder().encodeToString(badCt)}"
        assertTrue(workingCodec.unprotectResult(tampered) is UnprotectResult.Failed)
        assertEquals("", workingCodec.unprotect(tampered))
    }
}
