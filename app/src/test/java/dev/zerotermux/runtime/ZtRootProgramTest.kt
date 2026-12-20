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
 * Builds `app/src/main/cpp/ztroot/` with the host's C compiler, without the mount namespace
 * steps a phone's root provides (`-DZTROOT_NO_NAMESPACE`), and runs the rest: the subcommand
 * table, the marker, the working directory, the PATH and the su `nsexec` starts with the
 * caller's arguments and environment, and the fixed error line. The namespace steps are
 * checked on devices (doc/runtime.md).
 */
class ZtRootProgramTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private lateinit var program: File

    private data class Run(val exitCode: Int, val stdout: String, val stderr: String)

    @Before
    fun build() {
        assumeTrue("a C compiler is required", File("/usr/bin/cc").canExecute())
        val sources = generateSequence(File("").absoluteFile) { it.parentFile }
            .map { File(it, "src/main/cpp/ztroot") }
            .first { it.isDirectory }
            .listFiles { file -> file.extension == "c" }!!
            .map { it.path }
            .sorted()
        program = File(temporaryFolder.root, "ztroot")
        val compile = ProcessBuilder(
            listOf("/usr/bin/cc", "-DZTROOT_NO_NAMESPACE", "-DZTROOT_HOST_TEST", "-Wall", "-Werror", "-o", program.path) + sources,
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
        val result = run(listOf("nsexec", environmentDir().path, cwd.path, "/system/bin", su.path) + args)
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
            listOf("nsexec", environmentDir().path, "/", "/debug_ramdisk:/sbin:/system/bin", fakeSu().path),
            env = mapOf("PATH" to "/something/else"),
        )
        assertEquals(result.stderr, 0, result.exitCode)
        assertTrue(result.stdout.lines().contains("PATH=/debug_ramdisk:/sbin:/system/bin"))
    }

    @Test
    fun theMarkerTellsTheAppRootWasHere() {
        val envDir = environmentDir()
        run(listOf("nsexec", envDir.path, "/", "/system/bin", fakeSu().path))
        assertTrue(File(envDir, ".root-used").isFile)
    }

    @Test
    fun theMarkerBelongsToTheAppAtOnce() {
        val envDir = environmentDir()
        val log = File(temporaryFolder.root, "labels.log")
        val label = "u:object_r:app_data_file:s0:c512,c768"
        val result = run(
            listOf("nsexec", envDir.path, "/", "/system/bin", fakeSu().path),
            env = mapOf("ZTROOT_FAKE_CONTEXT" to label, "ZTROOT_CONTEXT_LOG" to log.path),
        )
        assertEquals(result.stderr, 0, result.exitCode)
        // The label of the environment directory goes onto the marker before su runs.
        assertEquals(listOf("${envDir.path}/.root-used\t$label"), log.readLines())
        val marker = File(envDir, ".root-used").toPath()
        assertEquals(java.nio.file.Files.getAttribute(envDir.toPath(), "unix:uid"), java.nio.file.Files.getAttribute(marker, "unix:uid"))
        assertEquals(java.nio.file.Files.getAttribute(envDir.toPath(), "unix:gid"), java.nio.file.Files.getAttribute(marker, "unix:gid"))
    }

    @Test
    fun aMarkerWithoutALabelOnTheEnvironmentIsStillCreated() {
        val envDir = environmentDir()
        val log = File(temporaryFolder.root, "labels.log")
        val result = run(
            listOf("nsexec", envDir.path, "/", "/system/bin", fakeSu().path),
            env = mapOf("ZTROOT_CONTEXT_LOG" to log.path),
        )
        assertEquals(result.stderr, 0, result.exitCode)
        assertTrue(File(envDir, ".root-used").isFile)
        assertFalse(log.exists())
    }

    @Test
    fun aDirectoryOnlyPRootShowsIsLeftAsItIs() {
        val result = run(listOf("nsexec", environmentDir().path, "/data/data/com.termux/files/home", "/p", fakeSu().path))
        assertEquals(result.stderr, 0, result.exitCode)
    }

    @Test
    fun aMarkerThatCannotBeWrittenStopsBeforeSu() {
        val su = fakeSu()
        val result = run(listOf("nsexec", File(temporaryFolder.root, "missing").path, "/", "/p", su.path))
        assertEquals(1, result.exitCode)
        assertTrue(result.stderr, result.stderr.startsWith("ztroot-error cmd=nsexec step=create-marker errno=ENOENT subject="))
        assertTrue(result.stderr, result.stderr.trimEnd().endsWith("message=No such file or directory"))
        assertEquals("", result.stdout)
    }

    @Test
    fun aWorkingDirectoryThatIsNotADirectoryStopsBeforeSu() {
        val file = File(temporaryFolder.root, "plain").apply { writeText("") }
        val result = run(listOf("nsexec", environmentDir().path, file.path, "/p", fakeSu().path))
        assertEquals(1, result.exitCode)
        assertTrue(result.stderr, result.stderr.startsWith("ztroot-error cmd=nsexec step=enter errno=ENOTDIR subject=${file.path} message="))
        assertEquals("", result.stdout)
    }

    @Test
    fun aMissingSuIsReportedWithItsPath() {
        val su = File(temporaryFolder.root, "no-su")
        val result = run(listOf("nsexec", environmentDir().path, "/", "/p", su.path))
        assertEquals(1, result.exitCode)
        assertEquals(
            "ztroot-error cmd=nsexec step=run errno=ENOENT subject=${su.path} message=No such file or directory\n",
            result.stderr,
        )
    }

    @Test
    fun tooFewArgumentsPrintTheUsage() {
        val result = run(listOf("nsexec", environmentDir().path, "/", "/p"))
        assertEquals(2, result.exitCode)
        assertTrue(result.stderr, result.stderr.startsWith("usage: ztroot nsexec "))
        assertFalse(result.stdout.isNotEmpty())
    }

    @Test
    fun theSuExitStatusIsTheProgramsOwn() {
        val su = File(temporaryFolder.root, "su-fail").apply {
            writeText("#!/bin/sh\nexit 7\n")
            setExecutable(true)
        }
        assertEquals(7, run(listOf("nsexec", environmentDir().path, "/", "/p", su.path)).exitCode)
    }

    @Test
    fun anUnknownSubcommandListsTheKnownOnes() {
        val result = run(listOf("nosuch", "x"))
        assertEquals(2, result.exitCode)
        assertEquals("usage: ztroot SUBCOMMAND [ARGUMENT...]\nsubcommands: guard rm-tree recover chown-tree apply-manifest relink ls stat resolve " +
            "read write mkdir rename symlink kill-session exec-record nsexec utimes size list-sockets\n", result.stderr)
    }

    @Test
    fun noSubcommandPrintsTheUsage() {
        val result = run(emptyList())
        assertEquals(2, result.exitCode)
        assertTrue(result.stderr, result.stderr.startsWith("usage: ztroot SUBCOMMAND"))
    }
}
