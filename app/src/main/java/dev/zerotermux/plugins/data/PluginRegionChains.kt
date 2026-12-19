package dev.zerotermux.plugins.data

import dev.zerotermux.common.RepairMode
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.RuntimeProfile
import dev.zerotermux.environment.profileFor
import dev.zerotermux.plugins.InstalledPlugin
import dev.zerotermux.plugins.PluginHookEvent
import dev.zerotermux.plugins.PluginSessionContext
import dev.zerotermux.plugins.SCRIPT_HOST_RUNTIMES
import dev.zerotermux.plugins.region.RegionBehavior
import dev.zerotermux.plugins.region.RegionDeclareResult
import dev.zerotermux.plugins.region.RegionId
import dev.zerotermux.plugins.region.RegionSource
import dev.zerotermux.plugins.region.Schema2HookMoment
import dev.zerotermux.plugins.region.schema2Hook
import dev.zerotermux.plugins.region.schema2Path
import dev.zerotermux.plugins.region.translateSchema2
import dev.zerotermux.plugins.scriptsApplyTo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/**
 * Runs the environment and session flows through their region chains. The links this
 * version runs are the ones schema 2 plugins get by translation: their lifecycle hooks,
 * which only observe and sit fixed innermost. A hook that observes before the host's
 * implementation runs once the chain lets the call through, just before the implementation;
 * one that observes after runs once the work the call set off has completed. So old hooks
 * see the call that really runs, and keep the count and timing they always had: before-hooks
 * one plugin after another in plugin id order, each waited for; after-hooks in one
 * asynchronous run in the same order, waited for by nothing. Nothing runs in repair mode.
 *
 * [registry] follows [plugins] on every call: enabled plugins take part through their
 * translations and the others are withdrawn, so a call sees the plugins as they are at that
 * moment, as the hooks always did.
 */
internal class PluginRegionChains(
    private val plugins: StateFlow<List<InstalledPlugin>>,
    private val profiles: StateFlow<List<RuntimeProfile>>,
    private val hooks: PluginLifecycleHooks,
    private val scope: CoroutineScope,
    private val registry: PluginRegionRegistry = PluginRegionRegistry(),
    private val repairMode: () -> Boolean = { RepairMode.requested },
) {
    private val lock = Any()

    /** The plugin list [registry] was last brought in line with. */
    private var loaded: List<InstalledPlugin>? = null

    /** The plugins [registry] holds declarations for. */
    private var declared: Set<String> = emptySet()

    /**
     * Runs one call of [region] on [environment]: the chain's links, then [implementation],
     * whose result it hands back.
     */
    suspend fun <R> call(region: RegionId, environment: LinuxEnvironment, implementation: suspend () -> R): R {
        // Links declared by schema 3 manifests will wrap the rest of the chain from here,
        // outermost first, once the wrapping primitive exists (plugin v3 plan, P3-1); until
        // then only translated schema 2 links reach the registry, and those sit innermost.
        observe(region, Schema2HookMoment.Before, environment, session = null)
        return implementation()
    }

    /**
     * Tells [region]'s links that the work a call set off has completed: the environment
     * came up, the session's process started, the install finished. The links run on [scope]
     * and nothing waits for them.
     */
    fun completed(region: RegionId, environment: LinuxEnvironment, session: PluginSessionContext? = null) {
        if (repairMode()) return
        scope.launch { observe(region, Schema2HookMoment.After, environment, session) }
    }

    private suspend fun observe(
        region: RegionId,
        moment: Schema2HookMoment,
        environment: LinuxEnvironment,
        session: PluginSessionContext?,
    ) {
        if (repairMode()) return
        val event = schema2Hook(region, moment) ?: return
        if (environment.runtime !in SCRIPT_HOST_RUNTIMES) return
        val profile = profiles.value.profileFor(environment)
        for ((plugin, script) in observers(region, event, environment, profile)) {
            hooks.run(plugin, environment, profile, event, script, session)
        }
    }

    /** The plugins whose translated [event] hook applies to this call, in chain order, with their scripts. */
    private fun observers(
        region: RegionId,
        event: PluginHookEvent,
        environment: LinuxEnvironment,
        profile: RuntimeProfile?,
    ): List<Pair<InstalledPlugin, String>> = synchronized(lock) {
        val current = plugins.value
        if (current !== loaded) {
            load(current)
            loaded = current
        }
        val byId = current.associateBy { it.id }
        val path = event.schema2Path
        // Every registration rather than a settled chain, in plugin id order: a schema 2
        // runtime plugin's one link in an environment region also replaces, which would put
        // its hook behind the other plugins' and drop it wherever two runtime plugins apply.
        // Replacing is not run by this version; the hooks keep the order they always had.
        registry.registrations(region).sortedBy { it.pluginId }.mapNotNull { link ->
            val source = link.declaration.source as? RegionSource.Schema2 ?: return@mapNotNull null
            if (RegionBehavior.Observe !in link.behaviors || path !in source.contributions) return@mapNotNull null
            val plugin = byId[link.pluginId] ?: return@mapNotNull null
            if (!plugin.appliesTo(environment) || !plugin.manifest.scriptsApplyTo(environment, profile)) {
                return@mapNotNull null
            }
            val script = plugin.manifest.contributions.hooks[event] ?: return@mapNotNull null
            plugin to script
        }
    }

    /** Brings [registry] in line with [current]: enabled plugins declared and registered, the rest withdrawn. */
    private fun load(current: List<InstalledPlugin>) {
        val enabled = current.filter { it.enabled }
        val ids = enabled.mapTo(HashSet()) { it.id }
        (declared - ids).forEach(registry::withdraw)
        for (plugin in enabled) {
            val declarations = translateSchema2(plugin.manifest).declarations
            // Translated links sit innermost in plugin id order, so install time never orders them.
            val result = registry.declare(plugin.id, installedAt = 0L, declarations)
            // The table only uses behaviors the contracts offer, which the translation tests
            // check for every key; a refusal here is a fault in the table itself.
            check(result == RegionDeclareResult.Accepted) {
                "the schema 2 translation of ${plugin.id} was refused: $result"
            }
            declarations.forEach { registry.register(plugin.id, it.region, it.may) }
        }
        declared = ids
    }
}
