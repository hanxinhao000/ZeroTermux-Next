package dev.zerotermux.mcp.data

/**
 * Everything the tool layer needs from the app, in one place. The wiring task
 * (`r4-mcp-server`) constructs one of these over the real backends and hands it
 * to [McpRequestHandler]; tests substitute fakes per interface.
 *
 * All members are required — there is no "feature off" variant, because a
 * permission that grants a zone expects its tools to work; an implementation
 * that cannot serve an operation answers [dev.zerotermux.mcp.McpOpResult.Failed]
 * with an honest reason instead of being absent.
 */
internal class McpBackend(
    val environments: McpEnvironmentOps,
    val sessions: McpSessionOps,
    val files: McpFileOps,
    val ssh: McpSshOps,
    val plugins: McpPluginOps,
    val sync: McpSyncOps,
    val profiles: McpProfileOps,
    val settings: McpSettingsOps,
    val access: McpAccessOps,
    val ai: McpAiOps,
    val pluginTools: McpPluginToolProvider,
    /** The person-facing confirmation rendezvous for gated commands. */
    val confirmations: McpConfirmationGate,
    /**
     * Why every changing tool must wait, or null when none must: the app is writing or restoring
     * its whole data (a full data package), which nothing may change meanwhile.
     */
    val maintenance: () -> String? = { null },
)
