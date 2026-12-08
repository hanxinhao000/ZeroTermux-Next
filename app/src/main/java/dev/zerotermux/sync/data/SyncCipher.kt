package dev.zerotermux.sync.data

import dev.zerotermux.sync.SyncFailure
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec
import org.json.JSONObject

/**
 * The `keys.ztenc` envelope: the sync passphrase wraps the keys payload in AES-GCM, with the KDF
 * parameters carried in the header so iterations can rise later without stranding old files.
 * PBKDF2-HMAC-SHA256 is the same KDF `SshKeyMaterial` already uses for key passphrases — a JDK
 * built-in, so no new dependency — and the passphrase itself is never stored anywhere.
 *
 * The envelope is plain JSON so `modifiedAt` stays readable without the passphrase; only `data`
 * is ciphertext.
 */
internal object SyncCipher {
    private const val FORMAT = "zerotermux-sync-keys"
    private const val SCHEMA = 1
    private const val KDF = "PBKDF2-HMAC-SHA256"
    private const val ITERATIONS = 210_000
    private const val KEY_BITS = 256
    private const val SALT_BYTES = 16
    private const val IV_BYTES = 12
    private const val TAG_BITS = 128
    private const val MAX_ITERATIONS = 10_000_000

    /** Seals [plain] under [passphrase]; [modifiedAt] rides along in clear for the engine. */
    fun seal(plain: ByteArray, passphrase: String, modifiedAt: Long): ByteArray {
        val salt = ByteArray(SALT_BYTES).also(random::nextBytes)
        val iv = ByteArray(IV_BYTES).also(random::nextBytes)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key(passphrase, salt, ITERATIONS), GCMParameterSpec(TAG_BITS, iv))
        val data = cipher.doFinal(plain)
        return envelope(salt, iv, ITERATIONS, data, modifiedAt)
    }

    /**
     * Opens an envelope written by [seal]. A wrong passphrase and a tampered file fail the same
     * way — GCM cannot tell them apart — so both report [SyncFailure.Passphrase].
     */
    fun open(bytes: ByteArray, passphrase: String): ByteArray {
        val envelope = runCatching { JSONObject(String(bytes, Charsets.UTF_8)) }
            .getOrElse { throw SyncException(SyncFailure.Format, "the keys file is not readable") }
        if (envelope.optString("format") != FORMAT || envelope.optInt("schema") != SCHEMA) {
            throw SyncException(SyncFailure.Format, "unsupported keys file format")
        }
        val kdf = envelope.optString("kdf")
        val iterations = envelope.optInt("iterations")
        if (kdf != KDF || iterations !in 1..MAX_ITERATIONS) {
            throw SyncException(SyncFailure.Format, "unsupported keys file parameters")
        }
        val salt = decode(envelope, "salt") ?: throw SyncException(SyncFailure.Format, "missing salt")
        val iv = decode(envelope, "iv") ?: throw SyncException(SyncFailure.Format, "missing iv")
        val data = decode(envelope, "data") ?: throw SyncException(SyncFailure.Format, "missing data")
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key(passphrase, salt, iterations), GCMParameterSpec(TAG_BITS, iv))
            cipher.doFinal(data)
        } catch (e: Exception) {
            throw SyncException(
                SyncFailure.Passphrase,
                "the sync passphrase is wrong or the keys file was changed",
                e,
            )
        }
    }

    /** The clear `modifiedAt` an envelope carries, without needing the passphrase. */
    fun modifiedAt(bytes: ByteArray): Long? = runCatching {
        JSONObject(String(bytes, Charsets.UTF_8)).optLong("modifiedAt", Long.MIN_VALUE)
            .takeIf { it != Long.MIN_VALUE }
    }.getOrNull()

    private fun envelope(salt: ByteArray, iv: ByteArray, iterations: Int, data: ByteArray, modifiedAt: Long): ByteArray =
        JSONObject()
            .put("format", FORMAT)
            .put("schema", SCHEMA)
            .put("kdf", KDF)
            .put("iterations", iterations)
            .put("salt", Base64.getEncoder().encodeToString(salt))
            .put("iv", Base64.getEncoder().encodeToString(iv))
            .put("modifiedAt", modifiedAt)
            .put("data", Base64.getEncoder().encodeToString(data))
            .toString()
            .toByteArray(Charsets.UTF_8)

    private fun key(passphrase: String, salt: ByteArray, iterations: Int): SecretKeySpec {
        val spec = PBEKeySpec(passphrase.toCharArray(), salt, iterations, KEY_BITS)
        val derived = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        return SecretKeySpec(derived, "AES")
    }

    private fun decode(envelope: JSONObject, name: String): ByteArray? =
        envelope.optString(name).takeIf { it.isNotEmpty() }
            ?.let { runCatching { Base64.getDecoder().decode(it) }.getOrNull() }

    private val random = SecureRandom()
}
