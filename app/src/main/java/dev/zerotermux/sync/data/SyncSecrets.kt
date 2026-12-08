package dev.zerotermux.sync.data

import android.content.SharedPreferences
import dev.zerotermux.ssh.data.AndroidKeyStoreSealer
import dev.zerotermux.ssh.data.PrivateKeySealer
import java.util.Base64
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Where sync secrets live: the WebDAV password and the Workers token, each sealed with the same
 * AndroidKeyStore AES/GCM sealer the SSH private keys use, under their own alias. Values are
 * write-only through this interface — nothing hands them back except [read] for the transport
 * that needs them, and they never enter `SyncConfiguration` or the sync file.
 */
internal interface SyncSecrets {
    /** Names of the secrets currently stored, for "already set" placeholders. */
    val present: StateFlow<Set<String>>

    fun has(name: String): Boolean
    fun read(name: String): String?

    /** Stores [value] under [name]; null or blank removes it. */
    fun write(name: String, value: String?)

    companion object {
        const val WEB_DAV_PASSWORD = "webdav_password"
        const val WORKERS_TOKEN = "workers_token"
    }
}

internal class AndroidSyncSecrets(
    private val preferences: SharedPreferences,
    private val sealer: PrivateKeySealer = AndroidKeyStoreSealer(ALIAS),
) : SyncSecrets {
    private val state = MutableStateFlow(readPresent())
    override val present = state.asStateFlow()

    override fun has(name: String): Boolean = name in state.value

    override fun read(name: String): String? {
        val encoded = preferences.getString(key(name), null) ?: return null
        return runCatching {
            String(sealer.open(Base64.getDecoder().decode(encoded)), Charsets.UTF_8)
        }.getOrNull()
    }

    override fun write(name: String, value: String?) {
        val trimmed = value?.takeIf { it.isNotEmpty() }
        if (trimmed == null) {
            preferences.edit().remove(key(name)).apply()
        } else {
            val sealed = Base64.getEncoder().encodeToString(
                sealer.seal(trimmed.toByteArray(Charsets.UTF_8)),
            )
            preferences.edit().putString(key(name), sealed).apply()
        }
        state.value = readPresent()
    }

    private fun key(name: String) = "secret_$name"

    private fun readPresent(): Set<String> =
        preferences.all.keys
            .filter { it.startsWith("secret_") }
            .mapTo(HashSet()) { it.removePrefix("secret_") }

    private companion object {
        const val ALIAS = "dev.zerotermux.sync.secrets"
    }
}
