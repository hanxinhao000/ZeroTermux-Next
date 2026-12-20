package dev.zerotermux.access.data

import android.content.SharedPreferences
import dev.zerotermux.access.AccessStorageDamagedException
import dev.zerotermux.access.AccessStorageState
import dev.zerotermux.access.CertificateMetadata
import dev.zerotermux.access.CertificateSource
import dev.zerotermux.access.PairedBrowser
import dev.zerotermux.access.RemoteAccessConfig
import dev.zerotermux.access.RemoteCertificate
import dev.zerotermux.access.ServicePermission
import dev.zerotermux.ssh.data.AndroidKeyStoreSealer
import dev.zerotermux.ssh.data.KeyValueStorage
import dev.zerotermux.ssh.data.PreferencesKeyValueStorage
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONException
import org.json.JSONObject

/**
 * The single remote access entry's configuration, persisted as one JSON document. The
 * certificate's private key — generated or imported alike — is sealed with the Android
 * Keystore like SSH private-key material and embedded in the document under the
 * certificate's "key" field. Generated keys are software keypairs sealed at rest: the
 * platform TLS stack cannot sign handshakes with non-exportable Keystore keys, so a
 * Keystore-held signing key would leave the listener unable to serve TLS at all.
 *
 * [storedConfig] reports what the saved document decoded to. While it is
 * [AccessStorageState.Damaged] the stored bytes are kept untouched — every write throws
 * [AccessStorageDamagedException] instead of overwriting them — until [clearDamagedConfig]
 * drops them and the configuration starts over.
 */
internal class RemoteAccessStore(
    private val storage: KeyValueStorage,
    private val accessSealer: AccessSealer,
) {
    constructor(preferences: SharedPreferences) : this(
        PreferencesKeyValueStorage(preferences),
        AccessSealer(AndroidKeyStoreSealer(KEY_ALIAS)),
    )

    /** Sealed private key bytes of the configured certificate; null before either source provides one. */
    private var sealedKey: ByteArray? = null

    private val _storedConfig = MutableStateFlow(readConfig())
    private val state = MutableStateFlow(loadedConfig(_storedConfig.value))
    private val lock = Any()

    /** The saved remote access configuration. */
    val config: StateFlow<RemoteAccessConfig> = state.asStateFlow()

    /**
     * What the saved configuration decoded to: [AccessStorageState.Loaded] with the stored
     * config, or [AccessStorageState.Damaged] when the stored JSON cannot be read. While
     * damaged, [config] shows the defaults and writes are refused.
     */
    val storedConfig: StateFlow<AccessStorageState<RemoteAccessConfig>> =
        _storedConfig.asStateFlow()

    fun setEnabled(enabled: Boolean) = update { it.copy(enabled = enabled) }

    fun setPort(port: Int) {
        require(port in 1..65535) { "port out of range" }
        update { it.copy(port = port) }
    }

    fun setPermission(permission: ServicePermission) = update { it.copy(permission = permission) }

    /**
     * Picks the certificate source. Switching sources discards the current certificate and its
     * key: a generated key cannot serve an uploaded certificate's slot and vice versa, so the
     * person imports or generates again under the new source.
     */
    fun setCertificateSource(source: CertificateSource) {
        if (source == state.value.certificateSource) return
        synchronized(lock) {
            requireWritable()
            sealedKey = null
            update { it.copy(certificateSource = source, certificate = null) }
        }
    }

    /**
     * Records a self-signed certificate generated on the device, with its metadata, the
     * certificate itself base64-encoded and its PKCS#8 private key sealed exactly like an
     * imported one — see the class doc for why the generated key is not a Keystore key.
     * A Keystore failure throws [AccessSecretException] and changes nothing.
     */
    fun setGeneratedCertificate(metadata: CertificateMetadata, data: String, privateKey: ByteArray) {
        synchronized(lock) {
            requireWritable()
            val sealed = accessSealer.seal(privateKey)
            sealedKey = sealed
            update {
                it.copy(
                    certificateSource = CertificateSource.Generated,
                    certificate = RemoteCertificate.Generated(metadata, data),
                )
            }
        }
    }

    /**
     * Records an imported certificate and seals its private key. [data] is the certificate
     * base64-encoded; [privateKey] is the PEM/DER bytes as picked, sealed before anything is
     * stored — a Keystore failure throws [AccessSecretException] and changes nothing.
     */
    fun importCertificate(metadata: CertificateMetadata, data: String, privateKey: ByteArray) {
        synchronized(lock) {
            requireWritable()
            val sealed = accessSealer.seal(privateKey)
            sealedKey = sealed
            update {
                it.copy(
                    certificateSource = CertificateSource.Uploaded,
                    certificate = RemoteCertificate.Uploaded(metadata, data),
                )
            }
        }
    }

    /** Drops the certificate and its key; the source choice stays. */
    fun clearCertificate() {
        synchronized(lock) {
            requireWritable()
            sealedKey = null
            update { it.copy(certificate = null) }
        }
    }

    /**
     * The configured certificate's private key, or null when there is none. Throws
     * [AccessSecretException] when the stored key cannot be opened.
     */
    fun privateKey(): ByteArray? = synchronized(lock) {
        sealedKey?.let { accessSealer.openBytes(it) }
    }

    /**
     * Registers a browser that just completed pairing. [credential] is the credential the
     * pairing issued; only its SHA-256 digest is kept, so the store cannot impersonate the
     * browser and a leaked store reveals nothing usable.
     */
    fun addPairedBrowser(displayName: String, credential: String): PairedBrowser {
        val browser = PairedBrowser(
            id = UUID.randomUUID().toString(),
            displayName = displayName,
            pairedAt = System.currentTimeMillis(),
            credentialDigest = credentialDigest(credential),
        )
        update { it.copy(pairedBrowsers = it.pairedBrowsers + browser) }
        return browser
    }

    /** The paired browser holding [credential], for request authentication; null when unknown. */
    fun pairedBrowserForCredential(credential: String): PairedBrowser? {
        val digest = credentialDigest(credential)
        return state.value.pairedBrowsers.firstOrNull { it.credentialDigest == digest }
    }

    /** Stamps the browser's last authenticated access; unknown ids change nothing. */
    fun recordBrowserAccess(id: String, at: Long = System.currentTimeMillis()) {
        update { config ->
            config.copy(
                pairedBrowsers = config.pairedBrowsers.map {
                    if (it.id == id) it.copy(lastAccessAt = at) else it
                },
            )
        }
    }

    fun removePairedBrowser(id: String) {
        update { it.copy(pairedBrowsers = it.pairedBrowsers.filterNot { browser -> browser.id == id }) }
    }

    fun clearPairedBrowsers() = update { it.copy(pairedBrowsers = emptyList()) }

    /**
     * The "clear and set up again" action for a damaged store: drops the unreadable stored
     * configuration so writes work again. Does nothing while the stored config reads fine.
     */
    fun clearDamagedConfig() {
        synchronized(lock) {
            if (_storedConfig.value !is AccessStorageState.Damaged) return
            storage.remove(KEY_CONFIG)
            sealedKey = null
            _storedConfig.value = AccessStorageState.Loaded(RemoteAccessConfig())
            state.value = RemoteAccessConfig()
        }
    }

    private fun requireWritable() {
        val stored = _storedConfig.value
        if (stored is AccessStorageState.Damaged) {
            throw AccessStorageDamagedException("config", stored.reason)
        }
    }

    private fun update(change: (RemoteAccessConfig) -> RemoteAccessConfig) {
        synchronized(lock) {
            requireWritable()
            val updated = change(state.value)
            if (updated != state.value) {
                state.value = updated
                persist()
            }
        }
    }

    private fun persist() {
        val json = AccessJson.encodeRemoteAccess(state.value)
        sealedKey?.let { key ->
            (json.opt(CERTIFICATE_FIELD) as? JSONObject)
                ?.put(CERTIFICATE_KEY_FIELD, Base64.getEncoder().encodeToString(key))
        }
        storage.putString(KEY_CONFIG, json.toString())
    }

    /**
     * Reads the saved configuration. An absent key is the defaults; a key that holds anything
     * but a decodable JSON object — including a certificate or browser entry that cannot be
     * read, or a sealed key that is not base64 — is [AccessStorageState.Damaged]. The sealed
     * key is only published on a clean read.
     */
    private fun readConfig(): AccessStorageState<RemoteAccessConfig> {
        val raw = storage.getString(KEY_CONFIG)
            ?: return AccessStorageState.Loaded(RemoteAccessConfig())
        val json = try {
            JSONObject(raw)
        } catch (e: JSONException) {
            return AccessStorageState.Damaged("config is not a JSON object")
        }
        val config = try {
            AccessJson.decodeRemoteAccess(json)
        } catch (e: JSONException) {
            return AccessStorageState.Damaged("config: ${e.message ?: "undecodable entry"}")
        }
        (json.opt(CERTIFICATE_FIELD) as? JSONObject)
            ?.optString(CERTIFICATE_KEY_FIELD)
            ?.takeIf { it.isNotEmpty() }
            ?.let { encoded ->
                val sealed = try {
                    Base64.getDecoder().decode(encoded)
                } catch (e: IllegalArgumentException) {
                    return AccessStorageState.Damaged("certificate key is not base64")
                }
                sealedKey = sealed
            }
        return AccessStorageState.Loaded(config)
    }

    private fun loadedConfig(stored: AccessStorageState<RemoteAccessConfig>): RemoteAccessConfig =
        (stored as? AccessStorageState.Loaded)?.value ?: RemoteAccessConfig()

    private fun credentialDigest(credential: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(credential.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    companion object {
        /** The preferences file the remote access configuration persists to. */
        const val PREFERENCES_NAME = "access_remote"

        internal const val KEY_CONFIG = "config"
        internal const val CERTIFICATE_FIELD = "certificate"
        internal const val CERTIFICATE_KEY_FIELD = "key"
        internal const val KEY_ALIAS = "dev.zerotermux.access.remote-key"
    }
}
