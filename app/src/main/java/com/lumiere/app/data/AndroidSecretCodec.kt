package com.lumiere.app.data

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.lumiere.app.platform.AesGcmSecretCodec
import com.lumiere.app.platform.Logger
import com.lumiere.app.platform.SecretCodec
import java.security.KeyStore
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

/**
 * Hardware/OS-backed Android Keystore wrapper for encrypting local tokens and the TDLib database
 * key on API 23+. Fails closed via [com.lumiere.app.platform.SecretCodecException] if Keystore
 * encryption cannot be performed.
 */
object AndroidSecretCodec {
    private const val PROVIDER = "AndroidKeyStore"
    private const val ALIAS = "lumiere_local_secrets_v1"
    private const val TAG = "AndroidSecretCodec"

    fun create(keyProvider: () -> SecretKey? = ::getOrCreateKey): SecretCodec =
        AesGcmSecretCodec(useProviderIv = true, keyProvider = keyProvider)

    @Synchronized
    internal fun getOrCreateKey(provider: String = PROVIDER): SecretKey? = runCatching {
        val ks = KeyStore.getInstance(provider).apply { load(null) }
        (ks.getKey(ALIAS, null) as? SecretKey)?.let { return@runCatching it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, provider)
        val spec = KeyGenParameterSpec.Builder(
            ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        gen.init(spec)
        gen.generateKey()
    }.onFailure { error ->
        Logger.w(TAG, "AndroidKeyStore unavailable: ${error.javaClass.simpleName}")
    }.getOrNull()
}
