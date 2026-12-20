package dev.zerotermux.plugins

import dev.zerotermux.plugins.region.RegionBehavior
import dev.zerotermux.plugins.region.RegionChoices
import dev.zerotermux.plugins.region.RegionDeclaration
import dev.zerotermux.plugins.region.RegionId
import dev.zerotermux.plugins.region.RegionRegistration
import dev.zerotermux.plugins.region.RegionSource
import dev.zerotermux.plugins.region.RegionSuspension
import dev.zerotermux.plugins.region.ReplacerResolution
import dev.zerotermux.plugins.region.chainOrder
import dev.zerotermux.plugins.region.resolveReplacers

/**
 * The "Behavior changes" overview (plugin-v3 plan E7, afterwards): every region where an
 * enabled plugin may change what the app does, grouped by functional area, with who changes
 * it and in what order. Plain data derived from the declarations, so the page takes it as a
 * parameter and the app layer rebuilds it when plugins, choices or pauses change.
 */

/** What a plugin does about a region's replacement, when it may replace there. */
internal enum class ReplaceStanding {
    /** It carries the work out in the app's place. */
    Provides,

    /** The person picked another replacer over it. */
    PassedOver,

    /** Several can replace and none is picked, so none does. */
    Undecided,
}

internal data class OverviewPlugin(
    val pluginId: String,
    /** What it may do here beyond watching, in behavior order. */
    val behaviors: List<RegionBehavior>,
    /** Its place in the region's chain, 1 for the outermost. */
    val position: Int,
    /** Present while the plugin is held back in this region, by the breaker or by the person. */
    val pause: RegionSuspension?,
    val replace: ReplaceStanding?,
)

internal data class OverviewRegion(val region: RegionId, val plugins: List<OverviewPlugin>) {
    /** Whether the order of [plugins] means something to the person: two or more act here. */
    val ordered: Boolean get() = plugins.size >= 2
}

internal data class OverviewGroup(val group: BehaviorGroup, val regions: List<OverviewRegion>)

/**
 * The overview of [declarations], the enabled plugins' region declarations by plugin id.
 * Only manifests that declare regions themselves (schema 3) appear: an older plugin's
 * menu entry or hook is listed on its own page and keeps running after every one of them.
 * A plugin that only watches is not a change, so a region where everyone only watches is
 * left out, and with it the whole page when nothing changes anything.
 */
internal fun buildBehaviorOverview(
    declarations: Map<String, List<RegionDeclaration>>,
    choices: RegionChoices,
    suspensions: List<RegionSuspension>,
): List<OverviewGroup> {
    val regions = declarations.values.flatten().filter { it.source is RegionSource.Schema3 }.map { it.region }.distinct()
    val sections = regions.mapNotNull { region ->
        val changing = declarations.mapNotNull { (id, list) ->
            list.firstOrNull { it.region == region && it.source is RegionSource.Schema3 }
                ?.takeIf { declaration -> declaration.may.any { it != RegionBehavior.Observe } }
                ?.let { id to it }
        }
        if (changing.isEmpty()) return@mapNotNull null
        val ordered = chainOrder(
            changing.map { (id, declaration) -> RegionRegistration(id, declaration, declaration.may, 0L) },
            choices.order[region].orEmpty(),
        )
        val replacers = changing.filter { (_, declaration) -> RegionBehavior.Replace in declaration.may }.map { it.first }.sorted()
        val resolution = resolveReplacers(replacers, choices.preferences[region].orEmpty())
        OverviewRegion(
            region,
            ordered.mapIndexed { index, link ->
                OverviewPlugin(
                    pluginId = link.pluginId,
                    behaviors = RegionBehavior.entries.filter { it != RegionBehavior.Observe && it in link.behaviors },
                    position = index + 1,
                    pause = suspensions.firstOrNull { it.pluginId == link.pluginId && it.region == region },
                    replace = if (link.pluginId !in replacers) {
                        null
                    } else {
                        when (resolution) {
                            is ReplacerResolution.Settled -> if (resolution.winner == link.pluginId) ReplaceStanding.Provides else ReplaceStanding.PassedOver
                            is ReplacerResolution.Undecided -> ReplaceStanding.Undecided
                            ReplacerResolution.None -> null
                        }
                    },
                )
            },
        )
    }
    return BehaviorGroup.entries.mapNotNull { group ->
        val inGroup = sections.filter { groupOf(it.region) == group }
        // By name, so the page reads the same whatever order the plugins were declared in.
        inGroup.sortedBy { it.region.toString() }.takeIf { it.isNotEmpty() }?.let { OverviewGroup(group, it) }
    }
}
