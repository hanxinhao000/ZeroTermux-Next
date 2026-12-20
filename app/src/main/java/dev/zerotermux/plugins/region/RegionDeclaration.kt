package dev.zerotermux.plugins.region

import dev.zerotermux.plugins.InterceptPhase

/**
 * Where a plugin's link sits among the others in a region. Three tiers rather than free
 * numbers so plugins cannot outbid each other for the outermost place; inside a tier the
 * person's order decides, then install time.
 */
internal enum class RegionOrder(val wireName: String) {
    /** Outermost: sees the call first and the result last. */
    Early("early"),
    Normal("normal"),
    Late("late"),
    ;

    companion object {
        /** The tier a manifest's word names, or null for a word this version does not know. */
        fun parse(value: String): RegionOrder? = entries.firstOrNull { it.wireName == value }
    }
}

/** Where a declaration came from, which also fixes where its link may sit. */
internal sealed interface RegionSource {
    /**
     * Translated at load time from a schema 2 manifest. Such links stay innermost, in plugin
     * id order, so old hooks see the arguments that really run and keep their count and
     * timing. [contributions] are the manifest key paths the declaration stands for, such as
     * `hooks.environment.beforeStart`, in the translation table's order: key by key, each
     * key's entries in manifest order.
     */
    data class Schema2(val contributions: List<String>) : RegionSource

    /** Declared by a schema 3 manifest. */
    data object Schema3 : RegionSource
}

/**
 * The most a plugin's manifest lets it do in one region: the upper bound shown to the
 * person at install. A running plugin registers within it and is refused beyond it.
 */
internal data class RegionDeclaration(
    val region: RegionId,
    /** The behaviors the plugin may use here. */
    val may: Set<RegionBehavior>,
    /** The tier; schema 2 declarations ignore it because their place is fixed. */
    val order: RegionOrder,
    val source: RegionSource,
    /**
     * The manifest entry's `experimental: true`, accepting that the region or a declared
     * behavior may change in any version. Only schema 3 manifests can say it.
     */
    val experimental: Boolean = false,
)

/** Why a declaration cannot be accepted. */
internal enum class RegionDeclarationProblem {
    /** No version of the region exists. */
    UnknownRegion,

    /** The region exists, but not in this major version. */
    UnsupportedVersion,

    /** `may` is empty. */
    NoBehaviors,

    /** `may` names a behavior the region does not offer. */
    BehaviorNotOffered,

    /** The region or a declared behavior is experimental and the declaration did not accept it. */
    ExperimentalNotAccepted,

    /** The plugin declares the same region twice. */
    DuplicateRegion,
}

internal data class RegionDeclarationIssue(
    val declaration: RegionDeclaration,
    val problem: RegionDeclarationProblem,
)

/**
 * The first problem that keeps [declaration] from this catalog's regions, or null when it
 * is acceptable. A shared check, so a manifest parser and the registry refuse the same
 * declarations for the same reasons.
 */
internal fun RegionCatalog.problemWith(declaration: RegionDeclaration): RegionDeclarationProblem? {
    val contract = find(declaration.region) ?: return if (knowsName(declaration.region.name)) {
        RegionDeclarationProblem.UnsupportedVersion
    } else {
        RegionDeclarationProblem.UnknownRegion
    }
    if (declaration.may.isEmpty()) return RegionDeclarationProblem.NoBehaviors
    if (!contract.behaviors.keys.containsAll(declaration.may)) {
        return RegionDeclarationProblem.BehaviorNotOffered
    }
    val accepted = declaration.experimental && declaration.source is RegionSource.Schema3
    if (declaration.may.any(contract::isExperimental) && !accepted) {
        return RegionDeclarationProblem.ExperimentalNotAccepted
    }
    return null
}

/** Every problem across one plugin's [declarations], duplicates included. */
internal fun RegionCatalog.issuesWith(declarations: List<RegionDeclaration>): List<RegionDeclarationIssue> {
    val seen = HashSet<RegionId>()
    return declarations.mapNotNull { declaration ->
        val problem = if (!seen.add(declaration.region)) {
            RegionDeclarationProblem.DuplicateRegion
        } else {
            problemWith(declaration)
        }
        problem?.let { RegionDeclarationIssue(declaration, it) }
    }
}

/** Who carries out a link when a call reaches it. */
internal sealed interface RegionLinkForm {
    /**
     * A schema 2 style contribution the host carries out itself: a lifecycle hook that
     * observes, or a runtime whose scripts start and stop its environments in place of the
     * host's implementation. Fixed innermost, whichever schema the manifest has.
     */
    data object Translated : RegionLinkForm

    /** A static `intercepts` entry, handled by one-shot runs of [script] in [phases]. */
    data class Script(val script: String, val phases: Set<InterceptPhase>) : RegionLinkForm

    /** Registered by the plugin's running program, which answers `hook/invoke`. */
    data object Program : RegionLinkForm

    /**
     * A static `intercepts` entry with `engine: "js"`: the app's JavaScript engine runs
     * [script] for every chunk of a session stream, without a process in the environment.
     */
    data class Js(val script: String) : RegionLinkForm
}

/**
 * One live link: a plugin taking part in a region with [behaviors], which never exceed its
 * [declaration]'s bound.  */
internal data class RegionRegistration(
    val pluginId: String,
    val declaration: RegionDeclaration,
    val behaviors: Set<RegionBehavior>,
    /** When the plugin was installed, in epoch milliseconds; orders plugins the person has not ordered. */
    val installedAt: Long,
    /**
     * The environment whose program instance made this link, or null for a link that reaches
     * every environment (translated schema 2 contributions and static script entries). A
     * plugin has at most one registration per region and environment, except that translated
     * contributions keep their observing and their replacing link apart (see
     * [dev.zerotermux.plugins.data.PluginRegionRegistry.register]).
     */
    val environmentId: Long? = null,
    /** The sessions the link takes part in, or null for all sessions of its environment. */
    val sessions: Set<Long>? = null,
    val form: RegionLinkForm = RegionLinkForm.Program,
) {
    val region: RegionId get() = declaration.region
    val replaces: Boolean get() = RegionBehavior.Replace in behaviors

    /**
     * Whether the link sits fixed innermost: translated from schema 2 style keys, which the
     * host carries out after every schema 3 link let the call through.
     */
    val innermost: Boolean
        get() = form == RegionLinkForm.Translated || declaration.source is RegionSource.Schema2

    /** Whether the link reaches a call in [environment], optionally in [session]. */
    fun reaches(environment: Long, session: Long? = null): Boolean =
        (environmentId == null || environmentId == environment) &&
            (sessions == null || session == null || session in sessions)
}

/** How declaring one plugin's regions went; a rejection changes nothing. */
internal sealed interface RegionDeclareResult {
    data object Accepted : RegionDeclareResult

    data class Rejected(val issues: List<RegionDeclarationIssue>) : RegionDeclareResult
}

/** How a running plugin's request to take part in a region went. */
internal sealed interface RegionRegisterResult {
    data class Registered(val registration: RegionRegistration) : RegionRegisterResult

    /** The plugin's manifest declares nothing for the region. */
    data object NotDeclared : RegionRegisterResult

    /** The request names no behavior. */
    data object NoBehaviors : RegionRegisterResult

    /** [beyond] are the requested behaviors the declaration does not allow. */
    data class BeyondDeclaration(val beyond: Set<RegionBehavior>) : RegionRegisterResult
}
