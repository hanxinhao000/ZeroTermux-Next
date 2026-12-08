package dev.zerotermux.terminal

import dev.zerotermux.runtime.LaunchSpec
import dev.zerotermux.terminal.data.execField
import dev.zerotermux.terminal.data.ptyArgv
import dev.zerotermux.terminal.data.ptyEnv
import dev.zerotermux.terminal.data.pumpPtyOutput
import dev.zerotermux.terminal.data.waitStatusExitCode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class PtyProcessTest {

    private fun spec(
        executable: String = "/data/app/lib/arm64/libproot.so",
        arguments: List<String> = listOf("--kill-on-exit", "/bin/sh", "-l"),
        environment: Map<String, String> = linkedMapOf("HOME" to "/root", "TERM" to "xterm-256color"),
        workingDirectory: String = "/data/user/0/dev.zerotermux/files",
    ) = LaunchSpec(executable, arguments, environment, workingDirectory)

    private fun Array<ByteArray>.texts() = map { String(it, Charsets.UTF_8) }

    // region execField / ptyArgv

    @Test
    fun ptyArgvPutsExecutableFirst() {
        val s = spec()
        assertEquals(
            listOf(s.executable) + s.arguments,
            ptyArgv(s).texts(),
        )
    }

    @Test
    fun ptyArgvEncodesUtf8() {
        val s = spec(arguments = listOf("-c", "echo 你好 → 🚀"))
        val argv = ptyArgv(s)
        assertEquals("echo 你好 → 🚀", String(argv[2], Charsets.UTF_8))
        // Real UTF-8, not modified UTF-8: the rocket is F0 9F 9A 80.
        assertTrue(argv[2].contentEquals("echo 你好 → 🚀".toByteArray(Charsets.UTF_8)))
    }

    @Test
    fun execFieldRejectsNul() {
        try {
            execField("bad" + 0.toChar() + "arg")
            fail("expected IllegalArgumentException")
        } catch (e: IllegalArgumentException) {
            // expected
        }
    }

    // endregion

    // region ptyEnv

    @Test
    fun ptyEnvFormatsNameValuePairs() {
        val s = spec()
        assertEquals(
            listOf("HOME=/root", "TERM=xterm-256color"),
            ptyEnv(s).texts(),
        )
    }

    @Test
    fun ptyEnvKeepsEqualsInsideValues() {
        val s = spec(environment = mapOf("FLAGS" to "a=b=c"))
        assertEquals(listOf("FLAGS=a=b=c"), ptyEnv(s).texts())
    }

    @Test
    fun ptyEnvRejectsBadNames() {
        for (name in listOf("", "A=B")) {
            try {
                ptyEnv(spec(environment = mapOf(name to "v")))
                fail("expected IllegalArgumentException for name '$name'")
            } catch (e: IllegalArgumentException) {
                // expected
            }
        }
    }

    @Test
    fun ptyEnvEncodesUtf8() {
        val s = spec(environment = mapOf("GREETING" to "你好"))
        assertTrue(ptyEnv(s)[0].contentEquals("GREETING=你好".toByteArray(Charsets.UTF_8)))
    }

    // endregion

    // region waitStatusExitCode

    @Test
    fun waitStatusDecodesExitCodes() {
        assertEquals(0, waitStatusExitCode(0))
        assertEquals(3, waitStatusExitCode(3 shl 8))
        assertEquals(255, waitStatusExitCode(255 shl 8))
    }

    @Test
    fun waitStatusDecodesSignals() {
        // Killed by SIGHUP(1): status is the signal number in the low 7 bits.
        assertEquals(129, waitStatusExitCode(1))
        // SIGKILL(9) and SIGSEGV(11), the latter with the core-dump bit set.
        assertEquals(137, waitStatusExitCode(9))
        assertEquals(139, waitStatusExitCode(11 or 0x80))
    }

    @Test
    fun waitStatusIsNullWhileRunning() {
        assertNull(waitStatusExitCode(-1))
        // Job-control stop status: low byte 0x7F means stopped, not terminated.
        assertNull(waitStatusExitCode(0x7F or (19 shl 8)))
    }

    // endregion

    // region pumpPtyOutput

    @Test
    fun idleReaderParksInAwaitWithoutDraining() = runBlocking {
        var awaits = 0
        var drains = 0
        var closed = false
        val entered = CompletableDeferred<Unit>()
        val wakes = Channel<Unit>(Channel.UNLIMITED)
        val done = CompletableDeferred<Unit>()
        val job = launch {
            pumpPtyOutput(
                isClosed = { closed },
                awaitReadable = {
                    awaits++
                    entered.complete(Unit)
                    wakes.receive()
                },
                drain = { drains++; true },
            )
            done.complete(Unit)
        }
        entered.await()
        // A polling reader would come back dozens of times a second; a parked
        // poll(2) never returns while the session is idle.
        delay(100)
        assertEquals(1, awaits)
        assertEquals(0, drains)
        closed = true
        wakes.trySend(Unit)
        withTimeout(1_000) { done.await() }
        job.join()
    }

    @Test
    fun closeWhileParkedEndsTheReaderPromptly() = runBlocking {
        var awaits = 0
        var drains = 0
        var closed = false
        val entered = CompletableDeferred<Unit>()
        val wakes = Channel<Unit>(Channel.UNLIMITED)
        val done = CompletableDeferred<Unit>()
        val job = launch {
            pumpPtyOutput(
                isClosed = { closed },
                awaitReadable = {
                    awaits++
                    entered.complete(Unit)
                    wakes.receive()
                },
                drain = { drains++; true },
            )
            done.complete(Unit)
        }
        entered.await()
        // close(): the flag flips and the wake pipe rings; the parked poll returns.
        closed = true
        wakes.trySend(Unit)
        withTimeout(1_000) { done.await() }
        job.join()
        assertEquals(1, awaits)
        assertEquals(0, drains)
    }

    @Test
    fun readerKeepsDrainingUntilTheFdEnds() = runBlocking {
        var awaits = 0
        var drains = 0
        val done = CompletableDeferred<Unit>()
        val job = launch {
            pumpPtyOutput(
                isClosed = { false },
                awaitReadable = { awaits++ },
                drain = { drains++; drains < 3 },
            )
            done.complete(Unit)
        }
        withTimeout(1_000) { done.await() }
        job.join()
        // The hangup path ends the loop through drain() == false, not isClosed.
        assertEquals(3, awaits)
        assertEquals(3, drains)
    }

    // endregion
}
