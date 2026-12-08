package dev.zerotermux.ssh

import android.net.Uri
import android.util.Base64
import dev.zerotermux.R
import java.security.MessageDigest

internal enum class SshKeyType(val label: String, val algorithm: String, val securityKey: Boolean) {
    EcdsaP384("ECDSA P-384", "ecdsa-sha2-nistp384", false),
    Ed25519("Ed25519", "ssh-ed25519", false),
    Rsa("RSA 4096", "ssh-rsa", false),
    Ed25519Sk("Ed25519-SK", "sk-ssh-ed25519@openssh.com", true),
}

internal enum class SshKeyOrigin(val label: Int) {
    Generated(R.string.ssh_key_generated),
    Imported(R.string.ssh_key_imported),
    Registered(R.string.ssh_key_registered),
}

/**
 * A key the app keeps for SSH and SFTP. The private part never leaves the app; people see the
 * public key and its fingerprint, which is what a server's authorized_keys needs.
 * [passphrase]: the private key is encrypted and asks for it on use. [pin]: the security key asks for its PIN.
 */
internal data class SshKey(
    val id: String,
    val name: String,
    val type: SshKeyType,
    val origin: SshKeyOrigin,
    val passphrase: Boolean,
    val pin: Boolean,
    val createdAt: Long,
    val blob: String,
) {
    val publicKey: String get() = "${type.algorithm} $blob $name"
    val fingerprint: String
        get() = "SHA256:" + Base64.encodeToString(
            MessageDigest.getInstance("SHA-256").digest(Base64.decode(blob, Base64.NO_WRAP)),
            Base64.NO_WRAP or Base64.NO_PADDING,
        )
}

/**
 * What importing a private key file answers: the stored key, a passphrase problem on an
 * encrypted file, a key type the store cannot represent, an ECDSA curve it does not sign
 * with, or bytes that are not a private key.
 */
internal sealed interface KeyImportResult {
    data class Imported(val key: SshKey) : KeyImportResult
    data object WrongPassphrase : KeyImportResult
    data object Unsupported : KeyImportResult
    data object UnsupportedCurve : KeyImportResult
    data object Unreadable : KeyImportResult
}

internal enum class KeyRequest { Generate, Import, SecurityKey }

/**
 * The ways the add-key menu offers. Registering a security key has no real implementation —
 * it fabricates the key a token would return — so it exists only while example data is on,
 * the same boundary the example keys themselves follow.
 */
internal fun offeredKeyRequests(showExamples: Boolean): List<KeyRequest> =
    KeyRequest.entries.filter { it != KeyRequest.SecurityKey || showExamples }

/**
 * What signing in with a key asks of the person and the security key: waits until the key is
 * connected or touched, and checks the passphrase or PIN that was typed.
 */
internal interface SshAuthenticator {
    /** Reaches the host and returns the host key it presents. */
    suspend fun hostKey(host: SshHost): HostKey
    /** The keyboard-interactive questions the host asks after sign-in, or null when it asks none. */
    suspend fun questions(host: SshHost): HostQuestions?
    suspend fun checkAnswers(host: SshHost, answers: List<String>): Boolean
    /** Returns once the security key answers that it is connected. */
    suspend fun keyConnected()
    /** Returns once the person has touched the security key. */
    suspend fun keyTouched()
    suspend fun checkPassphrase(key: SshKey, passphrase: String): Boolean
    suspend fun checkPin(key: SshKey, pin: String): Boolean
}

/**
 * Ways the key screens can add a key. The app layer connects them to the key store: [generate]
 * and [import] are suspending because real key generation and decoding take time, and [import]
 * reports a [KeyImportResult] so the screen can ask for a passphrase again or explain a failure.
 */
internal class SshKeyActions(
    val generate: suspend (name: String, type: SshKeyType, passphrase: String?) -> SshKey,
    val import: suspend (uri: Uri, passphrase: String?) -> KeyImportResult,
    val registerSecurityKey: (name: String, pin: Boolean) -> SshKey,
    val authenticator: SshAuthenticator,
)
