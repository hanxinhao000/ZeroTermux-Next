package dev.zerotermux.plugins.entry

import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.RuntimeProfile
import dev.zerotermux.plugins.InstalledPlugin
import dev.zerotermux.plugins.LocalizedText
import dev.zerotermux.plugins.PageContribution
import dev.zerotermux.plugins.PanelContribution
import dev.zerotermux.plugins.PluginCapability
import dev.zerotermux.plugins.PluginRunMode
import dev.zerotermux.plugins.ShortcutContribution
import dev.zerotermux.plugins.region.RegionContracts
import dev.zerotermux.plugins.suppliesRegion
import dev.zerotermux.plugins.scriptsApplyTo

/**
 * Why an entry target cannot run right now. The same reasons feed three consumers:
 * `disableShortcuts` messages on pinned shortcuts, the home list's per-row state, and
 * the boot filter's skips — so each names one concrete, user-meaningful cause rather
 * than a generic "unavailable".
 */
internal enum class PluginEntryInvalidReason {
    /** No installed plugin carries the target's plugin id (uninstalled, or never installed). */
    PluginMissing,

    /** The plugin is installed but off — disabled, tampered or on an outdated schema. */
    PluginDisabled,

    /** The target's environment id is not in the environment list (deleted). */
    EnvironmentMissing,

    /** The plugin is enabled but the contribution the target names is gone from its manifest. */
    TargetMissing,

    /**
     * The environment exists but the target cannot run there: the plugin's scope or
     * `requires` no longer covers it, or its runtime cannot host scripts.
     */
    EnvironmentUnsupported,

    /**
     * Repair mode is on: no plugin runs until it ends, when the target resolves again as it
     * did. The dormant plugin list would otherwise make every target read [PluginMissing].
     */
    RepairMode,
}

/** Which contribution list an [PluginEntryLaunch.Action] came from; the interface picks its page from it. */
internal enum class PluginEntryMenu { Terminal, Environment }

/**
 * A resolved target: what a launch would actually run, with the plugin and environment
 * objects already looked up. [title] is the contribution's own text — the interface
 * resolves [LocalizedText] for its locale; [PluginEntryLaunch.Boot] falls back to the
 * plugin name when its `onBoot` entry declares no title.
 */
internal sealed interface PluginEntryLaunch {
    val plugin: InstalledPlugin
    val environment: LinuxEnvironment
    val title: LocalizedText

    /**
     * A terminal or environment action. [script] is null when the action only opens
     * [panel]; [run] is the effective run mode (an environment action's null protocol
     * default resolves to [PluginRunMode.Background]).
     */
    data class Action(
        override val plugin: InstalledPlugin,
        override val environment: LinuxEnvironment,
        override val title: LocalizedText,
        val menu: PluginEntryMenu,
        val actionId: String,
        val script: String?,
        val panel: PanelContribution?,
        val run: PluginRunMode,
    ) : PluginEntryLaunch

    /** A panel contribution to open in [environment]. */
    data class Panel(
        override val plugin: InstalledPlugin,
        override val environment: LinuxEnvironment,
        val panel: PanelContribution,
    ) : PluginEntryLaunch {
        override val title: LocalizedText get() = panel.title
    }

    /** A page contribution to open in [environment]. */
    data class Page(
        override val plugin: InstalledPlugin,
        override val environment: LinuxEnvironment,
        val page: PageContribution,
    ) : PluginEntryLaunch {
        override val title: LocalizedText get() = page.title
    }

    /** An `onBoot` script to run in [environment]; [title] is the contribution's own or the plugin name's. */
    data class Boot(
        override val plugin: InstalledPlugin,
        override val environment: LinuxEnvironment,
        override val title: LocalizedText,
        val script: String,
    ) : PluginEntryLaunch
}

/** The outcome of resolving one [PluginEntryTarget] against current state. */
internal sealed interface PluginEntryResolution {
    data class Ready(val launch: PluginEntryLaunch) : PluginEntryResolution
    data class Invalid(val reason: PluginEntryInvalidReason) : PluginEntryResolution
}

/** One entry the pin or home pickers may offer: the target plus what it resolves to. */
internal data class PluginEntryOffer(
    val target: PluginEntryTarget,
    val launch: PluginEntryLaunch,
    /**
     * The `contributes.shortcuts` entry this offer came from — its own title and icon
     * are what a pinned launcher shortcut should show; null only for offers that did
     * not come through a shortcut declaration.
     */
    val shortcut: ShortcutContribution? = null,
)

/** A home-page row: the stored target and its current resolution (invalid rows stay visible). */
internal data class PluginHomeEntry(val target: PluginEntryTarget, val resolution: PluginEntryResolution)

/** A boot target that passed every filter, ready for the sequential runner. */
internal data class PluginBootEntry(val target: PluginEntryTarget.Boot, val launch: PluginEntryLaunch.Boot)

/**
 * One boot entry the interface may offer as a toggle: an `onBoot` contribution
 * bound to one environment it applies to. [title] is the contribution's own
 * text, or the plugin name's when it declares none — the same fallback
 * [PluginEntryLaunch.Boot] resolves to.
 */
internal data class PluginBootOffer(
    val target: PluginEntryTarget.Boot,
    val title: LocalizedText,
    val environment: LinuxEnvironment,
)

/**
 * The pure decisions behind plugin entry points: which stored or offered targets still
 * resolve, and which boot targets are due. No Android types — [canHostScripts] and
 * [profileFor] arrive as predicates so unit tests drive every branch directly; the data
 * layer supplies `environmentFilesPresent`-backed checks and the profile store.
 */
internal object PluginEntryPlan {

    /**
     * Resolves [target] against [plugins] and [environments]. The first failing check
     * wins, in this order: plugin present → plugin enabled → environment present →
     * contribution present → plugin scope/requires → script-hosting runtime. Repair mode
     * is not a resolution concern here: launches wait for it to end, and what the person
     * sees of a stored target goes through [stored].
     */
    fun resolve(
        target: PluginEntryTarget,
        plugins: List<InstalledPlugin>,
        environments: List<LinuxEnvironment>,
        canHostScripts: (LinuxEnvironment) -> Boolean,
        profileFor: (LinuxEnvironment) -> RuntimeProfile?,
    ): PluginEntryResolution {
        val plugin = plugins.firstOrNull { it.id == target.pluginId }
            ?: return PluginEntryResolution.Invalid(PluginEntryInvalidReason.PluginMissing)
        if (!plugin.enabled) {
            return PluginEntryResolution.Invalid(PluginEntryInvalidReason.PluginDisabled)
        }
        val environment = environments.firstOrNull { it.id == target.environmentId }
            ?: return PluginEntryResolution.Invalid(PluginEntryInvalidReason.EnvironmentMissing)

        val launch = when (target) {
            is PluginEntryTarget.TerminalAction ->
                resolveAction(plugin, environment, target.actionId, PluginEntryMenu.Terminal)
            is PluginEntryTarget.EnvironmentAction ->
                resolveAction(plugin, environment, target.actionId, PluginEntryMenu.Environment)
            is PluginEntryTarget.Panel ->
                resolvePanel(plugin, environment, target.panelId)
            is PluginEntryTarget.Page ->
                resolvePage(plugin, environment, target.pageId)
            is PluginEntryTarget.Boot ->
                resolveBoot(plugin, environment, target.contributionId)
        } ?: return PluginEntryResolution.Invalid(PluginEntryInvalidReason.TargetMissing)

        // Scope, requires and script hosting are environment-side failures, told apart
        // from a contribution that vanished.
        if (!environmentApplies(plugin, environment, profileFor(environment), canHostScripts)) {
            return PluginEntryResolution.Invalid(PluginEntryInvalidReason.EnvironmentUnsupported)
        }
        return PluginEntryResolution.Ready(launch)
    }

    /**
     * What a stored target (a home row, a pinned shortcut) reads as for the person: held by
     * repair mode while it is on, else [resolve]'s answer.
     */
    fun stored(
        target: PluginEntryTarget,
        plugins: List<InstalledPlugin>,
        environments: List<LinuxEnvironment>,
        repairMode: Boolean,
        canHostScripts: (LinuxEnvironment) -> Boolean,
        profileFor: (LinuxEnvironment) -> RuntimeProfile?,
    ): PluginEntryResolution =
        if (repairMode) {
            PluginEntryResolution.Invalid(PluginEntryInvalidReason.RepairMode)
        } else {
            resolve(target, plugins, environments, canHostScripts, profileFor)
        }

    /**
     * Every currently runnable entry target the plugins marked as pinnable: one offer
     * per `contributes.shortcuts` declaration whose `target` resolves, per environment.
     * Boot scripts are not offered: they are enabled through their own toggle, not
     * picked as entries.
     */
    fun offered(
        plugins: List<InstalledPlugin>,
        environments: List<LinuxEnvironment>,
        canHostScripts: (LinuxEnvironment) -> Boolean,
        profileFor: (LinuxEnvironment) -> RuntimeProfile?,
        /** What a plugin's program pushed to `home.entries@1`, as shortcut declarations. */
        pushed: (InstalledPlugin) -> List<ShortcutContribution> = { emptyList() },
    ): List<PluginEntryOffer> =
        plugins.asSequence().filter { it.enabled }.flatMap { plugin ->
            environments.asSequence().flatMap { environment ->
                shortcutTargets(plugin, environment, pushed).asSequence().mapNotNull { (shortcut, target) ->
                    (resolve(target, plugins, environments, canHostScripts, profileFor)
                        as? PluginEntryResolution.Ready)
                        ?.let { PluginEntryOffer(target, it.launch, shortcut) }
                }
            }
        }.toList()

    /**
     * The stored home entries in the user's order. Keys that no longer decode are
     * dropped; ones that decode but fail resolution stay, carrying their
     * [PluginEntryResolution.Invalid] so the interface can show why; in repair mode, that
     * every row waits for it to end.
     */
    fun homeEntries(
        keys: List<String>,
        plugins: List<InstalledPlugin>,
        environments: List<LinuxEnvironment>,
        repairMode: Boolean,
        canHostScripts: (LinuxEnvironment) -> Boolean,
        profileFor: (LinuxEnvironment) -> RuntimeProfile?,
    ): List<PluginHomeEntry> =
        keys.mapNotNull { key ->
            val target = PluginEntryTarget.parse(key) ?: return@mapNotNull null
            PluginHomeEntry(target, stored(target, plugins, environments, repairMode, canHostScripts, profileFor))
        }

    /**
     * The boot targets due to run, in key order: every stored enabled key that decodes
     * to a [PluginEntryTarget.Boot], resolves, and belongs to a plugin declaring the
     * `background` capability — the manifest's `onBoot` contract requires it because a
     * boot run outlives any screen. Repair mode and an empty key set both yield none.
     */
    fun bootDue(
        bootKeys: Set<String>,
        plugins: List<InstalledPlugin>,
        environments: List<LinuxEnvironment>,
        repairMode: Boolean,
        canHostScripts: (LinuxEnvironment) -> Boolean,
        profileFor: (LinuxEnvironment) -> RuntimeProfile?,
    ): List<PluginBootEntry> {
        if (repairMode || bootKeys.isEmpty()) return emptyList()
        return bootKeys.sorted().mapNotNull { key ->
            val target = PluginEntryTarget.parse(key) as? PluginEntryTarget.Boot
                ?: return@mapNotNull null
            val resolution = resolve(target, plugins, environments, canHostScripts, profileFor)
            val launch = (resolution as? PluginEntryResolution.Ready)?.launch
                as? PluginEntryLaunch.Boot ?: return@mapNotNull null
            if (PluginCapability.Background !in launch.plugin.manifest.capabilities) {
                return@mapNotNull null
            }
            PluginBootEntry(target, launch)
        }
    }

    /**
     * Every boot entry the interface may offer as a toggle: one per `onBoot`
     * contribution of each enabled plugin declaring the `background` capability —
     * the manifest's `onBoot` contract requires it because a boot run outlives any
     * screen — times each environment the plugin's scripts apply to and that can
     * host them. Unlike [offered] these are declared targets, not stored state:
     * the toggle itself lives in the entry records.
     */
    fun bootOffers(
        plugins: List<InstalledPlugin>,
        environments: List<LinuxEnvironment>,
        canHostScripts: (LinuxEnvironment) -> Boolean,
        profileFor: (LinuxEnvironment) -> RuntimeProfile?,
    ): List<PluginBootOffer> {
        val seen = HashSet<String>()
        return plugins.asSequence()
            .filter { it.enabled }
            .filter { PluginCapability.Background in it.manifest.capabilities }
            .flatMap { plugin ->
                plugin.manifest.contributions.onBoot.asSequence().flatMap { contribution ->
                    environments.asSequence().mapNotNull { environment ->
                        if (!environmentApplies(
                                plugin, environment, profileFor(environment), canHostScripts,
                            )
                        ) {
                            return@mapNotNull null
                        }
                        val target = PluginEntryTarget.Boot(plugin.id, environment.id, contribution.id)
                        if (!seen.add(target.key)) return@mapNotNull null
                        PluginBootOffer(
                            target = target,
                            title = contribution.title ?: plugin.manifest.name,
                            environment = environment,
                        )
                    }
                }
            }
            .toList()
    }

    // -- resolution pieces ----------------------------------------------------

    private fun environmentApplies(
        plugin: InstalledPlugin,
        environment: LinuxEnvironment,
        profile: RuntimeProfile?,
        canHostScripts: (LinuxEnvironment) -> Boolean,
    ): Boolean =
        plugin.appliesTo(environment) &&
            plugin.manifest.scriptsApplyTo(environment, profile) &&
            canHostScripts(environment)

    private fun resolveAction(
        plugin: InstalledPlugin,
        environment: LinuxEnvironment,
        actionId: String,
        menu: PluginEntryMenu,
    ): PluginEntryLaunch.Action? {
        val contributions = plugin.manifest.contributions
        val (title, script, panelId, run) = when (menu) {
            PluginEntryMenu.Terminal -> contributions.terminalActions
                .firstOrNull { it.id == actionId }
                ?.let { ActionParts(it.title, it.script, it.panel, it.run) }
                ?: return null
            PluginEntryMenu.Environment -> contributions.environmentActions
                .firstOrNull { it.id == actionId }
                ?.let { ActionParts(it.title, it.script, it.panel, it.run ?: PluginRunMode.Background) }
                ?: return null
        }
        // A dangling panel reference only matters when nothing else can run: the
        // terminal menu resolves it the same lenient way (script still works).
        val panel = panelId?.let { id -> contributions.panels.firstOrNull { it.id == id } }
        if (script == null && panel == null) return null
        return PluginEntryLaunch.Action(
            plugin = plugin,
            environment = environment,
            title = title,
            menu = menu,
            actionId = actionId,
            script = script,
            panel = panel,
            run = run,
        )
    }

    private fun resolvePanel(
        plugin: InstalledPlugin,
        environment: LinuxEnvironment,
        panelId: String,
    ): PluginEntryLaunch.Panel? {
        val panel = plugin.manifest.contributions.panels.firstOrNull { it.id == panelId }
            ?: return null
        return PluginEntryLaunch.Panel(plugin, environment, panel)
    }

    private fun resolvePage(
        plugin: InstalledPlugin,
        environment: LinuxEnvironment,
        pageId: String,
    ): PluginEntryLaunch.Page? {
        val page = plugin.manifest.contributions.pages.firstOrNull { it.id == pageId }
            ?: return null
        return PluginEntryLaunch.Page(plugin, environment, page)
    }

    private fun resolveBoot(
        plugin: InstalledPlugin,
        environment: LinuxEnvironment,
        contributionId: String,
    ): PluginEntryLaunch.Boot? {
        val contribution = plugin.manifest.contributions.onBoot
            .firstOrNull { it.id == contributionId } ?: return null
        return PluginEntryLaunch.Boot(
            plugin = plugin,
            environment = environment,
            title = contribution.title ?: plugin.manifest.name,
            script = contribution.script,
        )
    }

    private data class ActionParts(
        val title: LocalizedText,
        val script: String?,
        val panel: String?,
        val run: PluginRunMode,
    )

    /**
     * The entry targets [plugin]'s `shortcuts` declarations point at inside
     * [environment], in declaration order with duplicates dropped. [ShortcutContribution.target]
     * names a contribution id; the first matching kind wins when ids collide across
     * lists, mirroring how the manifest treats contribution ids as one namespace.
     */
    private fun shortcutTargets(
        plugin: InstalledPlugin,
        environment: LinuxEnvironment,
        pushed: (InstalledPlugin) -> List<ShortcutContribution>,
    ): List<Pair<ShortcutContribution, PluginEntryTarget>> {
        val contributions = plugin.manifest.contributions
        val seen = HashSet<String>()
        // Translated `shortcuts` first, then the entries the plugin's program pushed to home.entries@1.
        val translated = if (plugin.translation.suppliesRegion(RegionContracts.HomeEntries.id)) contributions.shortcuts else emptyList()
        return (translated + pushed(plugin)).mapNotNull { shortcut ->
            val target = when {
                contributions.terminalActions.any { it.id == shortcut.target } ->
                    PluginEntryTarget.TerminalAction(plugin.id, environment.id, shortcut.target)
                contributions.environmentActions.any { it.id == shortcut.target } ->
                    PluginEntryTarget.EnvironmentAction(plugin.id, environment.id, shortcut.target)
                contributions.panels.any { it.id == shortcut.target } ->
                    PluginEntryTarget.Panel(plugin.id, environment.id, shortcut.target)
                contributions.pages.any { it.id == shortcut.target } ->
                    PluginEntryTarget.Page(plugin.id, environment.id, shortcut.target)
                else -> null
            } ?: return@mapNotNull null
            if (!seen.add(target.key)) return@mapNotNull null
            shortcut to target
        }
    }
}
