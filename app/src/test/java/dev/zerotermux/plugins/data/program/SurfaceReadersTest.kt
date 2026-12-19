package dev.zerotermux.plugins.data.program

import dev.zerotermux.environment.Distribution
import dev.zerotermux.environment.EnvironmentStatus
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.RuntimeKind
import dev.zerotermux.environment.TerminalSession
import dev.zerotermux.plugins.InstalledPlugin
import dev.zerotermux.plugins.LocalizedText
import dev.zerotermux.plugins.PluginCallResult
import dev.zerotermux.plugins.PluginContributions
import dev.zerotermux.plugins.PluginManifest
import dev.zerotermux.plugins.PluginRequires
import dev.zerotermux.plugins.region.RegionId
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SurfaceReadersTest {
    private val environment = LinuxEnvironment(7, Distribution.Debian, RuntimeKind.PRoot, null, EnvironmentStatus.Running)
    private val other = LinuxEnvironment(8, Distribution.Debian, RuntimeKind.PRoot, null, EnvironmentStatus.Running)
    private val status = RegionId("terminal.status", 1)
    private val details = RegionId("environment.details", 1)

    private fun plugin(id: String = "dev.example.p", enabled: Boolean = true) = InstalledPlugin(
        manifest = PluginManifest(
            id = id, version = "1.0.0", minAppVersion = 1,
            name = LocalizedText(mapOf("en" to "Name of $id")), summary = LocalizedText(mapOf("en" to "")),
            description = LocalizedText(mapOf("en" to "")), developer = "d", license = "MIT",
            sourceUrl = "https://example.com", environments = null, capabilities = emptySet(),
            requires = PluginRequires(), contributions = PluginContributions(),
        ),
        previousVersion = null, enabled = enabled, environments = null,
    )

    private fun session(id: Long, environmentId: Long) = TerminalSession(id, environmentId, 1, "/root", null, 0L)

    private fun lines(vararg texts: String) = JSONObject().put(
        "lines", JSONArray().apply { texts.forEach { put(JSONObject().put("text", it).put("action", "reset")) } },
    )

    @Test
    fun `a session's own value wins over the environment's and lines keep their action`() {
        val values = mapOf(
            SurfaceKey("dev.example.p", 7, status, null) to lines("env"),
            SurfaceKey("dev.example.p", 7, status, 2) to lines("a", "b"),
        )
        val result = terminalStatusesOf(values, listOf(session(1, 7), session(2, 7), session(3, 8)), listOf(environment, other), listOf(plugin()))
        assertEquals(listOf("env"), result.getValue(1).map { it.status })
        assertEquals(listOf("a", "b"), result.getValue(2).map { it.status })
        assertEquals("reset", result.getValue(1).single().action)
        assertEquals("Name of dev.example.p", result.getValue(1).single().pluginName.resolve("en"))
        assertTrue(3L !in result)
    }

    @Test
    fun `a disabled plugin shows nothing whatever it pushed`() {
        val values = mapOf(SurfaceKey("dev.example.p", 7, status, null) to lines("x"))
        assertTrue(terminalStatusesOf(values, listOf(session(1, 7)), listOf(environment), listOf(plugin(enabled = false))).isEmpty())
    }

    @Test
    fun `detail rows that only show a reading become info rows`() {
        val rows = JSONArray()
            .put(JSONObject().put("id", "a").put("title", JSONObject().put("en", "Sessions")).put("text", "3"))
            .put(JSONObject().put("id", "b").put("title", JSONObject().put("en", "Open")).put("text", "x").put("opens", "page"))
            .put(JSONObject().put("id", "c").put("title", JSONObject().put("en", "Idle")))
        val values = mapOf(SurfaceKey("dev.example.p", 7, details, null) to JSONObject().put("rows", rows))
        val result = environmentRowsOf(values, environment, listOf(plugin()))
        assertEquals(listOf("a"), result.map { it.rowId })
        assertEquals("Sessions", result.single().label.resolve("en"))
        assertEquals("3", ((result.single().result as PluginCallResult.Responded).response.text))
        assertTrue(environmentRowsOf(values, other, listOf(plugin())).isEmpty())
    }
}
