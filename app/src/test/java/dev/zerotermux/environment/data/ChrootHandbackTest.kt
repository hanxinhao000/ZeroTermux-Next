package dev.zerotermux.environment.data

import dev.zerotermux.runtime.TEST_TERMUX_APP
import dev.zerotermux.runtime.RuntimePaths
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The chroot → PRoot/chroot-ng ownership handback spec: one guarded `chown-tree` pass to
 * the app's own ids that adds only owner bits, and no spec without su. The pass itself,
 * immutable bits included, is covered by ZtRootChownTreeTest.
 */
class ChrootHandbackTest {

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
    fun handbackSpecIsOneGuardedChownTree() {
        val spec = ChrootHandback.handbackSpec(paths(), "/data/x/rootfs", uid = 10208, gid = 10208)!!
        assertEquals("/system/bin/su", spec.executable)
        assertEquals(listOf("--mount-master"), spec.arguments)
        assertEquals(mapOf("PATH" to "/system/bin:/system/xbin"), spec.environment)
        // u+rwx on directories and u+rw on files only add owner bits; the mount guard
        // runs in the same process as the chown.
        assertEquals(
            "exec /data/app/lib/arm64/libztroot.so chown-tree --guard /data/x/rootfs /data/x/rootfs " +
                "--to 10208:10208 --xdev --add-dir-mode 700 --add-file-mode 600\n",
            spec.stdinScript,
        )
    }

    @Test
    fun handbackSpecQuotesTheRootfsPath() {
        val script = ChrootHandback.handbackSpec(paths(), "/data/x/my env/rootfs", 1, 2)!!.stdinScript.orEmpty()
        assertEquals(true, script.contains("'/data/x/my env/rootfs' --to 1:2"))
    }

    @Test
    fun handbackSpecRequiresSu() {
        assertNull(ChrootHandback.handbackSpec(paths(su = null), "/data/x/rootfs", 1, 2))
    }
}
