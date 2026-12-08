package dev.zerotermux.ssh.data

import com.google.crypto.tink.subtle.Ed25519Sign
import dev.zerotermux.ssh.IdentityResult
import dev.zerotermux.ssh.KeyImportResult
import dev.zerotermux.ssh.SshIdentity
import dev.zerotermux.ssh.SshKeyOrigin
import dev.zerotermux.ssh.SshKeyType
import java.math.BigInteger
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.PublicKey
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import java.security.spec.RSAPublicKeySpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.BeforeClass
import org.junit.Test

/**
 * Exercises the real key store on the JVM: generation, OpenSSH/PEM import and the passphrase
 * layer all run the same code as the app; only the Keystore seal and preferences are faked.
 * Signatures are verified with the JDK's own implementations, independent of the code under test.
 * The imported-key fixtures are generated once per run by [SshKeyFixtures].
 */
class SshKeyStoreTest {

    companion object {
        private lateinit var fixtures: SshKeyFixtures.Keys

        @JvmStatic
        @BeforeClass
        fun generateFixtures() {
            fixtures = SshKeyFixtures.generate()
        }
    }

    private class MemoryStorage : KeyValueStorage {
        private val values = mutableMapOf<String, String>()
        override fun getString(key: String): String? = values[key]
        override fun putString(key: String, value: String) {
            values[key] = value
        }
        override fun remove(key: String) {
            values.remove(key)
        }
    }

    private class MemorySealer : PrivateKeySealer {
        override fun seal(plain: ByteArray): ByteArray = plain.copyOf()
        override fun open(sealed: ByteArray): ByteArray = sealed.copyOf()
    }

    private fun newStore(
        storage: MemoryStorage = MemoryStorage(),
        sealer: MemorySealer = MemorySealer(),
        showExamples: Boolean = false,
    ) = SshKeyStore(storage, sealer, showExamples)

    private fun fixture(name: String): ByteArray = fixtures.privatePem.getValue(name)

    private fun readyIdentity(store: SshKeyStore, keyId: String, passphrase: String? = null): SshIdentity {
        val result = runBlocking { store.identity(keyId, passphrase) }
        assertTrue("expected Ready, got $result", result is IdentityResult.Ready)
        return (result as IdentityResult.Ready).identity
    }

    private fun assertSignsVerifiably(identity: SshIdentity, message: ByteArray = "authenticate".toByteArray()) {
        val signatureBlob = runBlocking { identity.sign(message) }
        val (algorithm, signatureField) = parseSignatureBlob(signatureBlob)
        assertEquals(identity.algorithm, algorithm)
        val verifier = Signature.getInstance(when (identity.algorithm) {
            "ssh-ed25519" -> "Ed25519"
            "rsa-sha2-512" -> "SHA512withRSA"
            "ecdsa-sha2-nistp384" -> "SHA384withECDSA"
            else -> throw AssertionError("unexpected algorithm ${identity.algorithm}")
        })
        verifier.initVerify(jdkPublicKey(identity))
        verifier.update(message)
        // ECDSA carries `string r || string s`; the JCA verifier wants the DER sequence.
        val rawSignature = when (algorithm) {
            "ecdsa-sha2-nistp384" -> ecdsaDerSignature(signatureField)
            else -> signatureField
        }
        assertTrue("signature did not verify", verifier.verify(rawSignature))
    }

    @Test
    fun generatedEd25519KeySignsVerifiably() {
        val store = newStore()
        val key = runBlocking { store.generateKey("laptop", SshKeyType.Ed25519, null) }
        assertEquals(SshKeyType.Ed25519, key.type)
        assertEquals(SshKeyOrigin.Generated, key.origin)
        assertFalse(key.passphrase)
        val identity = readyIdentity(store, key.id)
        assertEquals("ssh-ed25519", identity.algorithm)
        assertSignsVerifiably(identity)
        // The published blob is a well-formed authorized_keys line for the same key.
        assertEquals("ssh-ed25519 ${key.blob} ${key.name}", key.publicKey)
    }

    @Test
    fun generatedEcdsaP384KeySignsVerifiably() {
        val store = newStore()
        val key = runBlocking { store.generateKey("laptop", SshKeyType.EcdsaP384, null) }
        assertEquals(SshKeyType.EcdsaP384, key.type)
        assertEquals(SshKeyOrigin.Generated, key.origin)
        assertFalse(key.passphrase)
        val identity = readyIdentity(store, key.id)
        assertEquals("ecdsa-sha2-nistp384", identity.algorithm)
        assertSignsVerifiably(identity)
        assertEquals("ecdsa-sha2-nistp384 ${key.blob} ${key.name}", key.publicKey)
    }

    @Test
    fun generatedRsaKeyIs4096BitsAndSignsVerifiably() {
        val store = newStore()
        val key = runBlocking { store.generateKey("server", SshKeyType.Rsa, null) }
        val identity = readyIdentity(store, key.id)
        assertEquals("rsa-sha2-512", identity.algorithm)
        val (_, modulus) = rsaPublicParams(identity.publicKeyBlob)
        assertTrue("expected a 4096-bit modulus, got ${modulus.bitLength()}", modulus.bitLength() >= 4095)
        assertSignsVerifiably(identity)
    }

    @Test
    fun passphraseProtectsGeneratedKey() {
        val store = newStore()
        val key = runBlocking { store.generateKey("laptop", SshKeyType.Ed25519, "s3cret") }
        assertTrue(key.passphrase)
        assertEquals(IdentityResult.WrongPassphrase, runBlocking { store.identity(key.id, "wrong") })
        assertEquals(IdentityResult.WrongPassphrase, runBlocking { store.identity(key.id, null) })
        val identity = readyIdentity(store, key.id, "s3cret")
        assertSignsVerifiably(identity)
        // Once unlocked the identity is cached; the passphrase is not asked again.
        assertTrue(runBlocking { store.identity(key.id, "wrong") } is IdentityResult.Ready)
    }

    @Test
    fun identityReportsDeletedUnsupportedAndUnavailable() {
        val store = newStore()
        assertEquals(IdentityResult.Deleted, runBlocking { store.identity("missing", null) })

        val demo = newStore(showExamples = true)
        val securityKey = demo.registerSecurityKey("token", true)
        assertEquals(IdentityResult.Unsupported, runBlocking { demo.identity(securityKey.id, null) })

        // The example entries carry no private material and must never sign.
        assertEquals(IdentityResult.Unavailable, runBlocking { demo.identity(SshKeyStore.EXAMPLE_KEY, null) })

        val key = runBlocking { store.generateKey("laptop", SshKeyType.Ed25519, null) }
        store.delete(key.id)
        assertEquals(IdentityResult.Deleted, runBlocking { store.identity(key.id, null) })
    }

    @Test
    fun generateRejectsSecurityKeyType() {
        val store = newStore()
        try {
            runBlocking { store.generateKey("token", SshKeyType.Ed25519Sk, null) }
            fail("expected IllegalArgumentException")
        } catch (expected: IllegalArgumentException) {
        }
    }

    @Test
    fun securityKeyRegistrationExistsOnlyWhileExamplesAreOn() {
        val off = newStore()
        try {
            off.registerSecurityKey("token", true)
            fail("expected IllegalArgumentException")
        } catch (expected: IllegalArgumentException) {
        }
        assertTrue(off.keys.value.none { it.type.securityKey })
    }

    @Test
    fun registeredSecurityKeyIsExampleData() {
        val storage = MemoryStorage()
        val store = newStore(storage, showExamples = true)
        val key = store.registerSecurityKey("token", true)
        assertTrue(key.id.startsWith(SshKeyStore.EXAMPLE_PREFIX))
        assertTrue(store.keys.value.any { it.id == key.id })
        assertEquals(IdentityResult.Unsupported, runBlocking { store.identity(key.id, null) })

        // It is mock data: switching examples off drops it, and it never reaches the saved keys.
        store.setExamples(false)
        assertTrue(store.keys.value.none { it.id == key.id })
        val restarted = newStore(storage, showExamples = true)
        assertTrue(restarted.keys.value.none { it.id == key.id })
    }

    @Test
    fun importedKeysPublishExpectedBlobAndSign() {
        val cases = listOf(
            Triple("id_ed25519", null, SshKeyType.Ed25519),
            Triple("id_ed25519_enc", SshKeyFixtures.PASSPHRASE, SshKeyType.Ed25519),
            Triple("id_ed25519_pkcs8", null, SshKeyType.Ed25519),
            Triple("id_rsa", null, SshKeyType.Rsa),
            Triple("id_rsa_enc", SshKeyFixtures.PASSPHRASE, SshKeyType.Rsa),
            Triple("id_rsa_pkcs1", null, SshKeyType.Rsa),
            Triple("id_rsa_pkcs8_enc.pem", SshKeyFixtures.PASSPHRASE, SshKeyType.Rsa),
            Triple("id_rsa_pem_enc.pem", SshKeyFixtures.PASSPHRASE, SshKeyType.Rsa),
            Triple("id_ecdsa_p384", null, SshKeyType.EcdsaP384),
            Triple("id_ecdsa_p384_enc", SshKeyFixtures.PASSPHRASE, SshKeyType.EcdsaP384),
            Triple("id_ecdsa_p384_sec1", null, SshKeyType.EcdsaP384),
            Triple("id_ecdsa_p384_sec1_enc", SshKeyFixtures.PASSPHRASE, SshKeyType.EcdsaP384),
            Triple("id_ecdsa_p384_pkcs8", null, SshKeyType.EcdsaP384),
            Triple("id_ecdsa_p384_pkcs8_enc", SshKeyFixtures.PASSPHRASE, SshKeyType.EcdsaP384),
        )
        for ((file, passphrase, type) in cases) {
            val store = newStore()
            val result = runBlocking { store.importKey(file, fixture(file), passphrase) }
            assertTrue("$file: expected Imported, got $result", result is KeyImportResult.Imported)
            val key = (result as KeyImportResult.Imported).key
            assertEquals("$file", type, key.type)
            assertEquals("$file", SshKeyOrigin.Imported, key.origin)
            assertEquals("$file", passphrase != null, key.passphrase)
            // The stored public blob must equal the independently built blob for the same key.
            assertArrayEquals("$file public blob", expectedPublicBlob(file), Base64.getDecoder().decode(key.blob))
            assertSignsVerifiably(readyIdentity(store, key.id, passphrase), "imported-$file".toByteArray())
        }
    }

    @Test
    fun encryptedImportRejectsWrongOrMissingPassphrase() {
        val store = newStore()
        assertEquals(
            KeyImportResult.WrongPassphrase,
            runBlocking { store.importKey("k", fixture("id_ed25519_enc"), null) },
        )
        assertEquals(
            KeyImportResult.WrongPassphrase,
            runBlocking { store.importKey("k", fixture("id_ed25519_enc"), "wrong") },
        )
        assertEquals(
            KeyImportResult.WrongPassphrase,
            runBlocking { store.importKey("k", fixture("id_ecdsa_p384_enc"), "wrong") },
        )
        val result = runBlocking { store.importKey("k", fixture("id_ed25519_enc"), SshKeyFixtures.PASSPHRASE) }
        assertTrue(result is KeyImportResult.Imported)
    }

    @Test
    fun passphraseOnPlainImportProtectsTheStoredKey() {
        val store = newStore()
        val result = runBlocking { store.importKey("k", fixture("id_ed25519"), "extra") }
        val key = (result as KeyImportResult.Imported).key
        assertTrue(key.passphrase)
        assertEquals(IdentityResult.WrongPassphrase, runBlocking { store.identity(key.id, null) })
        assertSignsVerifiably(readyIdentity(store, key.id, "extra"))
    }

    @Test
    fun importRejectsUnsupportedAndUnreadableFiles() {
        val store = newStore()
        // ECDSA keys on curves other than P-384 are rejected with their own result, in every container.
        for (file in listOf("id_ec.pem", "id_ecdsa_p256", "id_ecdsa_p521")) {
            assertEquals(
                "$file",
                KeyImportResult.UnsupportedCurve,
                runBlocking { store.importKey("k", fixture(file), null) },
            )
        }
        assertEquals(
            KeyImportResult.Unreadable,
            runBlocking { store.importKey("junk", "this is not a key".toByteArray(), null) },
        )
        assertEquals(
            KeyImportResult.Unreadable,
            runBlocking { store.importKey("empty", ByteArray(0), null) },
        )
    }

    /**
     * A raw Ed25519 seed whose first bytes spell the passphrase-protection magic must still
     * open: whether the payload is protected is the key's recorded flag, not a byte sniff —
     * sniffing would answer WrongPassphrase for a key that has no passphrase at all.
     */
    @Test
    fun unprotectedKeyWhosePayloadStartsWithTheMagicStillOpens() {
        val storage = MemoryStorage()
        val seed = "ZTK1".toByteArray(Charsets.US_ASCII) +
            ByteArray(Ed25519Sign.SECRET_KEY_LEN - 4)
        storage.putString(
            "keys",
            JSONArray().put(
                JSONObject()
                    .put("id", "k1").put("name", "k1").put("type", "Ed25519")
                    .put("origin", "Generated").put("passphrase", false).put("pin", false)
                    .put("createdAt", 1L)
                    .put("blob", Base64.getEncoder().encodeToString(ByteArray(16)))
                    .put("sealed", Base64.getEncoder().encodeToString(seed)),
            ).toString(),
        )
        val store = newStore(storage)
        val result = runBlocking { store.identity("k1", null) }
        assertTrue("expected Ready, got $result", result is IdentityResult.Ready)
    }

    @Test
    fun storedKeysSurviveARestart() {
        val storage = MemoryStorage()
        val sealer = MemorySealer()
        val first = newStore(storage, sealer)
        val generated = runBlocking { first.generateKey("laptop", SshKeyType.Ed25519, "s3cret") }
        val imported = runBlocking { first.importKey("server", fixture("id_rsa"), null) }
            .let { (it as KeyImportResult.Imported).key }

        val second = newStore(storage, sealer)
        assertEquals(listOf(generated.id, imported.id).toSet(), second.keys.value.map { it.id }.toSet())
        assertSignsVerifiably(readyIdentity(second, generated.id, "s3cret"))
        assertSignsVerifiably(readyIdentity(second, imported.id))
    }

    /** The public blob the store must publish for [file], built from the fixture's JCA public key. */
    private fun expectedPublicBlob(file: String): ByteArray = fixtures.publicBlob.getValue(file)

    /** Parses `string algorithm || string signature` and returns both parts. */
    private fun parseSignatureBlob(blob: ByteArray): Pair<String, ByteArray> {
        val cursor = WireCursor(blob)
        return cursor.string().toString(Charsets.US_ASCII) to cursor.string()
    }

    /** Rebuilds the DER `SEQUENCE { r, s }` the JCA ECDSA verifier expects from `string r || string s`. */
    private fun ecdsaDerSignature(field: ByteArray): ByteArray {
        val cursor = WireCursor(field)
        val r = cursor.mpint()
        val s = cursor.mpint()
        fun tlv(tag: Int, content: ByteArray): ByteArray {
            val header = when {
                content.size < 0x80 -> byteArrayOf(content.size.toByte())
                else -> byteArrayOf(0x81.toByte(), content.size.toByte())
            }
            return byteArrayOf(tag.toByte()) + header + content
        }
        fun integer(value: BigInteger) = tlv(0x02, value.toByteArray())
        return tlv(0x30, integer(r) + integer(s))
    }

    /** JDK public key for verification, built from the SSH wire-format blob. */
    private fun jdkPublicKey(identity: SshIdentity): PublicKey = when (identity.algorithm) {
        "ssh-ed25519" -> {
            val cursor = WireCursor(identity.publicKeyBlob)
            assertEquals("ssh-ed25519", cursor.string().toString(Charsets.US_ASCII))
            val raw = cursor.string()
            assertEquals(32, raw.size)
            // Ed25519 SubjectPublicKeyInfo prefix from RFC 8410.
            val spki = byteArrayOf(
                0x30, 0x2a, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65, 0x70, 0x03, 0x21, 0x00,
            ) + raw
            KeyFactory.getInstance("Ed25519").generatePublic(X509EncodedKeySpec(spki))
        }
        "rsa-sha2-512" -> {
            val (e, n) = rsaPublicParams(identity.publicKeyBlob)
            KeyFactory.getInstance("RSA").generatePublic(RSAPublicKeySpec(n, e))
        }
        "ecdsa-sha2-nistp384" -> {
            val cursor = WireCursor(identity.publicKeyBlob)
            assertEquals("ecdsa-sha2-nistp384", cursor.string().toString(Charsets.US_ASCII))
            assertEquals("nistp384", cursor.string().toString(Charsets.US_ASCII))
            val point = cursor.string()
            assertEquals(1 + 2 * 48, point.size)
            assertEquals(4, point[0].toInt())
            val params = AlgorithmParameters.getInstance("EC")
                .apply { init(ECGenParameterSpec("secp384r1")) }
                .getParameterSpec(ECParameterSpec::class.java)
            KeyFactory.getInstance("EC").generatePublic(
                ECPublicKeySpec(
                    ECPoint(
                        BigInteger(1, point.copyOfRange(1, 49)),
                        BigInteger(1, point.copyOfRange(49, 97)),
                    ),
                    params,
                ),
            )
        }
        else -> throw AssertionError("unexpected algorithm ${identity.algorithm}")
    }

    /** Parses `string "ssh-rsa" || mpint e || mpint n` and returns (e, n). */
    private fun rsaPublicParams(blob: ByteArray): Pair<BigInteger, BigInteger> {
        val cursor = WireCursor(blob)
        assertEquals("ssh-rsa", cursor.string().toString(Charsets.US_ASCII))
        return cursor.mpint() to cursor.mpint()
    }

    /** Minimal SSH wire-format reader for the test assertions above. */
    private class WireCursor(private val data: ByteArray) {
        private var offset = 0

        fun uint32(): Int {
            require(offset + 4 <= data.size) { "truncated uint32" }
            val value = ((data[offset].toInt() and 0xFF) shl 24) or
                ((data[offset + 1].toInt() and 0xFF) shl 16) or
                ((data[offset + 2].toInt() and 0xFF) shl 8) or
                (data[offset + 3].toInt() and 0xFF)
            offset += 4
            return value
        }

        fun bytes(length: Int): ByteArray {
            require(offset + length <= data.size) { "truncated field" }
            val value = data.copyOfRange(offset, offset + length)
            offset += length
            return value
        }

        fun string(): ByteArray = bytes(uint32())

        fun mpint(): BigInteger = BigInteger(1, string())
    }
}
