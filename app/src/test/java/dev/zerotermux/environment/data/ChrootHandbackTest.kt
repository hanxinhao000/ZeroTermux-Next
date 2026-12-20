package dev.zerotermux.environment.data

import dev.zerotermux.runtime.TEST_TERMUX_APP
import dev.zerotermux.runtime.RuntimePaths
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The chroot → PRoot/chroot-ng ownership handback: the script must strip immutable
 * bits before chowning (they would EPERM the pass), hand the whole tree to the app
 * with link-safe chowns and owner-only chmods, and the spec must refuse to exist
 * without su and prove the mounts are gone before the script runs.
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
    fun scriptStripsImmutableBitsBeforeTheChown() {
        val lines = ChrootHandback.script("/data/x/rootfs", uid = 10208, gid = 10208)
            .lines().filter { it.isNotBlank() }
        assertEquals("set -e", lines.first())
        // pipefail keeps a find that dies mid-scan from passing as a complete chown.
        assertTrue(lines.contains("set -o pipefail"))
        val chattr = lines.indexOfFirst { it.startsWith("chattr ") }
        val chown = lines.indexOfFirst { it.contains("chown -h") }
        assertTrue(chattr in 1 until chown)
        assertEquals("chattr -i -R /data/x/rootfs 2>/dev/null || true", lines[chattr])
    }

    @Test
    fun scriptHandsTheWholeTreeToTheAppWithoutTouchingLinks() {
        val lines = ChrootHandback.script("/data/x/rootfs", uid = 10208, gid = 10208)
            .lines().filter { it.isNotBlank() }
        // The bulk pass is a find piped to xargs like the restore's: -xdev stays off
        // mounts on other filesystems, -print0/-0 keeps every name intact, and -h
        // chowns links instead of following them — the script never names a guest path.
        assertTrue(
            lines.any {
                it == "find /data/x/rootfs -xdev -print0 | xargs -0 -r chown -h 10208:10208"
            },
        )
        // Owner bits only: directories gain rwx, files gain rw; group, other and
        // the special bits stay as chown leaves them (files lose setuid/setgid,
        // directories keep theirs — see ChrootHandback's KDoc).
        assertTrue(
            lines.any {
                it == "find /data/x/rootfs -xdev -type d -print0 | xargs -0 -r chmod u+rwx"
            },
        )
        assertTrue(
            lines.any {
                it == "find /data/x/rootfs -xdev -type f -print0 | xargs -0 -r chmod u+rw"
            },
        )
        // chmod has no no-dereference form, so it must only ever name real files and
        // directories — the -type filters are what keep links out of its reach.
        lines.filter { it.contains("chmod ") }.forEach {
            assertTrue(it.contains("-type d") || it.contains("-type f"))
        }
    }

    @Test
    fun scriptQuotesTheRootfsPath() {
        val script = ChrootHandback.script("/data/x/my env/rootfs", uid = 1, gid = 2)
        assertTrue(script.contains("find '/data/x/my env/rootfs' -xdev"))
        assertTrue(script.contains("chattr -i -R '/data/x/my env/rootfs'"))
    }

    @Test
    fun handbackSpecRequiresSuAndVerifiesMountsFirst() {
        assertNull(ChrootHandback.handbackSpec(paths(su = null), "/tmp/x.sh", "/tmp/rootfs"))
        val spec = ChrootHandback.handbackSpec(
            paths(), "/data/x/.handback-owners.sh", "/data/x/rootfs",
        )
        assertEquals("/system/bin/su", spec?.executable)
        assertEquals(listOf("--mount-master"), spec?.arguments)
        // The same mount guard the restore and delete specs carry: su reads /proc/mounts
        // and refuses while anything is mounted under the rootfs.
        assertTrue(spec?.stdinScript.orEmpty().contains("done < /proc/mounts || exit 1"))
        assertTrue(spec?.stdinScript.orEmpty().endsWith("exec sh /data/x/.handback-owners.sh\n"))
        assertEquals(mapOf("PATH" to "/system/bin:/system/xbin"), spec?.environment)
    }
}
