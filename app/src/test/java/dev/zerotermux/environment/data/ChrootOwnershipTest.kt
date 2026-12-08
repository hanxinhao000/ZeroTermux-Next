package dev.zerotermux.environment.data

import dev.zerotermux.runtime.RuntimePaths
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The ownership manifest round-trip and the su scripts built from it: the restore must
 * chown the whole tree before any chmod (chown clears setuid bits), and both scripts must
 * refuse to exist without su on the device.
 */
class ChrootOwnershipTest {

    private fun paths(su: String? = "/system/bin/su") = RuntimePaths(
        nativeLibraryDir = "/data/app/lib/arm64",
        filesDir = "/data/user/0/dev.zerotermux/files",
        prootTempDir = "/data/user/0/dev.zerotermux/files/tmp",
        chrootNgTempDir = "/data/user/0/dev.zerotermux/files/cng-tmp",
        machine = "aarch64",
        suPath = su,
    )

    @Test
    fun manifestRoundTripsEntries() {
        val entries = listOf(
            ChrootOwnership.Entry("bin/sudo", uid = 0, gid = 0, mode = 0b100_111_101_101),
            ChrootOwnership.Entry("var/log", uid = 1, gid = 2, mode = 0b111_101_101),
        )
        val parsed = ChrootOwnership.manifestEntries(ChrootOwnership.manifestJson(entries))
        assertEquals(entries, parsed)
    }

    @Test
    fun restoreScriptChownsEverythingBeforeChmodding() {
        val script = ChrootOwnership.restoreScript(
            "/data/data/dev.zerotermux/files/envs/debian/rootfs",
            listOf(
                ChrootOwnership.Entry("bin/sudo", uid = 0, gid = 0, mode = 0b100_111_101_101),
                ChrootOwnership.Entry("var/log", uid = 1, gid = 2, mode = 0b010_111_101_000),
            ),
        )
        val lines = script.lines().filter { it.isNotBlank() }
        assertEquals("set -e", lines.first())
        assertTrue(lines[1].startsWith("chown -R 0:0 "))
        // Every chown precedes every chmod: chown would strip the bits chmod restores.
        val lastChown = lines.indexOfLast { it.startsWith("chown ") }
        val firstChmod = lines.indexOfFirst { it.startsWith("chmod ") }
        assertTrue(lastChown in 1 until firstChmod)
        assertTrue(lines.any { it == "chown 1:2 /data/data/dev.zerotermux/files/envs/debian/rootfs/var/log" })
        assertTrue(lines.any { it.startsWith("chmod 4755 ") })
        assertTrue(lines.any { it.startsWith("chmod 2750 ") })
    }

    @Test
    fun specsRequireSu() {
        assertNull(ChrootOwnership.restoreSpec(paths(su = null), "/tmp/x.sh"))
        assertNull(ChrootOwnership.deleteSpec(paths(su = null), "/tmp/env"))
        val restore = ChrootOwnership.restoreSpec(paths(), "/data/x/.restore-owners.sh")
        assertEquals("/system/bin/su", restore?.executable)
        assertEquals(listOf("-c", "sh /data/x/.restore-owners.sh"), restore?.arguments)
        val delete = ChrootOwnership.deleteSpec(paths(), "/data/x/environments/1")
        assertEquals(listOf("-c", "rm -rf /data/x/environments/1"), delete?.arguments)
    }
}
