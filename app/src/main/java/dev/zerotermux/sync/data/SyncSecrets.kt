package dev.zerotermux.sync.data

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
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
    /**
     * Names of the secrets whose stored value opens, for "already set" placeholders. A secret
     * that is stored but can no longer be opened is reported through [unreadable] instead.
     */
    val present: StateFlow<Set<String>>

    /** Names of the secrets that are stored but cannot be opened; the UI asks for them again. */
    val unreadable: StateFlow<Set<String>>

    fun has(name: String): Boolean

    /**
     * The secret's value, or null when none is stored.
     *
     * @throws SyncSecretUnreadable when a value is stored but cannot be opened — the Keystore
     * key was lost or the stored copy is damaged. Callers must not treat that as "not set".
     */
    fun read(name: String): String?

    /** Stores [value] under [name]; null or blank removes it. */
    fun write(name: String, value: String?)

    companion object {
        const val WEB_DAV_PASSWORD = "webdav_password"
        const val WORKERS_TOKEN = "workers_token"
    }
}

/** A stored sync secret cannot be opened; it has to be entered again before sync can use it. */
internal class SyncSecretUnreadable(name: String, cause: Throwable) :
    Exception("sync secret '$name' cannot be opened", cause)

/** String storage [AndroidSyncSecrets] persists through, so tests can substitute memory. */
internal interface SyncSecretStorage {
    /** Every entry; the backing file holds only the `secret_`-prefixed strings this class wrote. */
    fun all(): Map<String, String>
    fun get(key: String): String?
    fun put(key: String, value: String)
    fun remove(key: String)
}

internal class PreferencesSyncSecretStorage(private val preferences: SharedPreferences) : SyncSecretStorage {
    override fun all(): Map<String, String> =
        preferences.all.mapNotNull { (key, value) -> (value as? String)?.let { key to it } }.toMap()

    override fun get(key: String): String? = preferences.getString(key, null)

    override fun put(key: String, value: String) {
        preferences.edit { putString(key, value) }
    }

    override fun remove(key: String) {
        preferences.edit { remove(key) }
    }
}

internal class AndroidSyncSecrets(
    private val storage: SyncSecretStorage,
    private val sealer: PrivateKeySealer,
) : SyncSecrets {
    constructor(preferences: SharedPreferences) : this(
        PreferencesSyncSecretStorage(preferences),
        AndroidKeyStoreSealer(ALIAS),
    )

    private val readable = MutableStateFlow<Set<String>>(emptySet())
    private val broken = MutableStateFlow<Set<String>>(emptySet())
    override val present = readable.asStateFlow()
    override val unreadable = broken.asStateFlow()

    init {
        refresh()
    }

    override fun has(name: String): Boolean = name in readable.value

    override fun read(name: String): String? {
        val encoded = storage.get(key(name)) ?: return null
        val sealed = try {
            Base64.getDecoder().decode(encoded)
        } catch (e: IllegalArgumentException) {
            throw SyncSecretUnreadable(name, e)
        }
        val plain = try {
            sealer.open(sealed)
        } catch (e: Exception) {
            throw SyncSecretUnreadable(name, e)
        }
        return String(plain, Charsets.UTF_8)
    }

    override fun write(name: String, value: String?) {
        val trimmed = value?.takeIf { it.isNotEmpty() }
        if (trimmed == null) {
            storage.remove(key(name))
        } else {
            val sealed = Base64.getEncoder().encodeToString(
                sealer.seal(trimmed.toByteArray(Charsets.UTF_8)),
            )
            storage.put(key(name), sealed)
        }
        refresh()
    }

    /** Re-splits the stored names into those that open and those that do not. */
    private fun refresh() {
        val opens = HashSet<String>()
        val fails = HashSet<String>()
        storage.all().keys
            .filter { it.startsWith("secret_") }
            .forEach { prefKey ->
                val name = prefKey.removePrefix("secret_")
                val encoded = storage.get(prefKey)
                // Same contract as read(): any failure to open — bad Base64, a lost
                // Keystore key, damaged bytes — marks the secret unreadable, not absent.
                val ok = encoded != null && try {
                    sealer.open(Base64.getDecoder().decode(encoded))
                    true
                } catch (e: Exception) {
                    false
                }
                (if (ok) opens else fails).add(name)
            }
        readable.value = opens
        broken.value = fails
    }

    private fun key(name: String) = "$KEY_PREFIX$name"

    companion object {
        internal const val ALIAS = "dev.zerotermux.sync.secrets"

        /** Every sealed secret in the file starts with this prefix. */
        internal const val KEY_PREFIX = "secret_"

        /** The preferences file the sealed secrets persist to. */
        internal const val PREFERENCES = "sync_secrets"

        @Volatile
        private var instance: AndroidSyncSecrets? = null

        /**
         * The process-wide secrets: the settings page and the sync service share one
         * instance, so the `present`/`unreadable` flows neither side reads can diverge.
         */
        fun shared(context: Context): AndroidSyncSecrets =
            instance ?: synchronized(this) {
                instance ?: AndroidSyncSecrets(
                    context.applicationContext.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE),
                ).also { instance = it }
            }
    }
}
