package dev.zerotermux.environment.ui

import dev.zerotermux.environment.Distribution
import dev.zerotermux.environment.EnvironmentActivity
import dev.zerotermux.environment.EnvironmentStatus
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.RuntimeKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The activity card's fallback: real readings whenever the backend sampled them, the mock's
 * sample series only while example data is on — never invented numbers in a real build.
 */
class EnvironmentActivityTest {

    private fun environment(
        activity: EnvironmentActivity?,
        status: EnvironmentStatus = EnvironmentStatus.Running,
    ) = LinuxEnvironment(
        id = 5,
        distribution = Distribution.Debian,
        runtime = RuntimeKind.PRoot,
        storage = "1 GB",
        status = status,
        activity = activity,
    )

    @Test
    fun `real readings are used whenever the backend sampled them`() {
        val activity = EnvironmentActivity(1024, 4096, 37.6f, listOf(0.1f, 0.9f))
        val readings = activityReadings(environment(activity), showExamples = false)
        assertEquals("1 KB / 4 KB", readings.memory)
        assertEquals("37%", readings.cpu)
        assertEquals(listOf(0.1f, 0.9f), readings.trend)
    }

    @Test
    fun `missing readings stay empty while examples are off`() {
        val readings = activityReadings(environment(null), showExamples = false)
        assertEquals("—", readings.memory)
        assertEquals("—", readings.cpu)
        assertTrue(readings.trend.isEmpty())
    }

    @Test
    fun `the sample series stands in only while examples are on`() {
        val readings = activityReadings(environment(null), showExamples = true)
        assertEquals("1.21 / 3.80 GB", readings.memory)
        assertEquals(40, readings.trend.size)
        assertTrue(readings.cpu.endsWith("%"))
    }

    @Test
    fun `a too-short real trend is not padded with sample data`() {
        val activity = EnvironmentActivity(2048, 8192, 12f, listOf(0.5f))
        for (showExamples in listOf(false, true)) {
            val readings = activityReadings(environment(activity), showExamples)
            assertEquals("2 KB / 8 KB", readings.memory)
            assertEquals("12%", readings.cpu)
            assertTrue(readings.trend.isEmpty())
        }
    }

    @Test
    fun `the section stays away when a running environment has no readings`() {
        // Regression: the card used to render uptime plus dashes for memory and CPU.
        assertFalse(activitySectionVisible(environment(null), showExamples = false))
        assertTrue(activitySectionVisible(environment(null), showExamples = true))
        assertTrue(activitySectionVisible(
            environment(EnvironmentActivity(1, 2, 3f, listOf(0.1f, 0.2f))),
            showExamples = false,
        ))
        assertFalse(activitySectionVisible(
            environment(EnvironmentActivity(1, 2, 3f, listOf(0.1f, 0.2f)), EnvironmentStatus.Stopped),
            showExamples = true,
        ))
    }
}
