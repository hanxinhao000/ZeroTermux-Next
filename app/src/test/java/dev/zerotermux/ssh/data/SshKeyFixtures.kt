package dev.zerotermux.ssh.data

import java.math.BigInteger
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.SecureRandom
import java.security.interfaces.ECPrivateKey
import java.security.interfaces.ECPublicKey
import java.security.interfaces.RSAPublicKey
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec
import org.connectbot.sshlib.SshKeys

/**
 * Generates the private-key fixtures [SshKeyStoreTest] imports, covering the same formats the
 * committed ssh-keys resources did: OpenSSH plain and encrypted, PKCS#8, PKCS#1 and SEC1 PEM,
 * plus a PBES2-encrypted PKCS#8 RSA key. Encrypted files use [PASSPHRASE]. Everything is
 * produced inside the JVM: sshlib writes the OpenSSH and PEM containers, the PKCS#8 EC key is
 * assembled here because sshlib's own writers only emit SEC1 for EC, and the one format it
 * cannot emit for RSA (encrypted PKCS#8) is assembled from standard JCA primitives.
 */
internal object SshKeyFixtures {
    const val PASSPHRASE = "fixture-passphrase"

    /** Fixture name to PEM bytes, and fixture name to the independently built public blob. */
    internal class Keys(
        val privatePem: Map<String, ByteArray>,
        val publicBlob: Map<String, ByteArray>,
    )

    fun generate(): Keys {
        val fixtures = LinkedHashMap<String, Encoded>()
        fixtures["id_ed25519"] = openssh(ed25519KeyPair())
        fixtures["id_ed25519_enc"] = openssh(ed25519KeyPair(), PASSPHRASE)
        fixtures["id_ed25519_pkcs8"] = pem(ed25519KeyPair())
        fixtures["id_rsa"] = openssh(rsaKeyPair())
        fixtures["id_rsa_enc"] = openssh(rsaKeyPair(), PASSPHRASE)
        fixtures["id_rsa_pkcs1"] = pem(rsaKeyPair())
        fixtures["id_rsa_pem_enc.pem"] = pem(rsaKeyPair(), PASSPHRASE)
        fixtures["id_ecdsa_p384"] = openssh(ecKeyPair("secp384r1"))
        fixtures["id_ecdsa_p384_enc"] = openssh(ecKeyPair("secp384r1"), PASSPHRASE)
        fixtures["id_ecdsa_p384_sec1"] = pem(ecKeyPair("secp384r1"))
        fixtures["id_ecdsa_p384_sec1_enc"] = pem(ecKeyPair("secp384r1"), PASSPHRASE)
        val ecP384Pkcs8 = ecKeyPair("secp384r1")
        fixtures["id_ecdsa_p384_pkcs8"] = Encoded(pem("PRIVATE KEY", pkcs8Ec(ecP384Pkcs8)), ecP384Pkcs8)
        fixtures["id_ecdsa_p384_pkcs8_enc"] = Encoded(
            encryptPkcs8(pkcs8Ec(ecP384Pkcs8), PASSPHRASE),
            ecP384Pkcs8,
        )
        // ECDSA keys on curves the store does not sign with are only imported to prove rejection.
        fixtures["id_ec.pem"] = Encoded(SshKeys.encodePemPrivateKey(ecKeyPair("secp256r1")), null)
        fixtures["id_ecdsa_p256"] = openssh(ecKeyPair("secp256r1"))
        fixtures["id_ecdsa_p521"] = Encoded(SshKeys.encodePemPrivateKey(ecKeyPair("secp521r1")), null)
        val pkcs8Rsa = rsaKeyPair()
        fixtures["id_rsa_pkcs8_enc.pem"] = Encoded(
            encryptPkcs8(requireNotNull(pkcs8Rsa.private.encoded), PASSPHRASE),
            pkcs8Rsa,
        )

        val privatePem = LinkedHashMap<String, ByteArray>()
        val publicBlob = LinkedHashMap<String, ByteArray>()
        for ((name, fixture) in fixtures) {
            privatePem[name] = fixture.pem.toByteArray(Charsets.UTF_8)
            fixture.pair?.let { publicBlob[name] = wirePublicBlob(it) }
        }
        return Keys(privatePem, publicBlob)
    }

    private data class Encoded(val pem: String, val pair: KeyPair?)

    private fun openssh(pair: KeyPair, passphrase: String? = null) =
        Encoded(SshKeys.encodeOpenSshPrivateKey(pair, passphrase), pair)

    private fun pem(pair: KeyPair, passphrase: String? = null) =
        Encoded(SshKeys.encodePemPrivateKey(pair, passphrase), pair)

    private fun ed25519KeyPair(): KeyPair =
        KeyPairGenerator.getInstance("Ed25519").generateKeyPair()

    private fun rsaKeyPair(): KeyPair =
        KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()

    private fun ecKeyPair(curve: String): KeyPair =
        KeyPairGenerator.getInstance("EC")
            .apply { initialize(ECGenParameterSpec(curve)) }
            .generateKeyPair()

    /**
     * The SSH wire-format public blob built from the JCA public key parameters, independent of
     * the encoder the store uses, so the published blob is checked against a second
     * implementation.
     */
    private fun wirePublicBlob(pair: KeyPair): ByteArray = when (pair.public.algorithm) {
        "RSA" -> {
            val rsa = pair.public as RSAPublicKey
            sshString("ssh-rsa") + sshMpint(rsa.publicExponent) + sshMpint(rsa.modulus)
        }
        "Ed25519", "EdDSA" -> {
            // The X.509 SubjectPublicKeyInfo ends with the raw 32-byte Ed25519 point.
            val encoded = requireNotNull(pair.public.encoded)
            sshString("ssh-ed25519") + sshString(encoded.copyOfRange(encoded.size - 32, encoded.size))
        }
        "EC", "ECDSA" -> {
            val ec = pair.public as ECPublicKey
            val orderBits = ec.params.order.bitLength()
            val fieldSize = (orderBits + 7) / 8
            val curve = when (orderBits) {
                256 -> "nistp256"
                384 -> "nistp384"
                521 -> "nistp521"
                else -> throw AssertionError("unexpected EC curve order $orderBits")
            }
            sshString("ecdsa-sha2-nistp$orderBits") +
                sshString(curve) +
                sshString(uncompressedPoint(ec, fieldSize))
        }
        else -> throw AssertionError("unexpected public key algorithm ${pair.public.algorithm}")
    }

    /** The SEC1 uncompressed point `0x04 || X || Y`, each coordinate padded to [fieldSize]. */
    private fun uncompressedPoint(ec: ECPublicKey, fieldSize: Int): ByteArray =
        byteArrayOf(4) + coordinate(ec.w.affineX, fieldSize) + coordinate(ec.w.affineY, fieldSize)

    /** Fixed-width big-endian encoding of a positive curve coordinate. */
    private fun coordinate(value: BigInteger, size: Int): ByteArray {
        val raw = value.toByteArray()
        val digits = if (raw.size > size) raw.copyOfRange(raw.size - size, raw.size) else raw
        return ByteArray(size - digits.size) + digits
    }

    /**
     * PKCS#8 ("PRIVATE KEY") DER for [pair]'s EC key with the public key embedded in the
     * inner ECPrivateKey, the layout openssl and ssh-keygen write and the key reader needs.
     */
    private fun pkcs8Ec(pair: KeyPair): ByteArray {
        val priv = pair.private as ECPrivateKey
        val fieldSize = (priv.params.order.bitLength() + 7) / 8
        val inner = derSequence(
            derInteger(1),
            derOctetString(coordinate(priv.s, fieldSize)),
            der(0xA1, der(0x03, byteArrayOf(0) + uncompressedPoint(pair.public as ECPublicKey, fieldSize))),
        )
        return derSequence(
            derInteger(0),
            derSequence(
                derOid(OID_EC_PUBLIC_KEY),
                derOid(OID_SECP384R1),
            ),
            derOctetString(inner),
        )
    }

    /** SSH mpint: two's-complement big-endian, which is exactly BigInteger.toByteArray for positive values. */
    private fun sshMpint(value: BigInteger): ByteArray = sshString(value.toByteArray())

    private const val PBES2_ITERATIONS = 210_000
    private const val PBKDF2_KEY_BITS = 256
    private const val SALT_BYTES = 16
    private const val IV_BYTES = 16
    private const val PEM_LINE_LENGTH = 64

    private val OID_EC_PUBLIC_KEY = oid(0x2A, 0x86, 0x48, 0xCE, 0x3D, 0x02, 0x01)
    private val OID_SECP384R1 = oid(0x2B, 0x81, 0x04, 0x00, 0x22)
    private val OID_PBES2 = oid(0x2A, 0x86, 0x48, 0x86, 0xF7, 0x0D, 0x01, 0x05, 0x0D)
    private val OID_PBKDF2 = oid(0x2A, 0x86, 0x48, 0x86, 0xF7, 0x0D, 0x01, 0x05, 0x0C)
    private val OID_HMAC_SHA256 = oid(0x2A, 0x86, 0x48, 0x86, 0xF7, 0x0D, 0x02, 0x09)
    private val OID_AES_256_CBC = oid(0x60, 0x86, 0x48, 0x01, 0x65, 0x03, 0x04, 0x01, 0x2A)

    /**
     * PKCS#8-encrypted ("ENCRYPTED PRIVATE KEY") PEM for [pkcs8Der]: PBES2 with
     * PBKDF2-HMAC-SHA256 and AES-256-CBC, the scheme openssl's `genpkey -aes-256-cbc` emits and
     * the only encrypted PKCS#8 layout the key reader accepts.
     */
    private fun encryptPkcs8(pkcs8Der: ByteArray, passphrase: String): String {
        val random = SecureRandom()
        val salt = ByteArray(SALT_BYTES).also(random::nextBytes)
        val iv = ByteArray(IV_BYTES).also(random::nextBytes)
        val key = pbkdf2Key(passphrase, salt)
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        val ciphertext = cipher.doFinal(pkcs8Der)

        val encryptedPrivateKeyInfo = derSequence(
            derSequence(
                derOid(OID_PBES2),
                derSequence(
                    derSequence(
                        derOid(OID_PBKDF2),
                        derSequence(
                            derOctetString(salt),
                            derInteger(PBES2_ITERATIONS.toLong()),
                            derInteger((PBKDF2_KEY_BITS / 8).toLong()),
                            derSequence(derOid(OID_HMAC_SHA256), derNull()),
                        ),
                    ),
                    derSequence(derOid(OID_AES_256_CBC), derOctetString(iv)),
                ),
            ),
            derOctetString(ciphertext),
        )
        return pem("ENCRYPTED PRIVATE KEY", encryptedPrivateKeyInfo)
    }

    private fun pbkdf2Key(passphrase: String, salt: ByteArray): ByteArray {
        val spec = PBEKeySpec(passphrase.toCharArray(), salt, PBES2_ITERATIONS, PBKDF2_KEY_BITS)
        return try {
            requireNotNull(SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded)
        } finally {
            spec.clearPassword()
        }
    }

    private fun pem(label: String, der: ByteArray): String {
        val base64 = Base64.getEncoder().encodeToString(der)
        val body = base64.chunked(PEM_LINE_LENGTH).joinToString("\n")
        return "-----BEGIN $label-----\n$body\n-----END $label-----\n"
    }

    private fun oid(vararg bytes: Int): ByteArray = ByteArray(bytes.size) { bytes[it].toByte() }

    private fun derSequence(vararg parts: ByteArray): ByteArray = der(0x30, concat(parts.asList()))

    private fun derOctetString(bytes: ByteArray): ByteArray = der(0x04, bytes)

    private fun derInteger(value: Long): ByteArray = der(0x02, BigInteger.valueOf(value).toByteArray())

    private fun derOid(oid: ByteArray): ByteArray = der(0x06, oid)

    private fun derNull(): ByteArray = byteArrayOf(0x05, 0x00)

    private fun concat(parts: List<ByteArray>): ByteArray {
        val result = ByteArray(parts.sumOf { it.size })
        var offset = 0
        for (part in parts) {
            part.copyInto(result, offset)
            offset += part.size
        }
        return result
    }

    private fun der(tag: Int, content: ByteArray): ByteArray {
        val length = content.size
        val header = when {
            length < 0x80 -> byteArrayOf(length.toByte())
            length < 0x100 -> byteArrayOf(0x81.toByte(), length.toByte())
            length < 0x10000 -> byteArrayOf(0x82.toByte(), (length shr 8).toByte(), length.toByte())
            else -> byteArrayOf(
                0x83.toByte(),
                (length shr 16).toByte(),
                (length shr 8).toByte(),
                length.toByte(),
            )
        }
        return byteArrayOf(tag.toByte()) + header + content
    }
}
