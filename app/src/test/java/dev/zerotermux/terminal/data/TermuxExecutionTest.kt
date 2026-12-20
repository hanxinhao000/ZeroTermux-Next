package dev.zerotermux.terminal.data

import dev.zerotermux.runtime.LaunchSpec
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
    fun outputBeyondTheLimitIsCountedButNotKept() {
        val dir = temporaryFolder.newFolder()
        val result = runBackgroundCommand(
            shell("head -c 100 /dev/zero | tr '\\0' a", workdir = dir),
            outputLimit = 10,
        )
        assertEquals(100L, result.stdoutLength)
        assertEquals(10, result.stdout.length)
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
