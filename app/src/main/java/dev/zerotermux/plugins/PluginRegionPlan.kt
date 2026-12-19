package dev.zerotermux.plugins

import dev.zerotermux.R
import dev.zerotermux.plugins.region.RegionBehavior
import dev.zerotermux.plugins.region.RegionChoices
import dev.zerotermux.plugins.region.RegionDeclaration
import dev.zerotermux.plugins.region.RegionId
import dev.zerotermux.plugins.region.RegionOrder
import dev.zerotermux.plugins.region.RegionRegistration
import dev.zerotermux.plugins.region.RegionSource
import dev.zerotermux.plugins.region.ReplacerResolution
import dev.zerotermux.plugins.region.chainOrder
import dev.zerotermux.plugins.region.resolveReplacers

/**
 * What the behavior order page and the replacer choice need to know about regions, derived
 * from the enabled plugins' declarations and the person's choices (plugin-v3 plan, phase 3).
 * Plain data, so pages take it as a parameter and the app layer rebuilds it when either changes.
 */

/** One plugin's place in a region's order; [tier] is the declared tier that fixes which plugins it can swap with. */
internal data class OrderRow(val pluginId: String, val tier: RegionOrder)

/** The plugins whose own links share [region], outermost first, as a call runs them. */
internal data class OrderSection(val region: RegionId, val rows: List<OrderRow>)

/**
 * Several plugins that may replace [region]'s own work. [chosen] is the one the person picked
 * over all the others; null while nothing is decided, in which case none of them replaces.
 */
internal data class ReplacerContest(
    val region: RegionId,
    val candidates: List<String>,
    val chosen: String?,
    /** For a plugin about to join: the one that replaces now without it, which the pick starts at; null when none does. */
    val incumbent: String? = null,
) {
    /** The candidates left out because [chosen] was picked over them. */
    val superseded: List<String> get() = if (chosen == null) emptyList() else candidates - chosen
}

internal data class RegionPlan(
    /** Regions where two or more plugins can be ordered, in catalog order. */
    val orders: List<OrderSection> = emptyList(),
    val contests: List<ReplacerContest> = emptyList(),
) {
    /** The contests [pluginId] takes part in. */
    fun contestsOf(pluginId: String): List<ReplacerContest> = contests.filter { pluginId in it.candidates }

    /** The regions where [pluginId] is left out because the person picked another replacer, with the one picked. */
    fun supersededBy(pluginId: String): List<Pair<RegionId, String>> =
        contests.filter { pluginId in it.superseded }.mapNotNull { contest -> contest.chosen?.let { contest.region to it } }
}

/**
 * The plan for [declarations], the enabled plugins' region declarations by plugin id. Only
 * links the manifest itself declares (schema 3) can be ordered: translated schema 2 links
 * stay innermost in a fixed order. A replacer of either kind can compete.
 */
internal fun buildRegionPlan(declarations: Map<String, List<RegionDeclaration>>, choices: RegionChoices): RegionPlan {
    val regions = declarations.values.flatten().map { it.region }.distinct()
    val orders = mutableListOf<OrderSection>()
    val contests = mutableListOf<ReplacerContest>()
    for (region in regions.sortedBy { it.name }) {
        val declared = declarations.mapNotNull { (id, list) ->
            list.firstOrNull { it.region == region }?.let { id to it }
        }
        val own = declared.filter { (_, declaration) -> declaration.source is RegionSource.Schema3 }
        if (own.size >= 2) {
            val registrations = own.map { (id, declaration) -> RegionRegistration(id, declaration, declaration.may, 0L) }
            orders += OrderSection(
                region,
                chainOrder(registrations, choices.order[region].orEmpty()).map { OrderRow(it.pluginId, it.declaration.order) },
            )
        }
        val replacers = declared.filter { (_, declaration) -> RegionBehavior.Replace in declaration.may }.map { it.first }.sorted()
        if (replacers.size >= 2) {
            val chosen = (resolveReplacers(replacers, choices.preferences[region].orEmpty()) as? ReplacerResolution.Settled)?.winner
            contests += ReplacerContest(region, replacers, chosen)
        }
    }
    return RegionPlan(orders, contests)
}

/**
 * The name of [region] as the order, replacer and paused-behavior pages show it. Written out
 * per region rather than guessed, so a new region fails the label test until it has a name.
 */
internal fun regionLabelRes(region: RegionId): Int = when (region.name) {
    "environment.create" -> R.string.plugin_trace_region_environment_create
    "environment.start" -> R.string.plugin_trace_region_environment_start
    "environment.stop" -> R.string.plugin_trace_region_environment_stop
    "environment.details" -> R.string.plugin_region_environment_details
    "session.open" -> R.string.plugin_trace_region_session_open
    "session.close" -> R.string.plugin_trace_region_session_close
    "session.output" -> R.string.plugin_region_session_output
    "session.input" -> R.string.plugin_region_session_input
    "terminal.menu" -> R.string.plugin_region_terminal_menu
    "terminal.keys" -> R.string.plugin_region_terminal_keys
    "terminal.status" -> R.string.plugin_region_terminal_status
    "terminal.colorScheme" -> R.string.plugin_region_terminal_color_scheme
    "terminal.layout" -> R.string.plugin_region_terminal_layout
    "terminal.gesture" -> R.string.plugin_region_terminal_gesture
    "terminal.keyboard" -> R.string.plugin_region_terminal_keyboard
    "terminal.toolbar" -> R.string.plugin_region_terminal_toolbar
    "terminal.decorations" -> R.string.plugin_region_terminal_decorations
    "terminal.render" -> R.string.plugin_region_terminal_render
    "plugin.settings" -> R.string.plugin_region_plugin_settings
    "home.entries" -> R.string.plugin_region_home_entries
    "settings.entries" -> R.string.plugin_region_settings_entries
    else -> error("no label for region ${region.name}")
}

/** The name of a tier as the order page shows it. */
internal val RegionOrder.labelRes: Int
    get() = when (this) {
        RegionOrder.Early -> R.string.plugin_order_tier_early
        RegionOrder.Normal -> R.string.plugin_order_tier_normal
        RegionOrder.Late -> R.string.plugin_order_tier_late
    }
