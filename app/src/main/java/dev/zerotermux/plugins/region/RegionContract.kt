package dev.zerotermux.plugins.region

/**
 * What the host promises about one region and what it lets plugins do there: the shape of
 * the arguments and the result, the behaviors it offers with their data sensitivity, how
 * its chain runs, and the invariants every link's output must keep. Contracts are the
 * public interface of the plugin system, so a region's flow can be refactored freely as
 * long as its contract holds.
 */
internal data class RegionContract(
    val id: RegionId,
    val category: RegionCategory,
    /**
     * The whole region may still change in any version; a manifest must accept that
     * explicitly before using it, and the plugin's detail page says it uses one.
     */
    val experimental: Boolean,
    /** The behaviors plugins may declare here; anything else is refused at declaration. */
    val behaviors: Map<RegionBehavior, RegionBehaviorTerms>,
    /** What a link receives. */
    val args: List<RegionField>,
    /** What the chain hands back to its caller; empty when the flow produces nothing. */
    val result: List<RegionField>,
    val invariants: List<RegionInvariant>,
) {
    /** The highest sensitivity among the offered behaviors: how the region reads as a whole. */
    val sensitivity: RegionSensitivity get() = behaviors.values.maxOf { it.sensitivity }

    /**
     * Whether declaring [behavior] needs the manifest's experimental acceptance: the
     * region is experimental, or the behavior was added to a stable region experimentally.
     */
    fun isExperimental(behavior: RegionBehavior): Boolean =
        experimental || behaviors[behavior]?.experimental == true
}

/** How a region's chain runs relative to the flow it sits on. */
internal enum class RegionCategory(val wireName: String) {
    /**
     * The person waits on the flow (starting an environment, opening a session): links run
     * in order on its path, each within a time budget, and a late link is let through.
     */
    Blocking("blocking"),

    /**
     * Something already happened: links are told asynchronously, each plugin through its own
     * bounded queue, and can only observe.
     */
    Notification("notification"),

    /**
     * Terminal input or output, chunk by chunk: observers are fed asynchronously with their
     * own buffers, while links that change or stop a chunk sit on its path.
     */
    Streaming("streaming"),

    /**
     * Something the app draws (a menu, key rows, a settings group): plugins hand over data
     * ahead of time and the app composes it, never waiting on a plugin while drawing.
     */
    Surface("surface"),
}

/**
 * How much a behavior exposes or changes, which decides how install and detail pages
 * present it; [HighRisk] items get the same warning icon and confirmation as full access.
 */
internal enum class RegionSensitivity(val wireName: String) {
    Normal("normal"),
    Sensitive("sensitive"),
    HighRisk("high-risk"),
}

/**
 * One thing a link may do with a call. Every behavior is a use of the same wrapping
 * primitive — the link receives the arguments and the rest of the chain — so a manifest
 * declares behaviors only to state honestly what it may do.
 */
internal enum class RegionBehavior(val wireName: String) {
    /** Look at the arguments and the result without changing either. */
    Observe("observe"),

    /** Hand changed arguments to the rest of the chain, within the fields' access. */
    ModifyArgs("modify-args"),

    /** Hand back a changed result after the rest of the chain produced one. */
    ModifyResult("modify-result"),

    /**
     * Stop the call without running the rest of the chain; the person sees which plugin
     * stopped it and the plugin's reason.
     */
    Cancel("cancel"),

    /**
     * Produce the result without running the rest of the chain. Only one replacer takes
     * effect for a call; the person chooses between competing ones.
     */
    Replace("replace"),
    ;

    companion object {
        /** The behavior a manifest's word names, or null for a word this version does not know. */
        fun parse(value: String): RegionBehavior? = entries.firstOrNull { it.wireName == value }
    }
}

/** The terms one offered behavior comes with in a region. */
internal data class RegionBehaviorTerms(
    val sensitivity: RegionSensitivity,
    /**
     * The behavior was added to a stable region experimentally (the region's other
     * behaviors are stable); declaring it needs the manifest's experimental acceptance.
     */
    val experimental: Boolean = false,
)

/** One named value in a region's arguments or result. */
internal data class RegionField(
    /** Lower camel case, unique within its record. */
    val name: String,
    val type: RegionType,
    val description: String,
    val required: Boolean = true,
    /**
     * What a changing link may do to the value: an argument through modify-args, a result
     * through modify-result. Changes outside it fail the link's output check.
     */
    val access: RegionFieldAccess = RegionFieldAccess.ReadOnly,
)

internal enum class RegionFieldAccess(val wireName: String) {
    ReadOnly("read-only"),

    /** May be set to any valid value. */
    Modifiable("modifiable"),

    /** A list or map links may only add to; what the host or an earlier link put there stays. */
    AppendOnly("append-only"),
}

/** The type of a [RegionField]'s value, as JSON carries it to and from plugin programs. */
internal sealed interface RegionType {
    data object Text : RegionType

    data object Integer : RegionType

    data object Flag : RegionType

    /** Raw bytes, such as terminal output; base64 text in JSON. */
    data object Bytes : RegionType

    /** A text object: BCP 47 language tags to text, `en` required, as manifests write them. */
    data object Localized : RegionType

    /** Text to text, such as environment variables. */
    data object TextMap : RegionType

    /** One of a fixed set of words. */
    data class Choice(val values: List<String>) : RegionType

    data class ListOf(val item: RegionType) : RegionType

    data class Record(val fields: List<RegionField>) : RegionType

    /**
     * A nested document whose format is specified on its own and versioned with [format],
     * such as a terminal layout tree.
     */
    data class Document(val format: String) : RegionType
}
