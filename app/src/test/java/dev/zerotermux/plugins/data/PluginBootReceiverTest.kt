package dev.zerotermux.plugins.data

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PluginBootReceiverTest {

    @Test
    fun `a process started by the boot broadcast schedules the pass`() {
        assertFalse(leftStoppedState(listOf(ProcessStart(cold = true, wasForceStopped = false))))
    }

    @Test
    fun `a launch out of the stopped state is not a boot`() {
        val starts = listOf(
            ProcessStart(cold = true, wasForceStopped = true),
            ProcessStart(cold = true, wasForceStopped = false),
        )

        assertTrue(leftStoppedState(starts))
    }

    @Test
    fun `starts inside the running process do not decide how it began`() {
        val reopenedAfterForceStop = listOf(
            ProcessStart(cold = false, wasForceStopped = false),
            ProcessStart(cold = true, wasForceStopped = true),
        )
        val bootedNormally = listOf(
            ProcessStart(cold = false, wasForceStopped = true),
            ProcessStart(cold = true, wasForceStopped = false),
        )

        assertTrue(leftStoppedState(reopenedAfterForceStop))
        assertFalse(leftStoppedState(bootedNormally))
    }

    @Test
    fun `no start record leaves the broadcast treated as a boot`() {
        assertFalse(leftStoppedState(emptyList()))
    }
}
