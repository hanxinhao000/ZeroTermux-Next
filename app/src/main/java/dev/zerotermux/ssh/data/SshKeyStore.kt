package dev.zerotermux.ssh.data

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import com.google.crypto.tink.subtle.Ed25519Sign
import dev.zerotermux.common.documentDisplayName
import dev.zerotermux.ssh.IdentityResult
import dev.zerotermux.ssh.KeyImportResult
import dev.zerotermux.ssh.SshIdentity
import dev.zerotermux.ssh.SshKey
import dev.zerotermux.ssh.SshKeyOrigin
import dev.zerotermux.ssh.SshKeyType
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.connectbot.sshlib.SshKeys
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

internal class SshKeyStore(
    private val storage: KeyValueStorage,
    private val sealer: PrivateKeySealer,
) {
    constructor(preferences: SharedPreferences) : this(
        PreferencesKeyValueStorage(preferences),
        AndroidKeyStoreSealer(),
    )

    /** A store over the app's persisted keys file; building one per use re-reads it. */
    constructor(context: Context) : this(
        context.applicationContext.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE),
    )

    /** Sealed private key material per key id, kept out of [SshKey] so pages never see it. */
    private val sealedKeys = ConcurrentHashMap<String, ByteArray>()
    private val lock = Any()

    private val unreadableFlag = MutableStateFlow(false)
    private val state = MutableStateFlow(readKeys())
    val keys = state.asStateFlow()

    /**
     * True when the stored key JSON could not be decoded — corrupt data, not an empty
     * list. The in-memory keys still work, but writes stop persisting while it is set:
     * saving the loaded list would replace the unreadable data, including sealed private
     * material a skipped entry would silently lose, with whatever happens to be in memory.
     */
    val storedKeysUnreadable: StateFlow<Boolean> = unreadableFlag.asStateFlow()

    fun find(id: String?): SshKey? = state.value.find { it.id == id }

    /**
     * Generates a real ECDSA P-384, Ed25519 or RSA-4096 key pair and stores it sealed.
     * [passphrase], when given, adds the passphrase layer inside the Keystore seal; the key
     * then asks for it on use.
     */
    suspend fun generateKey(name: String, type: SshKeyType, passphrase: String?): SshKey =
        withContext(Dispatchers.Default) {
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
     * keys verify the passphrase here.
     */
    suspend fun identity(keyId: String, passphrase: String?): IdentityResult = withContext(Dispatchers.Default) {
        val key = find(keyId) ?: return@withContext IdentityResult.Deleted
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
            }
        } catch (e: Exception) {
            return@withContext IdentityResult.Unavailable
        }
        unlocked[keyId] = identity
        IdentityResult.Ready(identity)
    }

    /**
     * Runs [block] while holding the key store's write lock so callers can pair a
     * local-state check with a key replacement atomically against concurrent edits.
     */
    fun <T> withWriteLock(block: () -> T): T = synchronized(lock) { block() }

    fun rename(id: String, name: String) {
        synchronized(lock) {
            updateLocked(state.value.map { if (it.id == id) it.copy(name = name) else it })
        }
    }

    fun delete(id: String) {
        synchronized(lock) {
            unlocked.remove(id)
            sealedKeys.remove(id)
            updateLocked(state.value.filterNot { it.id == id })
        }
    }

    /**
     * The sealed-inner private material of [keyId], exported for sync: a key passphrase's
     * protection layer stays inside these bytes, so they remain protected by it. Null when the
     * key is missing or has no stored material.
     */
    suspend fun exportMaterial(keyId: String): ByteArray? = withContext(Dispatchers.Default) {
        val sealed = synchronized(lock) { sealedKeys[keyId] } ?: return@withContext null
        // A sealed blob that will not open is unreadable stored data, not "no material":
        // letting it read as absent would drop the key from the next sync export.
        sealer.open(sealed)
    }

    /**
     * Replaces every locally held key with the synced [entries] — key metadata plus its
     * sealed-inner material — keeping the ids so SSH hosts keep resolving them.
     */
    suspend fun replaceSyncedKeys(entries: List<Pair<SshKey, ByteArray>>) =
        withContext(Dispatchers.Default) {
            val sealedEntries = entries.map { (key, material) -> key to sealer.seal(material) }
            synchronized(lock) {
                val keepIds = sealedEntries.mapTo(HashSet()) { it.first.id }
                sealedKeys.keys.toList().forEach { id ->
                    if (id !in keepIds) {
                        sealedKeys.remove(id)
                        unlocked.remove(id)
                    }
                }
                sealedEntries.forEach { (key, sealed) ->
                    unlocked.remove(key.id)
                    sealedKeys[key.id] = sealed
                }
                updateLocked(sealedEntries.map { it.first }.distinctBy { it.id })
            }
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
            createdAt = System.currentTimeMillis(),
            blob = Base64.getEncoder().encodeToString(publicBlob),
        )
        val sealed = sealer.seal(inner)
        synchronized(lock) {
            sealedKeys[id] = sealed
            updateLocked(state.value + key)
        }
        return key
    }

    private fun updateLocked(keys: List<SshKey>) {
        state.value = keys
        val data = JSONArray()
        keys.forEach { key ->
            val entry = JSONObject()
                .put("id", key.id).put("name", key.name).put("type", key.type.name)
                .put("origin", key.origin.name).put("passphrase", key.passphrase)
                .put("createdAt", key.createdAt).put("blob", key.blob)
            sealedKeys[key.id]?.let { entry.put(SEALED_FIELD, Base64.getEncoder().encodeToString(it)) }
            data.put(entry)
        }
        if (!unreadableFlag.value) {
            storage.putString(PREFS_KEY, data.toString())
        }
    }

    /**
     * Every entry must read: a skipped entry would be deleted by the next persisted write,
     * taking its sealed private material with it. One unreadable entry therefore marks the
     * whole store unreadable — reported through [storedKeysUnreadable], never answered
     * with a partial list.
     */
    private fun readKeys(): List<SshKey> {
        val stored = storage.getString(PREFS_KEY) ?: return emptyList()
        val data = try {
            JSONArray(stored)
        } catch (e: JSONException) {
            unreadableFlag.value = true
            return emptyList()
        }
        val keys = mutableListOf<SshKey>()
        for (index in 0 until data.length()) {
            val entry = data.optJSONObject(index) ?: return unreadable()
            val id = entry.optString("id").ifBlank { return unreadable() }
            val type = try {
                SshKeyType.valueOf(entry.optString("type"))
            } catch (e: IllegalArgumentException) {
                return unreadable()
            }
            val origin = try {
                SshKeyOrigin.valueOf(entry.optString("origin"))
            } catch (e: IllegalArgumentException) {
                SshKeyOrigin.Generated
            }
            entry.optString(SEALED_FIELD).takeIf { it.isNotEmpty() }?.let { encoded ->
                val material = try {
                    Base64.getMimeDecoder().decode(encoded)
                } catch (e: IllegalArgumentException) {
                    return unreadable()
                }
                sealedKeys[id] = material
            }
            keys += SshKey(
                id = id,
                name = entry.optString("name"),
                type = type,
                origin = origin,
                passphrase = entry.optBoolean("passphrase"),
                createdAt = entry.optLong("createdAt"),
                blob = entry.optString("blob"),
            )
        }
        return keys
    }

    private fun unreadable(): List<SshKey> {
        unreadableFlag.value = true
        return emptyList()
    }

    companion object {
        /** The preferences file the key list persists to. */
        const val PREFERENCES_NAME = "ssh_keys"

        /** Internal so the full data package can find the sealed key material. */
        internal const val PREFS_KEY = "keys"
        internal const val SEALED_FIELD = "sealed"

        @Volatile
        private var instance: SshKeyStore? = null

        /**
         * The process-wide store over the app's keys file. The view model's key actions,
         * the SSH backend and the sync engine share it: [sealedKeys] lives in memory, so
         * a second instance over the same file would lose the sealed material a synced
         * key import just wrote.
         */
        fun shared(context: Context): SshKeyStore =
            instance ?: synchronized(this) {
                instance ?: SshKeyStore(context.applicationContext).also { instance = it }
            }

        /**
         * Signing identities unlocked by [SshKeyStore.identity], shared by every store over
         * the same keys file: the app layer may hold a second store for one-shot reads, and
         * a passphrase the person entered on the device must serve it too. Entries drop
         * with their keys, as before.
         */
        private val unlocked = ConcurrentHashMap<String, SshIdentity>()
    }
}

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
    return store.importKey(documentDisplayName(context, uri).ifBlank { "imported-key" }, bytes, passphrase)
}
