package dev.zerotermux.plugins.region

/**
 * One recorded decision between two replacers of a region: the person chose [preferred]
 * where both apply. Kept pairwise rather than as one ranking so the app never infers a
 * choice the person did not make: two replacers nobody compared stay undecided.
 */
internal data class RegionPreference(val preferred: String, val over: String)

/**
 * The person's choices that shape chains: their order of plugins per region and their
 * decisions between competing replacers. Plain data so a store can keep it as it is.
 */
internal data class RegionChoices(
    /** Per region, plugin ids in the person's order, outermost first. */
    val order: Map<RegionId, List<String>> = emptyMap(),
    /** Per region, the decisions between replacers. */
    val preferences: Map<RegionId, Set<RegionPreference>> = emptyMap(),
) {
    /** These choices with [pluginIds] as the person's order in [region]; empty clears it. */
    fun withOrder(region: RegionId, pluginIds: List<String>): RegionChoices {
        val ids = pluginIds.distinct()
        return copy(order = if (ids.isEmpty()) order - region else order + (region to ids))
    }

    /**
     * These choices after the person picked [chosen] over each of [rivals] in [region]. A
     * pick replaces any earlier opposite decision and leaves decisions between the rivals
     * themselves as they were.
     */
    fun preferring(region: RegionId, chosen: String, rivals: Collection<String>): RegionChoices {
        val others = rivals.filter { it != chosen }.toSet()
        val kept = preferences[region].orEmpty().filterNot { it.over == chosen && it.preferred in others }
        val next = kept.toSet() + others.map { RegionPreference(chosen, it) }
        return copy(preferences = preferences + (region to next))
    }
}

/** Which of a call's competing replacers takes effect. */
internal sealed interface ReplacerResolution {
    /** No replacer applies to the call. */
    data object None : ReplacerResolution

    /** [winner] takes effect, alone or chosen over every one in [superseded]. */
    data class Settled(val winner: String, val superseded: List<String>) : ReplacerResolution

    /** Several apply and the person's decisions name none of them over all the others. */
    data class Undecided(val candidates: List<String>) : ReplacerResolution
}

/**
 * Picks the replacer for one call among [candidates], the plugin ids whose registrations
 * replace and apply to it. A replacer alone takes effect; among several, the one the person
 * chose over each of the others does; otherwise none does, rather than the app silently
 * picking by order.
 */
internal fun resolveReplacers(
    candidates: List<String>,
    preferences: Set<RegionPreference>,
): ReplacerResolution {
    when (candidates.size) {
        0 -> return ReplacerResolution.None
        1 -> return ReplacerResolution.Settled(candidates.single(), emptyList())
    }
    val winner = candidates.firstOrNull { candidate ->
        candidates.all { it == candidate || RegionPreference(candidate, it) in preferences }
    } ?: return ReplacerResolution.Undecided(candidates)
    return ReplacerResolution.Settled(winner, candidates - winner)
}

/**
 * [registrations] of one region in chain order, outermost first. Schema 3 links come first,
 * by tier, then the person's order ([personOrder] lists plugin ids; listed plugins precede
 * unlisted ones), then install time, then plugin id. Translated links follow
 * ([RegionRegistration.innermost]), fixed innermost in plugin id order — the order old hooks run in today — with a translated replacer (a
 * schema 2 runtime) last because it stands in for the host's own implementation, which old
 * hooks always preceded.
 */
internal fun chainOrder(
    registrations: Collection<RegionRegistration>,
    personOrder: List<String>,
): List<RegionRegistration> {
    val rank = personOrder.withIndex().associate { (index, id) -> id to index }
    return registrations.sortedWith { a, b ->
        val aOld = a.innermost
        val bOld = b.innermost
        when {
            aOld != bOld -> aOld.compareTo(bOld)
            aOld -> compareValuesBy(a, b, { it.replaces }, { it.pluginId })
            else -> compareValuesBy(
                a,
                b,
                { it.declaration.order },
                { rank[it.pluginId] ?: Int.MAX_VALUE },
                { it.installedAt },
                { it.pluginId },
            )
        }
    }
}

/** A replacer left out of a chain because the person chose [by] where both apply. */
internal data class SupersededReplacer(val pluginId: String, val by: String)

/** The links one call runs through, after ordering and settling replacers. */
internal data class RegionChain(
    val region: RegionId,
    /**
     * Outermost first; the host's own implementation follows the last link. At most one
     * link replaces; the links inside it run only if it hands the call on.
     */
    val links: List<RegionRegistration>,
    /** Replacers left out because the person chose another one. */
    val superseded: List<SupersededReplacer>,
    /** Replacers left out until the person chooses between them, in chain order. */
    val undecided: List<String>,
    /**
     * Every link that applied, left-out replacers included, in chain order: what a call's
     * trace lists, so a person can see who was skipped and why.
     */
    val applied: List<RegionRegistration> = links,
)

/**
 * The chain for one call in [region] through [registrations], the ones that apply to the
 * call. Replacing links that lose or stay undecided are left out entirely: a replacer the
 * person did not choose does not take effect in the region at all. Only replacing links
 * compete; the same plugin's other link in the region (a translated hook beside a runtime)
 * keeps running.
 */
internal fun resolveChain(
    region: RegionId,
    registrations: Collection<RegionRegistration>,
    choices: RegionChoices,
): RegionChain {
    val ordered = chainOrder(registrations, choices.order[region].orEmpty())
    val replacers = ordered.filter { it.replaces }.map { it.pluginId }.distinct()
    return when (val resolution = resolveReplacers(replacers, choices.preferences[region].orEmpty())) {
        ReplacerResolution.None -> RegionChain(region, ordered, emptyList(), emptyList(), ordered)
        is ReplacerResolution.Settled -> RegionChain(
            region = region,
            links = ordered.filterNot { it.replaces && it.pluginId in resolution.superseded },
            superseded = resolution.superseded.map { SupersededReplacer(it, resolution.winner) },
            undecided = emptyList(),
            applied = ordered,
        )
        is ReplacerResolution.Undecided -> RegionChain(
            region = region,
            links = ordered.filterNot { it.replaces && it.pluginId in resolution.candidates },
            superseded = emptyList(),
            undecided = resolution.candidates,
            applied = ordered,
        )
    }
}
