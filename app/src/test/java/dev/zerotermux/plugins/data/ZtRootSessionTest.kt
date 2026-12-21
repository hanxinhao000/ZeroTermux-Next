package dev.zerotermux.plugins.data

import dev.zerotermux.runtime.ZtRootError
import dev.zerotermux.runtime.ZtRootHost
import dev.zerotermux.runtime.data.ZtRoot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.TimeUnit

/** exec-record and kill-session, the two subcommands the plugin runner uses for su-started engines. */
class ZtRootSessionTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private val started = mutableListOf<Process>()

    @org.junit.After
    fun stopLeftovers() {
        started.forEach { it.destroyForcibly() }
    }

    private fun startTime(pid: Long): String =
        File("/proc/$pid/stat").readText().substringAfterLast(')').trim().split(Regex("\\s+"))[19]

    private fun alive(pid: Long): Boolean = File("/proc/$pid/stat").let {
        it.isFile && it.readText().substringAfterLast(')').trim().first() !in "ZX"
    }

    /** Process.pid() needs a newer API level than the one unit tests compile against; the host JVM has it. */
    private fun pidOf(process: Process): Long = Process::class.java.getMethod("pid").invoke(process) as Long

    private fun spawn(vararg command: String): Process =
        ProcessBuilder(*command).redirectErrorStream(true).start().also { started += it }

    private fun waitDead(pid: Long) {
        val deadline = System.currentTimeMillis() + 5_000
        while (alive(pid) && System.currentTimeMillis() < deadline) Thread.sleep(20)
        assertFalse("process $pid survived", alive(pid))
    }

    // region exec-record

    @Test
    fun execRecordWritesItsPidAndStartTimeThenBecomesTheCommand() {
        // exec-record reads its own start time from /proc, which macOS does not have.
        assumeTrue("/proc is required", File("/proc/self/stat").isFile)
        val record = File(temporaryFolder.root, "engine.pid")
        val ready = File(temporaryFolder.root, "ready")
        val result = ZtRootHost.run(
            listOf("exec-record", record.path, "--ready", ready.path, "--", "/bin/sh", "-c", "echo \$\$; test -f '${ready.path}' && echo ready"),
        )
        assertEquals(0, result.exitCode)
        val (reported, marker) = result.text.trim().lines()
        assertEquals("ready", marker)
        val (pid, start) = record.readText().trim().split(' ')
        assertEquals("the recorded pid is the engine's own", reported, pid)
        assertTrue(start.toLong() > 0)
    }

    @Test
    fun execRecordRecordsTheStartTimeTheKernelReports() {
        assumeTrue("/proc is required", File("/proc/self/stat").isFile)
        val record = File(temporaryFolder.root, "engine.pid")
        val process = spawn("sleep", "30")
        val result = ZtRootHost.run(listOf("exec-record", record.path, "--", "/bin/sh", "-c", "cat /proc/\$\$/stat"))
        assertEquals(0, result.exitCode)
        val kernel = result.text.substringAfterLast(')').trim().split(Regex("\\s+"))[19]
        assertEquals(kernel, record.readText().trim().split(' ')[1])
        assertTrue(process.isAlive)
    }

    @Test
    fun execRecordLeavesStandardInputToTheCommand() {
        // exec-record reads its own start time from /proc, which macOS does not have.
        assumeTrue("/proc is required", File("/proc/self/stat").isFile)
        val record = File(temporaryFolder.root, "engine.pid")
        val result = ZtRootHost.run(
            listOf("exec-record", record.path, "--", "/bin/cat"),
            stdin = "request body".toByteArray(),
        )
        assertEquals("request body", result.text)
    }

    @Test
    fun execRecordReportsAMissingCommand() {
        // exec-record reads its own start time from /proc, which macOS does not have.
        assumeTrue("/proc is required", File("/proc/self/stat").isFile)
        val record = File(temporaryFolder.root, "engine.pid")
        val result = ZtRootHost.run(listOf("exec-record", record.path, "--", "/no/such/engine"))
        assertEquals(1, result.exitCode)
        val error = ZtRootError.parse(result.stderr)!!
        assertEquals("exec", error.step)
        assertEquals("ENOENT", error.errno)
        assertEquals("/no/such/engine", error.subject)
        assertTrue("the pid is recorded before the exec", record.length() > 0)
    }

    @Test
    fun execRecordReportsAnUnwritableRecord() {
        // exec-record reads its own start time from /proc, which macOS does not have.
        assumeTrue("/proc is required", File("/proc/self/stat").isFile)
        val result = ZtRootHost.run(
            listOf("exec-record", File(temporaryFolder.root, "missing/dir/pid").path, "--", "/bin/true"),
        )
        assertEquals(1, result.exitCode)
        val error = ZtRootError.parse(result.stderr)!!
        assertEquals("open-record", error.step)
        assertEquals("ENOENT", error.errno)
    }

    @Test
    fun execRecordDoesNotFollowASymlinkedRecord() {
        // exec-record reads its own start time from /proc, which macOS does not have.
        assumeTrue("/proc is required", File("/proc/self/stat").isFile)
        val target = temporaryFolder.newFile("victim")
        val link = File(temporaryFolder.root, "record")
        java.nio.file.Files.createSymbolicLink(link.toPath(), target.toPath())
        val result = ZtRootHost.run(listOf("exec-record", link.path, "--", "/bin/true"))
        assertEquals(1, result.exitCode)
        assertEquals("ELOOP", ZtRootError.parse(result.stderr)!!.errno)
        assertEquals(0, target.length())
    }

    @Test
    fun execRecordRejectsMalformedArguments() {
        assertEquals(2, ZtRootHost.run(listOf("exec-record")).exitCode)
        assertEquals(2, ZtRootHost.run(listOf("exec-record", "record")).exitCode)
        assertEquals(2, ZtRootHost.run(listOf("exec-record", "record", "/bin/true")).exitCode)
        assertEquals(2, ZtRootHost.run(listOf("exec-record", "record", "--ready", "ready")).exitCode)
        assertEquals(2, ZtRootHost.run(listOf("exec-record", "record", "--")).exitCode)
    }

    // endregion

    // region kill-session

    @Test
    fun killSessionEndsTheRecordedEngine() {
        assumeTrue("/proc is required", File("/proc/self/stat").isFile)
        val engine = spawn("sleep", "60")
        val result = ZtRootHost.run(
            listOf("kill-session", "--pid", pidOf(engine).toString(), "--start-time", startTime(pidOf(engine))),
        )
        assertEquals(0, result.exitCode)
        assertTrue(engine.waitFor(5, TimeUnit.SECONDS))
    }

    @Test
    fun killSessionLeavesAReusedPidAlone() {
        assumeTrue("/proc is required", File("/proc/self/stat").isFile)
        val other = spawn("sleep", "60")
        val result = ZtRootHost.run(
            listOf("kill-session", "--pid", pidOf(other).toString(), "--start-time", "1"),
        )
        assertEquals(0, result.exitCode)
        assertTrue("a process with another start time is not the engine", other.isAlive)
    }

    @Test
    fun killSessionSignalsTheListedPidsToo() {
        assumeTrue("/proc is required", File("/proc/self/stat").isFile)
        val first = spawn("sleep", "60")
        val second = spawn("sleep", "60")
        val result = ZtRootHost.run(listOf("kill-session", pidOf(first).toString(), pidOf(second).toString()))
        assertEquals(0, result.exitCode)
        assertTrue(first.waitFor(5, TimeUnit.SECONDS))
        assertTrue(second.waitFor(5, TimeUnit.SECONDS))
    }

    @Test
    fun killSessionTakesTheWholeGroupOfASessionLeader() {
        assumeTrue("/proc is required", File("/proc/self/stat").isFile)
        assumeTrue("setsid is required", File("/usr/bin/setsid").canExecute())
        // setsid execs in place for a process that leads no group, so this pid is the leader.
        val leader = spawn("/usr/bin/setsid", "/bin/sh", "-c", "sleep 60 & echo \$!; exec sleep 60")
        val orphan = leader.inputStream.bufferedReader().readLine().trim().toLong()
        assertTrue(alive(orphan))
        val result = ZtRootHost.run(
            listOf("kill-session", "--verify", "--pid", pidOf(leader).toString(), "--start-time", startTime(pidOf(leader))),
        )
        assertEquals(result.stderr, 0, result.exitCode)
        waitDead(orphan)
    }

    @Test
    fun killSessionTreatsAVanishedProcessAsDone() {
        // kill-session --verify lists /proc to find the survivors, which macOS does not have.
        assumeTrue("/proc is required", File("/proc/self/stat").isFile)
        val result = ZtRootHost.run(listOf("kill-session", "--verify", "--pid", "999999", "--start-time", "5", "999998"))
        assertEquals(0, result.exitCode)
    }

    @Test
    fun killSessionVerifyReportsASurvivor() {
        assumeTrue("/proc is required", File("/proc/self/stat").isFile)
        assumeTrue("setsid is required", File("/usr/bin/setsid").canExecute())
        val leader = spawn("/usr/bin/setsid", "/bin/sh", "-c", "trap '' TERM; echo up; while :; do sleep 1; done")
        leader.inputStream.bufferedReader().readLine()
        val result = ZtRootHost.run(
            listOf("kill-session", "--signal", "15", "--verify", "--pid", pidOf(leader).toString(), "--start-time", startTime(pidOf(leader))),
        )
        assertEquals(1, result.exitCode)
        val error = ZtRootError.parse(result.stderr)!!
        assertEquals("verify", error.step)
        assertEquals("EBUSY", error.errno)
        assertEquals("processes survived the root kill", error.message)
    }

    @Test
    fun killSessionRejectsMalformedArguments() {
        assertEquals(2, ZtRootHost.run(listOf("kill-session", "--pid", "5")).exitCode)
        assertEquals(2, ZtRootHost.run(listOf("kill-session", "--start-time", "5")).exitCode)
        assertEquals(2, ZtRootHost.run(listOf("kill-session", "abc")).exitCode)
        assertEquals(2, ZtRootHost.run(listOf("kill-session", "--signal", "0", "5")).exitCode)
        assertEquals(2, ZtRootHost.run(listOf("kill-session", "--unknown")).exitCode)
    }

    // endregion

    // region the scripts the runner hands su

    @Test
    fun recordExecRoutesTheClosingExecLineThroughExecRecord() {
        val record = File("/tmp/a b/engine.pid")
        val script = ZtRoot.recordExec(
            "/lib/libztroot.so",
            "set -e\nexec /lib/libruri.so -u /rootfs /bin/sh\n",
            record,
            File("/tmp/ready"),
        )
        assertEquals(
            "set -e\nexec /lib/libztroot.so exec-record '/tmp/a b/engine.pid' --ready /tmp/ready -- " +
                "/lib/libruri.so -u /rootfs /bin/sh\n",
            script,
        )
    }

    @Test
    fun recordExecRefusesAScriptWithoutAClosingExec() {
        val error = org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            ZtRoot.recordExec("/p", "echo hi\n", File("/r"), File("/y"))
        }
        assertTrue(error.message!!.contains("exec line"))
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            ZtRoot.recordExec("/p", "exec x", File("/r"), File("/y"))
        }
    }

    @Test
    fun killSessionScriptNamesTheEngineAndThePids() {
        assertEquals(
            "exec /p/libztroot.so kill-session --signal 9 --verify --pid 42 --start-time 777 11 12\n",
            ZtRoot.killSessionScript("/p/libztroot.so", 9, listOf(11L, 12L), 42L to 777L, verify = true),
        )
        assertEquals(
            "exec /p/libztroot.so kill-session --signal 15 7\n",
            ZtRoot.killSessionScript("/p/libztroot.so", 15, listOf(7L), null, verify = false),
        )
    }

    // endregion
}
