package dev.zerotermux.plugins.data.program

import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.TerminalSession
import dev.zerotermux.plugins.InstalledPlugin
import dev.zerotermux.plugins.LocalizedText
import dev.zerotermux.plugins.PluginCallResult
import dev.zerotermux.plugins.PluginInfoRow
import dev.zerotermux.plugins.PluginResponse
import dev.zerotermux.plugins.TerminalPluginStatus
import dev.zerotermux.plugins.region.RegionId
import org.json.JSONObject

private val TERMINAL_STATUS = RegionId("terminal.status", 1)
private val ENVIRONMENT_DETAILS = RegionId("environment.details", 1)

/**
 * The status lines programs pushed to `terminal.status@1`, per open session: a plugin's value
 * for the session itself wins over its value for the whole environment. A plugin that is
 * disabled or does not apply to the session's environment shows nothing, whatever it pushed.
 */
internal fun terminalStatusesOf(
    values: Map<SurfaceKey, JSONObject>,
    terminals: List<TerminalSession>,
    environments: List<LinuxEnvironment>,
    plugins: List<InstalledPlugin>,
): Map<Long, List<TerminalPluginStatus>> {
    if (values.isEmpty()) return emptyMap()
    val statuses = HashMap<Long, List<TerminalPluginStatus>>()
    for (session in terminals) {
        val environment = environments.firstOrNull { it.id == session.environmentId } ?: continue
        val lines = plugins.filter { it.enabled && it.appliesTo(environment) }.flatMap { plugin ->
            val own = values[SurfaceKey(plugin.id, environment.id, TERMINAL_STATUS, session.id)]
                ?: values[SurfaceKey(plugin.id, environment.id, TERMINAL_STATUS, null)]
            val items = own?.optJSONArray("lines") ?: return@flatMap emptyList()
            (0 until items.length()).mapNotNull { i ->
                val line = items.optJSONObject(i) ?: return@mapNotNull null
                TerminalPluginStatus(plugin.id, plugin.manifest.name, line.getString("text"), line.optString("action").ifEmpty { null })
            }
        }
        if (lines.isNotEmpty()) statuses[session.id] = lines
    }
    return statuses
}

/**
 * The rows programs pushed to `environment.details@1` that only show a reading. A row that
 * opens something or waits for a tap needs a place the details page does not draw yet, so it is
 * left out rather than shown as text that does nothing.
 */
internal fun environmentRowsOf(
    values: Map<SurfaceKey, JSONObject>,
    environment: LinuxEnvironment,
    plugins: List<InstalledPlugin>,
): List<PluginInfoRow> = plugins.filter { it.enabled && it.appliesTo(environment) }.flatMap { plugin ->
    val rows = values[SurfaceKey(plugin.id, environment.id, ENVIRONMENT_DETAILS, null)]?.optJSONArray("rows")
        ?: return@flatMap emptyList()
    (0 until rows.length()).mapNotNull { i ->
        val row = rows.optJSONObject(i) ?: return@mapNotNull null
        val text = row.optString("text").ifEmpty { null }
        if (text == null || row.has("opens")) return@mapNotNull null
        val title = row.getJSONObject("title")
        PluginInfoRow(
            pluginId = plugin.id,
            pluginName = plugin.manifest.name,
            rowId = row.getString("id"),
            label = LocalizedText(title.keys().asSequence().associateWith { title.getString(it) }),
            result = PluginCallResult.Responded(PluginResponse(ok = true, text = text)),
        )
    }
}
