package dev.zerotermux.ssh.data

import com.google.crypto.tink.subtle.Ed25519Sign
import dev.zerotermux.ssh.SshIdentity
import dev.zerotermux.ssh.SshKeyType
import java.math.BigInteger
import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.security.Signature
import java.security.interfaces.ECPrivateKey
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.RSAPublicKeySpec
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.connectbot.sshlib.SshSigning

/** The passphrase did not open the stored private payload. */
internal class WrongPassphraseException : Exception()

/** SSH wire-format string: a uint32 length followed by the bytes (RFC 4251 section 5). */
internal fun sshString(value: ByteArray): ByteArray {
    val result = ByteArray(4 + value.size)
    result[0] = (value.size shr 24).toByte()
    result[1] = (value.size shr 16).toByte()
    result[2] = (value.size shr 8).toByte()
    result[3] = value.size.toByte()
    System.arraycopy(value, 0, result, 4, value.size)
    return result
}

internal fun sshString(value: String): ByteArray = sshString(value.toByteArray(Charsets.US_ASCII))

/** A fresh key pair split into the private half the store seals and the public blob it publishes. */
internal class GeneratedKeyMaterial(
    /** Ed25519: the 32-byte seed. RSA and ECDSA: the PKCS#8 encoding of the private key. */
    val privatePayload: ByteArray,
    /** The public key in SSH wire format. */
    val publicBlob: ByteArray,
)

/**
 * The private-key half of the key store: generation, storable private material, the optional
 * passphrase layer inside the Keystore seal, and the [SshIdentity] implementations that sign.
 * Everything here is plain JVM crypto so unit tests exercise the same code the app runs.
 */
internal object SshKeyMaterial {
    private const val RSA_KEY_BITS = 4096
    private const val RSA_SIGNATURE_ALGORITHM = "rsa-sha2-512"
    private const val ECDSA_P384_CURVE = "secp384r1"
    private const val ECDSA_P384_ORDER_BITS = 384
    private const val PBKDF2_ITERATIONS = 210_000
    private const val SALT_LENGTH = 16
    private const val GCM_IV_LENGTH = 12
    private const val GCM_TAG_BITS = 128
    private const val AES_KEY_BITS = 256
    private const val PROTECTED_HEADER_LENGTH = 4 + SALT_LENGTH + GCM_IV_LENGTH
    private val PROTECTED_MAGIC = "ZTK1".toByteArray(Charsets.US_ASCII)
    private val random = SecureRandom()

    /**
     * Generates a key pair. Ed25519 goes through Tink because the platform only offers Ed25519
     * from API 33; ECDSA P-384 and RSA-4096 use the standard JCA generators.
     */
    fun generate(type: SshKeyType): GeneratedKeyMaterial = when (type) {
        SshKeyType.EcdsaP384 -> {
            val generator = KeyPairGenerator.getInstance("EC")
            generator.initialize(ECGenParameterSpec(ECDSA_P384_CURVE))
            val pair = generator.generateKeyPair()
            GeneratedKeyMaterial(
                privatePayload = requireNotNull(pair.private.encoded),
                publicBlob = SshSigning.encodePublicKey(pair).publicKeyBlob,
            )
        }
        SshKeyType.Ed25519 -> {
            val pair = Ed25519Sign.KeyPair.newKeyPair()
            GeneratedKeyMaterial(
                privatePayload = pair.privateKey,
                publicBlob = sshString(SshKeyType.Ed25519.algorithm) + sshString(pair.publicKey),
            )
        }
        SshKeyType.Rsa -> {
            val generator = KeyPairGenerator.getInstance("RSA")
            generator.initialize(RSA_KEY_BITS, random)
            val pair = generator.generateKeyPair()
            GeneratedKeyMaterial(
                privatePayload = requireNotNull(pair.private.encoded),
                publicBlob = SshSigning.encodePublicKey(pair).publicKeyBlob,
            )
        }
        SshKeyType.Ed25519Sk -> throw IllegalArgumentException("a security key is registered on its token, not generated")
    }

    /**
     * The private half of an imported key pair in storable form: the Ed25519 seed, or the
     * PKCS#8 encoding of the RSA or ECDSA private key.
     */
    fun privatePayload(keyPair: KeyPair, type: SshKeyType): ByteArray = when (type) {
        SshKeyType.EcdsaP384 -> requireNotNull(keyPair.private.encoded)
        SshKeyType.Ed25519 -> ed25519SeedFromPkcs8(requireNotNull(keyPair.private.encoded))
        SshKeyType.Rsa -> requireNotNull(keyPair.private.encoded)
        SshKeyType.Ed25519Sk -> throw IllegalArgumentException("security keys are registered on their token, not imported")
    }

    /**
     * The key type an imported ECDSA public key maps to: P-384 is the only curve the store
     * signs with, so P-256, P-521 and anything else answer null and import as unsupported.
     */
    fun ecdsaKeyType(publicKey: PublicKey): SshKeyType? =
        if ((publicKey as? ECPublicKey)?.params?.order?.bitLength() == ECDSA_P384_ORDER_BITS) {
            SshKeyType.EcdsaP384
        } else {
            null
        }

    /**
     * Rebuilds the ECDSA P-384 private key from its PKCS#8 encoding, refusing other curves:
     * the stored type names the curve the identity signs with.
     */
    fun ecdsaPrivateKey(pkcs8: ByteArray): PrivateKey {
        val key = KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(pkcs8))
        require((key as? ECPrivateKey)?.params?.order?.bitLength() == ECDSA_P384_ORDER_BITS) {
            "not an ECDSA P-384 key"
        }
        return key
    }

    /** The public key of an imported key pair in SSH wire format. */
    fun publicBlob(keyPair: KeyPair): ByteArray = SshSigning.encodePublicKey(keyPair).publicKeyBlob

    /**
     * Rebuilds the RSA key pair from its PKCS#8 encoding and the stored SSH public blob, which
     * carries the public exponent and modulus as mpints.
     */
    fun rsaKeyPair(pkcs8: ByteArray, publicBlob: ByteArray): KeyPair {
        val factory = KeyFactory.getInstance("RSA")
        val privateKey = factory.generatePrivate(PKCS8EncodedKeySpec(pkcs8))
        val (exponent, modulus) = rsaPublicParams(publicBlob)
        val publicKey = factory.generatePublic(RSAPublicKeySpec(modulus, exponent))
        return KeyPair(publicKey, privateKey)
    }

    /** Parses `string "ssh-rsa" || mpint e || mpint n` and returns (publicExponent, modulus). */
    fun rsaPublicParams(blob: ByteArray): Pair<BigInteger, BigInteger> {
        val reader = WireReader(blob)
        require(reader.string().toString(Charsets.US_ASCII) == "ssh-rsa") { "not an RSA public blob" }
        return reader.mpint() to reader.mpint()
    }

    /** The SSH wire-format signature blob for a raw signature, matching sshlib's layout. */
    fun signatureBlob(algorithm: String, rawSignature: ByteArray): ByteArray =
        sshString(algorithm) + sshString(rawSignature)

    /**
     * Adds the passphrase layer stored inside the Keystore seal: PBKDF2-HMAC-SHA256 derives an
     * AES-256-GCM key. The result starts with [PROTECTED_MAGIC]; unprotected payloads are stored
     * raw and pass through [unprotectPayload] unchanged.
     */
    fun protectPayload(plain: ByteArray, passphrase: String): ByteArray {
        val salt = ByteArray(SALT_LENGTH).also(random::nextBytes)
        val iv = ByteArray(GCM_IV_LENGTH).also(random::nextBytes)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.ENCRYPT_MODE,
            SecretKeySpec(pbkdf2Key(passphrase, salt), "AES"),
            GCMParameterSpec(GCM_TAG_BITS, iv),
        )
        return PROTECTED_MAGIC + salt + iv + cipher.doFinal(plain)
    }

    /**
     * Reverses [protectPayload] when the store recorded the key as passphrase-protected
     * ([protectedPayload], the `passphrase` flag on the stored key); an unprotected payload
     * returns unchanged. The flag decides, not a sniff of the leading bytes — raw private
     * material that happens to start with [PROTECTED_MAGIC] must not be mistaken for a
     * protected payload. Throws [WrongPassphraseException] when the passphrase cannot open it.
     */
    fun unprotectPayload(payload: ByteArray, passphrase: String?, protectedPayload: Boolean): ByteArray {
        if (!protectedPayload) return payload
        require(
            payload.size > PROTECTED_HEADER_LENGTH &&
                payload.copyOfRange(0, PROTECTED_MAGIC.size).contentEquals(PROTECTED_MAGIC),
        ) { "malformed protected payload" }
        if (passphrase.isNullOrEmpty()) throw WrongPassphraseException()
        val salt = payload.copyOfRange(PROTECTED_MAGIC.size, PROTECTED_MAGIC.size + SALT_LENGTH)
        val ivOffset = PROTECTED_MAGIC.size + SALT_LENGTH
        val iv = payload.copyOfRange(ivOffset, ivOffset + GCM_IV_LENGTH)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.DECRYPT_MODE,
            SecretKeySpec(pbkdf2Key(passphrase, salt), "AES"),
            GCMParameterSpec(GCM_TAG_BITS, iv),
        )
        return try {
            cipher.doFinal(payload.copyOfRange(ivOffset + GCM_IV_LENGTH, payload.size))
        } catch (e: GeneralSecurityException) {
            throw WrongPassphraseException()
        }
    }

    /**
     * Whether the picked file carries an encrypted private key, so a failed decode can be
     * reported as a passphrase problem rather than unreadable bytes.
     */
    fun isEncryptedKey(content: ByteArray): Boolean {
        val text = content.toString(Charsets.UTF_8).trim()
        return when {
            text.startsWith("-----BEGIN OPENSSH PRIVATE KEY-----") -> openSshIsEncrypted(text)
            text.startsWith("-----BEGIN ENCRYPTED PRIVATE KEY-----") -> true
            LEGACY_PEM_HEADERS.any(text::startsWith) -> text.contains(LEGACY_ENCRYPTED_MARKER)
            else -> false
        }
    }

    private fun pbkdf2Key(passphrase: String, salt: ByteArray): ByteArray {
        val spec = PBEKeySpec(passphrase.toCharArray(), salt, PBKDF2_ITERATIONS, AES_KEY_BITS)
        return try {
            requireNotNull(SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded)
        } finally {
            spec.clearPassword()
        }
    }

    private fun openSshIsEncrypted(pem: String): Boolean {
        val body = pem
            .substringAfter("-----BEGIN OPENSSH PRIVATE KEY-----", "")
            .substringBefore("-----END OPENSSH PRIVATE KEY-----", "")
            .filterNot(Char::isWhitespace)
        val blob = runCatching { Base64.getMimeDecoder().decode(body) }.getOrNull() ?: return false
        if (blob.size < OPENSSH_MAGIC.size ||
            !blob.copyOfRange(0, OPENSSH_MAGIC.size).contentEquals(OPENSSH_MAGIC)
        ) {
            return false
        }
        var position = OPENSSH_MAGIC.size
        fun readString(): ByteArray? {
            if (position + 4 > blob.size) return null
            var length = 0
            for (index in 0 until 4) {
                length = (length shl 8) or (blob[position + index].toInt() and 0xFF)
            }
            position += 4
            if (length < 0 || length > blob.size - position) return null
            val value = blob.copyOfRange(position, position + length)
            position += length
            return value
        }
        val cipher = readString() ?: return false
        readString()
        return cipher.toString(Charsets.US_ASCII) != "none"
    }

    /**
     * Extracts the 32-byte seed from a PKCS#8 PrivateKeyInfo for Ed25519, tolerating the
     * optional public key and parameters fields different writers add.
     */
    fun ed25519SeedFromPkcs8(encoded: ByteArray): ByteArray {
        val (outerTag, sequence) = DerReader(encoded).readElement()
        require(outerTag == TAG_SEQUENCE) { "not a PKCS#8 PrivateKeyInfo" }
        val fields = DerReader(sequence)
        val (versionTag, _) = fields.readElement()
        require(versionTag == TAG_INTEGER) { "bad PKCS#8 version" }
        val (algorithmTag, algorithm) = fields.readElement()
        require(algorithmTag == TAG_SEQUENCE) { "missing AlgorithmIdentifier" }
        val (oidTag, oid) = DerReader(algorithm).readElement()
        require(oidTag == TAG_OID && oid.contentEquals(ED25519_OID)) { "not an Ed25519 key" }
        val (keyTag, keyBytes) = fields.readElement()
        require(keyTag == TAG_OCTET_STRING) { "missing private key" }
        val (innerTag, seed) = DerReader(keyBytes).readElement()
        require(innerTag == TAG_OCTET_STRING && seed.size == Ed25519Sign.SECRET_KEY_LEN) { "bad Ed25519 seed" }
        return seed
    }

    private const val TAG_INTEGER = 0x02
    private const val TAG_OCTET_STRING = 0x04
    private const val TAG_OID = 0x06
    private const val TAG_SEQUENCE = 0x30
    private val ED25519_OID = byteArrayOf(0x2b, 0x65, 0x70)
    private val OPENSSH_MAGIC = "openssh-key-v1".toByteArray(Charsets.US_ASCII) + byteArrayOf(0)
    private val LEGACY_PEM_HEADERS = listOf(
        "-----BEGIN RSA PRIVATE KEY-----",
        "-----BEGIN EC PRIVATE KEY-----",
        "-----BEGIN DSA PRIVATE KEY-----",
    )
    private const val LEGACY_ENCRYPTED_MARKER = "Proc-Type: 4,ENCRYPTED"
}

/** Minimal SSH wire-format reader for the public blob fields the store needs back. */
private class WireReader(private val data: ByteArray) {
    private var position = 0

    fun string(): ByteArray {
        require(position + 4 <= data.size) { "truncated SSH string" }
        var length = 0
        for (index in 0 until 4) {
            length = (length shl 8) or (data[position + index].toInt() and 0xFF)
        }
        position += 4
        require(length >= 0 && length <= data.size - position) { "truncated SSH string" }
        val value = data.copyOfRange(position, position + length)
        position += length
        return value
    }

    fun mpint(): BigInteger = BigInteger(1, string())
}

/** Minimal DER reader, just enough to walk a PKCS#8 PrivateKeyInfo down to the Ed25519 seed. */
private class DerReader(private val data: ByteArray) {
    private var position = 0

    /** Returns the tag and content octets of the next element. */
    fun readElement(): Pair<Int, ByteArray> {
        require(position + 2 <= data.size) { "truncated DER element" }
        val tag = data[position].toInt() and 0xFF
        position++
        var length = data[position].toInt() and 0xFF
        position++
        if (length and 0x80 != 0) {
            val count = length and 0x7F
            require(count in 1..4 && position + count <= data.size) { "bad DER length" }
            length = 0
            repeat(count) {
                length = (length shl 8) or (data[position].toInt() and 0xFF)
                position++
            }
        }
        require(length in 0..(data.size - position)) { "truncated DER element" }
        val content = data.copyOfRange(position, position + length)
        position += length
        return tag to content
    }
}

/** Signs with a generated or imported Ed25519 seed through Tink, which works on every API level. */
internal class Ed25519Identity(seed: ByteArray, override val publicKeyBlob: ByteArray) : SshIdentity {
    private val signer = Ed25519Sign(seed)

    override val algorithm = SshKeyType.Ed25519.algorithm

    override suspend fun sign(data: ByteArray): ByteArray = withContext(Dispatchers.Default) {
        SshKeyMaterial.signatureBlob(algorithm, signer.sign(data))
    }
}

/** Signs with RSA through the JCA SHA512withRSA, reported to the server as rsa-sha2-512. */
internal class RsaIdentity(
    private val keyPair: KeyPair,
    override val publicKeyBlob: ByteArray,
) : SshIdentity {
    override val algorithm = "rsa-sha2-512"

    override suspend fun sign(data: ByteArray): ByteArray = withContext(Dispatchers.Default) {
        SshSigning.signWithKeyPair(algorithm, keyPair, data)
    }
}

/**
 * Signs with ECDSA P-384 through the JCA SHA384withECDSA; the DER signature is wrapped into
 * the SSH `(mpint r, mpint s)` blob sshlib produces for ecdsa-sha2-nistp384.
 */
internal class EcdsaIdentity(
    private val privateKey: PrivateKey,
    override val publicKeyBlob: ByteArray,
) : SshIdentity {
    override val algorithm = SshKeyType.EcdsaP384.algorithm

    override suspend fun sign(data: ByteArray): ByteArray = withContext(Dispatchers.Default) {
        val derSignature = Signature.getInstance("SHA384withECDSA").run {
            initSign(privateKey)
            update(data)
            sign()
        }
        SshSigning.encodeEcdsaSignature(algorithm, derSignature)
    }
}
