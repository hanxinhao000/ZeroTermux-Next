package io.zerotermux.next.ssh.data

import java.security.Provider
import java.security.Security

/**
 * Android's Conscrypt has no Ed25519 [java.security.KeyFactory], so cbssh's host-key
 * verification falls back to its own key type that no installed Signature engine accepts.
 * This provider registers only `Signature.Ed25519` and `KeyFactory.Ed25519`, backed by the
 * small pure-Java eddsa library, at the front of the provider list so cbssh's lookups land
 * here. It exposes no other algorithm, so every other JCA lookup still uses the platform
 * providers.
 */
internal object Ed25519Provider {
    private const val NAME = "ZeroTermuxEd25519"
    private const val VERSION = 1.0
    private const val DESCRIPTION = "Ed25519 signature and key factory for SSH host keys"

    fun install() {
        if (Security.getProvider(NAME) != null) return
        val provider = object : Provider(NAME, VERSION, DESCRIPTION) {}
        provider["Signature.Ed25519"] = "net.i2p.crypto.eddsa.EdDSAEngine"
        provider["KeyFactory.Ed25519"] = "net.i2p.crypto.eddsa.KeyFactory"
        Security.insertProviderAt(provider, 1)
    }
}
