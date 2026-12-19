package dev.zerotermux.plugins.data

import dev.zerotermux.plugins.region.RegionBehavior
import dev.zerotermux.plugins.region.RegionCatalog
import dev.zerotermux.plugins.region.RegionChain
import dev.zerotermux.plugins.region.RegionChoices
import dev.zerotermux.plugins.region.RegionContracts
import dev.zerotermux.plugins.region.RegionDeclaration
import dev.zerotermux.plugins.region.RegionDeclareResult
import dev.zerotermux.plugins.region.RegionId
import dev.zerotermux.plugins.region.RegionRegisterResult
import dev.zerotermux.plugins.region.RegionRegistration
import dev.zerotermux.plugins.region.chainOrder
import dev.zerotermux.plugins.region.issuesWith
import dev.zerotermux.plugins.region.resolveChain

/**
 * Every plugin's part in every region: the bounds their manifests declare, the links they
 * registered within those bounds, and the person's choices that order the links and settle
 * competing replacers. Executors ask it for the chain of one call; install and detail pages
 * ask it who is in a region and who was superseded.
 *
 * Declaring happens when a plugin loads, updates or is enabled (schema 2 translations and
 * schema 3 manifests alike); registering happens at load for translated contributions and
 * whenever a running program asks. All methods are safe from any thread: state changes
 * under one lock, and chains resolve on a snapshot so the caller's filter never runs under
 * it. Registrations live in memory only; the choices go to [choiceStore].
 */
internal class PluginRegionRegistry(
    private val catalog: RegionCatalog = RegionContracts.catalog,
    private val choiceStore: PluginRegionChoiceStore = MemoryRegionChoiceStore(),
) {
    /** One plugin's bounds and live links; replaced whole on every change. */
    private data class PluginRegions(
        val installedAt: Long,
        val declarations: Map<RegionId, RegionDeclaration>,
        val registrations: Map<RegistrationKey, RegionRegistration>,
    )

    /** A link is one per plugin, region and environment; null means every environment. */
    private data class RegistrationKey(val region: RegionId, val environmentId: Long?)

    private val lock = Any()
    private val plugins = HashMap<String, PluginRegions>()
    private var current: RegionChoices = choiceStore.load()

    /**
     * Sets [pluginId]'s declarations to [declarations], replacing what it declared before.
     * Rejected as a whole, changing nothing, when any declaration has a problem. Links that
     * no longer fit the new bounds are dropped; the rest keep running. An empty list takes
     * the plugin out, as [withdraw] does.
     */
    fun declare(
        pluginId: String,
        installedAt: Long,
        declarations: List<RegionDeclaration>,
    ): RegionDeclareResult {
        val issues = catalog.issuesWith(declarations)
        if (issues.isNotEmpty()) return RegionDeclareResult.Rejected(issues)
        val bounds = declarations.associateBy { it.region }
        synchronized(lock) {
            if (bounds.isEmpty()) {
                plugins.remove(pluginId)
                return RegionDeclareResult.Accepted
            }
            val kept = plugins[pluginId]?.registrations.orEmpty().mapNotNull { (key, registration) ->
                val bound = bounds[key.region]
                if (bound == null || !bound.may.containsAll(registration.behaviors)) {
                    null
                } else {
                    key to registration.copy(declaration = bound, installedAt = installedAt)
                }
            }.toMap()
            plugins[pluginId] = PluginRegions(installedAt, bounds, kept)
        }
        return RegionDeclareResult.Accepted
    }

    /** Takes [pluginId] out of every region: disabled, uninstalled or in repair mode. */
    fun withdraw(pluginId: String) {
        synchronized(lock) { plugins.remove(pluginId) }
    }

    /**
     * Makes [pluginId] a link in [region] using [behaviors], replacing its earlier link
     * there. Refused when the plugin declared nothing for the region or asks for more than
     * it declared. [environmentId] limits the link to one environment (a program instance's
     * registrations) and [sessions] to some of that environment's sessions; the default
     * reaches everything, as links always did. Links of different environments coexist.
     */
    fun register(
        pluginId: String,
        region: RegionId,
        behaviors: Set<RegionBehavior>,
        environmentId: Long? = null,
        sessions: Set<Long>? = null,
    ): RegionRegisterResult {
        if (behaviors.isEmpty()) return RegionRegisterResult.NoBehaviors
        synchronized(lock) {
            val entry = plugins[pluginId] ?: return RegionRegisterResult.NotDeclared
            val bound = entry.declarations[region] ?: return RegionRegisterResult.NotDeclared
            val beyond = behaviors - bound.may
            if (beyond.isNotEmpty()) return RegionRegisterResult.BeyondDeclaration(beyond)
            val registration = RegionRegistration(
                pluginId, bound, behaviors.toSet(), entry.installedAt, environmentId, sessions?.toSet(),
            )
            plugins[pluginId] = entry.copy(
                registrations = entry.registrations + (RegistrationKey(region, environmentId) to registration),
            )
            return RegionRegisterResult.Registered(registration)
        }
    }

    /**
     * Removes [pluginId]'s link in [region] for [environmentId] (null: the all-environment
     * link); its declaration stays. False when there was none.
     */
    fun unregister(pluginId: String, region: RegionId, environmentId: Long? = null): Boolean = synchronized(lock) {
        val entry = plugins[pluginId]
        val key = RegistrationKey(region, environmentId)
        if (entry == null || key !in entry.registrations) {
            false
        } else {
            plugins[pluginId] = entry.copy(registrations = entry.registrations - key)
            true
        }
    }

    /**
     * Removes every link [pluginId] made for [environmentId]: a program instance stopped, so
     * what it registered is gone with it. Declarations and links of other environments stay.
     */
    fun unregisterEnvironment(pluginId: String, environmentId: Long) {
        synchronized(lock) {
            val entry = plugins[pluginId] ?: return
            plugins[pluginId] = entry.copy(
                registrations = entry.registrations.filterKeys { it.environmentId != environmentId },
            )
        }
    }

    /** What [pluginId] currently declares, in the order it declared it. */
    fun declarations(pluginId: String): List<RegionDeclaration> = synchronized(lock) {
        plugins[pluginId]?.declarations?.values?.toList().orEmpty()
    }

    /** Every live link in [region] in chain order, before competing replacers are settled. */
    fun registrations(region: RegionId): List<RegionRegistration> {
        val (registrations, choices) = snapshot(region)
        return chainOrder(registrations, choices.order[region].orEmpty())
    }

    /**
     * The chain for one call in [region]. [applies] keeps the links that reach this call —
     * the caller knows the call's environment or session and each plugin's scope — so two
     * replacers compete only where both apply.
     */
    fun chain(region: RegionId, applies: (RegionRegistration) -> Boolean = { true }): RegionChain {
        val (registrations, choices) = snapshot(region)
        return resolveChain(region, registrations.filter(applies), choices)
    }

    fun choices(): RegionChoices = synchronized(lock) { current }

    /** Sets the person's order of plugins in [region], outermost first; empty clears it. */
    fun setOrder(region: RegionId, pluginIds: List<String>) {
        updateChoices { it.withOrder(region, pluginIds) }
    }

    /** Records that the person chose [chosen] over each of [rivals] as [region]'s replacer. */
    fun chooseReplacer(region: RegionId, chosen: String, rivals: Collection<String>) {
        updateChoices { it.preferring(region, chosen, rivals) }
    }

    private fun updateChoices(change: (RegionChoices) -> RegionChoices) {
        synchronized(lock) {
            val next = change(current)
            if (next != current) {
                current = next
                // Saved under the lock so saves land in the order the changes were made.
                choiceStore.save(next)
            }
        }
    }

    private fun snapshot(region: RegionId): Pair<List<RegionRegistration>, RegionChoices> =
        synchronized(lock) {
            plugins.values.flatMap { entry -> entry.registrations.filterKeys { it.region == region }.values } to current
        }
}
