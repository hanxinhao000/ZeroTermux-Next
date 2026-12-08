package dev.zerotermux.environment.data

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The su request state machine: who may ask, what each answer becomes, and that asking is never cached. */
class RootAccessControllerTest {

    @Test
    fun startsUnasked() = runBlocking {
        val controller = RootAccessController(askable = true) { true }
        assertEquals(RootAccess.Unasked, controller.state.value)
    }

    @Test
    fun grantedAskAllowsAndRefusedAskRefuses() = runBlocking {
        val granted = RootAccessController(askable = true) { true }
        assertEquals(RootAccess.Allowed, granted.request())
        assertEquals(RootAccess.Allowed, granted.state.value)

        val refused = RootAccessController(askable = true) { false }
        assertEquals(RootAccess.Refused, refused.request())
        assertEquals(RootAccess.Refused, refused.state.value)
    }

    @Test
    fun unaskableNeverRunsTheAsk() = runBlocking {
        var calls = 0
        val controller = RootAccessController(askable = false) {
            calls++
            true
        }
        assertEquals(RootAccess.Unasked, controller.request())
        assertEquals(0, calls)
        assertEquals(RootAccess.Unasked, controller.state.value)
    }

    @Test
    fun throwingAskFailsDifferentlyFromRefusal() = runBlocking {
        val controller = RootAccessController(askable = true) { error("su exploded") }
        assertEquals(RootAccess.Failed, controller.request())
        assertEquals(RootAccess.Failed, controller.state.value)
    }

    @Test
    fun cancellationPropagatesInsteadOfReadingAsFailure() = runBlocking {
        val controller = RootAccessController(askable = true) {
            throw kotlinx.coroutines.CancellationException("cancelled")
        }
        try {
            controller.request()
            org.junit.Assert.fail("expected CancellationException")
        } catch (expected: kotlinx.coroutines.CancellationException) {
            // Structured concurrency must not see the ask's cancellation as a verdict.
        }
    }

    @Test
    fun everyRequestAsksAgainSoRevocationIsSeen() = runBlocking {
        var calls = 0
        var granted = true
        val controller = RootAccessController(askable = true) {
            calls++
            granted
        }
        assertEquals(RootAccess.Allowed, controller.request())
        // The grant is only the current state: the next request re-verifies and can fail.
        granted = false
        assertEquals(RootAccess.Refused, controller.request())
        assertEquals(2, calls)
        // And asking again after a refusal is possible — nothing is cached permanently.
        granted = true
        assertEquals(RootAccess.Allowed, controller.request())
        assertEquals(3, calls)
    }

    @Test
    fun statePassesThroughCheckingWhileAsking() = runBlocking {
        val seen = mutableListOf<RootAccess>()
        val holder = arrayOfNulls<RootAccessController>(1)
        val controller = RootAccessController(askable = true) {
            seen += holder[0]!!.state.value
            true
        }
        holder[0] = controller
        assertEquals(RootAccess.Allowed, controller.request())
        assertEquals(listOf(RootAccess.Checking), seen)
    }
}
