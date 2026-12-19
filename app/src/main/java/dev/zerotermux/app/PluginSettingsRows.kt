package dev.zerotermux.app

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.RuntimeProfile
import dev.zerotermux.environment.profileFor
import dev.zerotermux.plugins.PluginCallResult
import dev.zerotermux.plugins.PluginKind
import dev.zerotermux.plugins.PluginSettingsRow
import dev.zerotermux.plugins.PushedItem
import dev.zerotermux.plugins.SettingsRowAction
import dev.zerotermux.plugins.data.PluginRuntime
import dev.zerotermux.plugins.region.RegionContracts
import dev.zerotermux.plugins.uiTarget
import kotlinx.coroutines.launch

/**
 * The settings page's plugin rows with the state of script-backed switches filled in: each
 * reads its script's `info` answer once for the row and again whenever [revision] changes,
 * which is when a plugin may have changed something. Until the answer comes the switch is off
 * and cannot be turned.
 */
@Composable
internal fun rememberPluginSettingsRows(
    rows: List<PluginSettingsRow>,
    environments: List<LinuxEnvironment>,
    profiles: List<RuntimeProfile>,
    runtime: PluginRuntime,
    revision: Int,
): List<PluginSettingsRow> {
    var states by remember { mutableStateOf<Map<String, Boolean>>(emptyMap()) }
    val toggles = rows.filterIsInstance<PluginSettingsRow.Toggle>().filter { it.action is SettingsRowAction.Script }
    LaunchedEffect(toggles.map { it.key }, revision) {
        toggles.forEach { row ->
            val script = row.action as SettingsRowAction.Script
            val environment = environments.firstOrNull { it.id == script.environmentId } ?: return@forEach
            launch {
                val result = runtime.call(row.plugin, environment, profiles.profileFor(environment), PluginKind.Info, script.script)
                val checked = (result as? PluginCallResult.Responded)?.response?.checked
                if (checked != null) states = states + (row.key to checked)
            }
        }
    }
    return rows.map { row ->
        if (row is PluginSettingsRow.Toggle && row.action is SettingsRowAction.Script) row.copy(checked = states[row.key]) else row
    }
}

/**
 * What a tap on [this] row starts, as the request every plugin entry makes; null for the
 * plugin's own page, which navigation opens, and for a row whose environment is gone.
 */
internal fun PluginSettingsRow.request(environments: List<LinuxEnvironment>): PluginActionRequest? {
    fun environment(id: Long?) = environments.firstOrNull { it.id == id }
    return when (this) {
        is PluginSettingsRow.OwnPage -> null
        is PluginSettingsRow.Page -> environment(environmentId)?.let {
            PluginActionRequest(plugin, it, id, title, null, null, plugin.manifest.uiTarget(page))
        }
        is PluginSettingsRow.Toggle -> actionRequest(id, action, environments)
        is PluginSettingsRow.Action -> actionRequest(id, action, environments)
    }
}

private fun PluginSettingsRow.actionRequest(
    id: String,
    action: SettingsRowAction,
    environments: List<LinuxEnvironment>,
): PluginActionRequest? = when (action) {
    is SettingsRowAction.Script -> environments.firstOrNull { it.id == action.environmentId }?.let {
        PluginActionRequest(plugin, it, id, title, action.script, action.run, null)
    }
    is SettingsRowAction.Program -> environments.firstOrNull { it.id == action.environmentId }?.let {
        PluginActionRequest(
            plugin, it, id, title, null, null, null,
            action.pushed ?: PushedItem(RegionContracts.SettingsEntries.id, null),
        )
    }
}
