package io.zerotermux.next.ssh.data

import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.Security
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test

/** The provider must verify what the JDK's own Ed25519 signs, through the lookups cbssh makes. */
class Ed25519ProviderTest {
    companion object {
        @BeforeClass
        @JvmStatic
        fun install() = Ed25519Provider.install()
    }

    private val provider get() = Security.getProvider("ZeroTermuxEd25519")

    private fun signed(message: ByteArray): Triple<ByteArray, ByteArray, ByteArray> {
        val pair = KeyPairGenerator.getInstance("Ed25519", "SunEC").generateKeyPair()
        val signer = Signature.getInstance("Ed25519", "SunEC")
        signer.initSign(pair.private)
        signer.update(message)
        return Triple(pair.public.encoded, message, signer.sign())
    }

    private fun verify(publicX509: ByteArray, message: ByteArray, signature: ByteArray): Boolean {
        val key = KeyFactory.getInstance("Ed25519", provider).generatePublic(X509EncodedKeySpec(publicX509))
        val verifier = Signature.getInstance("Ed25519", provider)
        verifier.initVerify(key)
        verifier.update(message)
        return verifier.verify(signature)
    }

    @Test
    fun verifiesJdkSignature() {
        val (key, message, signature) = signed("exchange hash".toByteArray())
        assertTrue(verify(key, message, signature))
    }

    @Test
    fun rejectsChangedMessage() {
        val (key, _, signature) = signed("exchange hash".toByteArray())
        assertFalse(verify(key, "exchange hasH".toByteArray(), signature))
    }

    @Test
    fun rejectsSignatureFromAnotherKey() {
        val (key, message, _) = signed("exchange hash".toByteArray())
        val (_, _, otherSignature) = signed("exchange hash".toByteArray())
        assertFalse(verify(key, message, otherSignature))
    }

    @Test
    fun isTheFirstEd25519SignatureProvider() {
        assertTrue(Signature.getInstance("Ed25519").provider === provider)
    }
}
