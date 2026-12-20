package dev.zerotermux.environment.data

import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import dev.zerotermux.runtime.LaunchSpec

/**
 * [runLaunchSpec] against a script that leaves a grandchild holding the pipe: the
 * output a failed run reports must still contain the last line even when it has no
 * trailing newline — a line reader only emits it once the stream ends, which a
 * held-open pipe may never reach.
 */
class RunLaunchSpecTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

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

    private fun script(dir: File, body: String) = LaunchSpec(
        executable = "/bin/sh",
        arguments = emptyList(),
        environment = emptyMap(),
        workingDirectory = dir.absolutePath,
        stdinScript = body,
    )

    @Test
    fun `progress filter hides progress lines and keeps everything else in order`() {
        val sink = java.io.ByteArrayOutputStream()
        val filter = ProgressFilter { b, o, l -> sink.write(b, o, l) }
        // Chunks cut through lines, as a pipe delivers them.
        listOf("first\nPROG", "RESS 3 9\nsecond\r\nPROGRESS 12 0\nlast-no-newline").forEach {
            val bytes = it.toByteArray()
            filter.accept(bytes, 0, bytes.size)
        }
        assertEquals(12L, filter.done)
        assertEquals("first\nsecond\r\n", sink.toString())
        filter.flush()
        assertEquals("first\nsecond\r\nlast-no-newline", sink.toString())
    }

    @Test
    fun `progress filter keeps lines that merely resemble progress`() {
        val sink = java.io.ByteArrayOutputStream()
        val filter = ProgressFilter { b, o, l -> sink.write(b, o, l) }
        val bytes = "PROGRESS soon\nxPROGRESS 1 2\nPROGRESS 1\n".toByteArray()
        filter.accept(bytes, 0, bytes.size)
        assertEquals(-1L, filter.done)
        assertEquals("PROGRESS soon\nxPROGRESS 1 2\nPROGRESS 1\n", sink.toString())
    }

    @Test
    fun `a launch that never reports progress dies on the fixed timeout`() = runBlocking {
        assumeTrue("sleep is required", File("/bin/sleep").canExecute())
        val process = ProcessBuilder("sleep", "30").redirectErrorStream(true).start()
        try {
            val start = System.currentTimeMillis()
            val finished = awaitLaunchProgress(process, ProgressFilter { _, _, _ -> }, timeoutMs = 400, pollMs = 50)
            assertFalse(finished)
            assertTrue(System.currentTimeMillis() - start < 10_000)
        } finally {
            process.destroyForcibly()
        }
    }

    @Test
    fun `fresh progress counts extend the deadline until the work goes quiet`() = runBlocking {
        assumeTrue("sleep is required", File("/bin/sleep").canExecute())
        val process = ProcessBuilder("sleep", "30").redirectErrorStream(true).start()
        val filter = ProgressFilter { _, _, _ -> }
        // The writer keeps bumping the count well past the timeout; only when it
        // stops does the deadline start counting down again.
        val stop = AtomicBoolean(false)
        val writer = Thread {
            var done = 0L
            while (!stop.get()) {
                val bytes = "PROGRESS ${++done} 0\n".toByteArray()
                filter.accept(bytes, 0, bytes.size)
                Thread.sleep(50)
            }
        }
        writer.isDaemon = true
        val finished = AtomicReference<Boolean?>()
        val done = CountDownLatch(1)
        val waiter = Thread {
            runBlocking { finished.set(awaitLaunchProgress(process, filter, 800, pollMs = 50)) }
            done.countDown()
        }
        try {
            writer.start()
            waiter.start()
            // 1200ms > 800ms timeout, but counts keep arriving every 50ms.
            assertFalse("still waiting while progress flows", done.await(1_200, TimeUnit.MILLISECONDS))
            stop.set(true)
            writer.join(5_000)
            assertTrue(done.await(5_000, TimeUnit.MILLISECONDS))
            assertEquals(false, finished.get())
        } finally {
            stop.set(true)
            process.destroyForcibly()
        }
    }

    @Test
    fun `a finished launch reports success through the progress wait`() = runBlocking {
        assumeTrue("/bin/sh is required", File("/bin/sh").canExecute())
        val process = ProcessBuilder("/bin/sh", "-c", "exit 0").start()
        assertTrue(awaitLaunchProgress(process, ProgressFilter { _, _, _ -> }, timeoutMs = 10_000, pollMs = 50))
    }

    @Test
    fun `stdin script specs run and keep their output`() = runBlocking {
        assumeTrue("/bin/sh is required", File("/bin/sh").canExecute())
        val dir = temporaryFolder.newFolder("launch")
        val outcome = runLaunchSpec(script(dir, "echo script-ok\nexit 0\n"), timeoutMs = 10_000)
        assertTrue(outcome.ok)
        assertTrue(outcome.output.orEmpty().contains("script-ok"))
        assertTrue("no helper files are left", dir.listFiles().isNullOrEmpty())
    }

    @Test
    fun `a reporting stdin script is not cut off at the fixed timeout`() = runBlocking {
        assumeTrue("/bin/sh is required", File("/bin/sh").canExecute())
        val dir = temporaryFolder.newFolder("launch")
        // Runs for about two seconds, four times the timeout, but reports every 0.2 s,
        // the way chown-tree and rm-tree do on a big tree; the lines stay out of the text.
        val body = "i=0\nwhile [ \$i -lt 10 ]; do i=\$((i + 1)); echo \"PROGRESS \$i 0\" >&2; sleep 0.2; done\n" +
            "echo walk-done\n"
        val outcome = runLaunchSpec(script(dir, body), timeoutMs = 500)
        assertTrue(outcome.ok)
        assertEquals("walk-done\n", outcome.output)
    }

    @Test
    fun `a silent stdin script still hits the timeout`() = runBlocking {
        assumeTrue("/bin/sh is required", File("/bin/sh").canExecute())
        val dir = temporaryFolder.newFolder("launch")
        val outcome = runLaunchSpec(script(dir, "sleep 30\n"), timeoutMs = 500)
        assertTrue(outcome.timedOut)
        assertTrue(dir.listFiles().isNullOrEmpty())
    }

    @Test
    fun `a failing run keeps its error line for the caller to parse`() = runBlocking {
        assumeTrue("/bin/sh is required", File("/bin/sh").canExecute())
        val dir = temporaryFolder.newFolder("launch")
        val body = "echo 'PROGRESS 1 0' >&2\n" +
            "echo 'ztroot-error cmd=rm-tree step=mounts errno=EBUSY subject=/d message=Mounts remain under /d' >&2\n" +
            "exit 1\n"
        val outcome = runLaunchSpec(script(dir, body), timeoutMs = 10_000)
        assertFalse(outcome.ok)
        assertEquals(1, outcome.exitCode)
        assertTrue(dev.zerotermux.runtime.ZtRootError.parse(outcome.output)!!.mountsRemain)
    }
}
