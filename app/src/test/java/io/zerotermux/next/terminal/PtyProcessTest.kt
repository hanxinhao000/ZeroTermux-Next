package io.zerotermux.next.terminal

import io.zerotermux.next.runtime.LaunchSpec
import io.zerotermux.next.terminal.data.execField
import io.zerotermux.next.terminal.data.ptyArgv
import io.zerotermux.next.terminal.data.ptyEnv
import io.zerotermux.next.terminal.data.waitStatusExitCode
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
        workingDirectory: String = "/data/user/0/io.zerotermux.next/files",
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
}
