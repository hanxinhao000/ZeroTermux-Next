package dev.zerotermux.plugins.data

import dev.zerotermux.environment.Distribution
import dev.zerotermux.environment.EnvironmentStatus
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.RuntimeKind
import dev.zerotermux.plugins.region.CallMarkKind
import dev.zerotermux.plugins.region.RegionCallOrigin
import dev.zerotermux.plugins.region.RegionId
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PluginCallMarksTest {

    private val start = RegionId.parse("environment.start@1")!!
    private val open = RegionId.parse("session.open@1")!!

    private fun call(region: RegionId, sessionId: Long? = null) = RegionCall(
        region, environment(), RegionCallOrigin.Person, JSONObject(), sessionId,
    )

    private fun environment() = LinuxEnvironment(
        id = 3, distribution = Distribution.Debian, runtime = RuntimeKind.PRoot, status = EnvironmentStatus.Stopped,
    )

    private fun completed(invocation: String, changedBy: List<String> = emptyList(), replacedBy: String? = null) =
        RegionCallResult.Completed(invocation, JSONObject(), JSONObject(), replacedBy, changedBy)

    @Test
    fun `an adjusted, provided and blocked call each leave their mark`() {
        val marks = PluginCallMarks()
        marks.record(call(start), 3, completed("i1", changedBy = listOf("a", "b")))
        marks.record(call(open, 9), 3, completed("i2", replacedBy = "r"))
        marks.record(call(open, 10), 3, RegionCallResult.Cancelled("i3", "c", "no"))
        val byKind = marks.marks.value.associateBy { it.invocation }
        assertEquals(CallMarkKind.Adjusted, byKind.getValue("i1").kind)
        assertEquals(listOf("a", "b"), byKind.getValue("i1").plugins)
        assertEquals(CallMarkKind.Provided, byKind.getValue("i2").kind)
        assertEquals(9L, byKind.getValue("i2").sessionId)
        assertEquals(CallMarkKind.Blocked, byKind.getValue("i3").kind)
        assertEquals("no", byKind.getValue("i3").reason)
    }

    @Test
    fun `a later call replaces the mark and an unchanged one clears it`() {
        val marks = PluginCallMarks()
        marks.record(call(start), 3, completed("i1", changedBy = listOf("a")))
        marks.record(call(start), 3, completed("i2", changedBy = listOf("b")))
        assertEquals("i2", marks.marks.value.single().invocation)
        marks.record(call(start), 3, completed("i3"))
        assertTrue(marks.marks.value.isEmpty())
    }

    @Test
    fun `forgetting an environment drops its marks, a session only its own`() {
        val marks = PluginCallMarks()
        marks.record(call(start), 3, completed("i1", changedBy = listOf("a")))
        marks.record(call(open, 9), 3, completed("i2", changedBy = listOf("a")))
        marks.forgetSession(9)
        assertEquals("i1", marks.marks.value.single().invocation)
        marks.forgetEnvironment(3)
        assertNull(marks.marks.value.firstOrNull())
    }
}
