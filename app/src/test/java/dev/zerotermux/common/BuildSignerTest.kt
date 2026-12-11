package dev.zerotermux.common

import java.security.MessageDigest
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The fingerprint comparison behind [BuildSigner.verified]: any listed certificate passes. */
class BuildSignerTest {

    private fun fingerprint(certificate: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(certificate)
            .joinToString("") { "%02x".format(it) }

    private val current = byteArrayOf(1, 2, 3)
    private val rotated = byteArrayOf(9, 8, 7)
    private val stranger = byteArrayOf(4, 5, 6)

    @Test
    fun matchingFingerprintPasses() {
        assertTrue(BuildSigner.matches(listOf(current), listOf(fingerprint(current))))
    }

    @Test
    fun differentFingerprintFails() {
        assertFalse(BuildSigner.matches(listOf(current), listOf(fingerprint(stranger))))
    }

    @Test
    fun emptyExpectedListFails() {
        assertFalse(BuildSigner.matches(listOf(current), emptyList()))
        assertFalse(BuildSigner.matches(listOf(current), listOf("", "   ")))
    }

    @Test
    fun anyExpectedFingerprintPasses() {
        assertTrue(
            BuildSigner.matches(
                listOf(current),
                listOf(fingerprint(stranger), fingerprint(current)),
            ),
        )
        assertFalse(
            BuildSigner.matches(
                listOf(current),
                listOf(fingerprint(stranger), fingerprint(rotated)),
            ),
        )
    }

    @Test
    fun caseAndWhitespaceInExpectedAreIgnored() {
        val messy = "  ${fingerprint(current).uppercase()} , ${fingerprint(stranger)}"
        assertTrue(BuildSigner.matches(listOf(current), messy.split(',')))
    }

    @Test
    fun certificateFromRotationHistoryPasses() {
        assertTrue(
            BuildSigner.matches(
                listOf(current, rotated),
                listOf(fingerprint(rotated)),
            ),
        )
        assertFalse(
            BuildSigner.matches(
                listOf(current, rotated),
                listOf(fingerprint(stranger)),
            ),
        )
    }
}
