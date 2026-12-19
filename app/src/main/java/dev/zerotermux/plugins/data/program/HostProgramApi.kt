package dev.zerotermux.plugins.data.program

import dev.zerotermux.common.GuardKind
import dev.zerotermux.common.withCrashGuard
import dev.zerotermux.plugins.ProgramKey
import dev.zerotermux.plugins.data.rpc.RpcCodes
import dev.zerotermux.plugins.data.rpc.RpcError
import dev.zerotermux.plugins.data.rpc.RpcReply
import dev.zerotermux.plugins.host.HostApiError
import dev.zerotermux.plugins.host.HostApiEvent
import dev.zerotermux.plugins.host.HostApiEventQueue
import dev.zerotermux.plugins.host.data.HostApiContext
import dev.zerotermux.plugins.host.data.HostApiHandler
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

/**
 * The host API of protocol 3 as [ProgramApi] (spec section 4): one [HostApiHandler] and one
 * event queue per running instance, created on first use and dropped when the process ends.
 * Requests and notifications are decoded here, handled under the message crash guard (spec
 * 3.9), and answered as JSON-RPC results or errors. Events are queued per instance by
 * [publish] and delivered in batches, so a publisher never waits on a program.
 *
 * [contextOf] builds what one instance's handler may reach, or null when the instance's
 * plugin or environment is gone. [deliver] writes one notification to the instance.
 */
internal class HostProgramApi(
    private val scope: CoroutineScope,
    private val contextOf: (ProgramKey, HostApiEventQueue) -> HostApiContext?,
    private val deliver: (ProgramKey, String, JSONObject) -> Unit,
    /** Serves `hook/next`, which belongs to the call chain that is waiting on the program's link. */
    private val hookNext: suspend (ProgramKey, JSONObject) -> RpcReply = { _, _ ->
        RpcReply.Err(RpcError(RpcCodes.METHOD_NOT_FOUND, "method not found"))
    },
    /** Serves `ui/update` for the pages the program supplies. */
    private val uiUpdate: (ProgramKey, JSONObject) -> RpcReply = { _, _ ->
        RpcReply.Err(RpcError(RpcCodes.METHOD_NOT_FOUND, "method not found"))
    },
    /** Serves `surface/update` for the interface regions the program feeds. */
    private val surfaceUpdate: (ProgramKey, JSONObject) -> RpcReply = { _, _ ->
        RpcReply.Err(RpcError(RpcCodes.METHOD_NOT_FOUND, "method not found"))
    },
    private val batchMs: Long = EVENT_BATCH_MS,
) : ProgramApi {
    private class Binding(val handler: HostApiHandler, val queue: HostApiEventQueue)

    private val bindings = ConcurrentHashMap<ProgramKey, Binding>()
    private val wake = Channel<Unit>(Channel.CONFLATED)

    init {
        scope.launch {
            for (ignored in wake) {
                // One short wait lets a burst of events leave as one batch.
                delay(batchMs)
                for ((key, binding) in bindings) {
                    for (note in binding.queue.drain()) deliver(key, note.method, toJson(note.params) as JSONObject)
                }
            }
        }
    }

    private fun bindingOf(key: ProgramKey): Binding? = bindings[key] ?: synchronized(bindings) {
        bindings[key] ?: run {
            val queue = HostApiEventQueue()
            contextOf(key, queue)?.let { Binding(HostApiHandler(it), queue) }?.also { bindings[key] = it }
        }
    }

    /** Queues [event] for every instance in [environmentId] that subscribed to it. */
    fun publish(environmentId: Long, event: HostApiEvent, data: Map<String, Any?>) {
        var any = false
        for ((key, binding) in bindings) {
            if (key.environmentId != environmentId || !binding.queue.isSubscribed(event)) continue
            binding.queue.publish(event, data)
            any = true
        }
        if (any) wake.trySend(Unit)
    }

    override suspend fun onRequest(key: ProgramKey, method: String, params: JSONObject): RpcReply {
        if (method == "hook/next") return hookNext(key, params)
        // These two only touch the plugin's own pages and declared regions, so they need no capability or handler.
        if (method == "ui/update" || method == "surface/update") {
            return withCrashGuard(key.pluginId, GuardKind.Message) {
                if (method == "ui/update") uiUpdate(key, params) else surfaceUpdate(key, params)
            }
        }
        val binding = bindingOf(key)
            ?: return RpcReply.Err(RpcError(RpcCodes.INTERNAL_ERROR, "instance not available"))
        // The calls that wait for the person stay outside the guard: a kill while a picker
        // is open is the person's doing, not the plugin's.
        return if (method in WAITS_FOR_PERSON) {
            answer(binding, method, params)
        } else {
            withCrashGuard(key.pluginId, GuardKind.Message) { answer(binding, method, params) }
        }
    }

    private suspend fun answer(binding: Binding, method: String, params: JSONObject): RpcReply = try {
        RpcReply.Ok(toJson(binding.handler.handle(method, toMap(params))))
    } catch (e: HostApiError) {
        RpcReply.Err(RpcError(e.code, e.message ?: "error", e.data.takeIf { it.isNotEmpty() }?.let { toJson(it) as JSONObject }))
    }

    override fun onNotification(key: ProgramKey, method: String, params: JSONObject) {
        val binding = bindingOf(key) ?: return
        // Notifications (`log/write`) never suspend, so starting undispatched keeps their order.
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            withCrashGuard(key.pluginId, GuardKind.Message) {
                try {
                    binding.handler.handle(method, toMap(params))
                } catch (e: HostApiError) {
                    // A notification has no reply to carry the error; the handler already refused it.
                }
            }
        }
    }

    override suspend fun subscribe(key: ProgramKey, events: List<String>): List<SubscriptionStatus> {
        val binding = bindingOf(key) ?: return events.map { SubscriptionStatus(it, "unknown-event") }
        val outcome = try {
            binding.handler.handle("event/subscribe", mapOf("events" to events)) as Map<*, *>
        } catch (e: HostApiError) {
            return events.map { SubscriptionStatus(it, "unknown-event") }
        }
        val refused = (outcome["refused"] as List<*>).associate {
            val item = it as Map<*, *>
            item["event"] as String to item["reason"] as String
        }
        return events.map { SubscriptionStatus(it, refused[it]) }
    }

    override fun instanceStopped(key: ProgramKey) {
        bindings.remove(key)
    }

    private companion object {
        const val EVENT_BATCH_MS = 100L
        val WAITS_FOR_PERSON = setOf("phone/share", "phone/open", "phone/pickFile", "phone/saveFile")
    }
}

/** A decoded request's `params` as the handler reads them: objects and arrays become maps and lists. */
internal fun toMap(json: JSONObject): Map<String, Any?> =
    json.keys().asSequence().associateWith { fromJson(json.get(it)) }

private fun fromJson(value: Any?): Any? = when (value) {
    JSONObject.NULL -> null
    is JSONObject -> toMap(value)
    is JSONArray -> (0 until value.length()).map { fromJson(value.get(it)) }
    else -> value
}

/** A handler result as JSON; null members stay as explicit nulls, which `JSONObject(Map)` would drop. */
internal fun toJson(value: Any?): Any = when (value) {
    null -> JSONObject.NULL
    is JSONObject, is JSONArray -> value
    is Map<*, *> -> JSONObject().also { out -> value.forEach { (k, v) -> out.put(k as String, toJson(v)) } }
    is Iterable<*> -> JSONArray().also { out -> value.forEach { out.put(toJson(it)) } }
    else -> value
}
