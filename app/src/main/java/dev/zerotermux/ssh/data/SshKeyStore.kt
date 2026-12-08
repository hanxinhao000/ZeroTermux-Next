package dev.zerotermux.ssh.data

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.provider.OpenableColumns
import com.google.crypto.tink.subtle.Ed25519Sign
import dev.zerotermux.ssh.IdentityResult
import dev.zerotermux.ssh.KeyImportResult
import dev.zerotermux.ssh.SshIdentity
import dev.zerotermux.ssh.SshKey
import dev.zerotermux.ssh.SshKeyOrigin
import dev.zerotermux.ssh.SshKeyType
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.connectbot.sshlib.SshKeys
import org.json.JSONArray
import org.json.JSONObject

internal class SshKeyStore(
    private val storage: KeyValueStorage,
    private val sealer: PrivateKeySealer,
    showExamples: Boolean,
) {
    constructor(preferences: SharedPreferences, showExamples: Boolean) : this(
        PreferencesKeyValueStorage(preferences),
        AndroidKeyStoreSealer(),
        showExamples,
    )

    /** Sealed private key material per key id, kept out of [SshKey] so pages never see it. */
    private val sealedKeys = ConcurrentHashMap<String, ByteArray>()

    /** Signing identities unlocked by [identity], dropped together with their keys. */
    private val unlocked = ConcurrentHashMap<String, SshIdentity>()

    private val state = MutableStateFlow(readKeys())
    val keys = state.asStateFlow()
    private val random = SecureRandom()
    /** Whether example data is on; only then may the mock's security-key registration run. */
    private var examplesOn = false

    init {
        setExamples(showExamples)
    }

    /** Example keys cover each kind: a plain key, a passphrase-protected one and a security key with a PIN. */
    fun setExamples(show: Boolean) {
        examplesOn = show
        val own = state.value.filterNot { it.id.startsWith(EXAMPLE_PREFIX) }
        if (!show) {
            state.value = own
            return
        }
        val now = System.currentTimeMillis()
        val examples = listOf(
            key(EXAMPLE_KEY, "pixel-8", SshKeyType.EcdsaP384, SshKeyOrigin.Generated, false, false, now - 40 * DAY),
            key(EXAMPLE_PROTECTED_KEY, "work-laptop", SshKeyType.Rsa, SshKeyOrigin.Imported, true, false, now - 120 * DAY),
            key(EXAMPLE_SECURITY_KEY, "YubiKey 5C", SshKeyType.Ed25519Sk, SshKeyOrigin.Registered, false, true, now - 9 * DAY),
        )
        state.value = examples + own
    }

    fun find(id: String?): SshKey? = state.value.find { it.id == id }

    /**
     * The mock's stand-in for registering a security key: there is no real token to ask, so it
     * fabricates the public half and adds an `example-` key — never persisted and dropped when
     * the switch goes off, like every other piece of example data. Only the mock's flows can
     * use it, so it refuses to run while example data is off.
     */
    fun registerSecurityKey(name: String, pin: Boolean): SshKey {
        require(examplesOn) { "security key registration is a mock feature" }
        return add(key(
            "${EXAMPLE_PREFIX}registered-${UUID.randomUUID()}",
            name, SshKeyType.Ed25519Sk, SshKeyOrigin.Registered, false, pin,
        ))
    }

    /**
     * Generates a real ECDSA P-384, Ed25519 or RSA-4096 key pair and stores it sealed.
     * [passphrase], when given, adds the passphrase layer inside the Keystore seal; the key
     * then asks for it on use.
     */
    suspend fun generateKey(name: String, type: SshKeyType, passphrase: String?): SshKey =
        withContext(Dispatchers.Default) {
            require(type != SshKeyType.Ed25519Sk) { "a security key is registered on its token, not generated" }
            val material = SshKeyMaterial.generate(type)
            storeKey(name, type, SshKeyOrigin.Generated, passphrase, material.privatePayload, material.publicBlob)
        }

    /**
     * Imports an OpenSSH or PEM private key (PKCS#1, SEC1 or PKCS#8, encrypted or not) from the
     * picked file's bytes. A wrong or missing passphrase on an encrypted key answers
     * [KeyImportResult.WrongPassphrase]; key types the store cannot represent — among them
     * ECDSA curves other than P-384 — answer [KeyImportResult.Unsupported].
     */
    suspend fun importKey(name: String, content: ByteArray, passphrase: String?): KeyImportResult =
        withContext(Dispatchers.Default) {
            val keyPair = try {
                SshKeys.decodePemPrivateKey(
                    content.toString(Charsets.UTF_8),
                    passphrase?.takeIf { it.isNotEmpty() },
                )
            } catch (e: Exception) {
                return@withContext if (SshKeyMaterial.isEncryptedKey(content)) {
                    KeyImportResult.WrongPassphrase
                } else {
                    KeyImportResult.Unreadable
                }
            }
            val type = when (keyPair.public.algorithm) {
                "RSA" -> SshKeyType.Rsa
                "Ed25519", "EdDSA" -> SshKeyType.Ed25519
                "EC", "ECDSA" -> SshKeyMaterial.ecdsaKeyType(keyPair.public)
                    ?: return@withContext KeyImportResult.UnsupportedCurve
                else -> return@withContext KeyImportResult.Unsupported
            }
            val payload = try {
                SshKeyMaterial.privatePayload(keyPair, type)
            } catch (e: Exception) {
                return@withContext KeyImportResult.Unreadable
            }
            val blob = try {
                SshKeyMaterial.publicBlob(keyPair)
            } catch (e: Exception) {
                return@withContext KeyImportResult.Unreadable
            }
            KeyImportResult.Imported(
                storeKey(name, type, SshKeyOrigin.Imported, passphrase, payload, blob),
            )
        }

    /**
     * The signing identity for [keyId], unlocking the stored key once and caching it. Passphrase
     * keys verify the passphrase here; security keys and keys without private material cannot sign.
     */
    suspend fun identity(keyId: String, passphrase: String?): IdentityResult = withContext(Dispatchers.Default) {
        val key = find(keyId) ?: return@withContext IdentityResult.Deleted
        if (key.type.securityKey) return@withContext IdentityResult.Unsupported
        unlocked[keyId]?.let { return@withContext IdentityResult.Ready(it) }
        val sealed = sealedKeys[keyId] ?: return@withContext IdentityResult.Unavailable
        val payload = try {
            SshKeyMaterial.unprotectPayload(
                sealer.open(sealed),
                passphrase?.takeIf { it.isNotEmpty() },
                key.passphrase,
            )
        } catch (e: WrongPassphraseException) {
            return@withContext IdentityResult.WrongPassphrase
        } catch (e: Exception) {
            return@withContext IdentityResult.Unavailable
        }
        val publicBlob = try {
            Base64.getMimeDecoder().decode(key.blob)
        } catch (e: Exception) {
            return@withContext IdentityResult.Unavailable
        }
        val identity = try {
            when (key.type) {
                SshKeyType.EcdsaP384 -> EcdsaIdentity(SshKeyMaterial.ecdsaPrivateKey(payload), publicBlob)
                SshKeyType.Ed25519 -> {
                    require(payload.size == Ed25519Sign.SECRET_KEY_LEN) { "bad Ed25519 seed" }
                    Ed25519Identity(payload.copyOf(), publicBlob)
                }
                SshKeyType.Rsa -> RsaIdentity(SshKeyMaterial.rsaKeyPair(payload, publicBlob), publicBlob)
                SshKeyType.Ed25519Sk -> return@withContext IdentityResult.Unsupported
            }
        } catch (e: Exception) {
            return@withContext IdentityResult.Unavailable
        }
        unlocked[keyId] = identity
        IdentityResult.Ready(identity)
    }

    fun rename(id: String, name: String) = update(state.value.map { if (it.id == id) it.copy(name = name) else it })

    fun delete(id: String) {
        unlocked.remove(id)
        sealedKeys.remove(id)
        update(state.value.filterNot { it.id == id })
    }

    /**
     * The sealed-inner private material of [keyId], exported for sync: a key passphrase's
     * protection layer stays inside these bytes, so they remain protected by it. Null when the
     * key is missing or has no stored material, as with security keys whose key half lives on
     * the token.
     */
    suspend fun exportMaterial(keyId: String): ByteArray? = withContext(Dispatchers.Default) {
        val sealed = sealedKeys[keyId] ?: return@withContext null
        runCatching { sealer.open(sealed) }.getOrNull()
    }

    /**
     * Replaces every locally held software key with the synced [entries] — key metadata plus
     * its sealed-inner material — keeping the ids so SSH hosts keep resolving them. Security
     * keys stay: their material never leaves the token, so they cannot come from a sync file.
     */
    suspend fun replaceSyncedKeys(entries: List<Pair<SshKey, ByteArray>>) =
        withContext(Dispatchers.Default) {
            val keep = state.value.filter { it.type.securityKey }
            val keepIds = keep.mapTo(HashSet()) { it.id }
            sealedKeys.keys.toList().forEach { id ->
                if (id !in keepIds) {
                    sealedKeys.remove(id)
                    unlocked.remove(id)
                }
            }
            entries.filter { !it.first.type.securityKey }.forEach { (key, material) ->
                unlocked.remove(key.id)
                sealedKeys[key.id] = sealer.seal(material)
            }
            update((keep + entries.map { it.first }.filter { !it.type.securityKey }).distinctBy { it.id })
        }

    private fun storeKey(
        name: String,
        type: SshKeyType,
        origin: SshKeyOrigin,
        passphrase: String?,
        privatePayload: ByteArray,
        publicBlob: ByteArray,
    ): SshKey {
        val protection = passphrase?.takeIf { it.isNotEmpty() }
        val inner = protection?.let { SshKeyMaterial.protectPayload(privatePayload, it) } ?: privatePayload
        val id = UUID.randomUUID().toString()
        val key = SshKey(
            id = id,
            name = name,
            type = type,
            origin = origin,
            passphrase = protection != null,
            pin = false,
            createdAt = System.currentTimeMillis(),
            blob = Base64.getEncoder().encodeToString(publicBlob),
        )
        sealedKeys[id] = sealer.seal(inner)
        add(key)
        return key
    }

    private fun add(key: SshKey): SshKey {
        update(state.value + key)
        return key
    }

    private fun update(keys: List<SshKey>) {
        state.value = keys
        val data = JSONArray()
        keys.filterNot { it.id.startsWith(EXAMPLE_PREFIX) }.forEach { key ->
            val entry = JSONObject()
                .put("id", key.id).put("name", key.name).put("type", key.type.name)
                .put("origin", key.origin.name).put("passphrase", key.passphrase).put("pin", key.pin)
                .put("createdAt", key.createdAt).put("blob", key.blob)
            sealedKeys[key.id]?.let { entry.put("sealed", Base64.getEncoder().encodeToString(it)) }
            data.put(entry)
        }
        storage.putString(PREFS_KEY, data.toString())
    }

    private fun readKeys(): List<SshKey> {
        val data = runCatching { JSONArray(storage.getString(PREFS_KEY).orEmpty()) }.getOrNull()
            ?: return emptyList()
        return (0 until data.length()).mapNotNull { index ->
            val entry = data.optJSONObject(index) ?: return@mapNotNull null
            val id = entry.optString("id").ifBlank { return@mapNotNull null }
            val type = runCatching { SshKeyType.valueOf(entry.optString("type")) }.getOrNull()
                ?: return@mapNotNull null
            val origin = runCatching { SshKeyOrigin.valueOf(entry.optString("origin")) }
                .getOrDefault(SshKeyOrigin.Generated)
            entry.optString("sealed").takeIf { it.isNotEmpty() }?.let { encoded ->
                runCatching { sealedKeys[id] = Base64.getMimeDecoder().decode(encoded) }
            }
            SshKey(
                id = id,
                name = entry.optString("name"),
                type = type,
                origin = origin,
                passphrase = entry.optBoolean("passphrase"),
                pin = entry.optBoolean("pin"),
                createdAt = entry.optLong("createdAt"),
                blob = entry.optString("blob"),
            )
        }
    }

    /**
     * The prototype's placeholder keys: only security keys and the example entries still need a
     * fabricated public blob, because a real security key's public half lives on its token and
     * examples are never persisted or used to sign.
     */
    private fun key(
        id: String,
        name: String,
        type: SshKeyType,
        origin: SshKeyOrigin,
        passphrase: Boolean,
        pin: Boolean,
        createdAt: Long = System.currentTimeMillis(),
    ): SshKey {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            fun field(value: ByteArray) {
                out.writeInt(value.size)
                out.write(value)
            }
            field(type.algorithm.toByteArray())
            when (type) {
                SshKeyType.EcdsaP384 -> {
                    field("nistp384".toByteArray())
                    // 0x04 plus the two 48-byte coordinates of an uncompressed P-384 point.
                    field(byteArrayOf(4) + ByteArray(96).also(random::nextBytes))
                }
                SshKeyType.Ed25519 -> field(ByteArray(32).also(random::nextBytes))
                SshKeyType.Rsa -> {
                    field(byteArrayOf(1, 0, 1))
                    field(byteArrayOf(0) + ByteArray(512).also(random::nextBytes))
                }
                SshKeyType.Ed25519Sk -> {
                    field(ByteArray(32).also(random::nextBytes))
                    field("ssh:".toByteArray())
                }
            }
        }
        return SshKey(id, name, type, origin, passphrase, pin, createdAt, Base64.getEncoder().encodeToString(bytes.toByteArray()))
    }

    companion object {
        const val EXAMPLE_PREFIX = "example-"
        const val EXAMPLE_KEY = "${EXAMPLE_PREFIX}key"
        const val EXAMPLE_PROTECTED_KEY = "${EXAMPLE_PREFIX}protected-key"
        const val EXAMPLE_SECURITY_KEY = "${EXAMPLE_PREFIX}security-key"
        private const val PREFS_KEY = "keys"
        private const val DAY = 24 * 60 * 60 * 1000L
    }
}

/** The picked key file's display name, used as the imported key's name. */
internal fun keyFileName(context: Context, uri: Uri): String =
    context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
        if (cursor.moveToFirst()) cursor.getString(0) else null
    } ?: uri.lastPathSegment.orEmpty()

/** Reads the picked key file and hands its bytes to the key store under the file's name. */
internal suspend fun importSshKey(
    context: Context,
    store: SshKeyStore,
    uri: Uri,
    passphrase: String?,
): KeyImportResult {
    val bytes = withContext(Dispatchers.IO) {
        context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
    } ?: return KeyImportResult.Unreadable
    return store.importKey(keyFileName(context, uri).ifBlank { "imported-key" }, bytes, passphrase)
}
