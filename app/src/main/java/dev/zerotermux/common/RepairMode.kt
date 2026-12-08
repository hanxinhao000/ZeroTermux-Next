package dev.zerotermux.common

/**
 * Whether the process was launched through the "Repair mode" launcher shortcut.
 * MainActivity writes it from the launch intent before the view model builds the
 * backends, so [dev.zerotermux.plugins.data.PluginStore] can skip its disk scan and
 * the environment backend can leave installs alone: a startup crash a plugin could
 * cause never happens while repairing. Process-wide because the backends are
 * singletons; entering repair mode on a warm start toggles the plugin store at
 * runtime instead.
 */
internal object RepairMode {
    @Volatile
    var requested: Boolean = false
}
