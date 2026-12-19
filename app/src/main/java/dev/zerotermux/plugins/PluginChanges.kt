package dev.zerotermux.plugins

import dev.zerotermux.R
import dev.zerotermux.plugins.deps.PluginDependency
import dev.zerotermux.plugins.deps.depVersionSatisfies
import dev.zerotermux.plugins.host.HostCapability

/**
 * An extension point a plugin contributes to (doc/runtime.md, Plugins). The "Interface" group of "What
 * it changes" lists the kinds a manifest declares; enum order is the display order.
 */
internal enum class ContributionKind {
    /** A terminal color scheme the user can pick in settings. */
    ColorScheme,

    /** An extra-keys layout the user can pick on the terminal page. */
    ExtraKeys,

    /** Keys added to the built-in extra keys row, next to the keys already there. */
    ExtraKeyAddition,

    /** An item in the terminal's More menu. */
    TerminalAction,

    /** A row on an environment's details page that opens a panel or runs a script there. */
    EnvironmentAction,

    /** A form or list the app draws as a bottom panel. */
    Panel,

    /** A page built from the app's components, opened from an action. */
    Page,

    /** A line of text on the environment details page. */
    InfoRow,

    /** A new kind of environment with create, start, stop and status scripts. */
    Runtime,

    /** A script the app runs on a schedule; its status shows on the plugin page. */
    BackgroundTask,

    /** A process that runs for as long as its environment is up. */
    Service,

    /** A tool the app's MCP service offers to connected clients. */
    McpTool,

    /** An entry the person can put on the home page or the launcher. */
    Shortcut,

    /** A script the person can switch on to run after the phone boots. */
    OnBoot,

    /** Scripts run when an environment is created, starts or stops, or a session opens. */
    Hook,

    /** A status line under the terminal's top bar while a session is open. */
    TerminalStatus,

    /** Secrets the plugin asks the person to enter, sealed by the app. */
    Secret,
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

    /** The `modify-environment` capability: scripts may change the environment's own settings. */
    ModifyEnvironment,

    /** The `background` capability: scripts may keep running when the app is closed. */
    RunInBackground,

    /** Any contribution whose behavior is a script run inside the environment. */
    RunScripts,
}

/** What a manifest declares it changes, split into interface and execution groups. */
internal data class DeclaredChanges(
    val ui: List<ContributionKind>,
    val exec: List<PluginExecChange>,
    /** Phone capabilities (`notify`, `clipboard`, `share`, `open`, `pick-file`, `save-file`, `vibrate`). */
    val hostCapabilities: List<HostCapability> = emptyList(),
    /** The "Behavior" group: region behaviors of a schema 3 plugin; empty for schema 2. */
    val behaviors: List<BehaviorLine> = emptyList(),
)

/**
 * What an update newly declares: execution capabilities and contribution kinds the previous
 * version did not have. The update flow shows these before anything else.
 */
internal data class CapabilityChanges(
    val addedCapabilities: List<PluginCapability>,
    val addedContributions: List<ContributionKind>,
    /** The update newly allows scripts to modify the environment. */
    val addedModifyEnvironment: Boolean = false,
    /** Phone capabilities newly declared by the update. */
    val addedHostCapabilities: List<HostCapability> = emptyList(),
    /** Dependencies newly added or whose minimum version increased in the update. */
    val addedDependencies: List<PluginDependency> = emptyList(),
    /** Region behaviors a schema 3 update newly asks for ([addedBehaviorLines]); empty for schema 2. */
    val addedBehaviors: List<BehaviorLine> = emptyList(),
)

/** The "What it changes" text for one contribution kind. */
internal val ContributionKind.labelRes: Int
    get() = when (this) {
        ContributionKind.ColorScheme -> R.string.plugin_kind_color_scheme
        ContributionKind.ExtraKeys -> R.string.plugin_kind_extra_keys
        ContributionKind.ExtraKeyAddition -> R.string.plugin_kind_extra_key_addition
        ContributionKind.TerminalAction -> R.string.plugin_kind_terminal_action
        ContributionKind.EnvironmentAction -> R.string.plugin_kind_environment_action
        ContributionKind.Panel -> R.string.plugin_kind_panel
        ContributionKind.Page -> R.string.plugin_kind_page
        ContributionKind.InfoRow -> R.string.plugin_kind_info_row
        ContributionKind.Runtime -> R.string.plugin_kind_runtime
        ContributionKind.BackgroundTask -> R.string.plugin_kind_background_task
        ContributionKind.Service -> R.string.plugin_kind_service
        ContributionKind.McpTool -> R.string.plugin_kind_mcp_tool
        ContributionKind.Shortcut -> R.string.plugin_kind_shortcut
        ContributionKind.OnBoot -> R.string.plugin_kind_on_boot
        ContributionKind.Hook -> R.string.plugin_kind_hook
        ContributionKind.TerminalStatus -> R.string.plugin_kind_terminal_status
        ContributionKind.Secret -> R.string.plugin_kind_secret
    }

/** The "What it changes" text for one declared execution reach. */
internal val PluginExecChange.labelRes: Int
    get() = when (this) {
        PluginExecChange.AccessNetwork -> R.string.plugin_exec_network
        PluginExecChange.ModifyFiles -> R.string.plugin_exec_modify_files
        PluginExecChange.ModifyEnvironment -> R.string.plugin_exec_modify_environment
        PluginExecChange.RunInBackground -> R.string.plugin_exec_background
        PluginExecChange.RunScripts -> R.string.plugin_exec_scripts
    }

/** The "Runs" text for one phone ability the plugin may use. */
internal val HostCapability.labelRes: Int
    get() = when (this) {
        HostCapability.Notify -> R.string.plugin_host_notify
        HostCapability.Clipboard -> R.string.plugin_host_clipboard
        HostCapability.Share -> R.string.plugin_host_share
        HostCapability.Open -> R.string.plugin_host_open
        HostCapability.PickFile -> R.string.plugin_host_pick_file
        HostCapability.SaveFile -> R.string.plugin_host_save_file
        HostCapability.Vibrate -> R.string.plugin_host_vibrate
    }

/** The "Runs" group as text: the execution reach first, then the phone abilities. */
internal val DeclaredChanges.execLabels: List<Int>
    get() = exec.map { it.labelRes } + hostCapabilities.map { it.labelRes }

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
            if (manifest.modifyEnvironment) add(PluginExecChange.ModifyEnvironment)
            if (PluginCapability.Background in manifest.capabilities) add(PluginExecChange.RunInBackground)
            if (manifest.contributions.hasScriptContributions) add(PluginExecChange.RunScripts)
        },
        hostCapabilities = HostCapability.entries.filter { it in manifest.hostCapabilities },
        behaviors = behaviorLines(manifest.intercepts.map { it.toRegionDeclaration() }),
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
    val oldDeps = old.dependencies.associateBy { it.pluginId }
    val addedDeps = new.dependencies.filter { dep ->
        val prev = oldDeps[dep.pluginId]
        prev == null || !depVersionSatisfies(prev.minVersion, dep.minVersion)
    }
    return CapabilityChanges(
        addedCapabilities = PluginCapability.entries.filter {
            it in new.capabilities && it !in old.capabilities
        },
        addedContributions = ContributionKind.entries.filter {
            it in newKinds && it !in oldKinds
        },
        addedModifyEnvironment = new.modifyEnvironment && !old.modifyEnvironment,
        addedHostCapabilities = HostCapability.entries.filter {
            it in new.hostCapabilities && it !in old.hostCapabilities
        },
        addedDependencies = addedDeps,
        addedBehaviors = addedBehaviorLines(
            old = if (old.schema >= 3) old.intercepts.map { it.toRegionDeclaration() } else null,
            new = new.intercepts.map { it.toRegionDeclaration() },
        ),
    )
}

private fun contributionKinds(contributions: PluginContributions): Set<ContributionKind> = buildSet {
    if (contributions.colorSchemes.isNotEmpty()) add(ContributionKind.ColorScheme)
    if (contributions.extraKeys.isNotEmpty()) add(ContributionKind.ExtraKeys)
    // Additions are listed apart from layouts: they change the built-in row without the person picking anything.
    if (contributions.extraKeyAdditions.isNotEmpty()) add(ContributionKind.ExtraKeyAddition)
    if (contributions.terminalActions.isNotEmpty()) add(ContributionKind.TerminalAction)
    if (contributions.environmentActions.isNotEmpty()) add(ContributionKind.EnvironmentAction)
    if (contributions.panels.isNotEmpty()) add(ContributionKind.Panel)
    if (contributions.pages.isNotEmpty()) add(ContributionKind.Page)
    if (contributions.infoRows.isNotEmpty()) add(ContributionKind.InfoRow)
    if (contributions.runtimes.isNotEmpty()) add(ContributionKind.Runtime)
    if (contributions.backgroundTasks.isNotEmpty()) add(ContributionKind.BackgroundTask)
    if (contributions.services.isNotEmpty()) add(ContributionKind.Service)
    if (contributions.mcpTools.isNotEmpty()) add(ContributionKind.McpTool)
    if (contributions.shortcuts.isNotEmpty()) add(ContributionKind.Shortcut)
    if (contributions.onBoot.isNotEmpty()) add(ContributionKind.OnBoot)
    if (contributions.hooks.isNotEmpty()) add(ContributionKind.Hook)
    if (contributions.terminalStatus != null) add(ContributionKind.TerminalStatus)
    if (contributions.secrets.isNotEmpty()) add(ContributionKind.Secret)
}

/**
 * Whether any contribution's behavior is a script run inside an environment — the "plugin has
 * script contributions" data of plugin-protocol-v2 §10. File-based color schemes and key
 * layouts, and text-only key additions, are data the app reads; everything else runs
 * scripts. This is the single list of script-bearing kinds: a contribution type that runs
 * scripts joins it here.
 */
internal val PluginContributions.hasScriptContributions: Boolean
    get() = colorSchemes.any { it.script != null } ||
        extraKeys.any { it.script != null } ||
        extraKeyAdditions.any { addition ->
            addition.keys.any { it !is ExtraKeySpec.Text }
        } ||
        terminalActions.isNotEmpty() ||
        environmentActions.isNotEmpty() ||
        panels.isNotEmpty() ||
        pages.isNotEmpty() ||
        infoRows.isNotEmpty() ||
        runtimes.isNotEmpty() ||
        backgroundTasks.isNotEmpty() ||
        services.isNotEmpty() ||
        mcpTools.isNotEmpty() ||
        hooks.isNotEmpty() ||
        onBoot.isNotEmpty() ||
        terminalStatus != null

/** [PluginContributions.hasScriptContributions] on this manifest's contributions, plus exported operations. */
internal val PluginManifest.hasScriptContributions: Boolean
    get() = contributions.hasScriptContributions || exports.isNotEmpty()

/**
 * True when every contribution is a data file the app reads itself (color schemes, key
 * layouts): environment scope cannot affect such a plugin, so the detail page does not offer
 * it. A plugin with no contributions at all counts as data-only too.
 */
internal val PluginManifest.dataOnly: Boolean
    get() = !hasScriptContributions
