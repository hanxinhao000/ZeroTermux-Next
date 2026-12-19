package dev.zerotermux.plugins.data.program

import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.plugins.InstalledPlugin
import dev.zerotermux.plugins.PageContribution
import dev.zerotermux.plugins.PluginCallResult
import dev.zerotermux.plugins.PluginPage
import dev.zerotermux.plugins.PluginPageConnection
import dev.zerotermux.plugins.PluginPageOpen
import dev.zerotermux.plugins.PluginResponse
import dev.zerotermux.plugins.PluginUiUpdate
import dev.zerotermux.plugins.ProgramKey
import dev.zerotermux.plugins.ProgramStartReason
import dev.zerotermux.plugins.ProgramUnavailableReason
import dev.zerotermux.plugins.ScriptFailureKind
import dev.zerotermux.plugins.data.DecodedResponse
import dev.zerotermux.plugins.data.DecodedUiUpdate
import dev.zerotermux.plugins.data.PluginScriptProtocol
import dev.zerotermux.plugins.data.rpc.RpcCodes
import dev.zerotermux.plugins.data.rpc.RpcError
import dev.zerotermux.plugins.data.rpc.RpcReply
import dev.zerotermux.plugins.data.rpc.RpcResult
import dev.zerotermux.plugins.failureId
import dev.zerotermux.plugins.panelItems
import dev.zerotermux.plugins.panelResponseOptions
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import org.json.JSONArray
import org.json.JSONObject

/**
 * The plugin pages a program supplies (`pages[].program: true`, protocol 3 spec 3.8 and 4.3):
 * opening one sends the program `ui/load` with a host-made `view` id, the program pushes
 * `ui/update` to that view while the page stays open, a submit is a `ui/event` request and
 * leaving the page sends `ui/closed`. The page itself is the same component model the script
 * pages use, so the sheet cannot tell the two apart. An open page holds its instance awake.
 */
internal class ProgramPages(
    private val instanceOf: (ProgramKey) -> ProgramInstance,
    private val pluginOf: (String) -> InstalledPlugin?,
) {
    private class View(val id: String, val key: ProgramKey) {
        /** Updates wait here until the page collects them; the oldest go first when it falls behind. */
        val updates = Channel<PluginUiUpdate>(UPDATE_BUFFER, BufferOverflow.DROP_OLDEST)
    }

    private val views = ConcurrentHashMap<String, View>()
    private val closed = LinkedHashSet<String>()
    private val counter = AtomicLong()

    /** Opens [page] for [environment]: starts the program if needed and asks it for the page's data. */
    suspend fun open(plugin: InstalledPlugin, environment: LinuxEnvironment, page: PageContribution, parsed: PluginPage): PluginPageOpen {
        val key = ProgramKey(plugin.id, environment.id)
        val instance = instanceOf(key)
        val view = View("view-${counter.incrementAndGet()}", key)
        views[view.id] = view
        // Counted before the call so the instance does not idle-stop while the page loads.
        instance.viewOpened()
        val params = JSONObject()
            .put("contribution", page.id)
            .put("values", JSONObject())
            .put("terminal", JSONObject.NULL)
            .put("session", JSONObject.NULL)
            .put("view", view.id)
        val outcome = when (val call = instance.call("ui/load", params, LOAD_TIMEOUT_MS, ProgramStartReason.Call)) {
            is ProgramCall.NotStarted -> notStarted(call.start) ?: failed(ScriptFailureKind.EarlyExit)
            is ProgramCall.Answered -> when (val result = call.result) {
                is RpcResult.Ok -> {
                    val response = responseOf(result.result)
                    if (response == null) {
                        failed(ScriptFailureKind.InvalidJson)
                    } else {
                        PluginPageOpen.Ready(
                            page = parsed,
                            values = response.values.orEmpty(),
                            options = panelResponseOptions(response.options),
                            items = panelItems(response.items),
                            message = response.message,
                            connection = connectionOf(view, instance),
                        )
                    }
                }
                is RpcResult.Error ->
                    if (result.error.code == RpcCodes.PLUGIN_FAILED) {
                        PluginPageOpen.Failed(result.error.message, failure = null)
                    } else {
                        failed(ScriptFailureKind.InvalidJson)
                    }
                RpcResult.TimedOut -> failed(ScriptFailureKind.Timeout)
                RpcResult.Closed -> failed(ScriptFailureKind.EarlyExit)
            }
        }
        if (outcome !is PluginPageOpen.Ready) release(view)
        return outcome
    }

    private fun failed(kind: ScriptFailureKind) = PluginPageOpen.Failed(null, kind.failureId, kind)

    /** A page submit (`ui/event`): [event] is [dev.zerotermux.plugins.pluginPageEvent]'s map. */
    suspend fun send(
        plugin: InstalledPlugin,
        environment: LinuxEnvironment,
        page: PageContribution,
        event: Map<String, Any?>,
    ): PluginCallResult {
        val params = JSONObject()
            .put("contribution", page.id)
            .put("values", toJson(event))
            .put("terminal", JSONObject.NULL)
            .put("session", JSONObject.NULL)
        val instance = instanceOf(ProgramKey(plugin.id, environment.id))
        return when (val call = instance.call("ui/event", params, EVENT_TIMEOUT_MS, ProgramStartReason.Call)) {
            is ProgramCall.NotStarted ->
                if (notStarted(call.start) != null) PluginCallResult.Unsupported else PluginCallResult.Failed(ScriptFailureKind.EarlyExit, null)
            is ProgramCall.Answered -> when (val result = call.result) {
                is RpcResult.Ok -> responseOf(result.result)?.let { PluginCallResult.Responded(it) }
                    ?: PluginCallResult.Failed(ScriptFailureKind.InvalidJson, null)
                is RpcResult.Error ->
                    if (result.error.code == RpcCodes.PLUGIN_FAILED) {
                        PluginCallResult.Responded(PluginResponse(ok = false, error = result.error.message))
                    } else {
                        PluginCallResult.Failed(ScriptFailureKind.InvalidJson, null)
                    }
                RpcResult.TimedOut -> PluginCallResult.Failed(ScriptFailureKind.Timeout, null)
                RpcResult.Closed -> PluginCallResult.Failed(ScriptFailureKind.EarlyExit, null)
            }
        }
    }

    /** `ui/update` from the program of [key] (spec 4.3). */
    fun onUpdate(key: ProgramKey, params: JSONObject): RpcReply {
        val plugin = pluginOf(key.pluginId)
        val view = params.optString("view").takeIf { params.opt("view") is String && it.isNotEmpty() }
            ?: return invalid("view", "missing")
        val unknown = params.keys().asSequence().filter { it != "view" && it !in UPDATE_FIELDS }.firstOrNull()
        if (unknown != null) return invalid(unknown, "unknown-field")
        val open = views[view]
        if (open == null || open.key != key) {
            val wasClosed = synchronized(closed) { view in closed }
            return RpcReply.Err(
                if (wasClosed) RpcError(RpcCodes.INVALID_STATE, "page closed") else RpcError(NOT_FOUND, "unknown view"),
            )
        }
        val fields = JSONObject(params.toString()).apply { remove("view") }
        val update = when (val decoded = PluginScriptProtocol.decodeUiFields(fields)) {
            is DecodedUiUpdate.Update -> decoded.update
            is DecodedUiUpdate.Invalid -> return invalid(decoded.key, "wrong-type")
        }
        // An environment change the plugin never declared makes the whole update unusable.
        if (update.environment != null && plugin?.manifest?.modifyEnvironment != true) {
            return RpcReply.Err(RpcError(CAPABILITY_NOT_GRANTED, "capability not granted", JSONObject().put("capability", "modify-environment")))
        }
        open.updates.trySend(update)
        return RpcReply.Ok(JSONObject())
    }

    private fun connectionOf(view: View, instance: ProgramInstance) = object : PluginPageConnection {
        override val updates = view.updates.receiveAsFlow()

        override fun close() {
            if (views.remove(view.id) == null) return
            remember(view.id)
            view.updates.close()
            instance.notify("ui/closed", JSONObject().put("view", view.id))
            instance.viewClosed()
        }
    }

    private fun release(view: View) {
        if (views.remove(view.id) != null) {
            remember(view.id)
            view.updates.close()
            instanceOf(view.key).viewClosed()
        }
    }

    private fun remember(view: String) = synchronized(closed) {
        closed += view
        while (closed.size > CLOSED_REMEMBERED) closed.remove(closed.first())
    }

    /** The page's end for a program that cannot be used: null when the start itself failed. */
    private fun notStarted(start: ProgramStart): PluginPageOpen? =
        if (start is ProgramStart.Unavailable &&
            (start.reason == ProgramUnavailableReason.EnvironmentUnsupported || start.reason == ProgramUnavailableReason.MissingCommand)
        ) {
            PluginPageOpen.Unsupported
        } else {
            null
        }

    private fun invalid(path: String, problem: String) = RpcReply.Err(
        RpcError(
            RpcCodes.INVALID_PARAMS, "invalid params",
            JSONObject().put("problems", JSONArray().put(JSONObject().put("path", path).put("problem", problem))),
        ),
    )

    /** A result's members as the protocol 2 response the page code already reads. */
    private fun responseOf(result: Any?): PluginResponse? {
        val body = when (result) {
            null, JSONObject.NULL -> JSONObject()
            is JSONObject -> JSONObject(result.toString())
            else -> return null
        }
        body.put("ok", true)
        return (PluginScriptProtocol.decodeResponse(body.toString()) as? DecodedResponse.Response)?.response
    }

    private companion object {
        const val LOAD_TIMEOUT_MS = 30_000L
        const val EVENT_TIMEOUT_MS = 60_000L
        const val UPDATE_BUFFER = 64
        const val CLOSED_REMEMBERED = 64
        const val NOT_FOUND = -32004
        const val CAPABILITY_NOT_GRANTED = -32001
        val UPDATE_FIELDS = setOf("values", "items", "options", "page", "close", "message", "apply", "environment")
    }
}
