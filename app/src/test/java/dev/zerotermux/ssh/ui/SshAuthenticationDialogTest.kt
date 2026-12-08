package dev.zerotermux.ssh.ui

import dev.zerotermux.ssh.AuthStep
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The ended page — Close or Retry — belongs to endings the flow reports on its own. A cancel
 * the person chose closes the dialog before the flow lands on [AuthStep.Canceled], so no step
 * still waiting for input may be treated as finished.
 */
class SshAuthenticationDialogTest {

    @Test
    fun `the three ending steps finish the attempt`() {
        assertTrue(authStepFinished(AuthStep.Canceled))
        assertTrue(authStepFinished(AuthStep.TimedOut))
        assertTrue(authStepFinished(AuthStep.Failed))
    }

    @Test
    fun `every step still waiting for input or progress is not finished`() {
        AuthStep.entries
            .filter { it != AuthStep.Canceled && it != AuthStep.TimedOut && it != AuthStep.Failed }
            .forEach { assertFalse("$it must not be finished", authStepFinished(it)) }
    }
}
