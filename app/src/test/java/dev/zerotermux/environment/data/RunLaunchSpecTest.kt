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
 * trailing newline, because the reader only emits it once the stream ends.
 */
class RunLaunchSpecTest {

    @Test
    fun `output survives a grandchild holding the pipe open`() = runBlocking {
        assumeTrue("/bin/sh is required", File("/bin/sh").canExecute())
        val spec = LaunchSpec(
            executable = "/bin/sh",
            arguments = listOf(
                "-c",
                """printf 'last-line-without-newline'; (sleep 30) & exit 0""",
            ),
            environment = emptyMap(),
            workingDirectory = System.getProperty("java.io.tmpdir"),
        )
        val outcome = runLaunchSpec(spec, timeoutMs = 10_000)
        assertTrue(outcome.ok)
        assertTrue(outcome.output.orEmpty().contains("last-line-without-newline"))
    }
}
