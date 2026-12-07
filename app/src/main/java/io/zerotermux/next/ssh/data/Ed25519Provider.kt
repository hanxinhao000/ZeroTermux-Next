package io.zerotermux.next.ssh.data

import com.google.crypto.tink.subtle.Ed25519Verify
import java.io.ByteArrayOutputStream
import java.security.GeneralSecurityException
import java.security.InvalidKeyException
import java.security.Key
import java.security.KeyFactorySpi
import java.security.PrivateKey
import java.security.Provider
import java.security.PublicKey
import java.security.Security
import java.security.SignatureException
import java.security.SignatureSpi
import java.security.spec.InvalidKeySpecException
import java.security.spec.KeySpec
import java.security.spec.X509EncodedKeySpec

/**
 * Android's Conscrypt has no Ed25519 [java.security.KeyFactory] or [java.security.Signature],
 * and cbssh verifies ssh-ed25519 host keys through exactly those two lookups: a KeyFactory
 * fed an X.509 key and a Signature in verify mode. This provider answers both with Tink's
 * Ed25519 verifier, which the key store already ships. It is inserted first so the lookups
 * land here, and registers nothing else, so every other algorithm still comes from the
 * platform. Signing is not offered: client keys sign through [io.zerotermux.next.ssh.SshIdentity].
 */
internal object Ed25519Provider {
    private const val NAME = "ZeroTermuxEd25519"
    private const val VERSION = 1.0
    private const val DESCRIPTION = "Ed25519 host key verification backed by Tink"

    fun install() {
        if (Security.getProvider(NAME) != null) return
        val provider = object : Provider(NAME, VERSION, DESCRIPTION) {}
        provider["Signature.Ed25519"] = Ed25519VerifySignature::class.java.name
        provider["KeyFactory.Ed25519"] = Ed25519PublicKeyFactory::class.java.name
        Security.insertProviderAt(provider, 1)
    }
}

/** SubjectPublicKeyInfo header for an Ed25519 key (RFC 8410); the raw 32-byte key follows. */
private val X509_PREFIX = byteArrayOf(
    0x30, 0x2a, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65, 0x70, 0x03, 0x21, 0x00,
)
private const val RAW_KEY_BYTES = 32

private class Ed25519PublicKey(val raw: ByteArray) : PublicKey {
    override fun getAlgorithm() = "Ed25519"
    override fun getFormat() = "X.509"
    override fun getEncoded(): ByteArray = X509_PREFIX + raw
}

/** The raw key inside an X.509 Ed25519 encoding, or null for anything else. */
private fun rawKey(encoded: ByteArray?): ByteArray? =
    encoded?.takeIf {
        it.size == X509_PREFIX.size + RAW_KEY_BYTES &&
            it.copyOfRange(0, X509_PREFIX.size).contentEquals(X509_PREFIX)
    }?.copyOfRange(X509_PREFIX.size, X509_PREFIX.size + RAW_KEY_BYTES)

/** Instantiated by the JCA through the provider entry; the public no-argument constructor is required. */
internal class Ed25519PublicKeyFactory : KeyFactorySpi() {
    override fun engineGeneratePublic(keySpec: KeySpec?): PublicKey {
        val raw = (keySpec as? X509EncodedKeySpec)?.let { rawKey(it.encoded) }
            ?: throw InvalidKeySpecException("expected an X.509 Ed25519 public key")
        return Ed25519PublicKey(raw)
    }

    override fun engineGeneratePrivate(keySpec: KeySpec?): PrivateKey =
        throw InvalidKeySpecException("Ed25519 private keys are not handled here")

    override fun <T : KeySpec?> engineGetKeySpec(key: Key?, keySpec: Class<T>?): T =
        throw InvalidKeySpecException("not supported")

    override fun engineTranslateKey(key: Key?): Key =
        throw InvalidKeyException("not supported")
}

/** Instantiated by the JCA through the provider entry; the public no-argument constructor is required. */
internal class Ed25519VerifySignature : SignatureSpi() {
    private var verifier: Ed25519Verify? = null
    private val data = ByteArrayOutputStream()

    override fun engineInitVerify(publicKey: PublicKey?) {
        val raw = rawKey(publicKey?.encoded) ?: throw InvalidKeyException("expected an Ed25519 public key")
        verifier = Ed25519Verify(raw)
        data.reset()
    }

    override fun engineInitSign(privateKey: PrivateKey?) =
        throw InvalidKeyException("this provider only verifies Ed25519 signatures")

    override fun engineUpdate(b: Byte) = data.write(b.toInt())

    override fun engineUpdate(b: ByteArray, off: Int, len: Int) = data.write(b, off, len)

    override fun engineSign(): ByteArray = throw SignatureException("not initialized for signing")

    override fun engineVerify(sigBytes: ByteArray): Boolean {
        val active = verifier ?: throw SignatureException("not initialized for verification")
        val message = data.toByteArray()
        data.reset()
        return try {
            active.verify(sigBytes, message)
            true
        } catch (e: GeneralSecurityException) {
            false
        }
    }

    @Deprecated("Deprecated in Java")
    override fun engineSetParameter(param: String?, value: Any?) =
        throw UnsupportedOperationException()

    @Deprecated("Deprecated in Java")
    override fun engineGetParameter(param: String?): Any = throw UnsupportedOperationException()
}
