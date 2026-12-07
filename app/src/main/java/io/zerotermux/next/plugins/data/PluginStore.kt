package io.zerotermux.next.plugins.data

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import io.zerotermux.next.R
import io.zerotermux.next.environment.Distribution
import io.zerotermux.next.environment.RuntimeKind
import io.zerotermux.next.plugins.Plugin
import io.zerotermux.next.plugins.PluginInstall

internal val PluginCatalog = listOf(
    Plugin(
        "extra-keys", R.string.plugin_extra_keys, R.string.plugin_extra_keys_summary, R.string.plugin_extra_keys_about,
        null, R.string.zerotermux_team, true, "1.2.0", "18k", "Apache-2.0",
        "github.com/zerotermux/plugin-extra-keys", null,
        listOf(R.string.plugin_extra_keys_ui), emptyList(), R.string.plugin_extra_keys_whatsnew, R.drawable.ic_keyboard,
    ),
    Plugin(
        "colors", R.string.plugin_colors, R.string.plugin_colors_summary, R.string.plugin_colors_about,
        null, R.string.zerotermux_team, true, "2.1.0", "25k", "Apache-2.0",
        "github.com/zerotermux/plugin-colors", null,
        listOf(R.string.plugin_colors_ui), emptyList(), R.string.plugin_colors_whatsnew, R.drawable.ic_palette,
    ),
    Plugin(
        "mirror", R.string.plugin_mirror, R.string.plugin_mirror_summary, R.string.plugin_mirror_about,
        "mirror-tools", null, false, "0.9.4", "9.6k", "MIT",
        "github.com/mirror-tools/zt-mirror", listOf(Distribution.Termux, Distribution.Ubuntu, Distribution.Debian),
        emptyList(), listOf(R.string.plugin_mirror_exec1, R.string.plugin_mirror_exec2), R.string.plugin_mirror_whatsnew,
        R.drawable.ic_speed,
    ),
    Plugin(
        "qemu", R.string.plugin_qemu, R.string.plugin_qemu_summary, R.string.plugin_qemu_about,
        null, R.string.zerotermux_team, true, "3.0.2", "12k", "GPL-3.0",
        "github.com/zerotermux/plugin-qemu", listOf(Distribution.Termux),
        listOf(R.string.plugin_qemu_ui), listOf(R.string.plugin_qemu_exec1, R.string.plugin_qemu_exec2),
        R.string.plugin_qemu_whatsnew, R.drawable.ic_monitor,
    ),
    Plugin(
        "backup", R.string.plugin_backup, R.string.plugin_backup_summary, R.string.plugin_backup_about,
        "backup-kit", null, false, "1.0.1", "4.1k", "MIT",
        "github.com/backup-kit/zt-backup", listOf(Distribution.Ubuntu, Distribution.Debian),
        listOf(R.string.plugin_backup_ui), listOf(R.string.plugin_backup_exec1, R.string.plugin_backup_exec2),
        R.string.plugin_backup_whatsnew, R.drawable.ic_history,
        // Leaves out chroot-ng, so a listed distribution running on it is not a target.
        runtimes = setOf(RuntimeKind.Avf, RuntimeKind.PRoot),
    ),
)

/** Installed plugins for the prototype; kept in memory, two preinstalled to show both states. */
internal class PluginStore(showExamples: Boolean) {
    private val state = MutableStateFlow(if (showExamples) ExampleInstalls else emptyMap())
    val installed = state.asStateFlow()

    /** Example data covers each state: installed everywhere, update available, scoped to some environments, turned off. */
    fun setExamples(show: Boolean) {
        state.value = if (show) ExampleInstalls + state.value.filterKeys { it !in ExampleInstalls } else
            state.value.filterKeys { it !in ExampleInstalls }
    }

    fun install(plugin: Plugin, environments: Set<Long>?) {
        val previous = state.value[plugin.id]
        state.value = state.value + (
            plugin.id to PluginInstall(plugin.version, previous?.enabled ?: true, environments)
        )
    }

    fun setEnabled(id: String, enabled: Boolean) {
        val current = state.value[id] ?: return
        state.value = state.value + (id to current.copy(enabled = enabled))
    }

    fun disableAll() {
        state.value = state.value.mapValues { (_, install) -> install.copy(enabled = false) }
    }

    fun uninstall(id: String) {
        state.value = state.value - id
    }
}

private val ExampleInstalls = mapOf(
    "extra-keys" to PluginInstall("1.2.0", enabled = true),
    "colors" to PluginInstall("2.0.1", enabled = true),
    "mirror" to PluginInstall("0.9.4", enabled = true, environments = setOf(1L, 2L)),
    "backup" to PluginInstall("1.0.1", enabled = false, environments = setOf(1L)),
)
