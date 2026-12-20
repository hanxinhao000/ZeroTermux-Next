package dev.zerotermux.terminal

import dev.zerotermux.runtime.LaunchSpec
import dev.zerotermux.terminal.data.execField
import dev.zerotermux.terminal.data.ptyArgv
import dev.zerotermux.terminal.data.ptyEnv
import dev.zerotermux.terminal.data.pumpPtyInput
import dev.zerotermux.terminal.data.pumpPtyOutput
import dev.zerotermux.terminal.data.waitStatusExitCode
import dev.zerotermux.terminal.data.waitStatusSignal
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
    fun waitStatusSignalNamesTheKillingSignalOnly() {
        assertNull(waitStatusSignal(0))
        assertNull(waitStatusSignal(3 shl 8))
        assertNull(waitStatusSignal(255 shl 8))
        assertEquals(1, waitStatusSignal(1))
        assertEquals(9, waitStatusSignal(9))
        // The core-dump bit is not part of the signal.
        assertEquals(11, waitStatusSignal(11 or 0x80))
        assertNull(waitStatusSignal(-1))
        assertNull(waitStatusSignal(0x7F or (19 shl 8)))
    }

    @Test
    fun anExitOf130IsNotASignal() {
        // `exit 130` and a SIGINT death share 130 as a status; only the signal check tells them apart.
        assertEquals(130, waitStatusExitCode(130 shl 8))
        assertNull(waitStatusSignal(130 shl 8))
        assertEquals(130, waitStatusExitCode(2))
        assertEquals(2, waitStatusSignal(2))
    }

    @Test
    fun waitStatusIsNullWhileRunning() {
        assertNull(waitStatusExitCode(-1))
        // Job-control stop status: low byte 0x7F means stopped, not terminated.
        assertNull(waitStatusExitCode(0x7F or (19 shl 8)))
    }

    // endregion

    // region pumpPtyOutput

    @Test(timeout = 15_000)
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
        done.await()
        job.join()
    }

    @Test(timeout = 15_000)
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
        done.await()
        job.join()
        assertEquals(1, awaits)
        assertEquals(0, drains)
    }

    @Test(timeout = 15_000)
    fun readerKeepsDrainingUntilTheFdEnds() = runBlocking {
        var awaits = 0
        var drains = 0
        // The injected edges never suspend, so the pump runs inline to completion.
        pumpPtyOutput(
            isClosed = { false },
            awaitReadable = { awaits++ },
            drain = { drains++; drains < 3 },
        )
        // The hangup path ends the loop through drain() == false, not isClosed.
        assertEquals(3, awaits)
        assertEquals(3, drains)
    }

    // endregion

    // region pumpPtyInput

    @Test(timeout = 15_000)
    fun aWriteWaitingOutAFullPtyIsDeliveredWholeAndInOrder() = runBlocking {
        // Pre-input a foreground is not reading yet must survive however long the
        // wait: the pty takes what its buffer holds, then EAGAINs until the
        // foreground resumes reading — the apt/compile/sleep case — and then gets
        // every byte in order.
        val ptyRoom = 6 * 1024
        val total = 24 * 1024
        val foregroundReads = CompletableDeferred<Unit>()
        val delivered = mutableListOf<Pair<Int, Int>>()
        var drained = 0
        val finished = CompletableDeferred<Boolean>()
        val job = launch {
            finished.complete(
                pumpPtyInput(
                    total = total,
                    isClosed = { false },
                    retryDelayMs = 5,
                ) { offset ->
                    val room = if (foregroundReads.isCompleted) {
                        total - offset
                    } else {
                        ptyRoom - drained
                    }
                    if (room <= 0) {
                        0
                    } else {
                        val n = minOf(room, total - offset)
                        drained += n
                        delivered += offset to n
                        n
                    }
                },
            )
        }
        // Past the old stall bound: the held bytes must still arrive once the
        // foreground starts reading.
        delay(2_500)
        foregroundReads.complete(Unit)
        assertTrue(finished.await())
        job.join()
        var expected = 0
        for ((offset, count) in delivered) {
            assertEquals(expected, offset)
            expected += count
        }
        assertEquals(total, expected)
    }

    @Test
    fun aClosedFdEndsTheWriteAtOnce() = runBlocking {
        var attempts = 0
        val finished = pumpPtyInput(
            total = 10,
            isClosed = { false },
            retryDelayMs = 5,
        ) { attempts++; -1 }
        assertFalse(finished)
        assertEquals(1, attempts)
    }

    @Test
    fun closingEndsTheWrite() = runBlocking {
        var closed = false
        val finished = pumpPtyInput(
            total = 10,
            isClosed = { closed },
            retryDelayMs = 5,
        ) { closed = true; 0 }
        assertFalse(finished)
    }

    // endregion
}
