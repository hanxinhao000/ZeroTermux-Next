package io.zerotermux.next.ssh.data

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Base64
import androidx.core.content.edit
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.security.SecureRandom
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import io.zerotermux.next.ssh.SshKey
import io.zerotermux.next.ssh.SshKeyOrigin
import io.zerotermux.next.ssh.SshKeyType

internal class SshKeyStore(private val preferences: SharedPreferences, showExamples: Boolean) {
    private val state = MutableStateFlow(readKeys())
    val keys = state.asStateFlow()
    private val random = SecureRandom()

    init {
        setExamples(showExamples)
    }

    /** Example keys cover each kind: a plain key, a passphrase-protected one and a security key with a PIN. */
    fun setExamples(show: Boolean) {
        val own = state.value.filterNot { it.id.startsWith(EXAMPLE_PREFIX) }
        if (!show) {
            state.value = own
            return
        }
        val now = System.currentTimeMillis()
        val examples = listOf(
            key(EXAMPLE_KEY, "pixel-8", SshKeyType.Ed25519, SshKeyOrigin.Generated, false, false, now - 40 * DAY),
            key(EXAMPLE_PROTECTED_KEY, "work-laptop", SshKeyType.Rsa, SshKeyOrigin.Imported, true, false, now - 120 * DAY),
            key(EXAMPLE_SECURITY_KEY, "YubiKey 5C", SshKeyType.Ed25519Sk, SshKeyOrigin.Registered, false, true, now - 9 * DAY),
        )
        state.value = examples + own
    }

    fun find(id: String?): SshKey? = state.value.find { it.id == id }

    fun generate(name: String, type: SshKeyType, passphrase: Boolean): SshKey =
        add(key(UUID.randomUUID().toString(), name, type, SshKeyOrigin.Generated, passphrase, false))

    fun import(name: String, passphrase: Boolean): SshKey =
        add(key(UUID.randomUUID().toString(), name, SshKeyType.Ed25519, SshKeyOrigin.Imported, passphrase, false))

    fun registerSecurityKey(name: String, pin: Boolean): SshKey =
        add(key(UUID.randomUUID().toString(), name, SshKeyType.Ed25519Sk, SshKeyOrigin.Registered, false, pin))

    fun rename(id: String, name: String) = update(state.value.map { if (it.id == id) it.copy(name = name) else it })

    fun delete(id: String) = update(state.value.filterNot { it.id == id })

    private fun add(key: SshKey): SshKey {
        update(state.value + key)
        return key
    }

    private fun update(keys: List<SshKey>) {
        state.value = keys
        val data = JSONArray()
        keys.filterNot { it.id.startsWith(EXAMPLE_PREFIX) }.forEach {
            data.put(
                JSONObject().put("id", it.id).put("name", it.name).put("type", it.type.name)
                    .put("origin", it.origin.name).put("passphrase", it.passphrase).put("pin", it.pin)
                    .put("createdAt", it.createdAt).put("blob", it.blob),
            )
        }
        preferences.edit { putString("keys", data.toString()) }
    }

    private fun readKeys(): List<SshKey> {
        val data = JSONArray(preferences.getString("keys", "[]"))
        return (0 until data.length()).map { index ->
            val entry = data.getJSONObject(index)
            SshKey(
                id = entry.getString("id"),
                name = entry.getString("name"),
                type = SshKeyType.valueOf(entry.getString("type")),
                origin = SshKeyOrigin.valueOf(entry.getString("origin")),
                passphrase = entry.getBoolean("passphrase"),
                pin = entry.getBoolean("pin"),
                createdAt = entry.getLong("createdAt"),
                blob = entry.getString("blob"),
            )
        }
    }

    /** The prototype makes a well-formed public key blob from random bytes; the runtime core generates real keys. */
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
        return SshKey(id, name, type, origin, passphrase, pin, createdAt, Base64.encodeToString(bytes.toByteArray(), Base64.NO_WRAP))
    }

    companion object {
        const val EXAMPLE_PREFIX = "example-"
        const val EXAMPLE_KEY = "${EXAMPLE_PREFIX}key"
        const val EXAMPLE_PROTECTED_KEY = "${EXAMPLE_PREFIX}protected-key"
        const val EXAMPLE_SECURITY_KEY = "${EXAMPLE_PREFIX}security-key"
        private const val DAY = 24 * 60 * 60 * 1000L
    }
}

/** The picked key file's display name, used as the imported key's name. */
internal fun keyFileName(context: Context, uri: Uri): String =
    context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
        if (cursor.moveToFirst()) cursor.getString(0) else null
    } ?: uri.lastPathSegment.orEmpty()
