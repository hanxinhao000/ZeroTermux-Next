package dev.zerotermux.plugins.data

import dev.zerotermux.plugins.region.RegionBehavior
import dev.zerotermux.plugins.region.RegionCatalog
import dev.zerotermux.plugins.region.RegionChain
import dev.zerotermux.plugins.region.RegionChoices
import dev.zerotermux.plugins.region.RegionContracts
import dev.zerotermux.plugins.region.RegionDeclaration
import dev.zerotermux.plugins.region.RegionDeclareResult
import dev.zerotermux.plugins.region.RegionId
import dev.zerotermux.plugins.region.RegionLinkForm
import dev.zerotermux.plugins.region.RegionRegisterResult
import dev.zerotermux.plugins.region.RegionRegistration
import dev.zerotermux.plugins.region.chainOrder
import dev.zerotermux.plugins.region.issuesWith
import dev.zerotermux.plugins.region.resolveChain
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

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

    /**
     * A link is one per plugin, region and environment (null: every environment) and slot:
     * translated contributions keep their replacing and their other link apart, and both
     * apart from links the plugin's schema 3 entries or program make.
     */
    private data class RegistrationKey(val region: RegionId, val environmentId: Long?, val slot: Slot)

    private enum class Slot { Link, Translated, TranslatedReplacer }

    private val lock = Any()
    private val plugins = HashMap<String, PluginRegions>()
    private val currentChoices = MutableStateFlow(choiceStore.load())

    /** The person's choices as they change, for pages that show or edit them. */
    val choicesFlow: StateFlow<RegionChoices> get() = currentChoices

    /** The regions that have at least one live link, so hot paths can skip a chain in one read. */
    @Volatile
    private var linked: Set<RegionId> = emptySet()

    private val revisionFlow = MutableStateFlow(0L)

    /**
     * Grows on every change to declarations or links. Whoever keeps something alive per link
     * (an output observer per plugin and session) re-reads the links when it moves.
     */
    val revision: StateFlow<Long> = revisionFlow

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
                changedLocked()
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
            changedLocked()
        }
        return RegionDeclareResult.Accepted
    }

    /** Takes [pluginId] out of every region: disabled, uninstalled or in repair mode. */
    fun withdraw(pluginId: String) {
        synchronized(lock) {
            if (plugins.remove(pluginId) != null) changedLocked()
        }
    }

    /**
     * Makes [pluginId] a link in [region] using [behaviors], replacing its earlier link
     * there. Refused when the plugin declared nothing for the region or asks for more than
     * it declared. [environmentId] limits the link to one environment (a program instance's
     * registrations) and [sessions] to some of that environment's sessions; the default
     * reaches everything, as links always did. Links of different environments coexist.
     *
     * A [RegionLinkForm.Translated] link that replaces has its own slot: one schema 2 style
     * declaration can stand for unrelated contributions, such as a runtime that replaces the
     * start and a hook that watches it, and only the replacing one may compete with other
     * replacers. Translations register those two parts as two links.
     */
    fun register(
        pluginId: String,
        region: RegionId,
        behaviors: Set<RegionBehavior>,
        environmentId: Long? = null,
        sessions: Set<Long>? = null,
        form: RegionLinkForm = RegionLinkForm.Program,
    ): RegionRegisterResult {
        if (behaviors.isEmpty()) return RegionRegisterResult.NoBehaviors
        synchronized(lock) {
            val entry = plugins[pluginId] ?: return RegionRegisterResult.NotDeclared
            val bound = entry.declarations[region] ?: return RegionRegisterResult.NotDeclared
            val beyond = behaviors - bound.may
            if (beyond.isNotEmpty()) return RegionRegisterResult.BeyondDeclaration(beyond)
            val registration = RegionRegistration(
                pluginId, bound, behaviors.toSet(), entry.installedAt, environmentId, sessions?.toSet(), form,
            )
            val slot = when {
                form != RegionLinkForm.Translated -> Slot.Link
                registration.replaces -> Slot.TranslatedReplacer
                else -> Slot.Translated
            }
            val key = RegistrationKey(region, environmentId, slot)
            plugins[pluginId] = entry.copy(registrations = entry.registrations + (key to registration))
            changedLocked()
            return RegionRegisterResult.Registered(registration)
        }
    }

    /**
     * Removes [pluginId]'s links in [region] for [environmentId] (null: the all-environment
     * links); its declaration stays. False when there were none.
     */
    fun unregister(pluginId: String, region: RegionId, environmentId: Long? = null): Boolean = synchronized(lock) {
        val entry = plugins[pluginId] ?: return false
        val kept = entry.registrations.filterKeys { it.region != region || it.environmentId != environmentId }
        if (kept.size == entry.registrations.size) {
            false
        } else {
            plugins[pluginId] = entry.copy(registrations = kept)
            changedLocked()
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
            changedLocked()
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

    /**
     * [pluginIds] in the order their items draw in the interface region [region]: the plugins
     * that declared it first, in chain order (the person's order, then install time), the rest
     * by id. Surfaces have no calls to chain, so this is the only place the order reaches them.
     */
    fun surfaceOrder(region: RegionId, pluginIds: Collection<String>): List<String> {
        val (ordered, choices) = synchronized(lock) {
            val links = pluginIds.distinct().mapNotNull { id ->
                val entry = plugins[id] ?: return@mapNotNull null
                val bound = entry.declarations[region] ?: return@mapNotNull null
                RegionRegistration(id, bound, setOf(RegionBehavior.ModifyResult), entry.installedAt)
            }
            links to currentChoices.value
        }
        val chain = chainOrder(ordered, choices.order[region].orEmpty()).map { it.pluginId }
        return chain + (pluginIds.distinct() - chain.toSet()).sorted()
    }

    fun choices(): RegionChoices = currentChoices.value

    /**
     * Whether any plugin has a live link in [region]. One volatile read: the terminal asks it
     * for every keystroke and output chunk, so a region nobody joined costs nothing more.
     */
    fun hasLinks(region: RegionId): Boolean = region in linked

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
            val next = change(currentChoices.value)
            if (next != currentChoices.value) {
                currentChoices.value = next
                // Saved under the lock so saves land in the order the changes were made.
                choiceStore.save(next)
            }
        }
    }

    // Must be called under [lock].
    private fun changedLocked() {
        linked = plugins.values.flatMapTo(HashSet()) { entry -> entry.registrations.keys.map { it.region } }
        revisionFlow.value++
    }

    private fun snapshot(region: RegionId): Pair<List<RegionRegistration>, RegionChoices> =
        synchronized(lock) {
            plugins.values.flatMap { entry -> entry.registrations.filterKeys { it.region == region }.values } to currentChoices.value
        }
}
