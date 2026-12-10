package dev.zerotermux.environment.data

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test

class RootAccessControllerTest {
    @Test
    fun requestsPublishEachVerdict() = runBlocking {
        val controller = RootAccessController(askable = true)
        assertEquals(RootAccess.Unasked, controller.state.value)
        for (verdict in listOf(RootAccess.Allowed, RootAccess.Refused, RootAccess.Failed, RootAccess.Allowed)) {
            val result = controller.request {
                assertEquals(RootAccess.Checking, controller.state.value)
                verdict
            }
            assertEquals(verdict, result)
            assertEquals(verdict, controller.state.value)
        }
    }

    @Test
    fun unaskableNeverRunsTheAsk() = runBlocking {
        val controller = RootAccessController(askable = false)
        assertEquals(RootAccess.Unasked, controller.request { error("unexpected root request") })
        assertEquals(RootAccess.Unasked, controller.state.value)
    }

    @Test
    fun cancellationRestoresTheLastVerdict() = runBlocking {
        val controller = RootAccessController(askable = true)
        controller.request { RootAccess.Allowed }
        try {
            controller.request { throw CancellationException("cancelled") }
            fail("expected CancellationException")
        } catch (_: CancellationException) {
            assertEquals(RootAccess.Allowed, controller.state.value)
        }
    }
}
