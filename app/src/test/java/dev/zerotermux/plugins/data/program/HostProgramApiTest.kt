package dev.zerotermux.plugins.data.program

import dev.zerotermux.plugins.ProgramKey
import dev.zerotermux.plugins.data.rpc.RpcReply
import dev.zerotermux.plugins.host.HostApiCapability
import dev.zerotermux.plugins.host.HostApiCodes
import dev.zerotermux.plugins.host.HostApiEnvironments
import dev.zerotermux.plugins.host.HostApiEvent
import dev.zerotermux.plugins.host.HostApiPluginCalls
import dev.zerotermux.plugins.host.HostEnvironmentInfo
import dev.zerotermux.plugins.host.HostApiError
import dev.zerotermux.plugins.host.data.HostApiContext
import dev.zerotermux.plugins.host.data.PluginStateStore
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class HostProgramApiTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val key = ProgramKey("dev.example.p", 7)
    private val delivered = CopyOnWriteArrayList<Triple<ProgramKey, String, JSONObject>>()
    private var capabilities = setOf(HostApiCapability.Storage, HostApiCapability.ReadEnvironments)
    private var contexts = 0
    private lateinit var store: PluginStateStore

    private val env = HostEnvironmentInfo(7, "Debian", "debian", emptyList(), "13", "proot", true, "running")

    @Before
    fun setUp() {
        store = PluginStateStore(folder.newFolder("state"))
    }

    @After
    fun tearDown() = scope.coroutineContext[Job]!!.cancel()

    private fun api() = HostProgramApi(
        scope = scope,
        contextOf = { _, queue ->
            contexts++
            HostApiContext(
                pluginId = key.pluginId,
                capabilities = capabilities,
                secretNames = emptySet(),
                environmentId = 7,
                guestDataDir = "/data/p",
                dataDir = folder.newFolder("data$contexts"),
                environments = object : HostApiEnvironments {
                    override fun current() = env
                    override fun list() = listOf(env)
                },
                storage = store,
                calls = HostApiPluginCalls { _, _, _ -> throw HostApiError.notFound("plugin") },
                events = queue,
            )
        },
        deliver = { k, method, params -> delivered += Triple(k, method, params) },
        batchMs = 10,
    )

    private fun ok(reply: RpcReply) = (reply as RpcReply.Ok).result as JSONObject

    @Test
    fun `a request reaches the handler and its result is JSON with explicit nulls`() = runBlocking {
        val api = api()
        ok(api.onRequest(key, "storage/set", JSONObject().put("key", "n").put("value", 3)))
        assertEquals(3, ok(api.onRequest(key, "storage/get", JSONObject().put("key", "n"))).getInt("value"))
        val missing = ok(api.onRequest(key, "storage/get", JSONObject().put("key", "none")))
        assertTrue(missing.isNull("value"))
        assertFalse(missing.getBoolean("exists"))
    }

    @Test
    fun `a method without its capability is refused before the backend`() = runBlocking {
        capabilities = setOf(HostApiCapability.ReadEnvironments)
        val reply = api().onRequest(key, "storage/get", JSONObject().put("key", "n")) as RpcReply.Err
        assertEquals(HostApiCodes.CAPABILITY_NOT_GRANTED, reply.error.code)
        assertEquals("storage", reply.error.data!!.getString("capability"))
        assertTrue(store.list("dev.example.p", null, "").isEmpty())
    }

    @Test
    fun `unknown methods and invalid params become errors`() = runBlocking {
        val api = api()
        assertEquals(HostApiCodes.METHOD_NOT_FOUND, (api.onRequest(key, "surface/update", JSONObject()) as RpcReply.Err).error.code)
        assertEquals(HostApiCodes.INVALID_PARAMS, (api.onRequest(key, "environment/get", JSONObject().put("x", 1)) as RpcReply.Err).error.code)
        assertEquals(7, ok(api.onRequest(key, "environment/get", JSONObject())).getInt("id"))
    }

    @Test
    fun `hook next goes to the call chain and not the handler`() = runBlocking {
        val seen = CopyOnWriteArrayList<Pair<ProgramKey, JSONObject>>()
        val api = HostProgramApi(
            scope, { _, _ -> null }, { _, _, _ -> },
            hookNext = { k, p -> seen += k to p; RpcReply.Ok(JSONObject().put("args", JSONObject())) },
            batchMs = 10,
        )
        ok(api.onRequest(key, "hook/next", JSONObject().put("invocation", "inv-1")))
        assertEquals(key, seen.single().first)
        assertEquals("inv-1", seen.single().second.getString("invocation"))
    }

    @Test
    fun `an instance whose plugin is gone gets an internal error`() = runBlocking {
        val api = HostProgramApi(scope, { _, _ -> null }, { _, _, _ -> }, batchMs = 10)
        assertEquals(HostApiCodes.INTERNAL_ERROR, (api.onRequest(key, "environment/get", JSONObject()) as RpcReply.Err).error.code)
    }

    @Test
    fun `subscriptions report each event and refuse unknown ones and ones without the capability`() = runBlocking {
        val statuses = api().subscribe(key, listOf("environment.state", "session.list", "nope"))
        assertEquals(listOf(null, "capability", "unknown-event"), statuses.map { it.refusal })
    }

    @Test
    fun `a published event reaches only subscribed instances of that environment in a batch`() = runBlocking {
        val api = api()
        api.subscribe(key, listOf("environment.state"))
        val other = ProgramKey("dev.example.q", 8)
        api.subscribe(other, listOf("environment.state"))
        api.publish(7, HostApiEvent.EnvironmentState, mapOf("state" to "stopped", "previous" to "running"))
        api.publish(7, HostApiEvent.SessionList, mapOf("change" to "opened"))
        withTimeout(2000) { while (delivered.isEmpty()) delay(5) }
        val (to, method, params) = delivered.single()
        assertEquals(key, to)
        assertEquals("event/notify", method)
        assertEquals("environment.state", params.getString("event"))
        assertEquals("stopped", params.getJSONObject("data").getString("state"))
    }

    @Test
    fun `a stopped instance loses its subscriptions`() = runBlocking {
        val api = api()
        api.subscribe(key, listOf("environment.state"))
        api.instanceStopped(key)
        api.publish(7, HostApiEvent.EnvironmentState, mapOf("state" to "stopped"))
        delay(100)
        assertTrue(delivered.isEmpty())
    }

    @Test
    fun `log writes are notifications and never answer`() {
        val api = api()
        api.onNotification(key, "log/write", JSONObject().put("level", "info").put("message", "hi"))
        api.onNotification(key, "log/write", JSONObject().put("level", "nope").put("message", "hi"))
        assertTrue(delivered.isEmpty())
    }
}
