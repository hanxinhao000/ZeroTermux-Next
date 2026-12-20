package dev.zerotermux.files.data

import dev.zerotermux.runtime.TEST_TERMUX_APP
import dev.zerotermux.files.FileFailure
import dev.zerotermux.files.FileKind
import dev.zerotermux.files.FileOperationException
import dev.zerotermux.runtime.LaunchSpec
import dev.zerotermux.runtime.RuntimePaths
import dev.zerotermux.runtime.data.ChrootLaunch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayOutputStream

class SuFileSystemTest {

    private fun testPaths(suPath: String? = "/system/bin/su") = RuntimePaths(
        nativeLibraryDir = "/data/app/lib/arm64",
        filesDir = "/data/user/0/dev.zerotermux/files",
        prootTempDir = "/data/user/0/dev.zerotermux/files/proot-tmp",
        chrootNgTempDir = "/data/user/0/dev.zerotermux/files/cng-tmp",
        suPath = suPath,
        environment = mapOf("PATH" to "/system/bin"),
        termuxApp = TEST_TERMUX_APP,
    )

    @Test
    fun singleQuoteEscapesQuotesNewlinesAndSpaces() {
        assertEquals("'hello world'", SuScripts.singleQuote("hello world"))
        assertEquals("'it'\\''s'", SuScripts.singleQuote("it's"))
        assertEquals("'line1\nline2'", SuScripts.singleQuote("line1\nline2"))
        assertEquals("''", SuScripts.singleQuote(""))
    }

    @Test
    fun normalizeDisplayPathClampsDotDotAtRoot() {
        assertEquals("/", SuFileSystem.normalizeDisplayPath("/"))
        assertEquals("/", SuFileSystem.normalizeDisplayPath("/../.."))
        assertEquals("/etc/hosts", SuFileSystem.normalizeDisplayPath("/a/../etc/./hosts"))
        assertEquals("/sdcard", SuFileSystem.normalizeDisplayPath("/../../sdcard/"))
    }

    @Test
    fun normalizeDisplayPathRejectsRelativeOrNul() {
        expectFailure(FileFailure.NotFound) { SuFileSystem.normalizeDisplayPath("relative/path") }
        expectFailure(FileFailure.NotFound) { SuFileSystem.normalizeDisplayPath("/bad\u0000name") }
    }

    @Test
    fun chrootMountRelativePathsHandlesAliasesAndEscapes() {
        val rootfs = "/data/data/dev.zerotermux/files/environments/1/rootfs"
        val mounts = """
            tmpfs /data/data/dev.zerotermux/files/environments/1/rootfs/proc tmpfs rw 0 0
            /dev/fuse /data/user/0/dev.zerotermux/files/environments/1/rootfs/sdcard fuse rw 0 0
            /dev/block/dm-0 /data_mirror/data_ce/null/0/dev.zerotermux/files/environments/1/rootfs/mnt/with\040space ext4 rw 0 0
            tmpfs /data/data/dev.zerotermux/files/environments/2/rootfs/proc tmpfs rw 0 0
        """.trimIndent()
        val rels = ChrootLaunch.mountRelativePaths(rootfs, mounts)
        assertEquals(setOf("/proc", "/sdcard", "/mnt/with space"), rels)
    }

    @Test
    fun parseListOutputHandlesNewlinesNonUtf8LinksAndMountPoints() = runBlocking {
        val mounts = "tmpfs /sdcard/mounted tmpfs rw 0 0\n"
        val baos = ByteArrayOutputStream()
        fun writeToken(bytes: ByteArray) {
            baos.write(bytes)
            baos.write(0)
        }
        fun writeStr(s: String) = writeToken(s.toByteArray(Charsets.UTF_8))

        writeStr(mounts)
        // 1) Regular file with newline in name
        writeStr("81b6|123|1700000000")
        writeStr("line1\nline2.txt")
        // 2) Directory that is a mount point
        writeStr("41ff|4096|1700000001")
        writeStr("mounted")
        // 3) File with non-UTF-8 bytes in name
        writeStr("81b6|5|1700000002")
        writeToken(byteArrayOf('b'.code.toByte(), 'a'.code.toByte(), 'd'.code.toByte(), 0xFF.toByte()))
        // 4) Symlink to directory with newline in target
        writeStr("a1ff|10|1700000003")
        writeStr("link_dir")
        writeStr("dir\ntarget")
        writeStr("1")

        val fakeRunner = RecordingRunner(onRun = {
            SuCommandResult(true, false, 0, baos.toByteArray(), "")
        })
        val fs = SuFileSystem.phone(pathsProvider = { testPaths() }, runner = fakeRunner)
        val entries = fs.list("/sdcard")

        assertEquals(4, entries.size)
        assertEquals("--mount-master", fakeRunner.specs.single().arguments.single())

        val f1 = entries[0]
        assertEquals("line1\nline2.txt", f1.name)
        assertEquals("/sdcard/line1\nline2.txt", f1.path)
        assertEquals(FileKind.File, f1.kind)
        assertEquals(123L, f1.sizeBytes)
        assertEquals(1700000000_000L, f1.modifiedAt)
        assertFalse(f1.mountPoint)

        val d2 = entries[1]
        assertEquals("mounted", d2.name)
        assertEquals(FileKind.Directory, d2.kind)
        assertNull(d2.sizeBytes)
        assertTrue(d2.mountPoint)

        val f3 = entries[2]
        assertEquals(FileKind.File, f3.kind)
        assertTrue(f3.name.contains('\uFFFD'))

        val l4 = entries[3]
        assertEquals(FileKind.Link, l4.kind)
        assertEquals("dir\ntarget", l4.linkTarget)
        assertTrue(l4.linkToDirectory)
    }

    @Test
    fun chrootListMarksAliasedMountPoint() = runBlocking {
        val rootfs = "/data/data/dev.zerotermux/files/environments/7/rootfs"
        val mounts = "/dev/fuse /data/user/0/dev.zerotermux/files/environments/7/rootfs/sdcard fuse rw 0 0\n"
        val baos = ByteArrayOutputStream()
        fun writeStr(s: String) {
            baos.write(s.toByteArray(Charsets.UTF_8))
            baos.write(0)
        }
        writeStr(mounts)
        writeStr("41ff|4096|1700000010")
        writeStr("sdcard")

        val fakeRunner = RecordingRunner(onRun = {
            SuCommandResult(true, false, 0, baos.toByteArray(), "")
        })
        val fs = SuFileSystem.chroot(rootfs, busy = { false }, pathsProvider = { testPaths() }, runner = fakeRunner)
        val entries = fs.list("/")
        assertEquals(1, entries.size)
        assertEquals("/sdcard", entries[0].path)
        assertTrue(entries[0].mountPoint)
    }

    @Test
    fun failureMappingCoversSuAndCommandErrors() {
        assertEquals(FileFailure.NotFound, SuFileSystem.mapFailure(1, "stat: '/x': No such file or directory").failure)
        assertEquals(FileFailure.AlreadyExists, SuFileSystem.mapFailure(1, "mkdir: '/x': File exists").failure)
        assertEquals(FileFailure.PermissionDenied, SuFileSystem.mapFailure(1, "cat: '/x': Permission denied").failure)
        assertEquals(FileFailure.PermissionDenied, SuFileSystem.mapFailure(1, "rm: Read-only file system").failure)
        assertEquals(FileFailure.NoSpace, SuFileSystem.mapFailure(1, "cat: write error: No space left on device").failure)
        assertEquals(FileFailure.Failed, SuFileSystem.mapFailure(1, "mv: invalid cross-device link").failure)
        assertEquals(FileFailure.PermissionDenied, SuFileSystem.mapFailure(1, "su: uid 10214 not allowed to su").failure)
        assertEquals(FileFailure.PermissionDenied, SuFileSystem.mapFailure(1, "").failure)
    }

    @Test
    fun missingOrTimedOutSuMapsToPermissionDenied() = runBlocking {
        val noSu = SuFileSystem.phone(pathsProvider = { testPaths(suPath = null) })
        expectSuspendFailure(FileFailure.PermissionDenied) { noSu.list("/") }

        val timeoutRunner = RecordingRunner(onRun = {
            SuCommandResult(spawned = true, timedOut = true, exitCode = null, stdout = ByteArray(0), stderr = "")
        })
        val timedOutFs = SuFileSystem.phone(pathsProvider = { testPaths() }, runner = timeoutRunner)
        expectSuspendFailure(FileFailure.PermissionDenied) { timedOutFs.list("/") }
    }

    @Test
    fun chrootWritesFailWithBusyWhenBusy() = runBlocking {
        val runner = RecordingRunner(onRun = {
            throw AssertionError("su should not run when busy")
        })
        val fs = SuFileSystem.chroot(
            rootfs = "/data/user/0/dev.zerotermux/files/environments/1/rootfs",
            busy = { true },
            pathsProvider = { testPaths() },
            runner = runner,
        )
        expectSuspendFailure(FileFailure.Busy) { fs.makeDirectory("/test") }
        expectSuspendFailure(FileFailure.Busy) { fs.rename("/a", "/b") }
        expectSuspendFailure(FileFailure.Busy) { fs.delete("/a") }
        expectSuspendFailure(FileFailure.Busy) { fs.makeLink("/a", "/b") }
        expectSuspendFailure(FileFailure.Busy) { fs.write("/a", false) {} }
    }

    @Test
    fun deleteFailsWithMountPointBeforeRunningRm() = runBlocking {
        val runner = RecordingRunner(onRun = { spec ->
            val script = spec.stdinScript.orEmpty()
            if ("exit 0" in script) {
                SuCommandResult(true, false, 1, ByteArray(0), "Mounts remain under /data/local/tmp/t")
            } else {
                throw AssertionError("rm script must not run when mount guard fails")
            }
        })
        val fs = SuFileSystem.phone(pathsProvider = { testPaths() }, runner = runner)
        expectSuspendFailure(FileFailure.MountPoint) { fs.delete("/data/local/tmp/t") }
        assertEquals(1, runner.specs.size)
    }

    @Test
    fun cancelledWriteRunsTempCleanup() = runBlocking {
        val runner = RecordingRunner(
            onRun = { SuCommandResult(true, false, 0, ByteArray(0), "") },
            onStreamWrite = { _, _ -> throw CancellationException("cancelled") },
        )
        val fs = SuFileSystem.phone(pathsProvider = { testPaths() }, runner = runner)
        var cancelled = false
        try {
            fs.write("/data/local/tmp/test.bin", false) {}
        } catch (_: CancellationException) {
            cancelled = true
        }
        assertTrue(cancelled)
        assertTrue(runner.specs.any { it.stdinScript?.contains("rm -f -- '/data/local/tmp/.zt-tmp-") == true })
    }

    private class RecordingRunner(
        private val onRun: (LaunchSpec) -> SuCommandResult = {
            SuCommandResult(true, false, 0, ByteArray(0), "")
        },
        private val onStreamWrite: suspend (LaunchSpec, suspend (suspend (ByteArray, Int) -> Unit) -> Unit) -> SuCommandResult = { _, _ ->
            SuCommandResult(true, false, 0, ByteArray(0), "")
        },
    ) : SuCommandRunner {
        val specs = mutableListOf<LaunchSpec>()

        override suspend fun run(spec: LaunchSpec, timeoutMs: Long): SuCommandResult {
            specs += spec
            return onRun(spec)
        }

        override suspend fun streamRead(
            spec: LaunchSpec,
            idleTimeoutMs: Long,
            sink: suspend (ByteArray, Int) -> Unit,
        ): SuReadResult {
            specs += spec
            return SuReadResult(true, false, 0, 0L, "")
        }

        override suspend fun streamWrite(
            spec: LaunchSpec,
            timeoutMs: Long,
            source: suspend (suspend (ByteArray, Int) -> Unit) -> Unit,
        ): SuCommandResult {
            specs += spec
            return onStreamWrite(spec, source)
        }
    }

    private inline fun expectFailure(expected: FileFailure, block: () -> Unit) {
        try {
            block()
            fail("Expected $expected")
        } catch (e: FileOperationException) {
            assertEquals(expected, e.failure)
        }
    }

    private suspend inline fun expectSuspendFailure(expected: FileFailure, block: suspend () -> Unit) {
        try {
            block()
            fail("Expected $expected")
        } catch (e: FileOperationException) {
            assertEquals(expected, e.failure)
        }
    }
}
