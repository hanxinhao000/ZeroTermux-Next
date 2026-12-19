package dev.zerotermux.plugins.host.data

import dev.zerotermux.plugins.deps.PluginCallDenyReason
import dev.zerotermux.plugins.host.HostApiCapability
import dev.zerotermux.plugins.host.HostApiCodes
import dev.zerotermux.plugins.host.HostApiEnvironments
import dev.zerotermux.plugins.host.HostApiError
import dev.zerotermux.plugins.host.HostApiEvent
import dev.zerotermux.plugins.host.HostApiEventQueue
import dev.zerotermux.plugins.host.HostApiLogLevel
import dev.zerotermux.plugins.host.HostApiMethods
import dev.zerotermux.plugins.host.HostApiSessions
import dev.zerotermux.plugins.host.HostCallException
import dev.zerotermux.plugins.host.HostClipboard
import dev.zerotermux.plugins.host.HostEnvironmentInfo
import dev.zerotermux.plugins.host.HostNotifier
import dev.zerotermux.plugins.host.HostSessionInfo
import dev.zerotermux.plugins.host.HostVibrator
import dev.zerotermux.plugins.host.PickedFile
import dev.zerotermux.plugins.host.PluginHostUi
import dev.zerotermux.plugins.host.pluginCallDeniedError
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class HostApiHandlerTest {
    @get:Rule
    val folder = TemporaryFolder()

    private lateinit var dataDir: File
    private lateinit var store: PluginStateStore
    private val posted = mutableListOf<String>()
    private val vibrations = mutableListOf<Long>()
    private val logs = mutableListOf<Triple<HostApiLogLevel, String, Int>>()
    private var now = 0L
    private var foreground = true
    private val queue = HostApiEventQueue(capacity = 2)
    private val updates = mutableListOf<Pair<String, Map<String, Any?>>>()

    private val env = HostEnvironmentInfo(7, "Debian", "debian", emptyList(), "13", "proot", true, "running")
    private val session = HostSessionInfo(3, 1, 7, null, "person", 1000, false)

    @Before
    fun setUp() {
        dataDir = folder.newFolder("data")
        store = PluginStateStore(folder.newFolder("state"))
    }

    private fun handler(
        vararg caps: HostApiCapability,
        secretNames: Set<String> = setOf("token"),
        secret: String? = "s3cret",
    ): HostApiHandler {
        val ui = object : PluginHostUi {
            override val foreground get() = this@HostApiHandlerTest.foreground
            override suspend fun shareText(text: String, title: String?) {}
            override suspend fun shareFile(file: File, title: String?) {}
            override suspend fun open(uri: String) = true
            override suspend fun pickFile(destDir: File): PickedFile? = null
            override suspend fun saveFile(file: File, suggestedName: String?, mimeType: String?) = true
        }
        return HostApiHandler(
            HostApiContext(
                pluginId = "dev.example.p",
                capabilities = caps.toSet(),
                secretNames = secretNames,
                environmentId = 7,
                guestDataDir = "/data/p",
                dataDir = dataDir,
                environments = object : HostApiEnvironments {
                    override fun current() = env
                    override fun list() = listOf(env)
                },
                sessions = object : HostApiSessions {
                    override fun get(id: Long) = session.takeIf { it.id == id }
                    override fun list() = listOf(session)
                },
                notifier = object : HostNotifier {
                    override fun notify(title: String, body: String, tag: String): String {
                        posted += tag
                        return tag
                    }
                },
                clipboard = object : HostClipboard {
                    var text: String? = null
                    override fun get() = text
                    override fun set(text: String) { this.text = text }
                },
                vibrator = object : HostVibrator {
                    override fun vibrate(ms: Long) { vibrations += ms }
                },
                ui = ui,
                secrets = { secret },
                storage = store,
                calls = { plugin, op, _ ->
                    if (plugin == "x") throw pluginCallDeniedError(PluginCallDenyReason.NotDeclared)
                    "$plugin:$op"
                },
                views = { view, fields ->
                    if (view != "v1") throw HostApiError.notFound("view")
                    updates += view to fields
                },
                events = queue,
                log = { level, message, _, dropped -> logs += Triple(level, message, dropped) },
                clockMs = { now },
            ),
        )
    }

    private fun call(h: HostApiHandler, method: String, params: Map<String, Any?> = emptyMap()): Any? =
        runBlocking { h.handle(method, params) }

    private fun fails(code: Int, h: HostApiHandler, method: String, params: Map<String, Any?> = emptyMap()): HostApiError {
        try {
            call(h, method, params)
        } catch (e: HostApiError) {
            assertEquals(code, e.code)
            return e
        }
        fail("expected $code for $method")
        throw AssertionError()
    }

    @Test
    fun everyCapabilityMethodIsRefusedWithoutItsCapability() {
        val none = handler()
        val methods = listOf(
            "environment/get", "environment/list", "session/get", "session/list", "phone/notify",
            "phone/readClipboard", "phone/writeClipboard", "phone/share", "phone/open", "phone/pickFile",
            "phone/saveFile", "phone/vibrate", "secret/get", "storage/get", "storage/set",
            "storage/delete", "storage/list", "plugin/call",
        )
        for (m in methods) {
            val e = fails(HostApiCodes.CAPABILITY_NOT_GRANTED, none, m)
            assertEquals(HostApiMethods.capabilityOf(m)!!.wireName, e.data["capability"])
        }
        assertTrue(posted.isEmpty() && vibrations.isEmpty())
    }

    @Test
    fun oneCapabilityDoesNotOpenAnother() {
        fails(HostApiCodes.CAPABILITY_NOT_GRANTED, handler(HostApiCapability.Clipboard), "phone/share")
        fails(HostApiCodes.CAPABILITY_NOT_GRANTED, handler(HostApiCapability.Storage), "secret/get")
    }

    @Test
    fun unknownMethodAndUnknownMembers() {
        val h = handler(HostApiCapability.Vibrate)
        fails(HostApiCodes.METHOD_NOT_FOUND, h, "call")
        fails(HostApiCodes.INVALID_PARAMS, h, "phone/vibrate", mapOf("ms" to 5, "x" to 1))
    }

    @Test
    fun environmentAndSessionQueries() {
        val h = handler(HostApiCapability.ReadEnvironments, HostApiCapability.ReadSessions)
        val e = call(h, "environment/get") as Map<*, *>
        assertEquals(7L, e["id"])
        assertEquals("13", (e["os"] as Map<*, *>)["versionId"])
        assertEquals(1, ((call(h, "environment/list") as Map<*, *>)["environments"] as List<*>).size)
        assertEquals(3L, (call(h, "session/get", mapOf("session" to 3)) as Map<*, *>)["id"])
        fails(HostApiCodes.NOT_FOUND, h, "session/get", mapOf("session" to 9))
        fails(HostApiCodes.INVALID_PARAMS, h, "session/get", mapOf("session" to "3"))
    }

    @Test
    fun uiUpdateNeedsModifyEnvironmentOnlyForEnvironmentField() {
        val h = handler()
        call(h, "ui/update", mapOf("view" to "v1", "values" to mapOf("a" to 1)))
        assertEquals(1, updates.size)
        fails(HostApiCodes.CAPABILITY_NOT_GRANTED, h, "ui/update", mapOf("view" to "v1", "environment" to mapOf<String, Any?>()))
        assertEquals(1, updates.size)
        fails(HostApiCodes.NOT_FOUND, h, "ui/update", mapOf("view" to "gone"))
        call(handler(HostApiCapability.ModifyEnvironment), "ui/update", mapOf("view" to "v1", "environment" to mapOf<String, Any?>()))
        assertEquals(2, updates.size)
    }

    @Test
    fun phoneAbilities() {
        val h = handler(
            HostApiCapability.Notify, HostApiCapability.Clipboard, HostApiCapability.Vibrate,
            HostApiCapability.Share, HostApiCapability.Open, HostApiCapability.PickFile, HostApiCapability.SaveFile,
        )
        assertEquals("dev.example.p:n1", (call(h, "phone/notify", mapOf("title" to "t", "body" to "b", "id" to "n1")) as Map<*, *>)["id"])
        call(h, "phone/writeClipboard", mapOf("text" to "hi"))
        assertEquals("hi", (call(h, "phone/readClipboard") as Map<*, *>)["text"])
        call(h, "phone/vibrate", mapOf("ms" to 50))
        assertEquals(listOf(50L), vibrations)
        fails(HostApiCodes.INVALID_PARAMS, h, "phone/vibrate", mapOf("ms" to 60001))
        fails(HostApiCodes.DENIED, h, "phone/open", mapOf("uri" to "file:///etc/passwd"))
        assertEquals(true, (call(h, "phone/open", mapOf("uri" to "https://example.com")) as Map<*, *>)["opened"])
        assertEquals(true, (call(h, "phone/pickFile") as Map<*, *>)["cancelled"])
        fails(HostApiCodes.INVALID_PARAMS, h, "phone/share", mapOf("text" to "a", "path" to "/data/p/f"))
        fails(HostApiCodes.NOT_FOUND, h, "phone/share", mapOf("path" to "/data/p/missing"))
        fails(HostApiCodes.NOT_FOUND, h, "phone/saveFile", mapOf("path" to "/data/p/../x"))
        File(dataDir, "f.txt").writeText("x")
        assertEquals(true, (call(h, "phone/saveFile", mapOf("path" to "/data/p/f.txt")) as Map<*, *>)["saved"])
        foreground = false
        assertEquals("foreground", fails(HostApiCodes.NOT_AVAILABLE, h, "phone/share", mapOf("text" to "a")).data["reason"])
        fails(HostApiCodes.NOT_AVAILABLE, h, "phone/pickFile")
    }

    @Test
    fun hostCallFailureReasonsBecomeNotAvailable() {
        val h = HostApiHandler(
            HostApiContext(
                "dev.example.p", setOf(HostApiCapability.Vibrate), emptySet(), 1, "/d", dataDir,
                vibrator = object : HostVibrator {
                    override fun vibrate(ms: Long) = throw HostCallException("no vibrator", "unsupported")
                },
            ),
        )
        assertEquals("unsupported", fails(HostApiCodes.NOT_AVAILABLE, h, "phone/vibrate", mapOf("ms" to 5)).data["reason"])
    }

    @Test
    fun secrets() {
        val h = handler(HostApiCapability.Secrets)
        assertEquals("s3cret", (call(h, "secret/get", mapOf("name" to "token")) as Map<*, *>)["value"])
        fails(HostApiCodes.NOT_FOUND, h, "secret/get", mapOf("name" to "other"))
        fails(HostApiCodes.NOT_FOUND, handler(HostApiCapability.Secrets, secret = null), "secret/get", mapOf("name" to "token"))
    }

    @Test
    fun storageRoundTripScopesAndLimits() {
        val h = handler(HostApiCapability.Storage)
        assertEquals(false, (call(h, "storage/get", mapOf("key" to "a")) as Map<*, *>)["exists"])
        call(h, "storage/set", mapOf("key" to "b", "value" to mapOf("n" to listOf(1, 2))))
        call(h, "storage/set", mapOf("key" to "a", "value" to "x"))
        call(h, "storage/set", mapOf("key" to "a", "value" to "y", "scope" to "environment"))
        assertEquals("x", (call(h, "storage/get", mapOf("key" to "a")) as Map<*, *>)["value"])
        assertEquals("y", (call(h, "storage/get", mapOf("key" to "a", "scope" to "environment")) as Map<*, *>)["value"])
        assertEquals(mapOf("n" to listOf(1, 2)), (call(h, "storage/get", mapOf("key" to "b")) as Map<*, *>)["value"])
        assertEquals(listOf("a", "b"), (call(h, "storage/list") as Map<*, *>)["keys"])
        assertEquals(listOf("b"), (call(h, "storage/list", mapOf("prefix" to "b")) as Map<*, *>)["keys"])
        assertEquals(true, (call(h, "storage/delete", mapOf("key" to "a")) as Map<*, *>)["deleted"])
        assertEquals(false, (call(h, "storage/delete", mapOf("key" to "a")) as Map<*, *>)["deleted"])
        fails(HostApiCodes.INVALID_PARAMS, h, "storage/get", mapOf("key" to "bad key"))
        fails(HostApiCodes.INVALID_PARAMS, h, "storage/get", mapOf("key" to "a", "scope" to "x"))
        fails(HostApiCodes.TOO_LARGE, h, "storage/set", mapOf("key" to "big", "value" to "x".repeat(70_000)))
        store.deleteEnvironment(7)
        assertFalse((store.get("dev.example.p", 7, "a")).exists)
        assertTrue(store.get("dev.example.p", null, "b").exists)
        store.deletePlugin("dev.example.p")
        assertFalse(store.get("dev.example.p", null, "b").exists)
    }

    @Test
    fun storageTotalLimitAcrossValues() {
        val h = handler(HostApiCapability.Storage)
        val chunk = "x".repeat(60_000)
        var failed = false
        for (i in 0 until 20) {
            try {
                call(h, "storage/set", mapOf("key" to "k$i", "value" to chunk))
            } catch (e: HostApiError) {
                assertEquals(HostApiCodes.TOO_LARGE, e.code)
                failed = true
                break
            }
        }
        assertTrue(failed)
        // A refused write leaves the earlier ones readable.
        assertTrue(store.get("dev.example.p", null, "k0").exists)
    }

    @Test
    fun pluginCall() {
        val h = handler(HostApiCapability.PluginCalls)
        assertEquals("p:op", (call(h, "plugin/call", mapOf("plugin" to "p", "operation" to "op")) as Map<*, *>)["result"])
        assertEquals("not-declared", fails(HostApiCodes.DENIED, h, "plugin/call", mapOf("plugin" to "x", "operation" to "op")).data["reason"])
        fails(HostApiCodes.INVALID_PARAMS, h, "plugin/call", mapOf("plugin" to "p", "operation" to "op", "args" to "s"))
    }

    @Test
    fun eventSubscriptionAndQueue() {
        val h = handler(HostApiCapability.ReadEnvironments)
        val r = call(h, "event/subscribe", mapOf("events" to listOf("environment.state", "session.list", "nope"))) as Map<*, *>
        assertEquals(listOf("environment.state"), r["subscribed"])
        assertEquals(
            listOf("capability", "unknown-event"),
            (r["refused"] as List<*>).map { (it as Map<*, *>)["reason"] },
        )
        queue.publish(HostApiEvent.SessionList, mapOf("x" to 1))
        assertTrue(queue.drain().isEmpty())
        for (i in 1..3) queue.publish(HostApiEvent.EnvironmentState, mapOf("state" to "s$i"))
        val out = queue.drain()
        assertEquals(listOf("event/dropped", "event/notify", "event/notify"), out.map { it.method })
        assertEquals(1, out[0].params["count"])
        assertEquals(mapOf("state" to "s2"), (out[1].params["data"]))
        queue.publish(HostApiEvent.EnvironmentState, mapOf("state" to "s4"))
        call(h, "event/unsubscribe", mapOf("events" to listOf("environment.state")))
        assertTrue(queue.drain().isEmpty())
    }

    @Test
    fun logWriteRateLimitAndSizes() {
        val h = handler()
        for (i in 1..52) call(h, "log/write", mapOf("level" to "info", "message" to "m$i"))
        assertEquals(50, logs.size)
        now = 1000
        call(h, "log/write", mapOf("level" to "warn", "message" to "again"))
        assertEquals(Triple(HostApiLogLevel.Warn, "again", 2), logs.last())
        fails(HostApiCodes.INVALID_PARAMS, h, "log/write", mapOf("level" to "trace", "message" to "x"))
        fails(HostApiCodes.INVALID_PARAMS, h, "log/write", mapOf("level" to "info", "message" to "x".repeat(4097)))
        fails(HostApiCodes.INVALID_PARAMS, h, "log/write", mapOf("level" to "info", "message" to "x", "data" to "y".repeat(5000)))
    }
}
