package dev.zerotermux.plugins.data.program

import dev.zerotermux.plugins.ProgramKey
import dev.zerotermux.plugins.data.rpc.RpcReply
import dev.zerotermux.plugins.region.RegionBehavior
import dev.zerotermux.plugins.region.RegionId
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProgramSurfacesTest {
    private val key = ProgramKey("dev.example.p", 7)
    private val status = RegionId("terminal.status", 1)
    private val details = RegionId("environment.details", 1)
    private val menu = RegionId("terminal.menu", 1)
    private val modify = setOf(RegionBehavior.ModifyResult)
    private var declaredRegions = mapOf(status to modify, details to modify, menu to modify)

    private val surfaces = ProgramSurfaces(
        declared = { _, region -> declaredRegions[region] },
        references = { SurfaceReferences(pages = setOf("counter"), actions = setOf("reset")) },
        sessionEnvironment = { id -> if (id == 3L) 7L else if (id == 4L) 9L else null },
    )

    private fun push(region: String, value: JSONObject, scope: JSONObject? = null): RpcReply =
        surfaces.update(key, JSONObject().put("region", region).put("value", value).apply { scope?.let { put("scope", it) } })

    private fun lines(vararg texts: String) = JSONObject().put(
        "lines", JSONArray().apply { texts.forEach { put(JSONObject().put("text", it)) } },
    )

    private fun errorCode(reply: RpcReply) = (reply as RpcReply.Err).error.code

    private fun problems(reply: RpcReply): List<String> {
        val array = (reply as RpcReply.Err).error.data!!.getJSONArray("problems")
        return (0 until array.length()).map { array.getJSONObject(it).getString("path") + ":" + array.getJSONObject(it).getString("problem") }
    }

    @Test
    fun `a value that keeps the contract is stored for the plugin and environment`() {
        assertTrue(push("terminal.status@1", lines("one", "two")) is RpcReply.Ok)
        val stored = surfaces.values.value.getValue(SurfaceKey(key.pluginId, 7, status, null))
        assertEquals(2, stored.getJSONArray("lines").length())
    }

    @Test
    fun `a new value replaces the old one and an empty value takes it back`() {
        push("terminal.status@1", lines("one"))
        push("terminal.status@1", lines("two"))
        assertEquals("two", surfaces.values.value.values.single().getJSONArray("lines").getJSONObject(0).getString("text"))
        assertTrue(push("terminal.status@1", JSONObject()) is RpcReply.Ok)
        assertTrue(surfaces.values.value.isEmpty())
    }

    @Test
    fun `a region the plugin did not declare or may not modify is refused with -32002`() {
        assertEquals(-32002, errorCode(push("terminal.keys@1", JSONObject().put("additions", JSONArray()))))
        declaredRegions = mapOf(status to setOf(RegionBehavior.Observe))
        assertEquals(-32002, errorCode(push("terminal.status@1", lines("x"))))
        // A flow region is not a surface even when declared.
        declaredRegions = mapOf(RegionId("session.open", 1) to modify)
        assertEquals(-32002, errorCode(push("session.open@1", lines("x"))))
    }

    @Test
    fun `contract violations name every problem and keep the old value`() {
        push("terminal.status@1", lines("kept"))
        val bad = JSONObject().put("lines", JSONArray().put(JSONObject().put("text", 5))).put("extra", 1)
        val reply = push("terminal.status@1", bad)
        assertEquals(-32602, errorCode(reply))
        assertEquals(setOf("result.extra:unknown-field", "result.lines.0.text:wrong-type"), problems(reply).toSet())
        assertEquals("kept", surfaces.values.value.values.single().getJSONArray("lines").getJSONObject(0).getString("text"))
    }

    @Test
    fun `an item inside a list may not omit its required members`() {
        val reply = push("terminal.status@1", JSONObject().put("lines", JSONArray().put(JSONObject())))
        assertEquals(listOf("result.lines.0.text:missing"), problems(reply))
    }

    @Test
    fun `pushed items run nothing and point only at the plugin's own contributions`() {
        val item = { extra: JSONObject.() -> Unit ->
            JSONObject().put(
                "entries",
                JSONArray().put(JSONObject().put("id", "a").put("title", JSONObject().put("en", "A")).put("kind", "action").apply(extra)),
            )
        }
        assertEquals(listOf("result.entries.0.run:not-allowed"), problems(push("terminal.menu@1", item { put("run", "session") })))
        assertEquals(listOf("result.entries.0.opens:unknown-contribution"), problems(push("terminal.menu@1", item { put("opens", "nope") })))
        assertTrue(push("terminal.menu@1", item { put("opens", "counter") }) is RpcReply.Ok)
        val withAction = lines("x").also { it.getJSONArray("lines").getJSONObject(0).put("action", "reset") }
        assertTrue(push("terminal.status@1", withAction) is RpcReply.Ok)
        withAction.getJSONArray("lines").getJSONObject(0).put("action", "missing")
        assertEquals(listOf("result.lines.0.action:unknown-contribution"), problems(push("terminal.status@1", withAction)))
    }

    @Test
    fun `a session scope needs a region with sessions and a session of the environment`() {
        assertTrue(push("terminal.status@1", lines("s"), JSONObject().put("session", 3)) is RpcReply.Ok)
        assertNotNull(surfaces.values.value[SurfaceKey(key.pluginId, 7, status, 3)])
        assertEquals(-32004, errorCode(push("terminal.status@1", lines("s"), JSONObject().put("session", 4))))
        assertEquals(-32004, errorCode(push("terminal.status@1", lines("s"), JSONObject().put("session", 99))))
        val rows = JSONObject().put("rows", JSONArray())
        assertEquals(-32602, errorCode(push("environment.details@1", rows, JSONObject().put("session", 3))))
    }

    @Test
    fun `size and item limits and unknown members are refused`() {
        val huge = JSONObject().put("lines", JSONArray().put(JSONObject().put("text", "x".repeat(70 * 1024))))
        assertEquals(-32007, errorCode(push("terminal.status@1", huge)))
        val many = JSONObject().put("lines", JSONArray().apply { repeat(33) { put(JSONObject().put("text", "t")) } })
        assertEquals(listOf("result.lines:too-many-items"), problems(push("terminal.status@1", many)))
        val unknown = surfaces.update(key, JSONObject().put("region", "terminal.status@1").put("value", lines("x")).put("oops", 1))
        assertEquals(listOf("oops:unknown-field"), problems(unknown))
    }

    @Test
    fun `values go with their plugin environment or session`() {
        push("terminal.status@1", lines("env"))
        push("terminal.status@1", lines("sess"), JSONObject().put("session", 3))
        surfaces.clearSession(3)
        assertEquals(1, surfaces.values.value.size)
        surfaces.clearEnvironment(9)
        assertEquals(1, surfaces.values.value.size)
        surfaces.clearInstance(key)
        assertTrue(surfaces.values.value.isEmpty())
        push("terminal.status@1", lines("env"))
        surfaces.clearPlugin(key.pluginId)
        assertNull(surfaces.values.value.values.firstOrNull())
    }
}
