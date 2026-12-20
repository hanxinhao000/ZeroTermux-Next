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
import java.io.File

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

    private fun error(errno: String, step: String = "open") =
        "ztroot-error cmd=x step=$step errno=$errno subject=/x message=text\n"

    @Test
    fun failureMappingFollowsTheProgramsErrnoName() {
        assertEquals(FileFailure.NotFound, SuFileSystem.mapFailure(1, error("ENOENT")).failure)
        assertEquals(FileFailure.NotFound, SuFileSystem.mapFailure(1, error("ENOTDIR")).failure)
        assertEquals(FileFailure.AlreadyExists, SuFileSystem.mapFailure(1, error("EEXIST", "create")).failure)
        assertEquals(FileFailure.PermissionDenied, SuFileSystem.mapFailure(1, error("EACCES")).failure)
        assertEquals(FileFailure.PermissionDenied, SuFileSystem.mapFailure(1, error("EROFS")).failure)
        assertEquals(FileFailure.PermissionDenied, SuFileSystem.mapFailure(1, error("EPERM")).failure)
        assertEquals(FileFailure.NoSpace, SuFileSystem.mapFailure(1, error("ENOSPC", "write")).failure)
        assertEquals(FileFailure.NoSpace, SuFileSystem.mapFailure(1, error("EDQUOT", "write")).failure)
        assertEquals(FileFailure.Failed, SuFileSystem.mapFailure(1, error("EXDEV", "rename")).failure)
        assertEquals(FileFailure.Failed, SuFileSystem.mapFailure(1, error("ELOOP", "resolve")).failure)
        assertEquals(FileFailure.Failed, SuFileSystem.mapFailure(1, error("EISDIR")).failure)
    }

    @Test
    fun theWordsOfTheSystemMessageDoNotDecideTheFailure() {
        // toybox's mv once blamed a missing source on a read-only file system; the program's
        // errno name is the only thing read.
        val line = "ztroot-error cmd=rename step=stat errno=ENOENT subject=/x message=Read-only file system\n"
        assertEquals(FileFailure.NotFound, SuFileSystem.mapFailure(1, line).failure)
    }

    @Test
    fun theMountGuardMapsToMountPoint() {
        val line = "ztroot-error cmd=rm-tree step=mounts errno=EBUSY subject=/r message=Mounts remain under /r\n"
        assertEquals(FileFailure.MountPoint, SuFileSystem.mapFailure(1, line).failure)
        // The same errno at another step is an ordinary failure.
        assertEquals(FileFailure.Failed, SuFileSystem.mapFailure(1, error("EBUSY", "unlink")).failure)
    }

    @Test
    fun withoutAnErrorLineSuRefusedTheProgram() {
        assertEquals(FileFailure.PermissionDenied, SuFileSystem.mapFailure(1, "").failure)
        assertEquals(FileFailure.PermissionDenied, SuFileSystem.mapFailure(1, "su: uid 10214 not allowed to su").failure)
        assertEquals(FileFailure.PermissionDenied, SuFileSystem.mapFailure(127, "inaccessible or not found").failure)
        assertEquals(FileFailure.Failed, SuFileSystem.mapFailure(2, "usage: ztroot ls").failure)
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

    private fun commandLine(spec: LaunchSpec): String = spec.stdinScript.orEmpty()

    @Test
    fun phoneCallsPassPathsAsProgramArguments() = runBlocking {
        val runner = RecordingRunner()
        val fs = SuFileSystem.phone(pathsProvider = { testPaths() }, runner = runner)
        fs.makeDirectory("/data/local/tmp/it's here")
        fs.makeLink("/data/local/tmp/l", "../target dir")
        fs.rename("/data/local/tmp/a", "/data/local/tmp/b")
        val lines = runner.specs.map(::commandLine)
        val program = "/data/app/lib/arm64/libztroot.so"
        assertEquals("exec $program mkdir '/data/local/tmp/it'\\''s here'\n", lines[0])
        assertEquals("exec $program symlink '../target dir' /data/local/tmp/l\n", lines[1])
        assertEquals("exec $program rename --guard-source /data/local/tmp/a /data/local/tmp/b\n", lines[2])
        assertTrue(runner.specs.all { it.arguments == listOf("--mount-master") })
    }

    @Test
    fun chrootCallsCarryTheRootfs() = runBlocking {
        val runner = RecordingRunner(onRun = { SuCommandResult(true, false, 0, ByteArray(0), "") })
        val rootfs = "/data/user/0/dev.zerotermux/files/environments/1/rootfs"
        val fs = SuFileSystem.chroot(rootfs, busy = { false }, pathsProvider = { testPaths() }, runner = runner)
        fs.stat("/etc")
        assertEquals(
            "exec /data/app/lib/arm64/libztroot.so stat --root ${rootfs.let { File(it).canonicalPath }} /etc\n",
            commandLine(runner.specs.single()),
        )
    }

    @Test
    fun deleteResolvesThenRemovesUnderTheMountGuard() = runBlocking {
        val runner = RecordingRunner(onRun = { spec ->
            if (" resolve " in commandLine(spec)) {
                SuCommandResult(true, false, 0, "/data/local/tmp/t\u0000".toByteArray(), "")
            } else {
                SuCommandResult(true, false, 0, ByteArray(0), "")
            }
        })
        val fs = SuFileSystem.phone(pathsProvider = { testPaths() }, runner = runner)
        var removed: String? = null
        fs.delete("/data/local/tmp/t") { removed = it }
        val program = "/data/app/lib/arm64/libztroot.so"
        assertEquals("exec $program resolve --exist /data/local/tmp/t\n", commandLine(runner.specs[0]))
        assertEquals(
            "exec $program rm-tree --guard /data/local/tmp/t /data/local/tmp/t\n",
            commandLine(runner.specs[1]),
        )
        assertEquals("t", removed)
    }

    @Test
    fun deleteReportsTheMountsThatBlockIt() = runBlocking {
        val runner = RecordingRunner(onRun = { spec ->
            if (" resolve " in commandLine(spec)) {
                SuCommandResult(true, false, 0, "/data/local/tmp/t\u0000".toByteArray(), "")
            } else {
                SuCommandResult(
                    true, false, 1, ByteArray(0),
                    "ztroot-error cmd=rm-tree step=mounts errno=EBUSY subject=/data/local/tmp/t message=Mounts remain\n",
                )
            }
        })
        val fs = SuFileSystem.phone(pathsProvider = { testPaths() }, runner = runner)
        expectSuspendFailure(FileFailure.MountPoint) { fs.delete("/data/local/tmp/t") }
    }

    @Test
    fun deleteOfAMissingPathIsNotFound() = runBlocking {
        val runner = RecordingRunner(onRun = {
            SuCommandResult(
                true, false, 1, ByteArray(0),
                "ztroot-error cmd=resolve step=stat errno=ENOENT subject=/x message=No such file or directory\n",
            )
        })
        val fs = SuFileSystem.phone(pathsProvider = { testPaths() }, runner = runner)
        expectSuspendFailure(FileFailure.NotFound) { fs.delete("/x") }
        assertEquals(1, runner.specs.size)
    }

    @Test
    fun aWriteSendsLengthPrefixedChunksWithoutCleanupCalls() = runBlocking {
        val runner = RecordingRunner(
            onStreamWrite = { _, _ -> SuCommandResult(true, false, 0, ByteArray(0), "") },
        )
        val fs = SuFileSystem.phone(pathsProvider = { testPaths() }, runner = runner)
        fs.write("/data/local/tmp/test.bin", executable = true) {}
        assertEquals(
            "exec /data/app/lib/arm64/libztroot.so write --exec /data/local/tmp/test.bin\n",
            commandLine(runner.specs.single()),
        )
    }

    @Test
    fun aCancelledWriteIsLeftToTheProgram() = runBlocking {
        val runner = RecordingRunner(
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
        // No second su call: the program drops its temporary file when the framed input ends early.
        assertEquals(1, runner.specs.size)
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
