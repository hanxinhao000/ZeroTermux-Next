package dev.zerotermux.terminal.data

import dev.zerotermux.runtime.LaunchSpec
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class TermuxExecutionTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private val root = "/data/data/dev.zerotermux/files/environments"

    @Test
    fun hostPathInsideAnEnvironmentMapsToItsGuestPath() {
        assertEquals(
            EnvironmentPath(8, "$GUEST_FILES_DIR/usr/bin/zsh"),
            environmentPathOf(root, "$root/8/usr/bin/zsh"),
        )
        assertEquals(
            EnvironmentPath(8, "$GUEST_FILES_DIR/home/.shortcuts/start"),
            environmentPathOf(root, "$root/8/home/.shortcuts/start"),
        )
    }

    @Test
    fun trailingSlashOnTheRootDoesNotChangeTheMapping() {
        assertEquals(
            EnvironmentPath(3, "$GUEST_FILES_DIR/usr/bin/ls"),
            environmentPathOf("$root/", "$root/3/usr/bin/ls"),
        )
    }

    @Test
    fun pathsOutsideOrOnlyNamingTheEnvironmentAreNotPrograms() {
        assertNull(environmentPathOf(root, "/data/data/dev.zerotermux/files/usr/bin/ls"))
        assertNull(environmentPathOf(root, "$root/8"))
        assertNull(environmentPathOf(root, "$root/8/"))
        // A sibling directory with the same prefix is another directory, not an environment.
        assertNull(environmentPathOf(root, "${root}2/8/usr/bin/ls"))
    }

    @Test
    fun nonNumericOrZeroEnvironmentIdsAreRefused() {
        assertNull(environmentPathOf(root, "$root/abc/usr/bin/ls"))
        assertNull(environmentPathOf(root, "$root/0/usr/bin/ls"))
    }

    private fun shell(script: String, stdin: String? = null, workdir: File): LaunchSpec = LaunchSpec(
        executable = "/bin/sh",
        arguments = listOf("-c", script),
        environment = mapOf("PATH" to "/usr/bin:/bin"),
        workingDirectory = workdir.path,
        stdinScript = stdin,
    )

    @Test
    fun backgroundCommandKeepsStdoutAndStderrApartWithItsExitCode() {
        val dir = temporaryFolder.newFolder()
        val result = runBackgroundCommand(shell("echo out; echo err 1>&2; exit 3", workdir = dir))
        assertEquals(3, result.exitCode)
        assertEquals("out\n", result.stdout)
        assertEquals(4L, result.stdoutLength)
        assertEquals("err\n", result.stderr)
        assertEquals(4L, result.stderrLength)
    }

    @Test
    fun outputIsReadByLinesLikeTheOfficialAppShell() {
        val dir = temporaryFolder.newFolder()
        // The official reader strips every line ending and adds a newline, so a missing final
        // newline appears and carriage returns do not.
        val result = runBackgroundCommand(shell("printf 'a\\r\\nb\\rc'", workdir = dir))
        assertEquals("a\nb\nc\n", result.stdout)
        assertEquals(6L, result.stdoutLength)
    }

    @Test
    fun stdinTextEndsWithANewlineBeforeItIsClosed() {
        val dir = temporaryFolder.newFolder()
        val result = runBackgroundCommand(shell("cat", workdir = dir), stdin = "one\ntwo")
        assertEquals("one\ntwo\n", result.stdout)
    }

    @Test
    fun stdinScriptIsWrittenToTheCommand() {
        val dir = temporaryFolder.newFolder()
        val result = runBackgroundCommand(shell("read x; echo got \$x", stdin = "hello\n", workdir = dir))
        assertEquals(0, result.exitCode)
        assertEquals("got hello\n", result.stdout)
    }

    @Test
    fun commandWithoutStdinReadsEmptyInputInsteadOfWaiting() {
        val dir = temporaryFolder.newFolder()
        val result = runBackgroundCommand(shell("cat; echo done", workdir = dir))
        assertEquals("done\n", result.stdout)
    }

    @Test
    fun onlyTheEndOfALongOutputIsKeptWhileTheLengthCountsAll() {
        val dir = temporaryFolder.newFolder()
        val result = runBackgroundCommand(
            shell("i=1; while [ \$i -le 30 ]; do echo line\$i; i=\$((i+1)); done", workdir = dir),
            outputLimit = 20,
        )
        assertEquals(201L, result.stdoutLength)
        assertEquals(20, result.stdout.length)
        assertTrue(result.stdout.endsWith("line29\nline30\n"))
    }

    @Test
    fun everyLineGoesToTheOutputListener() {
        val dir = temporaryFolder.newFolder()
        val seen = mutableListOf<Pair<String, String>>()
        runBackgroundCommand(shell("echo o; echo e 1>&2", workdir = dir), onOutputLine = { stream, line -> synchronized(seen) { seen += stream to line } })
        assertEquals(setOf("stdout" to "o", "stderr" to "e"), seen.toSet())
    }

    @Test
    fun theStartedProcessIsHandedToTheCaller() {
        val dir = temporaryFolder.newFolder()
        var started: Process? = null
        runBackgroundCommand(shell("true", workdir = dir), onStarted = { started = it })
        assertNotNull(started)
    }

    @Test
    fun guestPathNamesTheDefaultEnvironmentOnlyWhenThereIsOne() {
        assertEquals(
            EnvironmentPath(5, "$GUEST_FILES_DIR/usr/bin/ls"),
            programPlace(root, 5, "$GUEST_FILES_DIR/usr/bin/ls"),
        )
        assertNull(programPlace(root, null, "$GUEST_FILES_DIR/usr/bin/ls"))
        assertNull(programPlace(root, 5, GUEST_FILES_DIR))
    }

    @Test
    fun hostPathInsideAnEnvironmentIgnoresTheDefault() {
        assertEquals(
            EnvironmentPath(8, "$GUEST_FILES_DIR/usr/bin/zsh"),
            programPlace(root, 5, "$root/8/usr/bin/zsh"),
        )
    }
}
