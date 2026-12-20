package dev.zerotermux.environment.data

import dev.zerotermux.runtime.TEST_TERMUX_APP
import dev.zerotermux.environment.RuntimeKind
import dev.zerotermux.runtime.RuntimePaths
import java.io.File
import java.nio.file.FileSystems
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import dev.zerotermux.verify.runTestProcess

/**
 * The ownership manifest round-trip and the su scripts built from it: the restore must
 * chown the whole tree before any chmod (chown clears setuid bits), every chown must be
 * link-safe because the script runs as root on the host, and both scripts must refuse to
 * exist without su on the device.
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

    private fun assumePosix() {
        assumeTrue(
            "symlinks need a POSIX filesystem",
            FileSystems.getDefault().supportedFileAttributeViews().contains("posix"),
        )
    }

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
    fun restorePlanChownsEverythingBeforeChmodding() {
        val rootfs = temporaryFolder.newFolder("rootfs")
        File(rootfs, "bin").mkdirs()
        File(rootfs, "bin/sudo").writeText("x")
        File(rootfs, "var/log").mkdirs()
        val plan = ChrootOwnership.planRestore(
            rootfs,
            listOf(
                ChrootOwnership.Entry("bin/sudo", uid = 0, gid = 0, mode = 0b100_111_101_101),
                ChrootOwnership.Entry("var/log", uid = 1, gid = 2, mode = 0b010_111_101_000),
            ),
        )
        assertTrue(plan.dropped.isEmpty())
        val lines = plan.script.lines().filter { it.isNotBlank() }
        assertEquals("set -e", lines.first())
        // pipefail keeps a find that dies mid-scan from passing as a complete chown.
        assertTrue(lines.contains("set -o pipefail"))
        // The bulk pass is a find piped to xargs: -xdev stays off bind mounts, and
        // .rurienv — ruri's immutable tracking file — is pruned because chowning it
        // fails even as root. Names go through -print0/-0 so no path is mangled, and
        // xargs — not find's -exec {} +, whose ARG_MAX budget overflows on big
        // rootfs — batches chown under the execve limit.
        val bulk = lines.first { it.startsWith("find ") }
        assertTrue(bulk.startsWith("find ${rootfs.path} -xdev "))
        assertTrue(bulk.contains("-name .rurienv -prune"))
        assertTrue(bulk.endsWith("-o -print0 | xargs -0 -r chown -h 0:0"))
        // chmod 755 on the top runs before the chown pass so a mid-script failure
        // cannot strand the app outside its own rootfs.
        val topChmod = lines.indexOfFirst { it == "chmod 755 ${rootfs.path}" }
        assertTrue(topChmod in 1 until lines.indexOf(bulk))
        // Every per-entry chown precedes every per-entry chmod: chown would strip
        // the setuid/setgid bits chmod restores.
        val lastChown = lines.indexOfLast { it.startsWith("chown ") }
        val firstChmod = lines.indexOfFirst {
            it.startsWith("chmod ") && it != "chmod 755 ${rootfs.path}"
        }
        assertTrue(lastChown in 1 until firstChmod)
        assertTrue(lines.any { it == "chown -h 1:2 ${rootfs.path}/var/log" })
        assertTrue(lines.any { it.startsWith("chmod 4755 ") })
        assertTrue(lines.any { it.startsWith("chmod 2750 ") })
    }

    @Test
    fun restoreSpecGuardsMountsAndPlanChmodsTheTopBeforeChowning() {
        // The bulk chown must never see a mount under the rootfs: chowning a
        // mountpoint writes into the mounted filesystem — a dead fuse bind
        // fails the whole pass — and -xdev only stops find descending, not the
        // mountpoint entry itself or same-device binds. The guard is not in
        // the script itself: restoreSpec wraps it in the same su command — in
        // the mount-master namespace, where the app's own /proc/mounts cannot
        // see the mounts — right before `sh` starts this script, matching the
        // path tail every spelling (/data/data, /data/user/0, /data_mirror)
        // shares. chmod 755 on the top directory runs before the chown pass so
        // a later failure cannot leave the app locked out of its own rootfs.
        val rootfs = File(temporaryFolder.root, "files/environments/6/rootfs")
        rootfs.mkdirs()
        val plan = ChrootOwnership.planRestore(rootfs, emptyList())
        val lines = plan.script.lines()
        // One guard, one place: the script itself names no mount check — the
        // su wrapper's guard is the only scan, so the two can never disagree.
        assertFalse("the plan script must not carry its own mount scan", plan.script.contains("/proc/mounts"))
        val topChmod = lines.indexOfFirst { it.startsWith("chmod 755 ") }
        val bulk = lines.indexOfFirst { it.startsWith("find ") }
        assertTrue("chmod 755 must precede the bulk chown", topChmod in 1 until bulk)
        val script = ChrootOwnership.restoreSpec(paths(), "/data/x/.restore-owners.sh", rootfs.path)
            ?.stdinScript.orEmpty()
        assertTrue(script.contains("done < /proc/mounts || exit 1"))
        assertTrue(script.contains("\"/files/environments/6/rootfs\""))
        assertTrue(script.contains("\"/files/environments/6/rootfs/\""))
        assertTrue(script.endsWith("exec sh /data/x/.restore-owners.sh\n"))
    }

    @Test
    fun restorePlanStripsImmutableBitsBeforeAnyChmodOrChown() {
        // A guest running as root can flag any file immutable; chown and chmod
        // then fail with EPERM even as root and `set -e` aborts the pass, leaving
        // the environment at "ownership could not be restored" forever. The
        // script clears flags recursively first — restoreSpec's mount guard has
        // already proven nothing under the rootfs is mounted before `sh` starts
        // this script — and a failed chattr aborts with its diagnostics, the
        // same contract deleteCommand keeps.
        val rootfs = File(temporaryFolder.root, "files/environments/7/rootfs")
        rootfs.mkdirs()
        val plan = ChrootOwnership.planRestore(rootfs, emptyList())
        val lines = plan.script.lines()
        val strip = lines.indexOfFirst { it.startsWith("if command -v chattr") }
        val topChmod = lines.indexOfFirst { it.startsWith("chmod 755 ") }
        val bulk = lines.indexOfFirst { it.startsWith("find ") }
        assertTrue("the script must strip immutable bits", strip >= 0)
        assertTrue("stripping must precede the first chmod", strip < topChmod)
        assertTrue("stripping must precede the bulk chown", strip < bulk)
        val line = lines[strip]
        assertTrue(line.contains("chattr -i -R ${rootfs.path}"))
        assertTrue(line.contains("command -v chattr"))
        assertTrue(line.contains("||"))
        assertTrue(line.contains("exit 1"))
    }

    @Test
    fun everyChownInTheScriptIsLinkSafe() {
        val rootfs = temporaryFolder.newFolder("rootfs")
        File(rootfs, "bin/sudo").apply { parentFile.mkdirs() }.writeText("x")
        File(rootfs, "var/log").mkdirs()
        val plan = ChrootOwnership.planRestore(
            rootfs,
            listOf(
                ChrootOwnership.Entry("bin/sudo", uid = 0, gid = 1, mode = 0b100_111_101_101),
                ChrootOwnership.Entry("var/log", uid = 1, gid = 2, mode = 0b111_101_101),
            ),
        )
        val chowns = plan.script.lines().filter { it.startsWith("chown ") }
        assertTrue(chowns.isNotEmpty())
        chowns.forEach {
            assertTrue("chown without -h: $it", it.startsWith("chown -h ") || it.startsWith("chown -R -h "))
        }
    }

    @Test
    fun linkEntryKeepsChownButNeverGetsChmod() {
        assumePosix()
        val rootfs = temporaryFolder.newFolder("rootfs")
        File(rootfs, "etc").mkdirs()
        val outside = temporaryFolder.newFile("outside-passwd")
        Files.createSymbolicLink(File(rootfs, "etc/mtab").toPath(), outside.toPath())
        val entry = ChrootOwnership.Entry(
            "etc/mtab", uid = 1, gid = 2, mode = 0b100_111_101_101,
        )
        val plan = ChrootOwnership.planRestore(rootfs, listOf(entry))
        assertTrue(plan.dropped.isEmpty())
        val lines = plan.script.lines()
        // -h makes the chown land on the link itself; chmod has no such form, so the
        // entry's special bits are simply never restored.
        assertTrue(lines.any { it == "chown -h 1:2 ${rootfs.path}/etc/mtab" })
        assertFalse(lines.any { it.startsWith("chmod ") && it.contains("etc/mtab") })
        assertFalse("the script must never name the link's target", plan.script.contains(outside.path))
    }

    @Test
    fun entryBelowASymlinkedDirectoryIsDropped() {
        assumePosix()
        val rootfs = temporaryFolder.newFolder("rootfs")
        val outside = temporaryFolder.newFolder("outside")
        File(outside, "x").writeText("host file")
        // usr/lib is a planted absolute link: chown/chmod on usr/lib/x would hit the host.
        Files.createSymbolicLink(File(rootfs, "usr").toPath(), outside.toPath())
        val entry = ChrootOwnership.Entry("usr/x", uid = 1, gid = 1, mode = 0b111_111_101_101)
        val plan = ChrootOwnership.planRestore(rootfs, listOf(entry))
        assertEquals(listOf(entry), plan.dropped)
        assertFalse(plan.script.contains("usr/x"))
        assertFalse(plan.script.contains(outside.path))
    }

    @Test
    fun entryBelowALinkStayingInsideRootfsIsStillDropped() {
        assumePosix()
        val rootfs = temporaryFolder.newFolder("rootfs")
        File(rootfs, "real/bin").mkdirs()
        File(rootfs, "real/bin/tool").writeText("x")
        // Even a link whose target stays inside the root is refused: the rule is
        // "no symlinked parent", not "resolve and hope".
        Files.createSymbolicLink(File(rootfs, "usr").toPath(), File(rootfs, "real").toPath())
        val entry = ChrootOwnership.Entry("usr/bin/tool", uid = 1, gid = 1, mode = 0)
        val plan = ChrootOwnership.planRestore(rootfs, listOf(entry))
        assertEquals(listOf(entry), plan.dropped)
    }

    @Test
    fun missingAndEscapingPathsAreDropped() {
        val rootfs = temporaryFolder.newFolder("rootfs")
        File(rootfs, "present").writeText("x")
        val entries = listOf(
            ChrootOwnership.Entry("gone", uid = 1, gid = 1, mode = 0),
            ChrootOwnership.Entry("../escape", uid = 1, gid = 1, mode = 0),
            ChrootOwnership.Entry("/absolute", uid = 1, gid = 1, mode = 0),
            ChrootOwnership.Entry("a//b", uid = 1, gid = 1, mode = 0),
            ChrootOwnership.Entry("a/./b", uid = 1, gid = 1, mode = 0),
            ChrootOwnership.Entry("back\\slash", uid = 1, gid = 1, mode = 0),
        )
        val plan = ChrootOwnership.planRestore(rootfs, entries)
        assertEquals(entries.toSet(), plan.dropped.toSet())
        assertTrue(plan.script.lines().none { it.contains("gone") || it.contains("escape") })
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
    fun specsRequireSu() {
        assertNull(ChrootOwnership.restoreSpec(paths(su = null), "/tmp/x.sh", "/tmp/rootfs"))
        assertNull(ChrootOwnership.deleteSpec(paths(su = null), "/tmp/env"))
        val restore = ChrootOwnership.restoreSpec(paths(), "/data/x/.restore-owners.sh", "/data/x/rootfs")
        assertEquals("/system/bin/su", restore?.executable)
        // The command reaches su's stdin shell as `exec …`; su gets the app environment.
        assertEquals(listOf("--mount-master"), restore?.arguments)
        assertTrue(restore?.stdinScript.orEmpty().contains("done < /proc/mounts || exit 1"))
        assertTrue(restore?.stdinScript.orEmpty().endsWith("exec sh /data/x/.restore-owners.sh\n"))
        assertEquals(mapOf("PATH" to "/system/bin:/system/xbin"), restore?.environment)
        val delete = ChrootOwnership.deleteSpec(paths(), "/data/x/environments/1")
        assertEquals(listOf("--mount-master"), delete?.arguments)
        assertTrue(delete?.stdinScript.orEmpty().contains("done < /proc/mounts || exit 1"))
        // Immutable bits go first: ruri's .rurienv survives even root's rm without it.
        // A failed chattr must abort the script nonzero with its diagnostics intact —
        // swallowing it leaves immutable files behind and rm -rf half-deletes the tree.
        val script = delete?.stdinScript.orEmpty()
        assertTrue(script.contains("chattr -i -R /data/x/environments/1"))
        assertFalse(script.contains("chattr -i -R /data/x/environments/1 2>/dev/null"))
        assertTrue(script.contains("||"))
        assertTrue(script.indexOf("chattr") < script.indexOf("exec rm -rf"))
        assertTrue(script.endsWith("exec rm -rf /data/x/environments/1\n"))
    }

    // region deleteCommand

    private fun runDeleteCommand(dir: File, path: String): Int {
        val result = runTestProcess(
            listOf("/bin/sh", "-c", ChrootOwnership.deleteCommand(dir.absolutePath)),
            mergeStderr = true,
            environment = mapOf("PATH" to path),
        ) ?: error("/bin/sh did not start")
        return result.exitCode
    }

    private fun stubBin(name: String, body: String): File {
        val bin = temporaryFolder.newFolder("bin-${System.nanoTime()}")
        return File(bin, name).apply {
            writeText("#!/bin/sh\n$body\n")
            setExecutable(true)
        }.parentFile!!
    }

    @Test
    fun `delete command aborts nonzero when chattr fails`() {
        val dir = temporaryFolder.newFolder("env")
        File(dir, "keep.txt").writeText("x")
        val bin = stubBin("chattr", "exit 1")
        val exit = runDeleteCommand(dir, "$bin:/usr/bin:/bin")
        // rm -rf must never run: the tree stays for the retry the failure invites.
        assertNotEquals(0, exit)
        assertTrue(File(dir, "keep.txt").isFile)
    }

    @Test
    fun `delete command removes the tree when chattr succeeds`() {
        val dir = temporaryFolder.newFolder("env")
        File(dir, "keep.txt").writeText("x")
        val bin = stubBin("chattr", "exit 0")
        val exit = runDeleteCommand(dir, "$bin:/usr/bin:/bin")
        assertEquals(0, exit)
        assertFalse(dir.exists())
    }

    @Test
    fun `delete command proceeds without chattr on the device`() {
        val dir = temporaryFolder.newFolder("env")
        File(dir, "keep.txt").writeText("x")
        // A PATH with rm but no chattr: devices whose toybox lacks the applet must
        // still delete — immutable leftovers then fail rm honestly, as before.
        val bin = temporaryFolder.newFolder("bin-no-chattr")
        Files.createSymbolicLink(File(bin, "rm").toPath(), File("/bin/rm").toPath())
        val exit = runDeleteCommand(dir, bin.absolutePath)
        assertEquals(0, exit)
        assertFalse(dir.exists())
    }

    // endregion
}
