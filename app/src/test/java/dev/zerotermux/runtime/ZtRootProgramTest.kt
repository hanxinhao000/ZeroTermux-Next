package dev.zerotermux.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Builds `app/src/main/cpp/root/ztroot.c` with the host's C compiler, without the mount
 * namespace steps a phone's root provides (`-DZTROOT_NO_NAMESPACE`), and runs the rest: the
 * marker, the working directory, the PATH and the su it starts with the caller's arguments
 * and environment. The namespace steps are checked on devices (doc/runtime.md).
 */
class ZtRootProgramTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private lateinit var program: File

    private data class Run(val exitCode: Int, val stdout: String, val stderr: String)

    @Before
    fun build() {
        assumeTrue("a C compiler is required", File("/usr/bin/cc").canExecute())
        val source = generateSequence(File("").absoluteFile) { it.parentFile }
            .map { File(it, "src/main/cpp/root/ztroot.c") }
            .first { it.isFile }
        program = File(temporaryFolder.root, "ztroot")
        val compile = ProcessBuilder(
            "/usr/bin/cc", "-DZTROOT_NO_NAMESPACE", "-Wall", "-Werror", "-o", program.path, source.path,
        ).redirectErrorStream(true).start()
        val output = compile.inputStream.bufferedReader().readText()
        assertEquals(output, 0, compile.waitFor())
    }

    private fun run(args: List<String>, env: Map<String, String> = mapOf("HOME" to "/h", "ZT_X" to "1")): Run {
        val process = ProcessBuilder(listOf(program.path) + args)
            .apply {
                environment().clear()
                environment().putAll(env)
            }
            .start()
        process.outputStream.close()
        val stdout = process.inputStream.bufferedReader().readText()
        val stderr = process.errorStream.bufferedReader().readText()
        return Run(process.waitFor(), stdout, stderr)
    }

    /** A su that prints its arguments as `arg:` lines, its working directory, then its environment. */
    private fun fakeSu(): File = File(temporaryFolder.root, "su").apply {
        writeText("#!/bin/sh\nfor a in \"\$@\"; do printf 'arg:%s\\n' \"\$a\"; done\nprintf 'cwd:%s\\n' \"\$(pwd -P)\"\n/usr/bin/env\n")
        setExecutable(true)
    }

    private fun environmentDir(): File = temporaryFolder.newFolder("env")

    @Test
    fun theSuGetsTheCallersArgumentsAndEnvironmentUnchanged() {
        val su = fakeSu()
        val cwd = temporaryFolder.newFolder("cwd")
        val args = listOf("-c", "printf '%s|' \"it's\" 'a b'", "", "'", "--", "-i x")
        val result = run(listOf(environmentDir().path, cwd.path, "/system/bin", su.path) + args)
        assertEquals(result.stderr, 0, result.exitCode)
        val lines = result.stdout.lines()
        // argv[0] is the su itself, then the arguments as they came.
        assertEquals(args, lines.filter { it.startsWith("arg:") }.map { it.removePrefix("arg:") })
        assertTrue(lines.contains("cwd:${cwd.canonicalPath}"))
        assertTrue(lines.contains("HOME=/h"))
        assertTrue(lines.contains("ZT_X=1"))
    }

    @Test
    fun theSuGetsThePathItWasGiven() {
        val result = run(
            listOf(environmentDir().path, "/", "/debug_ramdisk:/sbin:/system/bin", fakeSu().path),
            env = mapOf("PATH" to "/something/else"),
        )
        assertEquals(result.stderr, 0, result.exitCode)
        assertTrue(result.stdout.lines().contains("PATH=/debug_ramdisk:/sbin:/system/bin"))
    }

    @Test
    fun theMarkerTellsTheAppRootWasHere() {
        val envDir = environmentDir()
        run(listOf(envDir.path, "/", "/system/bin", fakeSu().path))
        assertTrue(File(envDir, ".root-used").isFile)
    }

    @Test
    fun aDirectoryOnlyPRootShowsIsLeftAsItIs() {
        val result = run(listOf(environmentDir().path, "/data/data/com.termux/files/home", "/p", fakeSu().path))
        assertEquals(result.stderr, 0, result.exitCode)
    }

    @Test
    fun aMarkerThatCannotBeWrittenStopsBeforeSu() {
        val su = fakeSu()
        val result = run(listOf(File(temporaryFolder.root, "missing").path, "/", "/p", su.path))
        assertEquals(1, result.exitCode)
        assertTrue(result.stderr, result.stderr.startsWith("ztroot: create "))
        assertTrue(result.stderr, result.stderr.contains("No such file"))
        assertEquals("", result.stdout)
    }

    @Test
    fun aWorkingDirectoryThatIsNotADirectoryStopsBeforeSu() {
        val file = File(temporaryFolder.root, "plain").apply { writeText("") }
        val result = run(listOf(environmentDir().path, file.path, "/p", fakeSu().path))
        assertEquals(1, result.exitCode)
        assertTrue(result.stderr, result.stderr.startsWith("ztroot: enter "))
        assertEquals("", result.stdout)
    }

    @Test
    fun aMissingSuIsReportedWithItsPath() {
        val su = File(temporaryFolder.root, "no-su")
        val result = run(listOf(environmentDir().path, "/", "/p", su.path))
        assertEquals(1, result.exitCode)
        assertEquals("ztroot: run ${su.path}: No such file or directory\n", result.stderr)
    }

    @Test
    fun tooFewArgumentsPrintTheUsage() {
        val result = run(listOf(environmentDir().path, "/", "/p"))
        assertEquals(2, result.exitCode)
        assertTrue(result.stderr, result.stderr.startsWith("usage: ztroot "))
        assertFalse(result.stdout.isNotEmpty())
    }

    @Test
    fun theSuExitStatusIsTheProgramsOwn() {
        val su = File(temporaryFolder.root, "su-fail").apply {
            writeText("#!/bin/sh\nexit 7\n")
            setExecutable(true)
        }
        assertEquals(7, run(listOf(environmentDir().path, "/", "/p", su.path)).exitCode)
    }
}
