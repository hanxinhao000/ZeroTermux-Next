package dev.zerotermux.plugins.data.program

import dev.zerotermux.environment.Distribution
import dev.zerotermux.environment.EnvironmentStatus
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.RuntimeKind
import dev.zerotermux.plugins.InstalledPlugin
import dev.zerotermux.plugins.LocalizedText
import dev.zerotermux.plugins.PluginContributions
import dev.zerotermux.plugins.PluginManifest
import dev.zerotermux.plugins.PluginRequires
import dev.zerotermux.plugins.PluginSettingsRow
import dev.zerotermux.plugins.layout.TerminalLayoutFallback
import dev.zerotermux.plugins.layout.TerminalLayoutKey
import dev.zerotermux.plugins.layout.TerminalLayoutSource
import dev.zerotermux.plugins.layout.TerminalLayoutState
import dev.zerotermux.plugins.layout.terminalLayoutState
import dev.zerotermux.plugins.region.RegionContracts
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SurfaceFeedsTest {
    private val environment = LinuxEnvironment(7, Distribution.Debian, RuntimeKind.PRoot, null, EnvironmentStatus.Running)
    private val menu = RegionContracts.TerminalMenu.id
    private val schemes = RegionContracts.TerminalColorScheme.id
    private val keys = RegionContracts.TerminalKeys.id
    private val settings = RegionContracts.SettingsEntries.id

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

    private fun text(en: String) = JSONObject().put("en", en)
    private fun obj(vararg pairs: Pair<String, Any>) = JSONObject().apply { pairs.forEach { put(it.first, it.second) } }
    private fun list(vararg items: JSONObject) = JSONArray().apply { items.forEach { put(it) } }
    private fun key(region: dev.zerotermux.plugins.region.RegionId, session: Long? = null) =
        SurfaceKey("dev.example.p", 7, region, session)

    @Test
    fun `pushed menu entries become actions that go back to the program`() {
        val value = obj("entries" to list(obj("id" to "a", "title" to text("A"), "kind" to "action")))
        val actions = menuActionsOf(mapOf(key(menu, 3) to value), environment, 3, listOf(plugin()))
        assertEquals("a", actions.single().action.id)
        assertNull(actions.single().target)
        assertEquals(3L, actions.single().pushed?.session)
        assertTrue(menuActionsOf(mapOf(key(menu, 3) to value), environment, 4, listOf(plugin())).isEmpty())
        assertTrue(menuActionsOf(mapOf(key(menu, 3) to value), environment, 3, listOf(plugin(enabled = false))).isEmpty())
    }

    @Test
    fun `a pushed scheme needs every color and key layouts keep the data file caps`() {
        val colors = JSONObject().put("foreground", "#FFFFFF").put("background", "#000000")
        repeat(16) { colors.put("ansi$it", "#112233") }
        val value = obj("schemes" to list(obj("id" to "s", "name" to text("S"), "colors" to colors)))
        assertEquals("dev.example.p/s", colorSchemesOf(mapOf(key(schemes) to value), listOf(plugin())).single().key)
        colors.remove("ansi15")
        assertTrue(colorSchemesOf(mapOf(key(schemes) to value), listOf(plugin())).isEmpty())

        val rows = JSONArray().put(JSONArray().put("ESC").put("TAB"))
        val layouts = obj("layouts" to list(obj("id" to "l", "name" to text("L"), "rows" to rows)))
        assertEquals(listOf(listOf("ESC", "TAB")), keyLayoutsOf(mapOf(key(keys) to layouts), listOf(plugin())).single().rows)
        val tooLong = obj("layouts" to list(obj("id" to "l", "name" to text("L"), "rows" to JSONArray().put(JSONArray().put("x".repeat(65))))))
        assertTrue(keyLayoutsOf(mapOf(key(keys) to tooLong), listOf(plugin())).isEmpty())
    }

    @Test
    fun `pushed settings rows read as page toggle and action`() {
        val value = obj(
            "rows" to list(
                obj("id" to "p", "title" to text("P"), "kind" to "page", "opens" to "home"),
                obj("id" to "t", "title" to text("T"), "kind" to "toggle", "state" to true),
                obj("id" to "a", "title" to text("A"), "kind" to "action"),
            ),
        )
        val rows = pushedSettingsRows(mapOf(key(settings) to value), listOf(plugin()))
        assertEquals(3, rows.size)
        assertTrue(rows[0] is PluginSettingsRow.Page)
        assertEquals(true, (rows[1] as PluginSettingsRow.Toggle).checked)
        assertTrue(rows[2] is PluginSettingsRow.Action)
    }

    @Test
    fun `pushed plugin settings opens and details rows`() {
        val opens = obj("opens" to "home")
        assertEquals("home", pushedSettingsOpens(mapOf(key(RegionContracts.PluginSettings.id) to opens), "dev.example.p"))
        assertNull(pushedSettingsOpens(emptyMap(), "dev.example.p"))
        val rows = obj(
            "rows" to list(
                obj("id" to "r", "title" to text("R")),
                obj("id" to "t", "title" to text("T"), "text" to "x"),
            ),
        )
        val actions = environmentActionsOf(mapOf(key(RegionContracts.EnvironmentDetails.id) to rows), environment, listOf(plugin()))
        assertEquals(listOf("r"), actions.map { it.action.id })
    }

    @Test
    fun `a pushed layout that cannot be drawn is offered and falls back with its reason`() {
        val layoutRegion = RegionContracts.TerminalLayout.id
        val good = JSONObject("""{"format":"terminal-layout@1","portrait":{"type":"terminal","id":"t"}}""")
        val bad = JSONObject("""{"format":"terminal-layout@1","portrait":{"type":"column","id":"r","children":[
            {"type":"terminal","id":"a"},{"type":"terminal","id":"b"}]}}""")
        val pushed = obj(
            "layouts" to list(
                obj("id" to "good", "name" to text("Good"), "tree" to good),
                obj("id" to "bad", "name" to text("Bad"), "tree" to bad),
            ),
        )
        val entries = terminalLayoutsOf(mapOf(key(layoutRegion) to pushed), listOf(plugin()))
        assertEquals(listOf("good", "bad"), entries.map { it.key.layoutId })
        assertTrue(entries.all { it.source == TerminalLayoutSource.Program })

        val badKey = TerminalLayoutKey("dev.example.p", "bad")
        val state = terminalLayoutState(badKey, entries, { true }, emptySet(), null, repairMode = false)
        assertTrue((state as TerminalLayoutState.FellBack).reason is TerminalLayoutFallback.Invalid)
        val goodState = terminalLayoutState(TerminalLayoutKey("dev.example.p", "good"), entries, { true }, emptySet(), null, false)
        assertTrue(goodState is TerminalLayoutState.Applied)
    }
}
