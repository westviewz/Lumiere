package com.lumiere.app.online

import com.lumiere.app.platform.Logger
import com.lumiere.app.platform.PlatformSecrets
import com.lumiere.app.platform.SecretCodec
import com.lumiere.app.platform.SecretCodecException
import com.lumiere.app.platform.SecretFiles
import com.lumiere.app.platform.UnprotectResult
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Properties

/** [MetaSettings] kept in a small properties file in the app's private storage. */
class MetadataStore(
    private val file: File,
    private val codec: SecretCodec = PlatformSecrets.codec,
    private val requireEncrypted: Boolean = false,
) : MetaSettingsStore {

    private val lockedSecrets = mutableMapOf<String, String>()
    private val _decryptionFailed = MutableStateFlow(false)
    val decryptionFailed: StateFlow<Boolean> = _decryptionFailed.asStateFlow()

    private val state = MutableStateFlow(load())

    override val settings: StateFlow<MetaSettings> = state.asStateFlow()

    override val now: MetaSettings get() = state.value

    @Synchronized
    override fun update(change: (MetaSettings) -> MetaSettings) =
        updateCredentials(emptySet(), change)

    @Synchronized
    override fun updateCredentials(clearKeys: Set<String>, change: (MetaSettings) -> MetaSettings) {
        val next = change(state.value)
        val hasRelevantClear = clearKeys.any { it in lockedSecrets }
        if (next == state.value && !hasRelevantClear) return
        save(next, clearKeys)
        state.value = next
    }

    private fun load(): MetaSettings {
        if (requireEncrypted && codec === SecretCodec.Plain) {
            throw SecretCodecException("MetadataStore requires an active SecretCodec")
        }
        val p = Properties()
        runCatching { if (file.isFile) file.inputStream().use { p.load(it) } }
        // Posters were turned back on once for everybody (user, 2026-10-22); what is chosen after
        // that, with the mark saved beside it, stands.
        val onAgain = p.getProperty(ON_AGAIN) == "true"
        var needsMigration = false

        fun readSecret(prop: String): String {
            val raw = p.getProperty(prop).orEmpty()
            if (raw.isEmpty()) return ""
            return when (val result = codec.unprotectResult(raw)) {
                is UnprotectResult.Ok -> {
                    if (!result.encrypted && codec !== SecretCodec.Plain) {
                        needsMigration = true
                    }
                    result.value
                }
                is UnprotectResult.Failed -> {
                    lockedSecrets[prop] = result.rawStored
                    Logger.w(TAG, "Preserving unreadable encrypted property '$prop' in ${file.name}")
                    ""
                }
            }
        }

        val loaded = MetaSettings(
            enabled = !onAgain || p.getProperty("enabled") != "false",
            ownKey = readSecret("own_key"),
            refusedKey = readSecret("refused_key"),
            refusedAt = p.getProperty("refused_at")?.toLongOrNull() ?: 0L,
            omdbKey = readSecret("omdb_key"),
            omdbRefusedKey = readSecret("omdb_refused_key"),
            skipTimes = p.getProperty("skip_times") != "false",
            trailersInApp = p.getProperty("trailers_in_app") != "false",
            skipModes = SkipModes.decode(p.getProperty("skip_modes")),
            offByChoice = onAgain && p.getProperty("off_by_choice") == "true",
        )
        _decryptionFailed.value = lockedSecrets.isNotEmpty()
        if (needsMigration) {
            runCatching { save(loaded, emptySet()) }.onFailure { error ->
                Logger.w(TAG, "Could not migrate plaintext metadata secrets: ${error.javaClass.simpleName}")
            }
        }
        return loaded
    }

    private fun save(s: MetaSettings, clearKeys: Set<String>) {
        if (requireEncrypted && codec === SecretCodec.Plain) {
            throw SecretCodecException("MetadataStore refuses to persist secrets without encryption")
        }
        val nextLocked = lockedSecrets.toMutableMap()
        fun sealSecret(prop: String, plain: String): String {
            if (plain.isNotEmpty()) {
                val sealed = codec.protect(plain)
                if (requireEncrypted && !sealed.startsWith(SecretCodec.PREFIX)) {
                    throw SecretCodecException("Refused unsealed metadata secret write")
                }
                nextLocked.remove(prop)
                return sealed
            }
            if (prop in clearKeys) {
                nextLocked.remove(prop)
                return ""
            }
            // Preserve previously encrypted ciphertext when decryption failed transiently and no
            // explicit user clear was requested.
            return nextLocked[prop] ?: ""
        }

        val p = Properties()
        p["enabled"] = s.enabled.toString()
        p["own_key"] = sealSecret("own_key", s.ownKey)
        p["refused_key"] = sealSecret("refused_key", s.refusedKey)
        p["refused_at"] = s.refusedAt.toString()
        p["omdb_key"] = sealSecret("omdb_key", s.omdbKey)
        p["omdb_refused_key"] = sealSecret("omdb_refused_key", s.omdbRefusedKey)
        p["skip_times"] = s.skipTimes.toString()
        p["trailers_in_app"] = s.trailersInApp.toString()
        p["skip_modes"] = s.skipModes.encode()
        p["off_by_choice"] = s.offByChoice.toString()
        p[ON_AGAIN] = "true"
        val out = ByteArrayOutputStream()
        p.store(out, null)
        SecretFiles.writeAtomicBytes(file, out.toByteArray())
        lockedSecrets.clear()
        lockedSecrets.putAll(nextLocked)
        _decryptionFailed.value = lockedSecrets.isNotEmpty()
    }

    private companion object {
        const val TAG = "MetadataStore"
        /** Saved with every write once posters were turned back on for everybody; see [load]. */
        const val ON_AGAIN = "posters_on_again"
    }
}
