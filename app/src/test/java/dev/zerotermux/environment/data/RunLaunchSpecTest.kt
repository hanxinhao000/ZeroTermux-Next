package dev.zerotermux.environment.data

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import kotlinx.coroutines.runBlocking
import dev.zerotermux.runtime.LaunchSpec

/**
 * [runLaunchSpec] against a script that leaves a grandchild holding the pipe: the
 * output a failed run reports must still contain the last line even when it has no
 * trailing newline — a line reader only emits it once the stream ends, which a
 * held-open pipe may never reach.
 */
class RunLaunchSpecTest {

    @Test
    fun `output survives a grandchild holding the pipe open`() = runBlocking {
        assumeTrue("/bin/sh is required", File("/bin/sh").canExecute())
        val spec = LaunchSpec(
            executable = "/bin/sh",
            arguments = listOf(
                "-c",
                // The grandchild spawns first: forked right before `exit` it can lose
                // the race to inherit the pipes and the test would not exercise the bug.
                """(sleep 30) & printf 'last-line-without-newline'; exit 0""",
            ),
            environment = emptyMap(),
            workingDirectory = System.getProperty("java.io.tmpdir"),
        )
        // repeat: whether the grandchild ends up holding our end of the pipe is
        // itself racy — roughly half the spawns deliver an early EOF anyway — so
        // one pass may not exercise the held-pipe path at all.
        repeat(16) {
            val outcome = runLaunchSpec(spec, timeoutMs = 10_000)
            assertTrue(outcome.ok)
            assertTrue(outcome.output.orEmpty().contains("last-line-without-newline"))
        }
    }
}
