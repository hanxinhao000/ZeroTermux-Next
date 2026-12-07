package io.zerotermux.next.ssh

/**
 * A private key ready to sign an SSH user authentication. The key store produces one after any
 * passphrase or PIN step has succeeded; the connection only needs the public blob and a way to
 * sign, so it never handles private key material or knows how the key is stored.
 */
internal interface SshIdentity {
    /** The algorithm name the server sees, such as ssh-ed25519 or rsa-sha2-512. */
    val algorithm: String

    /** The public key in SSH wire format, as in authorized_keys before Base64. */
    val publicKeyBlob: ByteArray

    /** Signs the authentication data and returns the signature in SSH wire format. */
    suspend fun sign(data: ByteArray): ByteArray
}

/**
 * What asking the key store for a signing identity answers: the unlocked identity, a passphrase
 * that does not open the key, a key that is gone, a kind that cannot sign here, or stored key
 * material that cannot be read.
 */
internal sealed interface IdentityResult {
    data class Ready(val identity: SshIdentity) : IdentityResult
    data object WrongPassphrase : IdentityResult
    data object Deleted : IdentityResult
    data object Unsupported : IdentityResult
    data object Unavailable : IdentityResult
}
