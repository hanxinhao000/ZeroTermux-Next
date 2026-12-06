package io.zerotermux.next.ssh

import android.net.Uri
import android.util.Base64
import io.zerotermux.next.R
import java.security.MessageDigest

internal enum class SshKeyType(val label: String, val algorithm: String, val securityKey: Boolean) {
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

internal enum class KeyRequest { Generate, Import, SecurityKey }

/**
 * Waits for the person to act on a security key: each call returns once the key is connected or
 * touched. The screens show what to do and move on by themselves when the key responds.
 */
internal class SecurityKeyEvents(
    val connected: suspend () -> Unit,
    val touched: suspend () -> Unit,
)

/** Ways the key screens can add a key. The app layer connects them to the key store. */
internal class SshKeyActions(
    val generate: (name: String, type: SshKeyType, passphrase: Boolean) -> SshKey,
    val import: (Uri) -> SshKey,
    val registerSecurityKey: (name: String, pin: Boolean) -> SshKey,
    val securityKey: SecurityKeyEvents,
)
