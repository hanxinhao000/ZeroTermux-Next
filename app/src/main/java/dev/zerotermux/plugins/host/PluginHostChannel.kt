package dev.zerotermux.plugins.host

import java.io.File

/**
 * Everything one run's host-call channel needs, fixed when the run's script launch is
 * built. The channel serves exactly this run: its FIFOs live in a private directory
 * inside [dataDir], which the environment sees at [guestDataDir], so no other plugin
 * or run can reach them.
 *
 * [allowed] is the run's capability set — the manifest's declared phone capabilities
 * resolved by the caller; a call whose capability is absent is refused. Every backend
 * is optional: a null one makes its calls answer "not available".
 *
 * [resolveGuestFile] maps a guest path a `share` request names to a host file the app
 * may read, or null when the path is outside what may be shared. When null, only paths
 * under [guestDataDir] resolve (to [dataDir]).
 */
internal data class PluginHostChannelConfig(
    /** The plugin's manifest id; prefixes notification tags. */
    val pluginId: String,
    val allowed: Set<HostCapability>,
    /** The guest path the environment sees [dataDir] at, e.g. `/var/lib/zerotermux/plugins/<id>` in a rootfs. */
    val guestDataDir: String,
    /** The plugin's writable data directory on the host side. */
    val dataDir: File,
    val notify: HostNotifier? = null,
    val clipboard: HostClipboard? = null,
    val vibrator: HostVibrator? = null,
    val ui: PluginHostUi? = null,
    val forwarder: PluginCallForwarder? = null,
    val secrets: PluginSecretProvider? = null,
    val resolveGuestFile: ((String) -> File?)? = null,
)
