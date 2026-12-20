package dev.zerotermux.environment.data

import dev.zerotermux.runtime.TEST_TERMUX_APP
import dev.zerotermux.environment.RuntimeKind
import dev.zerotermux.runtime.RuntimePaths
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * The ownership manifest round-trip, the list `ztroot apply-manifest` reads and the su
 * specs built from them. What the program does with the entries is covered by
 * ZtRootApplyManifestTest against the real program.
 */
class ChrootOwnershipTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private fun paths(su: String? = "/system/bin/su") = RuntimePaths(
        nativeLibraryDir = "/data/app/lib/arm64",
        filesDir = "/data/user/0/dev.zerotermux/files",
        prootTempDir = "/data/user/0/dev.zerotermux/files/tmp",
        chrootNgTempDir = "/data/user/0/dev.zerotermux/files/cng-tmp",
        suPath = su,
        environment = mapOf("PATH" to "/system/bin:/system/xbin"),
        termuxApp = TEST_TERMUX_APP,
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
    fun manifestListHasFourNulTerminatedFieldsPerEntry() {
        val entries = listOf(
            ChrootOwnership.Entry("bin/sudo", uid = 0, gid = 0, mode = 0b100_111_101_101),
            ChrootOwnership.Entry("var/log/with space\nand newline", uid = 100, gid = 4, mode = 0x1ED),
        )
        val fields = ChrootOwnership.manifestList(entries).toString(Charsets.UTF_8).split('\u0000')
        // The trailing NUL leaves one empty element behind.
        assertEquals(
            listOf("0", "0", "2541", "bin/sudo", "100", "4", "493", "var/log/with space\nand newline", ""),
            fields,
        )
    }

    @Test
    fun emptyManifestListIsEmpty() {
        assertEquals(0, ChrootOwnership.manifestList(emptyList()).size)
    }

    @Test
    fun malformedManifestJsonThrows() {
        assertThrows(org.json.JSONException::class.java) { ChrootOwnership.manifestEntries("{") }
    }

    @Test
    fun chrootRestoreStaysPendingUntilTheMarkerLands() {
        val envDir = temporaryFolder.newFolder("env")
        // Only chroot owes the restore; the other runtimes never run it.
        assertTrue(chrootRestorePending(envDir, RuntimeKind.Chroot))
        assertFalse(chrootRestorePending(envDir, RuntimeKind.PRoot))
        assertFalse(chrootRestorePending(envDir, RuntimeKind.ChrootNg))
        assertFalse(chrootRestorePending(envDir, RuntimeKind.Termux))
        File(envDir, ChrootOwnership.RESTORED_NAME).writeText("")
        assertFalse(chrootRestorePending(envDir, RuntimeKind.Chroot))
    }

    @Test
    fun restoreSpecIsOneGuardedChainInTheMountMasterNamespace() {
        val spec = ChrootOwnership.restoreSpec(
            paths(), "/data/x/rootfs", File("/data/x/.restore-owners.list"), File("/data/x/.restore-relink.list"),
        )!!
        assertEquals("/system/bin/su", spec.executable)
        assertEquals(listOf("--mount-master"), spec.arguments)
        assertEquals(mapOf("PATH" to "/system/bin:/system/xbin"), spec.environment)
        val program = "/data/app/lib/arm64/libztroot.so"
        // The mount guard rides on the first command, so it runs in the process that
        // re-owns the tree; the chain stops at the first failure.
        assertEquals(
            "$program chown-tree --guard /data/x/rootfs /data/x/rootfs --to 0:0 --xdev --skip .rurienv " +
                "--top-mode 755 && " +
                "$program apply-manifest /data/x/rootfs /data/x/.restore-owners.list && " +
                "$program relink /data/x/.restore-relink.list\n",
            spec.stdinScript,
        )
    }

    @Test
    fun restoreSpecOmitsRelinkWhenThereIsNothingToLink() {
        val script = ChrootOwnership.restoreSpec(
            paths(), "/data/x/rootfs", File("/data/x/.restore-owners.list"), null,
        )!!.stdinScript.orEmpty()
        assertFalse(script.contains("relink"))
        assertTrue(script.contains("apply-manifest"))
    }

    @Test
    fun restoreSpecQuotesPathsWithSpaces() {
        val script = ChrootOwnership.restoreSpec(
            paths(), "/data/my envs/rootfs", File("/data/my envs/.restore-owners.list"), null,
        )!!.stdinScript.orEmpty()
        assertTrue(script.contains("--guard '/data/my envs/rootfs' '/data/my envs/rootfs'"))
    }

    @Test
    fun deleteSpecGuardsTheWholeDirectoryAndRemovesItWithOneProcess() {
        val spec = ChrootOwnership.deleteSpec(paths(), "/data/x/environments/1")!!
        assertEquals(listOf("--mount-master"), spec.arguments)
        assertEquals(
            "exec /data/app/lib/arm64/libztroot.so rm-tree --guard /data/x/environments/1 /data/x/environments/1\n",
            spec.stdinScript,
        )
    }

    @Test
    fun specsRequireSu() {
        assertNull(ChrootOwnership.restoreSpec(paths(su = null), "/tmp/rootfs", File("/tmp/x.list"), null))
        assertNull(ChrootOwnership.deleteSpec(paths(su = null), "/tmp/env"))
    }
}
