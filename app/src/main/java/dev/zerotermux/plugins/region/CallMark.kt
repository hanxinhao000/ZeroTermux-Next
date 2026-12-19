package dev.zerotermux.plugins.region

/** How a plugin's link left its mark on the latest call of a region (plan E7, the in-place notes). */
internal enum class CallMarkKind {
    /** A link changed the call's arguments or result. */
    Adjusted,

    /** A replacer carried the call out in the host's place. */
    Provided,

    /** A link cancelled the call. */
    Blocked,
}

/**
 * What the latest call of [region] on its subject told the person: the plugins that changed,
 * replaced or stopped it, and [invocation], the trace that holds the before and after. The
 * subject is the environment, or the session when [sessionId] is set.
 */
internal data class CallMark(
    val region: RegionId,
    val environmentId: Long,
    val sessionId: Long?,
    val invocation: String,
    val kind: CallMarkKind,
    /** The plugins behind the mark, outermost first. */
    val plugins: List<String>,
    /** The plugin's own words for a [CallMarkKind.Blocked] call, when it gave a usable one. */
    val reason: String? = null,
)
