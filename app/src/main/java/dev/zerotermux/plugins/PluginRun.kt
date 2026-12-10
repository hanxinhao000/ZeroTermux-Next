package dev.zerotermux.plugins

/**
 * How a user-triggered script contribution runs (doc/plugins.md): `background` streams
 * JSON Lines events into the app-level operation registry, `session` opens a terminal
 * session running the script. A contribution without `run` uses the default, background.
 */
internal enum class PluginRunMode(val wireName: String) {
    Background("background"),
    Session("session"),
    ;

    companion object {
        /** The mode a manifest's `run` value names, or null when it names something else. */
        fun parse(value: String): PluginRunMode? = entries.firstOrNull { it.wireName == value }
    }
}
