package dev.zerotermux.mcp.data

import dev.zerotermux.access.AccessLevel
import dev.zerotermux.access.AccessTarget
import dev.zerotermux.access.AccessZone
import dev.zerotermux.mcp.McpCaller
import dev.zerotermux.mcp.McpFailReason
import dev.zerotermux.mcp.McpPluginTool
import dev.zerotermux.mcp.McpProgressSink
import dev.zerotermux.mcp.McpToolError
import dev.zerotermux.mcp.McpToolResult
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject

/**
 * The `tools/list` and `tools/call` half of the protocol layer: permission
 * filtering, target resolution, confirmation gating (inside the tool itself)
 * and plugin-tool routing. Everything here is transport-blind — the request
 * handler owns JSON-RPC framing and HTTP status choices.
 */
internal class McpDispatcher(
    private val backend: McpBackend,
    private val errorLog: McpErrorLog = McpErrorLog.Logcat,
) {

    /**
     * The `result` member of a `tools/list` response: built-in tools the
     * caller's zone levels cover, plus plugin-contributed tools when the
     * Plugins zone grants Operate. Per-request authorization is expected to
     * change the set, which the spec explicitly allows.
     */
    suspend fun listTools(caller: McpCaller): JSONObject {
        val permission = caller.effectivePermission
        val builtIn = McpToolCatalog.all
            .filter { permission.allows(it.zone, it.level, AccessTarget.None) }
            .map { it.toListJson() }
        val pluginTools = pluginTools()
            .filter { permission.allows(AccessZone.Plugins, AccessLevel.Operate, AccessTarget.None) }
            .map { it.toListJson() }
        return JSONObject()
            .put("resultType", "complete")
            .put("tools", JSONArray().also { array -> (builtIn + pluginTools).forEach { array.put(it) } })
            .put("ttlMs", TOOL_LIST_TTL_MS)
    }

    /**
     * Runs one `tools/call`. [name] is already validated non-blank; [args] is the
     * `arguments` member (empty object when absent); [progress] is non-null only
     * when the request carried a progress token.
     */
    suspend fun callTool(
        caller: McpCaller,
        name: String,
        args: JSONObject,
        progress: McpProgressSink?,
    ): McpToolCall {
        val tool = McpToolCatalog.all.firstOrNull { it.name == name }
            ?: pluginTools().firstOrNull { it.qualifiedName == name }?.let { pluginTool(it) }
            ?: return McpToolCall.UnknownTool(name)

        val ctx = McpToolContext(caller, backend, args, progress)
        val target = try {
            tool.target(ctx)
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            errorLog.warn("tools/call ${tool.name}: target resolution failed for service ${caller.service.id}", e)
            null
        } ?: return McpToolCall.Done(
            // Fail closed: an unresolvable target must not degrade to "unscoped",
            // or a session outside the caller's scope could slip through.
            McpToolResult.Err(McpToolError.Failed(McpFailReason.Unavailable, "could not resolve the call target"))
                .toCallResultJson(),
        )
        if (!caller.effectivePermission.allows(tool.zone, tool.level, target)) {
            return McpToolCall.Done(McpToolResult.Err(McpToolError.PermissionDenied).toCallResultJson())
        }
        val maintenance = backend.maintenance()
        if (maintenance != null && tool.annotations?.optBoolean("readOnlyHint") != true) {
            return McpToolCall.Done(
                McpToolResult.Err(McpToolError.Failed(McpFailReason.Busy, maintenance)).toCallResultJson(),
            )
        }
        val result = try {
            tool.call(ctx)
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            // A tool implementation that throws is a tool failure, not a protocol
            // error; the detail stays generic because exception text can carry
            // paths and internals the wire contract forbids. The exception itself
            // goes to the error log so the generic answer is never a silent one.
            errorLog.warn("tools/call ${tool.name}: tool threw for service ${caller.service.id}", e)
            McpToolResult.Err(McpToolError.Failed(McpFailReason.Unknown))
        }
        return McpToolCall.Done(result.toCallResultJson())
    }

    /**
     * Plugin tools currently on offer. [dev.zerotermux.mcp.data.McpPluginToolProvider]
     * asks implementations to be total; one that throws is a bug and must surface —
     * as a logged INTERNAL_ERROR on `tools/call`, or propagate out of `tools/list` —
     * not degrade quietly into an empty catalog.
     */
    private suspend fun pluginTools(): List<McpPluginTool> = backend.pluginTools.tools()

    /** A plugin tool as a catalog entry: Plugins zone at Operate, unscoped target. */
    private fun pluginTool(tool: McpPluginTool): McpTool = McpTool(
        name = tool.qualifiedName,
        title = tool.title ?: tool.name,
        description = tool.description,
        zone = AccessZone.Plugins,
        level = AccessLevel.Operate,
        inputSchema = tool.inputSchema,
        annotations = org.json.JSONObject()
            .put("readOnlyHint", false)
            .put("destructiveHint", false)
            .put("idempotentHint", false)
            .put("openWorldHint", true),
        target = { AccessTarget.None },
        call = { ctx ->
            try {
                backend.pluginTools.call(tool, ctx.args)
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                errorLog.warn("plugin tool ${tool.qualifiedName} threw for service ${ctx.caller.service.id}", e)
                McpToolResult.Err(McpToolError.Failed(McpFailReason.Unknown, "plugin tool failed"))
            }
        },
    )

    private fun McpTool.toListJson(): JSONObject {
        val out = JSONObject()
            .put("name", name)
            .put("title", title)
            .put("description", description)
            .put("inputSchema", inputSchema)
        annotations?.let { out.put("annotations", it) }
        return out
    }

    private fun McpPluginTool.toListJson(): JSONObject = JSONObject()
        .put("name", qualifiedName)
        .put("title", title ?: name)
        .put("description", description)
        .put("inputSchema", inputSchema)
        .put("annotations", JSONObject()
            .put("readOnlyHint", false)
            .put("destructiveHint", false)
            .put("idempotentHint", false)
            .put("openWorldHint", true))

    private companion object {
        const val TOOL_LIST_TTL_MS = 60_000L
    }
}

/** What [McpDispatcher.callTool] produced: a CallToolResult, or an unknown name. */
internal sealed interface McpToolCall {
    /** The `result` member of the JSON-RPC response. */
    data class Done(val result: JSONObject) : McpToolCall

    /** No built-in or plugin tool answers to [name]; a protocol error, not a tool error. */
    data class UnknownTool(val name: String) : McpToolCall
}
