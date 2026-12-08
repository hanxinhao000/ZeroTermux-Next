package io.zerotermux.next.ai.data

import android.content.SharedPreferences
import io.zerotermux.next.ssh.data.AndroidKeyStoreSealer
import io.zerotermux.next.ssh.data.KeyValueStorage
import io.zerotermux.next.ssh.data.PreferencesKeyValueStorage
import io.zerotermux.next.ssh.data.PrivateKeySealer
import java.nio.charset.StandardCharsets
import java.util.Base64

/**
 * The AI service's API key, sealed with the Android Keystore the same way SSH private keys are:
 * the wrapping key never leaves the keystore, so the stored blob is useless outside this app.
 * [AiConnection.apiKeySet] only mirrors whether [apiKey] finds a readable key. The key is never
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

    /** The stored key, or null when none is saved or the sealed copy can no longer be opened. */
    fun apiKey(): String? {
        val encoded = storage.getString(PREF_KEY)?.takeIf { it.isNotEmpty() } ?: return null
        val sealed = runCatching { Base64.getDecoder().decode(encoded) }.getOrNull() ?: return null
        val plain = runCatching { sealer.open(sealed) }.getOrNull() ?: return null
        return String(plain, StandardCharsets.UTF_8).takeIf { it.isNotEmpty() }
    }

    /** Whether a readable key is stored; what [AiConnection.apiKeySet] reports. */
    fun hasKey(): Boolean = apiKey() != null

    fun save(apiKey: String) {
        val sealed = sealer.seal(apiKey.toByteArray(StandardCharsets.UTF_8))
        storage.putString(PREF_KEY, Base64.getEncoder().encodeToString(sealed))
    }

    fun clear() {
        storage.remove(PREF_KEY)
    }

    private companion object {
        const val PREF_KEY = "api_key"
        const val AI_KEY_ALIAS = "io.zerotermux.next.ai.api-key"
    }
}
