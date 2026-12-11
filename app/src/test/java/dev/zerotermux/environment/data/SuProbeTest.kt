package dev.zerotermux.environment.data

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * [probeSu] against fake su scripts: the libsu-style check must pass on a su that
 * only works with a real environment, on one that only reads stdin, and on one that
 * reports uid=0 with a nonzero exit — and refuse a genuine denial.
 */
class SuProbeTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private fun assumePosixShell() {
        assumeTrue("fake su scripts need /bin/sh", File("/bin/sh").canExecute())
    }

    /** Writes an executable `su` shell script and returns its path. */
    private fun fakeSu(dir: File, body: String): String {
        val su = File(dir, "su")
        su.writeText("#!/bin/sh\n$body\n")
        check(su.setExecutable(true)) { "could not mark fake su executable" }
        return su.absolutePath
    }

    /** The stdin command loop every fake shares: answer `id`, leave on `exit`. */
    private val commandLoop = """
        while IFS= read -r line; do
          case "${'$'}line" in
            id) echo "uid=0(root) gid=0(root) groups=0(root)" ;;
            exit) exit 0 ;;
          esac
        done
    """.trimIndent()

    @Test
    fun `su that needs an environment variable passes only with it`() {
        assumePosixShell()
        val su = fakeSu(
            temporaryFolder.newFolder("su-needs-env"),
            """
            [ -n "${'$'}ZT_SU_TOKEN" ] || { echo "su: missing token" >&2; exit 1; }
            $commandLoop
            """.trimIndent(),
        )
        val granted = probeSu(su, timeoutMs = 10_000, environment = mapOf("ZT_SU_TOKEN" to "yes"))
        assertTrue(granted.spawned)
        assertTrue(granted.rooted)
        assertEquals(0, granted.exitCode)
        assertTrue(granted.output.contains("uid=0"))
        // The same su with a cleared environment — what KernelSU's su would see —
        // fails before it ever answers `id`.
        val denied = probeSu(su, timeoutMs = 10_000, environment = emptyMap())
        assertTrue(denied.spawned)
        assertFalse(denied.rooted)
        assertEquals(1, denied.exitCode)
        assertTrue(denied.output.contains("missing token"))
    }

    @Test
    fun `su that only reads stdin passes without arguments`() {
        assumePosixShell()
        // The probe must not pass `-c` or anything else: this su refuses arguments
        // outright and answers only what its stdin shell is told.
        val su = fakeSu(
            temporaryFolder.newFolder("su-stdin-only"),
            """
            [ "${'$'}#" -eq 0 ] || { echo "su: unexpected arguments: ${'$'}@" >&2; exit 1; }
            $commandLoop
            """.trimIndent(),
        )
        val result = probeSu(su, timeoutMs = 10_000, environment = emptyMap())
        assertTrue(result.spawned)
        assertTrue(result.rooted)
        assertEquals(0, result.exitCode)
    }

    @Test
    fun `uid zero output wins over a nonzero exit code`() {
        assumePosixShell()
        // Some su implementations exit nonzero even when the root shell worked;
        // the verdict is uid=0 in the output, never the exit status.
        val su = fakeSu(
            temporaryFolder.newFolder("su-odd-exit"),
            """
            while IFS= read -r line; do
              case "${'$'}line" in
                id) echo "uid=0(root) gid=0(root) groups=0(root)" ;;
                exit) exit 3 ;;
              esac
            done
            """.trimIndent(),
        )
        val result = probeSu(su, timeoutMs = 10_000, environment = emptyMap())
        assertTrue(result.spawned)
        assertTrue(result.rooted)
        assertEquals(3, result.exitCode)
        assertTrue(result.output.contains("uid=0"))
    }

    @Test
    fun `a genuine refusal reports its exit code and output`() {
        assumePosixShell()
        val su = fakeSu(
            temporaryFolder.newFolder("su-refused"),
            """
            echo "su: permission denied" >&2
            while IFS= read -r line; do
              case "${'$'}line" in
                id) echo "uid=1000(u0_a402) gid=1000(u0_a402) groups=1000(u0_a402)" ;;
                exit) exit 1 ;;
              esac
            done
            """.trimIndent(),
        )
        val result = probeSu(su, timeoutMs = 10_000, environment = emptyMap())
        assertTrue(result.spawned)
        assertFalse(result.rooted)
        assertEquals(1, result.exitCode)
        assertTrue(result.output.contains("permission denied"))
        assertTrue(result.output.contains("uid=1000"))
    }
    @Test
    fun `missing executable reports a failed request and the attempted path`() {
        val missing = temporaryFolder.root.resolve("missing-su").path
        val result = probeSu(missing, timeoutMs = 10_000)
        assertEquals(RootAccess.Failed, result.access)
        assertEquals(missing, result.suPath)
        assertFalse(result.spawned)
        assertTrue(result.output.isNotBlank())
    }

    @Test
    fun `a hung su reports failure even if it printed uid zero`() {
        assumePosixShell()
        val su = fakeSu(
            temporaryFolder.newFolder("su-timeout"),
            "echo 'uid=0(root)'; exec /bin/sleep 30",
        )
        val result = probeSu(su, timeoutMs = 200)
        assertEquals(RootAccess.Failed, result.access)
        assertTrue(result.timedOut)
    }

    @Test
    fun `zero exit without a root uid reports failure`() {
        assumePosixShell()
        val su = fakeSu(temporaryFolder.newFolder("su-unprivileged"), "echo 'uid=00001(app)'; exit 0")
        val result = probeSu(su, timeoutMs = 10_000)
        assertEquals(0, result.exitCode)
        assertEquals(RootAccess.Failed, result.access)
    }

    @Test
    fun `a root answer without a trailing newline survives a pipe-holding grandchild`() {
        assumePosixShell()
        // The uid=0 line has no newline, so a line reader only emits it at end of
        // file — and the grandchild keeps the pipe open well past any grace. The
        // probe must drain what is buffered and collect it anyway, or a rooted su
        // reads as a refusal. The grandchild spawns first: forked right before
        // `exit` it can lose the race to inherit the pipes. repeat: whether it ends
        // up holding our end of the pipe is itself racy — roughly half the spawns
        // deliver an early EOF anyway — so one pass may not exercise the held-pipe
        // path at all.
        val su = fakeSu(
            temporaryFolder.newFolder("su-held-pipe"),
            """(sleep 30) & printf 'uid=0(root) gid=0(root)'; exit 0""",
        )
        repeat(16) {
            val result = probeSu(su, timeoutMs = 10_000, environment = emptyMap())
            assertTrue(result.spawned)
            assertTrue(result.rooted)
            assertTrue(result.output.contains("uid=0"))
        }
    }
}
