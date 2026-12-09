package dev.zerotermux.environment

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The shared id table behind the catalog bucket, backup probe and SSH host icon: every id
 * spelling a source uses lands on the same [Distribution], and ids with no bucket return
 * null so each caller can pick its own fallback.
 */
class DistributionIdsTest {

    @Test
    fun catalogIdsMapToTheirBuckets() {
        val expected = mapOf(
            "debian" to Distribution.Debian,
            "ubuntu" to Distribution.Ubuntu,
            "alpine" to Distribution.Alpine,
            "kali" to Distribution.Kali,
            "archlinux" to Distribution.Arch,
            "fedora" to Distribution.Fedora,
            "rockylinux" to Distribution.Rocky,
            "opensuse" to Distribution.OpenSuse,
            "openeuler" to Distribution.OpenEuler,
            "voidlinux" to Distribution.Void,
            "termux" to Distribution.Termux,
        )
        expected.forEach { (id, bucket) -> assertEquals(id, bucket, distributionOfId(id)) }
    }

    @Test
    fun osReleaseIdsMapToTheirBuckets() {
        val expected = mapOf(
            "debian" to Distribution.Debian,
            "raspbian" to Distribution.Debian,
            "ubuntu" to Distribution.Ubuntu,
            "alpine" to Distribution.Alpine,
            "kali" to Distribution.Kali,
            "arch" to Distribution.Arch,
            "archarm" to Distribution.Arch,
            "fedora" to Distribution.Fedora,
            "rocky" to Distribution.Rocky,
            "opensuse" to Distribution.OpenSuse,
            "opensuse-tumbleweed" to Distribution.OpenSuse,
            "opensuse-leap" to Distribution.OpenSuse,
            "opensuse-slowroll" to Distribution.OpenSuse,
            "openEuler" to Distribution.OpenEuler,
            "openeuler" to Distribution.OpenEuler,
            "void" to Distribution.Void,
            "termux" to Distribution.Termux,
        )
        expected.forEach { (id, bucket) -> assertEquals(id, bucket, distributionOfId(id)) }
    }

    @Test
    fun matchingIsCaseAndWhitespaceInsensitive() {
        assertEquals(Distribution.OpenEuler, distributionOfId(" OpenEuler "))
        assertEquals(Distribution.OpenSuse, distributionOfId("openSUSE-Leap"))
    }

    @Test
    fun unknownIdsReturnNull() {
        assertNull(distributionOfId("linuxmint"))
        assertNull(distributionOfId("other"))
        assertNull(distributionOfId(""))
        assertNull(distributionOfId("   "))
        assertNull(distributionOfId(null))
    }
}
