package io.zerotermux.next.plugins

/**
 * An extension point a plugin contributes to (doc/runtime.md, Plugins). The "Interface" group of "What
 * it changes" lists the kinds a manifest declares; enum order is the display order.
 */
internal enum class ContributionKind {
    /** A terminal color scheme the user can pick in settings. */
    ColorScheme,

    /** An extra-keys layout the user can pick on the terminal page. */
    ExtraKeys,

    /** An item in the terminal's More menu. */
    TerminalAction,

    /** A form or list the app draws as a bottom panel or page. */
    Panel,

    /** A line of text on the environment details page. */
    InfoRow,

    /** A new kind of environment with create, start, stop and status scripts. */
    Runtime,

    /** A script the app runs on a schedule; its status shows on the plugin page. */
    BackgroundTask,
}

/**
 * Something a plugin's scripts may do, listed in the "Runs" group of "What it changes".
 * Plugins carry no sandbox, so this group states the declared reach, not a guarantee.
 */
internal enum class PluginExecChange {
    /** The `network` capability: scripts may reach the network. */
    AccessNetwork,

    /** The `modify-files` capability: scripts may change files inside the environment. */
    ModifyFiles,

    /** The `background` capability: scripts may keep running when the app is closed. */
    RunInBackground,

    /** Any contribution whose behavior is a script run inside the environment. */
    RunScripts,
}

/** What a manifest declares it changes, split into interface and execution groups. */
internal data class DeclaredChanges(
    val ui: List<ContributionKind>,
    val exec: List<PluginExecChange>,
)

/**
 * What an update newly declares: execution capabilities and contribution kinds the previous
 * version did not have. The update flow shows these before anything else.
 */
internal data class CapabilityChanges(
    val addedCapabilities: List<PluginCapability>,
    val addedContributions: List<ContributionKind>,
)
