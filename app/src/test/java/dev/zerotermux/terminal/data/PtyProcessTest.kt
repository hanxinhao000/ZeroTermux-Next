package dev.zerotermux.terminal.data

import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertNotSame
import org.junit.Test

/** pty sessions park a reader and a reaper each; they must not sit on Dispatchers.IO. */
class PtyProcessTest {

    @Test
    fun `pty workers run on a dedicated pool, not Dispatchers IO`() {
        assertNotSame(Dispatchers.IO, ptyDispatcher)
    }
}
