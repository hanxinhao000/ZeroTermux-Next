package dev.zerotermux.ai.data

import android.content.SharedPreferences
import dev.zerotermux.ssh.data.AndroidKeyStoreSealer
import dev.zerotermux.ssh.data.KeyValueStorage
import dev.zerotermux.ssh.data.PreferencesKeyValueStorage
import dev.zerotermux.ssh.data.PrivateKeySealer
import java.nio.charset.StandardCharsets
import java.util.Base64

/**
 * The AI service's API key, sealed with the Android Keystore the same way SSH private keys are:
 * the wrapping key never leaves the keystore, so the stored blob is useless outside this app.
 * [AiConnection.apiKeySet] mirrors [hasStoredKey], so a key that can no longer be opened still
 * reports as saved — the settings page must not claim nothing was ever entered. The key is never
 * logged and never leaves the device except inside requests to the configured service.
 */
internal class AiKeyStore(
    private val storage: KeyValueStorage,
    private val sealer: PrivateKeySealer,
) {
    constructor(preferences: SharedPreferences) : this(
        PreferencesKeyValueStorage(preferences),
        AndroidKeyStoreSealer(AI_KEY_ALIAS),
    )

    /**
     * The stored key, or null when none is saved.
     *
     * @throws AiKeyUnreadable when a key is stored but cannot be opened — the Keystore
     * key was lost or the stored copy is damaged. Callers must not treat that as "not set".
     */
    fun apiKey(): String? {
        val encoded = storage.getString(PREF_KEY)?.takeIf { it.isNotEmpty() } ?: return null
        val sealed = try {
            Base64.getDecoder().decode(encoded)
        } catch (e: IllegalArgumentException) {
            throw AiKeyUnreadable(e)
        }
        val plain = try {
            sealer.open(sealed)
        } catch (e: Exception) {
            throw AiKeyUnreadable(e)
        }
        return String(plain, StandardCharsets.UTF_8).takeIf { it.isNotEmpty() }
            ?: throw AiKeyUnreadable(IllegalStateException("the stored key opened to an empty value"))
    }

    /**
     * Whether a key blob is stored, readable or not — what [AiConnection.apiKeySet] reports.
     * Checking presence only keeps [apiKey] cheap: no Keystore call on every settings read.
     */
    fun hasStoredKey(): Boolean = !storage.getString(PREF_KEY).isNullOrEmpty()

    fun save(apiKey: String) {
        val sealed = sealer.seal(apiKey.toByteArray(StandardCharsets.UTF_8))
        storage.putString(PREF_KEY, Base64.getEncoder().encodeToString(sealed))
    }

    fun clear() {
        storage.remove(PREF_KEY)
    }

    companion object {
        const val PREFERENCES_NAME = "ai"
        const val PREF_KEY = "api_key"
        const val AI_KEY_ALIAS = "dev.zerotermux.ai.api-key"
    }
}

/** A stored AI API key cannot be opened; it has to be entered again before the assistant can use it. */
internal class AiKeyUnreadable(cause: Throwable) :
    Exception("the stored AI API key cannot be opened", cause)
