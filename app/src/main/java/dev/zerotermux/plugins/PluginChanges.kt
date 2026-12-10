package dev.zerotermux.plugins

import dev.zerotermux.R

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

/** The "What it changes" text for one contribution kind. */
internal val ContributionKind.labelRes: Int
    get() = when (this) {
        ContributionKind.ColorScheme -> R.string.plugin_kind_color_scheme
        ContributionKind.ExtraKeys -> R.string.plugin_kind_extra_keys
        ContributionKind.TerminalAction -> R.string.plugin_kind_terminal_action
        ContributionKind.Panel -> R.string.plugin_kind_panel
        ContributionKind.InfoRow -> R.string.plugin_kind_info_row
        ContributionKind.Runtime -> R.string.plugin_kind_runtime
        ContributionKind.BackgroundTask -> R.string.plugin_kind_background_task
    }

/** The "What it changes" text for one declared execution reach. */
internal val PluginExecChange.labelRes: Int
    get() = when (this) {
        PluginExecChange.AccessNetwork -> R.string.plugin_exec_network
        PluginExecChange.ModifyFiles -> R.string.plugin_exec_modify_files
        PluginExecChange.RunInBackground -> R.string.plugin_exec_background
        PluginExecChange.RunScripts -> R.string.plugin_exec_scripts
    }

/** The text for one declared capability; capabilities share the "Runs" group's wording. */
internal val PluginCapability.labelRes: Int
    get() = when (this) {
        PluginCapability.Network -> R.string.plugin_exec_network
        PluginCapability.ModifyFiles -> R.string.plugin_exec_modify_files
        PluginCapability.Background -> R.string.plugin_exec_background
    }

/**
 * What [manifest] declares it changes, for the "What it changes" section of the plugin page
 * (doc/runtime.md, Plugins): [DeclaredChanges.ui] lists the extension points in use and
 * [DeclaredChanges.exec] what its scripts may do. The page maps each item to text.
 */
internal fun declaredChanges(manifest: PluginManifest): DeclaredChanges {
    val kinds = contributionKinds(manifest.contributions)
    return DeclaredChanges(
        ui = ContributionKind.entries.filter { it in kinds },
        exec = buildList {
            if (PluginCapability.Network in manifest.capabilities) add(PluginExecChange.AccessNetwork)
            if (PluginCapability.ModifyFiles in manifest.capabilities) add(PluginExecChange.ModifyFiles)
            if (PluginCapability.Background in manifest.capabilities) add(PluginExecChange.RunInBackground)
            if (manifest.contributions.hasScriptContributions) add(PluginExecChange.RunScripts)
        },
    )
}

/**
 * What changed between two manifest versions for the update flow: capabilities and
 * contribution kinds the new version declares and the old one did not. Items are listed in
 * enum order so the page can show "new" entries first.
 */
internal fun capabilityChanges(old: PluginManifest, new: PluginManifest): CapabilityChanges {
    val oldKinds = contributionKinds(old.contributions)
    val newKinds = contributionKinds(new.contributions)
    return CapabilityChanges(
        addedCapabilities = PluginCapability.entries.filter {
            it in new.capabilities && it !in old.capabilities
        },
        addedContributions = ContributionKind.entries.filter {
            it in newKinds && it !in oldKinds
        },
    )
}

private fun contributionKinds(contributions: PluginContributions): Set<ContributionKind> = buildSet {
    if (contributions.colorSchemes.isNotEmpty()) add(ContributionKind.ColorScheme)
    if (contributions.extraKeys.isNotEmpty()) add(ContributionKind.ExtraKeys)
    if (contributions.terminalActions.isNotEmpty()) add(ContributionKind.TerminalAction)
    if (contributions.panels.isNotEmpty()) add(ContributionKind.Panel)
    if (contributions.infoRows.isNotEmpty()) add(ContributionKind.InfoRow)
    if (contributions.runtimes.isNotEmpty()) add(ContributionKind.Runtime)
    if (contributions.backgroundTasks.isNotEmpty()) add(ContributionKind.BackgroundTask)
}

/**
 * Whether any contribution's behavior is a script run inside an environment — the "plugin has
 * script contributions" data of plugin-protocol-v2 §10. Color schemes and key layouts are data
 * the app reads; every other contribution kind runs scripts. This is the single list of
 * script-bearing kinds: a contribution type that runs scripts joins it here.
 */
internal val PluginContributions.hasScriptContributions: Boolean
    get() = terminalActions.isNotEmpty() ||
        environmentActions.isNotEmpty() ||
        panels.isNotEmpty() ||
        infoRows.isNotEmpty() ||
        runtimes.isNotEmpty() ||
        backgroundTasks.isNotEmpty() ||
        services.isNotEmpty()

/** [PluginContributions.hasScriptContributions] on this manifest's contributions. */
internal val PluginManifest.hasScriptContributions: Boolean
    get() = contributions.hasScriptContributions

/**
 * True when every contribution is a data file the app reads itself (color schemes, key
 * layouts): environment scope cannot affect such a plugin, so the detail page does not offer
 * it. A plugin with no contributions at all counts as data-only too.
 */
internal val PluginManifest.dataOnly: Boolean
    get() = !contributions.hasScriptContributions
