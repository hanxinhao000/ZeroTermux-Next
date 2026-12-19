package dev.zerotermux.plugins.region

/**
 * Who started a region call, as `context.origin` names it on the wire. Which origins a
 * region admits is the contract's business (for example [RegionInvariant.PersonOpenedSessionsOnly]);
 * which origins pass through other plugins' links at all is fixed here.
 */
internal enum class RegionCallOrigin(val wireName: String) {
    /** The person, in the app. */
    Person("person"),

    /** The person, on the remote web page: their own action, so it passes through links. */
    Remote("remote"),

    /** The AI assistant, after its command confirmation. */
    Ai("ai"),

    /** An MCP client, after its command confirmation. */
    Mcp("mcp"),

    /** A plugin's own flow, such as a `run: "session"` action. */
    Plugin("plugin"),

    /** The app itself, for example at boot or when restoring. */
    System("system"),
    ;

    /**
     * Whether schema 3 links may take part. Flows the AI assistant, an MCP client or a plugin
     * started never pass through other plugins' interception (plan E3): nothing after the
     * AI and MCP confirmations may change what runs, and one plugin's flow is not another
     * plugin's to change. Translated schema 2 hooks keep their present reach regardless.
     */
    val interceptable: Boolean get() = this == Person || this == Remote || this == System
}

/**
 * Time limits for the schema 3 links of one blocking call (plan, "D4 budget"). Configuration
 * rather than constants so a later measurement can retune them; schema 2 hooks keep their own
 * 10 seconds each and count against none of these.
 */
internal data class RegionBudgets(
    /** A program link's own time per call. */
    val programLinkMs: Long = 2_000,
    /** A one-shot script link's own time per call, both phases and their cold starts together. */
    val scriptLinkMs: Long = 5_000,
    /** All schema 3 links' own time in one call together. */
    val chainMs: Long = 10_000,
)
