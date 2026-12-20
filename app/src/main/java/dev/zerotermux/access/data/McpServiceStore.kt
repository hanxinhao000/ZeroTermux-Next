package dev.zerotermux.access.data

import android.content.SharedPreferences
import dev.zerotermux.access.AccessStorageDamagedException
import dev.zerotermux.access.AccessStorageState
import dev.zerotermux.access.AccessTokenStatus
import dev.zerotermux.access.McpService
import dev.zerotermux.access.McpSettings
import dev.zerotermux.access.ServicePermission
import dev.zerotermux.ssh.data.AndroidKeyStoreSealer
import dev.zerotermux.ssh.data.KeyValueStorage
import dev.zerotermux.ssh.data.PreferencesKeyValueStorage
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * The MCP services and the MCP-wide switches, persisted as JSON. Each service's access token
 * is generated at creation, sealed with the Android Keystore and kept in [sealedTokens] —
 * embedded in the service's JSON entry like `SshKeyStore` embeds sealed key material. Reading
 * a token that can no longer be opened throws [AccessSecretException] instead of reporting
 * "not set".
 *
 * [storedServices] and [storedSettings] report what each saved document decoded to. While one
 * is [AccessStorageState.Damaged] its stored bytes are kept untouched — the matching writes
 * throw [AccessStorageDamagedException] instead of overwriting them — until the matching
 * `clearDamaged*` method drops them and that part of the configuration starts over. The two
 * documents are tracked separately so a damaged service list does not freeze the port.
 */
internal class McpServiceStore(
    private val storage: KeyValueStorage,
    private val accessSealer: AccessSealer,
) {
    constructor(preferences: SharedPreferences) : this(
        PreferencesKeyValueStorage(preferences),
        AccessSealer(AndroidKeyStoreSealer(TOKEN_ALIAS)),
    )

    /** Sealed token bytes per service id; the plaintext never leaves this store's readers. */
    private val sealedTokens = ConcurrentHashMap<String, ByteArray>()

    private val _storedServices = MutableStateFlow(readServices())
    private val _storedSettings = MutableStateFlow(readSettings())
    private val state = MutableStateFlow(loadedServices(_storedServices.value))
    private val settingsState = MutableStateFlow(loadedSettings(_storedSettings.value))
    private val lock = Any()
    private val random = SecureRandom()

    /** The services in list order. */
    val services: StateFlow<List<McpService>> = state.asStateFlow()

    /** The MCP master switch and port. */
    val settings: StateFlow<McpSettings> = settingsState.asStateFlow()

    /**
     * What the saved services decoded to: [AccessStorageState.Loaded] with the stored list,
     * or [AccessStorageState.Damaged] when the stored JSON cannot be read. While damaged,
     * [services] is empty and service writes are refused.
     */
    val storedServices: StateFlow<AccessStorageState<List<McpService>>> =
        _storedServices.asStateFlow()

    /**
     * What the saved MCP switches decoded to; same [AccessStorageState] contract as
     * [storedServices], tracked separately because it is a separate stored document.
     */
    val storedSettings: StateFlow<AccessStorageState<McpSettings>> =
        _storedSettings.asStateFlow()

    fun service(id: String): McpService? = state.value.firstOrNull { it.id == id }

    /** The service answering [pathSegment]; disabled services still resolve, callers filter. */
    fun serviceByPathSegment(pathSegment: String): McpService? =
        state.value.firstOrNull { it.pathSegment == pathSegment }

    /**
     * Creates a service with a fresh id, a path segment no other service uses and a new access
     * token. The token is readable through [accessToken] for the "add to client" flow.
     */
    fun addService(name: String, permission: ServicePermission): McpService {
        val service = McpService(
            id = UUID.randomUUID().toString(),
            name = name,
            pathSegment = newPathSegment(),
            permission = permission,
        )
        synchronized(lock) {
            requireWritableServices()
            sealedTokens[service.id] = accessSealer.seal(newToken())
            state.value = state.value + service
            persist()
        }
        return service
    }

    /**
     * Replaces an existing service's editable fields — name, permission, disabled. The id and
     * path segment cannot change: clients already hold the address. Returns false when [service]
     * names no existing id.
     */
    fun updateService(service: McpService): Boolean = synchronized(lock) {
        requireWritableServices()
        val current = state.value
        val existing = current.firstOrNull { it.id == service.id } ?: return false
        val updated = current.map {
            if (it.id == service.id) {
                service.copy(id = existing.id, pathSegment = existing.pathSegment)
            } else {
                it
            }
        }
        if (updated != current) {
            state.value = updated
            persist()
        }
        true
    }

    /** Deletes a service and its token. */
    fun removeService(id: String) {
        synchronized(lock) {
            requireWritableServices()
            if (state.value.none { it.id == id }) return
            sealedTokens.remove(id)
            state.value = state.value.filterNot { it.id == id }
            persist()
        }
    }

    fun setEnabled(enabled: Boolean) = synchronized(lock) {
        requireWritableSettings()
        storage.putString(KEY_SETTINGS, AccessJson.encodeSettings(McpSettings(enabled, settingsState.value.port)).toString())
        settingsState.value = settingsState.value.copy(enabled = enabled)
    }

    fun setPort(port: Int) {
        require(port in 1..65535) { "port out of range" }
        synchronized(lock) {
            requireWritableSettings()
            storage.putString(KEY_SETTINGS, AccessJson.encodeSettings(McpSettings(settingsState.value.enabled, port)).toString())
            settingsState.value = settingsState.value.copy(port = port)
        }
    }

    /** Whether [serviceId] has a token that opens; [AccessTokenStatus.Unreadable] asks for a new one. */
    fun tokenStatus(serviceId: String): AccessTokenStatus {
        val sealed = sealedTokens[serviceId] ?: return AccessTokenStatus.None
        return try {
            accessSealer.openText(sealed)
            AccessTokenStatus.Set
        } catch (e: AccessSecretException) {
            AccessTokenStatus.Unreadable
        }
    }

    /**
     * The service's access token for authentication and the "show" action, or null when none
     * is stored. Throws [AccessSecretException] when the stored token cannot be opened.
     */
    fun accessToken(serviceId: String): String? {
        val sealed = sealedTokens[serviceId] ?: return null
        return accessSealer.openText(sealed)
    }

    /**
     * Replaces the service's token and returns the new plaintext once, for showing to the
     * person; the old token stops working immediately because only the sealed copy is kept.
     * Returns null when [serviceId] names no service.
     */
    fun regenerateToken(serviceId: String): String? = synchronized(lock) {
        requireWritableServices()
        if (state.value.none { it.id == serviceId }) return null
        val token = newToken()
        sealedTokens[serviceId] = accessSealer.seal(token)
        persist()
        token
    }

    /**
     * The "clear and set up again" action for a damaged service list: drops the unreadable
     * stored services and their tokens so writes work again. Does nothing while the stored
     * services read fine.
     */
    fun clearDamagedServices() {
        synchronized(lock) {
            if (_storedServices.value !is AccessStorageState.Damaged) return
            storage.remove(KEY_SERVICES)
            sealedTokens.clear()
            _storedServices.value = AccessStorageState.Loaded(emptyList())
            state.value = emptyList()
        }
    }

    /** The same clear for the damaged MCP switches; only the settings document is dropped. */
    fun clearDamagedSettings() {
        synchronized(lock) {
            if (_storedSettings.value !is AccessStorageState.Damaged) return
            storage.remove(KEY_SETTINGS)
            _storedSettings.value = AccessStorageState.Loaded(McpSettings())
            settingsState.value = McpSettings()
        }
    }

    private fun requireWritableServices() {
        val stored = _storedServices.value
        if (stored is AccessStorageState.Damaged) {
            throw AccessStorageDamagedException("services", stored.reason)
        }
    }

    private fun requireWritableSettings() {
        val stored = _storedSettings.value
        if (stored is AccessStorageState.Damaged) {
            throw AccessStorageDamagedException("settings", stored.reason)
        }
    }

    private fun newToken(): String {
        val bytes = ByteArray(TOKEN_BYTES).also(random::nextBytes)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    /** A path segment no service uses yet; URL-safe so it can sit in the path untouched. */
    private fun newPathSegment(): String {
        while (true) {
            val bytes = ByteArray(PATH_SEGMENT_BYTES).also(random::nextBytes)
            val segment = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
            if (state.value.none { it.pathSegment == segment }) return segment
        }
    }

    private fun persist() {
        val data = JSONArray()
        state.value.forEach { service ->
            val entry = AccessJson.encodeService(service)
            sealedTokens[service.id]?.let {
                entry.put(TOKEN_FIELD, Base64.getEncoder().encodeToString(it))
            }
            data.put(entry)
        }
        storage.putString(KEY_SERVICES, data.toString())
    }

    /**
     * Reads the saved services and their sealed tokens. An absent key is an empty list; a key
     * that holds anything but a JSON array of decodable entries — or an entry whose token is
     * not base64 — is [AccessStorageState.Damaged]. Sealed tokens are only published on a
     * clean read so a damaged document cannot half-populate them.
     */
    private fun readServices(): AccessStorageState<List<McpService>> {
        val raw = storage.getString(KEY_SERVICES) ?: return AccessStorageState.Loaded(emptyList())
        val data = try {
            JSONArray(raw)
        } catch (e: JSONException) {
            return AccessStorageState.Damaged("services is not a JSON array")
        }
        val services = mutableListOf<McpService>()
        val tokens = mutableMapOf<String, ByteArray>()
        for (index in 0 until data.length()) {
            val entry = data.optJSONObject(index)
                ?: return AccessStorageState.Damaged("services[$index] is not an object")
            val service = AccessJson.decodeService(entry)
                ?: return AccessStorageState.Damaged("services[$index] misses id or pathSegment")
            val encoded = entry.optString(TOKEN_FIELD)
            if (encoded.isNotEmpty()) {
                val sealed = try {
                    Base64.getDecoder().decode(encoded)
                } catch (e: IllegalArgumentException) {
                    return AccessStorageState.Damaged("services[$index] token is not base64")
                }
                tokens[service.id] = sealed
            }
            services += service
        }
        sealedTokens.putAll(tokens)
        return AccessStorageState.Loaded(services)
    }

    /** Reads the saved MCP switches; an absent key is the defaults, anything else must be a JSON object. */
    private fun readSettings(): AccessStorageState<McpSettings> {
        val raw = storage.getString(KEY_SETTINGS) ?: return AccessStorageState.Loaded(McpSettings())
        val json = try {
            JSONObject(raw)
        } catch (e: JSONException) {
            return AccessStorageState.Damaged("settings is not a JSON object")
        }
        return AccessStorageState.Loaded(AccessJson.decodeSettings(json))
    }

    private fun loadedServices(stored: AccessStorageState<List<McpService>>): List<McpService> =
        (stored as? AccessStorageState.Loaded)?.value.orEmpty()

    private fun loadedSettings(stored: AccessStorageState<McpSettings>): McpSettings =
        (stored as? AccessStorageState.Loaded)?.value ?: McpSettings()

    companion object {
        /** The preferences file services, settings and sealed tokens persist to. */
        const val PREFERENCES_NAME = "access_mcp"

        internal const val KEY_SERVICES = "services"
        internal const val TOKEN_FIELD = "token"
        private const val KEY_SETTINGS = "settings"
        internal const val TOKEN_ALIAS = "dev.zerotermux.access.mcp-tokens"
        private const val TOKEN_BYTES = 32
        private const val PATH_SEGMENT_BYTES = 16
    }
}
