package dev.zerotermux.app

import dev.zerotermux.runtime.RuntimePaths
import dev.zerotermux.runtime.TEST_TERMUX_APP
import java.nio.file.Paths
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The root scripts of the full data package call `libztroot.so` and name no device program but tar. */
class FullBackupSuScriptsTest {
    private val program = "/data/app/lib/libztroot.so"
    private val base = Paths.get("/data/user/0/dev.zerotermux")

    private fun paths(su: String? = "/system/bin/su") = RuntimePaths(
        nativeLibraryDir = "/data/app/lib",
        filesDir = "/data/user/0/dev.zerotermux/files",
        prootTempDir = "/data/user/0/dev.zerotermux/files/tmp",
        chrootNgTempDir = "/data/user/0/dev.zerotermux/files/cng-tmp",
        suPath = su,
        environment = mapOf("PATH" to "/system/bin:/system/xbin"),
        termuxApp = TEST_TERMUX_APP,
    )

    @Test
    fun `the size is measured by one ztroot call`() {
        val spec = FullBackupSuScripts.size(paths(), base, listOf("files/a b", "cache"))!!
        assertEquals("exec $program size /data/user/0/dev.zerotermux 'files/a b' cache\n", spec.stdinScript)
        assertTrue(spec.arguments.isEmpty())
    }

    @Test
    fun `without su there is no script`() {
        assertNull(FullBackupSuScripts.size(paths(su = null), base, listOf("files")))
        assertNull(FullBackupSuScripts.linkTimes(paths(su = null), base, "/l"))
    }

    @Test
    fun `packing guards every root, leaves the sockets out and reads the list with tar`() {
        val script = FullBackupSuScripts.pack(paths(), base, listOf("files/environments/3/rootfs", "files/x"), "/d/su-roots.txt", "/d/su-sockets.xcl")
        assertEquals(
            "cd /data/user/0/dev.zerotermux || exit 1\n" +
                "$program list-sockets --guard /data/user/0/dev.zerotermux/files/environments/3/rootfs " +
                "--guard /data/user/0/dev.zerotermux/files/x /d/su-sockets.xcl /data/user/0/dev.zerotermux " +
                "files/environments/3/rootfs files/x >&2 || exit \$?\n" +
                "exec tar -X /d/su-sockets.xcl -cf - -T /d/su-roots.txt\n",
            script,
        )
        for (word in listOf("find", "awk", "du ", "cat ", "chown", "chcon", "touch", "ls ")) {
            assertFalse("the script must not call $word: $script", script.contains(word))
        }
    }

    @Test
    fun `unpacking gives each root back to the app or only relabels a rootfs`() {
        val script = FullBackupSuScripts.unpack(
            paths(), base, listOf("files/environments/3/rootfs", "files/environments/3/.root-used", "files/plugin-data"), "READY",
        )
        assertEquals(
            "{\n" +
                "cd /data/user/0/dev.zerotermux || exit 1\n" +
                "printf 'READY\\n'\n" +
                "tar -xpf -\n" +
                "rc=\$?\n" +
                "[ \$rc = 0 ] || exit \$rc\n" +
                "$program chown-tree /data/user/0/dev.zerotermux/files/environments/3/rootfs --context-like /data/user/0/dev.zerotermux || exit \$?\n" +
                "$program chown-tree /data/user/0/dev.zerotermux/files/environments/3/.root-used --like /data/user/0/dev.zerotermux || exit \$?\n" +
                "$program chown-tree /data/user/0/dev.zerotermux/files/plugin-data --like /data/user/0/dev.zerotermux || exit \$?\n" +
                "exit 0\n" +
                "}\n",
            script,
        )
        for (word in listOf("chown ", "chcon", "stat ", "ls ", "awk")) {
            assertFalse("the script must not call $word: $script", script.contains(word))
        }
    }

    @Test
    fun `a base with a space is quoted for the shell`() {
        val script = FullBackupSuScripts.unpack(paths(), Paths.get("/data/my app"), listOf("files/a"), "READY")
        assertTrue(script.contains("cd '/data/my app' || exit 1\n"))
        assertTrue(script.contains("chown-tree '/data/my app/files/a' --like '/data/my app'"))
    }

    @Test
    fun `link times are set from a list file`() {
        val spec = FullBackupSuScripts.linkTimes(paths(), base, "/d/su-links.bin")!!
        assertEquals("exec $program utimes /data/user/0/dev.zerotermux /d/su-links.bin\n", spec.stdinScript)
        assertNotNull(spec.executable)
    }

    @Test
    fun `a mount under a root is told apart from other failures by the structured line`() {
        val line = "ztroot-error cmd=list-sockets step=mounts errno=EBUSY subject=/d message=Device or resource busy\n"
        val mounted = FullBackupSuScripts.failure(1, "PROGRESS 4 0\n$line")
        assertTrue(mounted.mountsRemain)
        val other = FullBackupSuScripts.failure(1, "tar: short read\n")
        assertFalse(other.mountsRemain)
        assertTrue(other.message!!.contains("tar: short read"))
    }

    @Test
    fun `the socket log does not push the error out of the message`() {
        val sockets = (1..100).joinToString("") { "SOCKET files/some/long/path/number-$it.sock\n" }
        val failure = FullBackupSuScripts.failure(1, sockets + "tar: cannot read x\n")
        assertTrue(failure.message!!.contains("tar: cannot read x"))
        assertFalse(failure.message!!.contains("SOCKET"))
    }

    @Test
    fun `a refused su is reported as denied`() {
        assertTrue(FullBackupSuScripts.failure(13, "su: Permission denied\n").denied)
        assertFalse(FullBackupSuScripts.failure(1, "su: Permission denied\n").denied)
        assertFalse(FullBackupSuScripts.failure(13, "other\n").denied)
    }
}
