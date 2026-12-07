package io.zerotermux.next.app

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import io.zerotermux.next.environment.LinuxEnvironment
import io.zerotermux.next.environment.RuntimeProfile
import io.zerotermux.next.environment.profileFor
import io.zerotermux.next.plugins.InstalledPlugin
import io.zerotermux.next.plugins.PluginCallResult
import io.zerotermux.next.plugins.PluginInfoRow
import io.zerotermux.next.plugins.PluginKind
import io.zerotermux.next.plugins.data.PluginRuntime
import io.zerotermux.next.plugins.infoRowsFor
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope

/**
 * The environment details page's plugin info rows: every enabled plugin's info contribution runs
 * its script once for the environment and keeps the answer until the environment or the installed
 * plugin set changes. Only environments that can host scripts produce rows.
 */
@Composable
internal fun rememberPluginInfoRows(
    environment: LinuxEnvironment,
    plugins: List<InstalledPlugin>,
    runtime: PluginRuntime,
    profiles: List<RuntimeProfile>,
): List<PluginInfoRow> {
    val supported = remember(environment.id) { runtime.supportsScripts(environment) }
    val specs = remember(environment.id, plugins, supported) {
        if (supported) plugins.infoRowsFor(environment) else emptyList()
    }
    var results by remember { mutableStateOf<Map<String, PluginCallResult>>(emptyMap()) }
    LaunchedEffect(specs) {
        val profile = profiles.profileFor(environment)
        coroutineScope {
            specs.map { spec ->
                async {
                    spec.plugin.id + "/" + spec.row.id to
                        runtime.call(spec.plugin, environment, profile, PluginKind.Info, spec.row.script)
                }
            }.awaitAll().forEach { (key, result) -> results = results + (key to result) }
        }
    }
    return specs.map { spec ->
        PluginInfoRow(
            pluginId = spec.plugin.id,
            rowId = spec.row.id,
            label = spec.row.label,
            result = results[spec.plugin.id + "/" + spec.row.id],
        )
    }
}
