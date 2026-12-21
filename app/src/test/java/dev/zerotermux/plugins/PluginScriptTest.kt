package dev.zerotermux.plugins

import dev.zerotermux.runtime.TEST_TERMUX_APP
import java.io.File
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import dev.zerotermux.environment.DirectoryBind
import dev.zerotermux.environment.Distribution
import dev.zerotermux.environment.EnvironmentStatus
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.OsReleaseInfo
import dev.zerotermux.environment.RuntimeKind
import dev.zerotermux.plugins.data.DecodedResponse
import dev.zerotermux.plugins.data.PluginScriptLaunch
import dev.zerotermux.plugins.data.PluginScriptProtocol
import dev.zerotermux.plugins.data.PluginScriptRunner
import dev.zerotermux.plugins.data.prootPluginLaunchSpec
import dev.zerotermux.runtime.LaunchSpec
import dev.zerotermux.runtime.RuntimePaths
import dev.zerotermux.runtime.data.ChrootNgLaunch
import dev.zerotermux.runtime.data.ProotLaunch
import dev.zerotermux.runtime.data.ZtLib
import dev.zerotermux.runtime.ZtRootHost
import dev.zerotermux.verify.HostSignals
import dev.zerotermux.verify.runTestProcess

class PluginScriptTest {

    @get:Rule
    val hostSignals = HostSignals()

    private val nld = "/data/app/~~abc==/dev.zerotermux-xyz==/lib/arm64"
    private val filesDir = "/data/user/0/dev.zerotermux/files"
    private val rootfs = "$filesDir/envs/debian/rootfs"

    private fun paths() = RuntimePaths(
        nativeLibraryDir = nld,
        filesDir = filesDir,
        prootTempDir = "$filesDir/tmp",
        chrootNgTempDir = "$filesDir/cng-tmp",
        suPath = "/system/bin/su",
        environment = mapOf("PATH" to "/system/bin:/system/xbin"),
        termuxApp = TEST_TERMUX_APP,
    )

    private fun plugin() = PluginScriptLaunch.PluginFiles(
        id = "dev.example.mirror",
        dir = "$filesDir/plugins/dev.example.mirror/1.0.0",
        dataDir = "$filesDir/plugin-data/dev.example.mirror",
    )

    private fun request(
        kind: PluginKind = PluginKind.Info,
        environment: PluginEnvironmentInfo = PluginEnvironmentInfo(
            id = 7,
            os = OsReleaseInfo("debian", listOf("debian"), "13"),
            runtime = RuntimeKind.PRoot,
            root = true,
        ),
        locale: String = "en-US",
        values: Map<String, Any?> = emptyMap(),
        terminal: PluginTerminalContext? = null,
        session: PluginSessionContext? = null,
    ) = PluginRequest(
        kind = kind,
        locale = locale,
        environment = environment,
        values = values,
        terminal = terminal,
        session = session,
    )

    private fun requestJson(kind: PluginKind = PluginKind.Info): String =
        PluginScriptProtocol.encodeRequest(request(kind = kind))

    /** A decoder that already saw [lines], the way the runner feeds it. */
    private fun fedDecoder(vararg lines: String): PluginScriptProtocol.StreamDecoder {
        val decoder = PluginScriptProtocol.StreamDecoder()
        lines.forEach { decoder.feed(it) }
        return decoder
    }

    /** The "spec" argument of every -b option, in order. */
    private fun bindSpecs(args: List<String>): List<String> =
        args.windowed(2).filter { it[0] == "-b" }.map { it[1] }

    private fun envPairSpecs(args: List<String>): List<String> =
        args.windowed(2).filter { it[0] == "-E" }.map { it[1] }

    // region encode (protocol 2 request)

    @Test
    fun encodeRequestWritesTheProtocolEnvelope() {
        val json = JSONObject(
            PluginScriptProtocol.encodeRequest(
                PluginRequest(
                    kind = PluginKind.PanelSubmit,
                    locale = "fr-CA",
                    environment = PluginEnvironmentInfo(
                        id = 7,
                        os = OsReleaseInfo("ubuntu", listOf("debian"), "24.04"),
                        runtime = RuntimeKind.ChrootNg,
                        root = false,
                    ),
                    values = mapOf(
                        "mirror" to " tuna",
                        "retries" to 2,
                        "force" to true,
                        "nested" to mapOf("a" to listOf(1, 2)),
                        "nothing" to null,
                        "has-dash" to "skipped",
                    ),
                ),
            ),
        )
        assertEquals(PluginScriptProtocol.PROTOCOL_VERSION, json.getInt("protocol"))
        assertEquals(2, json.getInt("protocol"))
        assertEquals("panel.submit", json.getString("kind"))
        assertEquals("fr-CA", json.getString("locale"))
        val environment = json.getJSONObject("environment")
        assertEquals(7L, environment.getLong("id"))
        val os = environment.getJSONObject("os")
        assertEquals("ubuntu", os.getString("id"))
        assertEquals(listOf("debian"), (0 until os.getJSONArray("idLike").length())
            .map { os.getJSONArray("idLike").getString(it) })
        assertEquals("24.04", os.getString("versionId"))
        assertEquals("chroot-ng", environment.getString("runtime"))
        assertFalse(environment.getBoolean("root"))

        val values = json.getJSONObject("values")
        assertEquals(" tuna", values.getString("mirror"))
        assertEquals(2, values.getInt("retries"))
        assertTrue(values.getBoolean("force"))
        assertEquals(1, values.getJSONObject("nested").getJSONArray("a").getInt(0))
        assertEquals(2, values.getJSONObject("nested").getJSONArray("a").getInt(1))
        assertTrue(values.isNull("nothing"))
        assertEquals("skipped", values.getString("has-dash"))
    }

    @Test
    fun encodeRequestWritesNullOsVersionAndEveryRuntimeName() {
        val json = JSONObject(
            PluginScriptProtocol.encodeRequest(
                request(
                    environment = PluginEnvironmentInfo(
                        id = 1,
                        os = OsReleaseInfo("alpine"),
                        runtime = RuntimeKind.Chroot,
                        root = true,
                    ),
                ),
            ),
        )
        val os = json.getJSONObject("environment").getJSONObject("os")
        assertTrue(os.isNull("versionId"))
        assertEquals(0, os.getJSONArray("idLike").length())

        val names = mapOf(
            RuntimeKind.PRoot to "proot",
            RuntimeKind.Chroot to "chroot",
            RuntimeKind.ChrootNg to "chroot-ng",
            RuntimeKind.Termux to "termux",
            RuntimeKind.Plugin to "plugin",
        )
        for ((runtime, wire) in names) {
            val env = json.getJSONObject("environment").put("runtime", runtime.scriptWireName)
            assertEquals(wire, env.getString("runtime"))
        }
    }

    @Test
    fun environmentVariablesMirrorTheRequest() {
        val variables = PluginScriptProtocol.environmentVariables(
            request(
                kind = PluginKind.Action,
                values = mapOf(
                    "mirror" to "tuna",
                    "retries" to 2,
                    "force" to true,
                    "nested" to mapOf("a" to 1),
                    "bad key" to "x",
                ),
            ),
        )
        assertEquals(
            mapOf(
                "ZT_PROTOCOL" to "2",
                "ZT_KIND" to "action",
                "ZT_LOCALE" to "en-US",
                "ZT_ENV_ID" to "7",
                "ZT_OS_ID" to "debian",
                "ZT_OS_ID_LIKE" to "debian",
                "ZT_OS_VERSION_ID" to "13",
                "ZT_RUNTIME" to "proot",
                "ZT_ROOT" to "1",
                "ZT_TERMINAL_FONT_SIZE" to "",
                "ZT_TERMINAL_CURSOR_BLINK" to "",
                "ZT_TERMINAL_SCROLLBACK_LINES" to "",
                "ZT_TERMINAL_BELL_VIBRATE" to "",
                "ZT_SESSION" to "0",
                "ZT_SESSION_TITLE" to "",
                "ZT_SESSION_ENV_ID" to "",
                "ZT_VALUE_mirror" to "tuna",
                "ZT_VALUE_retries" to "2",
                "ZT_VALUE_force" to "true",
            ),
            variables,
        )
    }

    @Test
    fun environmentVariablesMarkMissingOsFactsEmpty() {
        val variables = PluginScriptProtocol.environmentVariables(
            request(
                environment = PluginEnvironmentInfo(
                    id = 3,
                    os = OsReleaseInfo.EMPTY,
                    runtime = RuntimeKind.Termux,
                    root = false,
                ),
            ),
        )
        assertEquals("", variables["ZT_OS_ID"])
        assertEquals("", variables["ZT_OS_ID_LIKE"])
        assertEquals("", variables["ZT_OS_VERSION_ID"])
        assertEquals("termux", variables["ZT_RUNTIME"])
        assertEquals("0", variables["ZT_ROOT"])
    }

    @Test
    fun encodeRequestWritesEmptyValuesAndEveryKindName() {
        for (kind in PluginKind.entries) {
            val json = JSONObject(PluginScriptProtocol.encodeRequest(request(kind = kind)))
            assertEquals(kind.wireName, json.getString("kind"))
            assertEquals(0, json.getJSONObject("values").length())
            assertEquals(7L, json.getJSONObject("environment").getLong("id"))
            val variables = PluginScriptProtocol.environmentVariables(request(kind = kind))
            assertEquals("1", variables["ZT_ROOT"])
            assertEquals("proot", variables["ZT_RUNTIME"])
            assertEquals("7", variables["ZT_ENV_ID"])
        }
        assertEquals(
            setOf(
                "action", "panel.load", "panel.submit", "info",
                "runtime.create", "runtime.start", "runtime.stop", "runtime.status", "task.run",
                "service.start", "service.stop",
                "ui.load", "ui.event", "data.load", "mcp.call",
                "hook.environment.created", "hook.environment.beforeStart",
                "hook.environment.started", "hook.environment.beforeStop",
                "hook.session.opened", "terminalStatus", "call",
            ),
            PluginKind.entries.map { it.wireName }.toSet(),
        )
    }

    @Test
    fun encodeRequestWritesTerminalAndSessionContext() {
        val terminal = PluginTerminalContext(
            colorScheme = PluginTerminalColors(
                foreground = 0xFFEEEEEE.toInt(),
                background = 0xFF101418.toInt(),
                cursor = 0x8000FF00.toInt(),
                ansi = List(16) { 0xFF000000.toInt() or it },
            ),
            extraKeys = listOf(listOf("ESC", "TAB", "CTRL+c"), listOf("ALT+x", "ENTER")),
            fontSize = 15,
        )
        val session = PluginSessionContext(title = "ssh 主机", environmentId = 7)
        val json = JSONObject(
            PluginScriptProtocol.encodeRequest(request(terminal = terminal, session = session)),
        )

        val t = json.getJSONObject("terminal")
        val scheme = t.getJSONObject("colorScheme")
        // Opaque colors lose their alpha like the data files; translucent ones keep it.
        assertEquals("#EEEEEE", scheme.getString("foreground"))
        assertEquals("#101418", scheme.getString("background"))
        assertEquals("#8000FF00", scheme.getString("cursor"))
        val ansi = scheme.getJSONArray("ansi")
        assertEquals(16, ansi.length())
        assertEquals("#000000", ansi.getString(0))
        assertEquals("#00000F", ansi.getString(15))
        val keys = t.getJSONArray("extraKeys")
        assertEquals(2, keys.length())
        assertEquals("ESC", keys.getJSONArray(0).getString(0))
        assertEquals("CTRL+c", keys.getJSONArray(0).getString(2))
        assertEquals("ALT+x", keys.getJSONArray(1).getString(0))
        assertEquals(15, t.getInt("fontSize"))

        val s = json.getJSONObject("session")
        assertEquals("ssh 主机", s.getString("title"))
        assertEquals(7L, s.getLong("environmentId"))
    }

    @Test
    fun encodeRequestWritesNullContextAndNullSessionTitle() {
        // No context at all: both members are JSON null, not absent.
        val bare = JSONObject(PluginScriptProtocol.encodeRequest(request()))
        assertTrue(bare.isNull("terminal"))
        assertTrue(bare.isNull("session"))

        // A session without a title keeps the member as null inside the object.
        val json = JSONObject(
            PluginScriptProtocol.encodeRequest(
                request(session = PluginSessionContext(title = null, environmentId = 3)),
            ),
        )
        val session = json.getJSONObject("session")
        assertTrue(session.isNull("title"))
        assertEquals(3L, session.getLong("environmentId"))
    }

    @Test
    fun environmentVariablesCarryTheContextScalars() {
        val variables = PluginScriptProtocol.environmentVariables(
            request(
                terminal = PluginTerminalContext(
                    colorScheme = PluginTerminalColors(0, 0, null, List(16) { 0 }),
                    extraKeys = emptyList(),
                    fontSize = 17,
                ),
                session = PluginSessionContext(title = "主会话", environmentId = 9),
            ),
        )
        assertEquals("17", variables["ZT_TERMINAL_FONT_SIZE"])
        assertEquals("1", variables["ZT_SESSION"])
        assertEquals("主会话", variables["ZT_SESSION_TITLE"])
        assertEquals("9", variables["ZT_SESSION_ENV_ID"])
    }

    // endregion

    // region decodeResponse

    @Test
    fun decodeResponseReadsPayloadFields() {
        val decoded = PluginScriptProtocol.decodeResponse(
            """{"ok":true,"text":"hi","values":{"a":1,"b":"x"},"items":[{"k":"v"},2,"s",null]}""",
        )
        val response = (decoded as DecodedResponse.Response).response
        assertTrue(response.ok)
        assertEquals("hi", response.text)
        assertEquals(1, response.values?.get("a"))
        assertEquals("x", response.values?.get("b"))
        assertEquals(4, response.items?.size)
        val first = response.items?.get(0) as Map<*, *>
        assertEquals("v", first["k"])
        assertEquals(2, response.items?.get(1))
        assertNull(response.items?.get(3))
    }

    @Test
    fun decodeResponseReadsErrorMessageAndNestedValues() {
        val decoded = PluginScriptProtocol.decodeResponse(
            """{"ok":false,"error":"no network","message":"done","values":{"m":{"port":8080,"tags":["a",null]}}}""",
        )
        val response = (decoded as DecodedResponse.Response).response
        assertFalse(response.ok)
        assertEquals("no network", response.error)
        assertEquals("done", response.message)
        val mirror = response.values?.get("m") as Map<*, *>
        assertEquals(8080, mirror["port"])
        assertEquals(listOf("a", null), mirror["tags"])
    }

    @Test
    fun decodeResponseToleratesWhitespaceAndUnknownFields() {
        val decoded = PluginScriptProtocol.decodeResponse(
            "  \n{\"ok\":true,\"surprise\":{\"x\":[1,{\"y\":2}]}}\n\t ",
        )
        val response = (decoded as DecodedResponse.Response).response
        assertTrue(response.ok)
        assertNull(response.values)
        assertNull(response.items)
    }

    @Test
    fun decodeResponseRejectsNonJson() {
        for (output in listOf("", "   \n  ", "garbage", "[1,2,3]", "\"text\"", "123")) {
            assertTrue("expected Invalid for <$output>", PluginScriptProtocol.decodeResponse(output) is DecodedResponse.Invalid)
        }
    }

    @Test
    fun decodeResponseRejectsTrailingContent() {
        // A script that prints the response and then more output must not be trusted.
        for (output in listOf(
            """{"ok":true}garbage""",
            """{"ok":true}{"ok":false}""",
            """{"ok":true} 123""",
        )) {
            assertTrue(
                "expected Invalid for <$output>",
                PluginScriptProtocol.decodeResponse(output) is DecodedResponse.Invalid,
            )
        }
    }

    @Test
    fun decodeResponseRejectsMissingOrNonBooleanOk() {
        for (output in listOf(
            """{"text":"hi"}""",
            """{"ok":"yes"}""",
            """{"ok":null}""",
            """{"ok":1}""",
        )) {
            assertTrue(
                "expected MissingOk for <$output>",
                PluginScriptProtocol.decodeResponse(output) is DecodedResponse.MissingOk,
            )
        }
    }

    @Test
    fun decodeResponseRejectsWrongFieldTypes() {
        for (output in listOf(
            """{"ok":true,"values":[1,2]}""",
            """{"ok":true,"items":"none"}""",
            """{"ok":true,"error":5}""",
            """{"ok":true,"text":{"a":1}}""",
            """{"ok":true,"message":["x"]}""",
        )) {
            val decoded = PluginScriptProtocol.decodeResponse(output)
            assertTrue("expected Invalid for <$output>", decoded is DecodedResponse.Invalid)
            assertNotNull((decoded as DecodedResponse.Invalid).detail)
        }
    }

    private val ansiJson = (0 until 16).joinToString(",") { "\"#1020${"%02X".format(it)}\"" }

    private fun schemeJson() =
        """{"foreground":"#EEEEEE","background":"#101418","cursor":"#00FF00","ansi":[$ansiJson]}"""

    @Test
    fun decodeResponseReadsApply() {
        val decoded = PluginScriptProtocol.decodeResponse(
            """{"ok":true,"apply":{"colorScheme":${schemeJson()},"extraKeys":{"rows":[["ESC","TAB"],["ALT+x"]]},"fontSize":15}}""",
        )
        val apply = (decoded as DecodedResponse.Response).response.apply!!
        val scheme = apply.colorScheme!!
        assertEquals(0xFFEEEEEE.toInt(), scheme.foreground)
        assertEquals(0xFF101418.toInt(), scheme.background)
        assertEquals(0xFF00FF00.toInt(), scheme.cursor)
        assertEquals(16, scheme.ansi.size)
        assertEquals(0xFF102000.toInt(), scheme.ansi[0])
        assertEquals(listOf(listOf("ESC", "TAB"), listOf("ALT+x")), apply.extraKeys)
        assertEquals(15, apply.fontSize)
    }

    @Test
    fun decodeResponseReadsApplyPartsAndBareKeyRows() {
        // A bare rows array is the extraKeys file format too; absent parts stay null.
        val decoded = PluginScriptProtocol.decodeResponse(
            """{"ok":true,"apply":{"extraKeys":[["CTRL+c"]],"fontSize":8}}""",
        )
        val apply = (decoded as DecodedResponse.Response).response.apply!!
        assertNull(apply.colorScheme)
        assertEquals(listOf(listOf("CTRL+c")), apply.extraKeys)
        assertEquals(8, apply.fontSize)
    }

    @Test
    fun decodeResponseRejectsMalformedApply() {
        for (output in listOf(
            // fontSize must be an integer inside the app's 8..28 range.
            """{"ok":true,"apply":{"fontSize":30}}""",
            """{"ok":true,"apply":{"fontSize":7}}""",
            """{"ok":true,"apply":{"fontSize":"15"}}""",
            """{"ok":true,"apply":{"fontSize":13.5}}""",
            // colorScheme must parse like a colorSchemes data file.
            """{"ok":true,"apply":{"colorScheme":{"foreground":"red"}}}""",
            """{"ok":true,"apply":{"colorScheme":{"foreground":"#EEEEEE","background":"#101418","ansi":["#000000"]}}}""",
            """{"ok":true,"apply":{"colorScheme":"#EEEEEE"}}""",
            // extraKeys must parse like an extraKeys data file.
            """{"ok":true,"apply":{"extraKeys":{"rows":[[1,2]]}}}""",
            """{"ok":true,"apply":{"extraKeys":"ESC TAB"}}""",
            """{"ok":true,"apply":[1,2]}""",
        )) {
            val decoded = PluginScriptProtocol.decodeResponse(output)
            assertTrue("expected Invalid for <$output>", decoded is DecodedResponse.Invalid)
        }
    }

    @Test
    fun decodeResponseTreatsEmptyApplyAsAbsent() {
        val decoded = PluginScriptProtocol.decodeResponse("""{"ok":true,"apply":{}}""")
        assertNull((decoded as DecodedResponse.Response).response.apply)
    }

    @Test
    fun decodeResponseReadsEnvironment() {
        val decoded = PluginScriptProtocol.decodeResponse(
            """{"ok":true,"environment":{"name":"我的 Debian","profile":"small","loginShell":"/bin/bash"}}""",
        )
        val change = (decoded as DecodedResponse.Response).response.environment!!
        assertEquals("我的 Debian", change.name)
        assertEquals("small", change.profile)
        assertNull(change.newProfile)
        assertEquals("/bin/bash", change.loginShell)

        val withProfile = PluginScriptProtocol.decodeResponse(
            """{"ok":true,"environment":{"newProfile":{"sharedStorage":false,"binds":[{"host":"/sdcard","guest":"/sdcard","readOnly":true}],"dns":["1.1.1.1","8.8.8.8"],"fakeRoot":false,"isolate":true,"memoryLimitMb":2048,"cpuLimitPercent":50,"hostname":"myhost","readOnlyRoot":true}}}""",
        )
        val spec = (withProfile as DecodedResponse.Response).response.environment!!.newProfile!!
        assertEquals(false, spec.sharedStorage)
        assertEquals(
            listOf(DirectoryBind("/sdcard", "/sdcard", readOnly = true)),
            spec.binds,
        )
        assertEquals(listOf("1.1.1.1", "8.8.8.8"), spec.dns)
        assertEquals(false, spec.fakeRoot)
        assertEquals(true, spec.isolate)
        assertEquals(2048, spec.memoryLimitMb)
        assertEquals(50, spec.cpuLimitPercent)
        assertEquals("myhost", spec.hostname)
        assertEquals(true, spec.readOnlyRoot)
        // toProfile fills the fields the spec left out with RuntimeProfile defaults.
        val profile = spec.toProfile("p1", RuntimeKind.PRoot, "Small")
        assertEquals("p1", profile.id)
        assertEquals("Small", profile.name)
        assertEquals(false, profile.sharedStorage)
        assertEquals(true, profile.readOnlyRoot)
    }

    @Test
    fun decodeResponseRejectsMalformedEnvironment() {
        for (output in listOf(
            // profile and newProfile never appear together.
            """{"ok":true,"environment":{"profile":"a","newProfile":{"isolate":true}}}""",
            """{"ok":true,"environment":"rename"}""",
            """{"ok":true,"environment":{"name":5}}""",
            // newProfile members must have their store types and ranges.
            """{"ok":true,"environment":{"newProfile":{"memoryLimitMb":0}}}""",
            """{"ok":true,"environment":{"newProfile":{"memoryLimitMb":"2048"}}}""",
            """{"ok":true,"environment":{"newProfile":{"cpuLimitPercent":101}}}""",
            """{"ok":true,"environment":{"newProfile":{"cpuLimitPercent":0}}}""",
            """{"ok":true,"environment":{"newProfile":{"binds":[{"host":"","guest":"/x"}]}}}""",
            """{"ok":true,"environment":{"newProfile":{"binds":[{"host":"/a","guest":"/b","readOnly":"yes"}]}}}""",
            """{"ok":true,"environment":{"newProfile":{"dns":["","8.8.8.8"]}}}""",
            """{"ok":true,"environment":{"newProfile":{"dns":"1.1.1.1"}}}""",
            """{"ok":true,"environment":{"newProfile":"isolate"}}""",
        )) {
            val decoded = PluginScriptProtocol.decodeResponse(output)
            assertTrue("expected Invalid for <$output>", decoded is DecodedResponse.Invalid)
        }
    }

    @Test
    fun decodeResponseTreatsEmptyEnvironmentAsAbsent() {
        val decoded = PluginScriptProtocol.decodeResponse("""{"ok":true,"environment":{}}""")
        assertNull((decoded as DecodedResponse.Response).response.environment)
    }

    @Test
    fun decodeResponseReadsUiEventItemsAndOptions() {
        // A ui.event answer carries the same fields a ui.load answer does: component
        // values, new list rows and new choice options keyed by component id.
        val decoded = PluginScriptProtocol.decodeResponse(
            """{"ok":true,"values":{"title":"Hi"},"items":[{"id":"tuna","title":"TUNA"}],"options":{"proto":[{"value":"https","label":"HTTPS"}]},"page":"main","close":false}""",
        )
        val response = (decoded as DecodedResponse.Response).response
        assertTrue(response.ok)
        assertEquals(mapOf("title" to "Hi"), response.values)
        assertEquals(
            listOf(mapOf("id" to "tuna", "title" to "TUNA")),
            response.items,
        )
        assertEquals(
            mapOf("proto" to listOf(mapOf("value" to "https", "label" to "HTTPS"))),
            response.options,
        )
        assertEquals("main", response.page)
        assertEquals(false, response.close)
    }

    @Test
    fun decodeResponseReadsUiPageContentDataAndChecked() {
        val decoded = PluginScriptProtocol.decodeResponse(
            """{"ok":true,"page":"stats","close":true,"content":{"rows":[1,2]},"data":["a"],"checked":false}""",
        )
        val response = (decoded as DecodedResponse.Response).response
        assertEquals("stats", response.page)
        assertEquals(true, response.close)
        assertEquals(mapOf("rows" to listOf(1, 2)), response.content)
        assertEquals(listOf("a"), response.data)
        assertEquals(false, response.checked)

        // content takes any JSON value — mcp.call results are not shape-checked.
        val text = PluginScriptProtocol.decodeResponse("""{"ok":true,"content":"tool text"}""")
        assertEquals("tool text", (text as DecodedResponse.Response).response.content)
    }

    @Test
    fun decodeResponseRejectsMalformedExtensionFields() {
        for (output in listOf(
            """{"ok":true,"page":5}""",
            """{"ok":true,"close":"yes"}""",
            """{"ok":true,"checked":"true"}""",
            // data is the generated file's content: an object or an array only.
            """{"ok":true,"data":"text"}""",
            """{"ok":true,"data":42}""",
        )) {
            val decoded = PluginScriptProtocol.decodeResponse(output)
            assertTrue("expected Invalid for <$output>", decoded is DecodedResponse.Invalid)
        }
    }

    // endregion

    // region timeouts and failure messages

    @Test
    fun defaultTimeoutsFollowTheProtocol() {
        assertEquals(10_000L, PluginScriptProtocol.defaultTimeoutMs(PluginKind.Info))
        assertEquals(30_000L, PluginScriptProtocol.defaultTimeoutMs(PluginKind.PanelLoad))
        assertEquals(30_000L, PluginScriptProtocol.defaultTimeoutMs(PluginKind.UiLoad))
        assertEquals(30_000L, PluginScriptProtocol.defaultTimeoutMs(PluginKind.DataLoad))
        // User-triggered contributions run in the background registry or a session: no cap.
        for (kind in listOf(
            PluginKind.Action, PluginKind.PanelSubmit,
            PluginKind.RuntimeCreate, PluginKind.RuntimeStart, PluginKind.RuntimeStop,
            PluginKind.RuntimeStatus, PluginKind.TaskRun,
            PluginKind.ServiceStart, PluginKind.ServiceStop,
            PluginKind.UiEvent, PluginKind.McpCall,
        )) {
            assertNull("expected no default for $kind", PluginScriptProtocol.defaultTimeoutMs(kind))
        }
    }

    @Test
    fun interpretMapsOutcomesToResults() {
        val responded = PluginScriptProtocol.interpret(
            exitCode = 0, timedOut = false, stdoutOverflowed = false,
            decoder = fedDecoder("""{"ok":true,"text":"hi"}"""), stderrTail = "",
        )
        assertEquals("hi", (responded as PluginScriptResult.Responded).response.text)

        val timedOut = PluginScriptProtocol.interpret(
            exitCode = 0, timedOut = true, stdoutOverflowed = true,
            decoder = fedDecoder("""{"ok":true}"""), stderrTail = "killed",
        ) as PluginScriptResult.Failed
        assertEquals(ScriptFailureKind.Timeout, timedOut.failure.kind)

        val overflowed = PluginScriptProtocol.interpret(
            exitCode = 0, timedOut = false, stdoutOverflowed = true,
            decoder = fedDecoder(), stderrTail = "",
        ) as PluginScriptResult.Failed
        assertEquals(ScriptFailureKind.OutputTooLarge, overflowed.failure.kind)

        val exited = PluginScriptProtocol.interpret(
            exitCode = 3, timedOut = false, stdoutOverflowed = false,
            decoder = fedDecoder("""{"ok":false,"error":"denied"}"""), stderrTail = "oops",
        ) as PluginScriptResult.Failed
        assertEquals(ScriptFailureKind.ExitCode, exited.failure.kind)
        assertEquals(3, exited.failure.exitCode)
        assertEquals("denied", exited.failure.response?.error)

        val invalid = PluginScriptProtocol.interpret(
            exitCode = 0, timedOut = false, stdoutOverflowed = false,
            decoder = fedDecoder("junk"), stderrTail = "",
        ) as PluginScriptResult.Failed
        assertEquals(ScriptFailureKind.InvalidJson, invalid.failure.kind)

        val missingOk = PluginScriptProtocol.interpret(
            exitCode = 0, timedOut = false, stdoutOverflowed = false,
            decoder = fedDecoder("""{"text":"hi"}"""), stderrTail = "",
        ) as PluginScriptResult.Failed
        assertEquals(ScriptFailureKind.MissingOk, missingOk.failure.kind)
    }

    @Test
    fun streamDecoderCollectsEventsAndReadsTheResponse() {
        val events = mutableListOf<PluginScriptEvent>()
        val decoder = PluginScriptProtocol.StreamDecoder()
        decoder.feed("""{"progress":0.4}""") { events += it }
        decoder.feed("""{"status":"刷新索引"}""") { events += it }
        decoder.feed("""{"progress":null}""") { events += it }
        decoder.feed("""{"open":"https://example.com"}""") { events += it }
        decoder.feed("""{"ok":true,"message":"done"}""")
        assertEquals(
            listOf(
                PluginScriptEvent.Progress(0.4),
                PluginScriptEvent.Status("刷新索引"),
                PluginScriptEvent.Progress(null),
                PluginScriptEvent.Open("https://example.com"),
            ),
            events,
        )
        assertTrue(decoder.responded)
        assertEquals("done", decoder.response?.message)
        assertNull(decoder.invalid)
    }

    @Test
    fun streamDecoderRejectsMalformedAndOutOfRangeEventsQuietly() {
        val events = mutableListOf<PluginScriptEvent>()
        val decoder = PluginScriptProtocol.StreamDecoder()
        // Unknown objects, malformed event values and non-object lines-that-are-JSON are
        // not fatal before the response; a non-JSON line is.
        decoder.feed("""{"future":true}""") { events += it }
        decoder.feed("""{"progress":1.5}""") { events += it }
        decoder.feed("""{"status":42}""") { events += it }
        decoder.feed("""{"progress":"half"}""") { events += it }
        assertTrue(events.isEmpty())
        assertFalse(decoder.responded)
        decoder.feed("""{"ok":true}""")
        assertTrue(decoder.response?.ok == true)

        // A line that is not JSON at all is malformed output, not an ignorable event.
        val bad = PluginScriptProtocol.StreamDecoder()
        bad.feed("this is not json")
        assertNotNull(bad.invalid)
        assertTrue(bad.responded)
    }

    @Test
    fun streamDecoderRejectsDataAfterTheResponse() {
        // The `ok` line must be the last one: anything after it fails the call.
        for (tail in listOf("""{"progress":0.5}""", "plain text", """{"ok":false}""")) {
            val decoder = PluginScriptProtocol.StreamDecoder()
            decoder.feed("""{"ok":true}""")
            decoder.feed(tail)
            assertEquals("data after the final response", decoder.invalid)
            assertTrue(decoder.responded)
        }
    }

    @Test
    fun streamDecoderForwardsOnlyEventsAfterResponseWhenAllowed() {
        val events = mutableListOf<PluginScriptEvent>()
        val decoder = PluginScriptProtocol.StreamDecoder(eventsAfterResponse = true)
        decoder.feed("""{"ok":true}""") { events += it }
        decoder.feed("""{"status":"still up"}""") { events += it }
        decoder.feed("not json at all") { events += it }
        decoder.feed("""{"ok":false}""") { events += it }
        assertEquals(listOf(PluginScriptEvent.Status("still up")), events)
        assertNull(decoder.invalid)
        assertNotNull(decoder.response)
    }

    @Test
    fun streamDecoderResponseIsVisibleOnceRespondedTurnsTrue() {
        // feed() runs on the runner's pipe-reader thread while runPersistent polls
        // `responded` on its own; once it turns true the response must be there.
        // The big payload widens the decode window so the poll lands inside it.
        val line = """{"ok":true,"text":"${"x".repeat(256 * 1024)}"}"""
        repeat(20) {
            val decoder = PluginScriptProtocol.StreamDecoder(eventsAfterResponse = true)
            val polling = CountDownLatch(1)
            val feeder = thread {
                polling.await()
                decoder.feed(line)
            }
            var violated = false
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
            polling.countDown()
            while (System.nanoTime() < deadline) {
                if (decoder.responded) {
                    violated = decoder.response == null
                    break
                }
                Thread.yield()
            }
            feeder.join()
            assertTrue(decoder.responded)
            assertFalse("responded turned true before the response was visible", violated)
        }
    }

    @Test
    fun streamDecoderRoutesUiLinesToOnUi() {
        val updates = mutableListOf<PluginUiUpdate>()
        val events = mutableListOf<PluginScriptEvent>()
        val decoder = PluginScriptProtocol.StreamDecoder()
        decoder.feed(
            """{"ui":{"values":{"title":"Hi"},"message":"upd","apply":{"fontSize":16}}}""",
            onUi = { updates += it },
            onEvent = { events += it },
        )
        decoder.feed("""{"progress":0.5}""") { events += it }
        decoder.feed("""{"ok":true,"page":"main","close":true}""")
        assertEquals(1, updates.size)
        assertEquals(mapOf("title" to "Hi"), updates[0].values)
        assertEquals("upd", updates[0].message)
        assertEquals(16, updates[0].apply?.fontSize)
        assertEquals(listOf(PluginScriptEvent.Progress(0.5)), events)
        assertEquals("main", decoder.response?.page)
        assertEquals(true, decoder.response?.close)
    }

    @Test
    fun streamDecoderCarriesItemsAndOptionsOnUiLines() {
        // A script that measures as it goes re-sends its list rows and options on push lines.
        val updates = mutableListOf<PluginUiUpdate>()
        val decoder = PluginScriptProtocol.StreamDecoder()
        decoder.feed(
            """{"ui":{"items":[{"id":"tuna","title":"TUNA","subtitle":"12 ms"}],"options":{"proto":[{"value":"https","label":"HTTPS"}]}}}""",
            onUi = { updates += it },
        )
        assertEquals(1, updates.size)
        assertEquals(listOf(PanelItem("tuna", "TUNA", "12 ms")), panelItems(updates[0].items))
        assertEquals(listOf("https"), panelResponseOptions(updates[0].options)["proto"]?.map { it.value })
    }

    @Test
    fun streamDecoderIgnoresMalformedUiLines() {
        // A broken {"ui":...} line is ignored like any unknown object — it must
        // not fail a call whose response is still coming.
        val updates = mutableListOf<PluginUiUpdate>()
        val decoder = PluginScriptProtocol.StreamDecoder()
        decoder.feed("""{"ui":"not-an-object"}""", onUi = { updates += it })
        decoder.feed("""{"ui":{"close":"yes"}}""", onUi = { updates += it })
        decoder.feed("""{"ui":{"values":"x"}}""", onUi = { updates += it })
        assertTrue(updates.isEmpty())
        assertFalse(decoder.responded)
        decoder.feed("""{"ok":true}""")
        assertTrue(decoder.response?.ok == true)
    }

    @Test
    fun streamDecoderUiLinesAfterResponseNeedPersistentMode() {
        // Without eventsAfterResponse a {"ui":...} line after the answer fails the call.
        val plain = PluginScriptProtocol.StreamDecoder()
        plain.feed("""{"ok":true}""")
        plain.feed("""{"ui":{"close":true}}""")
        assertEquals("data after the final response", plain.invalid)

        // A persistent call routes it to onUi instead, next to the status events.
        val updates = mutableListOf<PluginUiUpdate>()
        val events = mutableListOf<PluginScriptEvent>()
        val persistent = PluginScriptProtocol.StreamDecoder(eventsAfterResponse = true)
        persistent.feed("""{"ok":true}""")
        persistent.feed("""{"ui":{"close":true,"values":{"x":1}}}""", onUi = { updates += it }) { events += it }
        persistent.feed("""{"status":"still up"}""") { events += it }
        persistent.feed("""{"ui":{"not":"valid","close":"yes"}}""", onUi = { updates += it })
        assertEquals(1, updates.size)
        assertEquals(true, updates[0].close)
        assertEquals(mapOf("x" to 1), updates[0].values)
        assertEquals(listOf(PluginScriptEvent.Status("still up")), events)
        assertNull(persistent.invalid)
        assertNotNull(persistent.response)
    }

    // endregion

    // region PluginScriptLaunch

    @Test
    fun termuxProotAddsBindsEnvAndScript() {
        val base = ProotLaunch.termuxLaunch(
            paths(), "$filesDir/environments/7", "/data/data/com.termux/files/usr/bin/bash", listOf("-l"),
            binds = listOf(ZtLib.bind(File(filesDir), termux = true)),
        )
        val spec = PluginScriptLaunch.termuxProot(base, plugin(), "scripts/switch.sh")
        val args = spec.arguments
        val prefix = "/data/data/com.termux/files/usr"
        val appDir = "/data/data/com.termux/files/apps/dev.zerotermux"
        val guestPlugin = "$appDir/plugins/dev.example.mirror"
        val guestData = "$appDir/data/dev.example.mirror"

        // The plugin binds follow the bind containing them — the Termux files directory —
        // and precede the session's own binds: a later ancestor mount would cover
        // them, and a later sibling under the app directory would shadow zt.sh the
        // way PRoot's parent materialization exposed the real rootfs directory.
        val prefixBind = "$filesDir/environments/7/files:/data/data/com.termux/files"
        val prefixBindIndex = args.indexOf(prefixBind)
        assertTrue(prefixBindIndex > 0)
        assertEquals(
            listOf(
                "-b", "${plugin().dir}:$guestPlugin",
                "-b", "${plugin().dataDir}:$guestData",
            ),
            args.subList(prefixBindIndex + 1, prefixBindIndex + 5),
        )
        val ztBind = "$filesDir/zerotermux/lib:$appDir/lib"
        assertTrue(args.indexOf(ztBind) > prefixBindIndex + 4)
        // Nothing of the app is mounted inside the prefix, which termux-restore clears.
        assertTrue(bindSpecs(args).none { it.substringAfter(':').startsWith("$prefix/") })
        // PRoot has no read-only bind, so the plugin directory is bound plainly.
        assertFalse(bindSpecs(args).any { it.endsWith(":ro") })
        // The ZT_PLUGIN_* pairs join the environment after the standard pairs; a plugin script
        // gets the helper library too, which an interactive Termux session never names.
        assertEquals(
            listOf(
                "ZT_PLUGIN_DIR=$guestPlugin",
                "ZT_PLUGIN_DATA=$guestData",
                "ZT_PLUGIN_ID=dev.example.mirror",
                "ZT_PLUGIN_LIB=$appDir/lib/zt.sh",
            ),
            args.subList(args.size - 6, args.size - 2),
        )
        // The program becomes sh plus the script path inside the plugin mount.
        assertEquals(
            listOf("$prefix/bin/sh", "$guestPlugin/scripts/switch.sh"),
            args.takeLast(2),
        )
        // The base spec is untouched.
        assertFalse(base.arguments.any { it.startsWith("ZT_PLUGIN") })
        assertEquals("-l", base.arguments.last())
    }

    @Test
    fun rootfsProotFakeRootAddsBindsEnvAndScript() {
        val base = ProotLaunch.rootfsLaunch(
            paths(), rootfs, "/bin/bash", listOf("-l"), fakeRoot = true,
            binds = listOf(ZtLib.bind(File(filesDir), termux = false)),
        )
        val spec = PluginScriptLaunch.rootfsProot(base, plugin(), "scripts/status.sh")
        val args = spec.arguments

        // No session bind contains the plugin paths, so the plugin binds lead
        // the engine options — ahead of the zt.sh bind they share a guest
        // parent with, whose later position would shadow them.
        val firstBind = args.indexOf("-b")
        assertEquals(
            listOf(
                "-b", "${plugin().dir}:/opt/zerotermux/plugins/dev.example.mirror",
                "-b", "${plugin().dataDir}:/var/lib/zerotermux/plugins/dev.example.mirror",
            ),
            args.subList(firstBind, firstBind + 4),
        )
        val ztBind = "$filesDir/zerotermux/lib:/opt/zerotermux/lib"
        assertTrue(args.indexOf(ztBind) > firstBind + 4)
        assertEquals(
            listOf(
                "ZT_PLUGIN_DIR=/opt/zerotermux/plugins/dev.example.mirror",
                "ZT_PLUGIN_DATA=/var/lib/zerotermux/plugins/dev.example.mirror",
                "ZT_PLUGIN_ID=dev.example.mirror",
            ),
            args.subList(args.size - 5, args.size - 2),
        )
        assertEquals(
            listOf("/bin/sh", "/opt/zerotermux/plugins/dev.example.mirror/scripts/status.sh"),
            args.takeLast(2),
        )
        assertTrue(args.contains("-0"))
        assertFalse(base.arguments.any { it.startsWith("ZT_PLUGIN") })
    }

    @Test
    fun rootfsProotWithoutFakeRootAddsBindsEnvAndScript() {
        val base = ProotLaunch.rootfsLaunch(
            paths(), rootfs, "/bin/sh", emptyList(), fakeRoot = false,
        )
        val spec = PluginScriptLaunch.rootfsProot(base, plugin(), "scripts/info.sh")
        val args = spec.arguments

        assertFalse(args.contains("-0"))
        assertTrue(bindSpecs(args).contains("${plugin().dataDir}:/var/lib/zerotermux/plugins/dev.example.mirror"))
        assertTrue(args.contains("ZT_PLUGIN_ID=dev.example.mirror"))
        assertEquals(
            listOf("/bin/sh", "/opt/zerotermux/plugins/dev.example.mirror/scripts/info.sh"),
            args.takeLast(2),
        )
    }

    @Test
    fun rootfsChrootNgAddsReadOnlyBindEnvAndScript() {
        val base = ChrootNgLaunch.rootfsLaunch(
            paths(), rootfs, "/bin/bash", listOf("-l"), fakeRoot = true,
        )
        val spec = PluginScriptLaunch.rootfsChrootNg(base, plugin(), "scripts/create.sh")
        val args = spec.arguments

        val wIndex = args.indexOf("-w")
        // The plugin options join the engine options right before -w: binds first,
        // then the -E variables, with :ro on the plugin directory only.
        assertEquals(
            listOf(
                "-b", "${plugin().dir}:/opt/zerotermux/plugins/dev.example.mirror:ro",
                "-b", "${plugin().dataDir}:/var/lib/zerotermux/plugins/dev.example.mirror",
                "-E", "ZT_PLUGIN_DIR=/opt/zerotermux/plugins/dev.example.mirror",
                "-E", "ZT_PLUGIN_DATA=/var/lib/zerotermux/plugins/dev.example.mirror",
                "-E", "ZT_PLUGIN_ID=dev.example.mirror",
            ),
            args.subList(wIndex - 10, wIndex),
        )
        // <rootfs> stays in place and the program becomes sh plus the script path.
        assertEquals(rootfs, args[wIndex + 2])
        assertEquals(
            listOf("/bin/sh", "/opt/zerotermux/plugins/dev.example.mirror/scripts/create.sh"),
            args.takeLast(2),
        )
        assertTrue(args.contains("-u"))
        assertFalse(base.arguments.any { it.startsWith("ZT_PLUGIN") })
    }

    @Test
    fun launchRejectsBadScriptPathsAndIds() {
        val base = ProotLaunch.rootfsLaunch(paths(), rootfs, "/bin/sh", emptyList(), fakeRoot = true)
        for (script in listOf("../x.sh", "/abs/x.sh", "a\\b.sh", "a//b.sh", "./x.sh", "a/./b.sh")) {
            assertThrows("script=$script", IllegalArgumentException::class.java) {
                PluginScriptLaunch.rootfsProot(base, plugin(), script)
            }
        }
        assertThrows(IllegalArgumentException::class.java) {
            PluginScriptLaunch.rootfsProot(base, plugin().copy(id = "a/b"), "x.sh")
        }
        assertThrows(IllegalArgumentException::class.java) {
            PluginScriptLaunch.rootfsProot(base, plugin().copy(id = ".."), "x.sh")
        }
    }

    @Test
    fun launchRejectsSpecsFromTheOtherEngine() {
        val chrootSpec = ChrootNgLaunch.rootfsLaunch(
            paths(), rootfs, "/bin/bash", listOf("-l"), fakeRoot = true,
        )
        assertThrows(IllegalArgumentException::class.java) {
            PluginScriptLaunch.rootfsProot(chrootSpec, plugin(), "x.sh")
        }
        val prootSpec = ProotLaunch.rootfsLaunch(paths(), rootfs, "/bin/bash", listOf("-l"), fakeRoot = true)
        assertThrows(IllegalArgumentException::class.java) {
            PluginScriptLaunch.rootfsChrootNg(prootSpec, plugin(), "x.sh")
        }
    }

    @Test
    fun prootLaunchCreates0700MountPointsBeforeSpec() {
        val posix = FileSystems.getDefault().supportedFileAttributeViews().contains("posix")
        assumeTrue("POSIX permissions required", posix)
        val tempFilesDir = Files.createTempDirectory("plugin-mp-create").toFile()
        try {
            val ownerRwx = setOf(
                PosixFilePermission.OWNER_READ,
                PosixFilePermission.OWNER_WRITE,
                PosixFilePermission.OWNER_EXECUTE,
            )
            val termuxEnv = LinuxEnvironment(
                id = 7,
                distribution = Distribution.Termux,
                runtime = RuntimeKind.Termux,
                storageBytes = 1_000_000_000L,
                status = EnvironmentStatus.Stopped,
            )
            val termuxBase = ProotLaunch.termuxLaunch(
                paths(),
                File(tempFilesDir, "environments/7").path,
                "/data/data/com.termux/files/usr/bin/bash",
                listOf("-l"),
            )
            prootPluginLaunchSpec(tempFilesDir, termuxBase, termuxEnv, plugin(), "scripts/switch.sh")
            val termuxPluginMp = File(tempFilesDir, "environments/7/files/apps/dev.zerotermux/plugins/dev.example.mirror")
            val termuxDataMp = File(tempFilesDir, "environments/7/files/apps/dev.zerotermux/data/dev.example.mirror")
            assertFalse("nothing is made in the prefix", File(tempFilesDir, "environments/7/files/usr").exists())
            assertTrue(termuxPluginMp.isDirectory)
            assertTrue(termuxDataMp.isDirectory)
            assertEquals(ownerRwx, Files.getPosixFilePermissions(termuxPluginMp.toPath()))
            assertEquals(ownerRwx, Files.getPosixFilePermissions(termuxDataMp.toPath()))

            val prootEnv = LinuxEnvironment(
                id = 8,
                distribution = Distribution.Debian,
                runtime = RuntimeKind.PRoot,
                storageBytes = 1_000_000_000L,
                status = EnvironmentStatus.Stopped,
            )
            val prootRootfs = File(tempFilesDir, "environments/8/rootfs")
            val prootBase = ProotLaunch.rootfsLaunch(paths(), prootRootfs.path, "/bin/bash", listOf("-l"), fakeRoot = true)
            prootPluginLaunchSpec(tempFilesDir, prootBase, prootEnv, plugin(), "scripts/status.sh")
            val prootPluginMp = File(prootRootfs, "opt/zerotermux/plugins/dev.example.mirror")
            val prootDataMp = File(prootRootfs, "var/lib/zerotermux/plugins/dev.example.mirror")
            assertTrue(prootPluginMp.isDirectory)
            assertTrue(prootDataMp.isDirectory)
            assertEquals(ownerRwx, Files.getPosixFilePermissions(prootPluginMp.toPath()))
            assertEquals(ownerRwx, Files.getPosixFilePermissions(prootDataMp.toPath()))
        } finally {
            tempFilesDir.deleteRecursively()
        }
    }

    @Test
    fun prootLaunchRepairs000MountPointsAndPreservesReadableDirs() {
        val posix = FileSystems.getDefault().supportedFileAttributeViews().contains("posix")
        assumeTrue("POSIX permissions required", posix)
        val tempFilesDir = Files.createTempDirectory("plugin-mp-repair").toFile()
        try {
            val ownerRwx = setOf(
                PosixFilePermission.OWNER_READ,
                PosixFilePermission.OWNER_WRITE,
                PosixFilePermission.OWNER_EXECUTE,
            )
            val perms0755 = ownerRwx + setOf(
                PosixFilePermission.GROUP_READ,
                PosixFilePermission.GROUP_EXECUTE,
                PosixFilePermission.OTHERS_READ,
                PosixFilePermission.OTHERS_EXECUTE,
            )
            val termuxEnv = LinuxEnvironment(
                id = 9,
                distribution = Distribution.Termux,
                runtime = RuntimeKind.Termux,
                storageBytes = 1_000_000_000L,
                status = EnvironmentStatus.Stopped,
            )
            val pluginMp = File(tempFilesDir, "environments/9/files/apps/dev.zerotermux/plugins/dev.example.mirror")
            val dataMp = File(tempFilesDir, "environments/9/files/apps/dev.zerotermux/data/dev.example.mirror")
            pluginMp.mkdirs()
            dataMp.mkdirs()
            // Simulate 000 placeholder directories left by an earlier PRoot session,
            // and a directory that already has owner rwx + group/other read+execute.
            Files.setPosixFilePermissions(pluginMp.toPath(), emptySet())
            Files.setPosixFilePermissions(dataMp.toPath(), emptySet())

            val termuxBase = ProotLaunch.termuxLaunch(
                paths(),
                File(tempFilesDir, "environments/9").path,
                "/data/data/com.termux/files/usr/bin/bash",
                listOf("-l"),
            )
            prootPluginLaunchSpec(tempFilesDir, termuxBase, termuxEnv, plugin(), "scripts/switch.sh")
            assertEquals(ownerRwx, Files.getPosixFilePermissions(pluginMp.toPath()))
            assertEquals(ownerRwx, Files.getPosixFilePermissions(dataMp.toPath()))

            Files.setPosixFilePermissions(pluginMp.toPath(), perms0755)
            prootPluginLaunchSpec(tempFilesDir, termuxBase, termuxEnv, plugin(), "scripts/switch.sh")
            assertEquals(perms0755, Files.getPosixFilePermissions(pluginMp.toPath()))
        } finally {
            tempFilesDir.walkBottomUp().forEach { file ->
                runCatching { Files.setPosixFilePermissions(file.toPath(), PosixFilePermission.values().toSet()) }
            }
            tempFilesDir.deleteRecursively()
        }
    }

    @Test
    fun ensureMountPointsRejectsBadPluginId() {
        val tempDir = Files.createTempDirectory("plugin-mp-bad-id").toFile()
        try {
            assertThrows(IllegalArgumentException::class.java) {
                PluginScriptLaunch.ensureMountPoints(tempDir, RuntimeKind.PRoot, "a/b")
            }
            assertThrows(IllegalArgumentException::class.java) {
                PluginScriptLaunch.ensureMountPoints(tempDir, RuntimeKind.PRoot, "..")
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun removeMountPointsDeletesEmptyPlaceholdersAndKeepsOtherContent() {
        val root = Files.createTempDirectory("plugin-mp-remove").toFile()
        try {
            PluginScriptLaunch.ensureMountPoints(root, RuntimeKind.PRoot, "dev.example.mirror")
            PluginScriptLaunch.ensureMountPoints(root, RuntimeKind.PRoot, "dev.example.other")
            val kept = File(root, "var/lib/zerotermux/plugins/dev.example.other")
            File(kept, "note").writeText("x")

            PluginScriptLaunch.removeMountPoints(root, RuntimeKind.PRoot, "dev.example.mirror")
            PluginScriptLaunch.removeMountPoints(root, RuntimeKind.PRoot, "dev.example.other")

            assertFalse(File(root, "opt/zerotermux/plugins/dev.example.mirror").exists())
            assertFalse(File(root, "var/lib/zerotermux/plugins/dev.example.mirror").exists())
            assertFalse(File(root, "opt/zerotermux/plugins/dev.example.other").exists())
            assertTrue("content inside a mountpoint is not ours to delete", File(kept, "note").exists())
            // Removing what is already gone is not an error.
            PluginScriptLaunch.removeMountPoints(root, RuntimeKind.PRoot, "dev.example.mirror")
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun removeMountPointsRejectsBadPluginId() {
        val root = Files.createTempDirectory("plugin-mp-remove-bad").toFile()
        try {
            assertThrows(IllegalArgumentException::class.java) {
                PluginScriptLaunch.removeMountPoints(root, RuntimeKind.PRoot, "../x")
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun termuxMountPointsAreMadeAndRemovedInTheAppsDirectoryOnly() {
        val envDir = Files.createTempDirectory("plugin-mp-termux").toFile()
        try {
            ZtLib.ensureTermuxDirectories(envDir)
            PluginScriptLaunch.ensureMountPoints(envDir, RuntimeKind.Termux, "dev.example.mirror")
            val app = File(envDir, "files/apps/dev.zerotermux")
            assertTrue(File(app, "lib").isDirectory)
            assertTrue(File(app, "plugins/dev.example.mirror").isDirectory)
            assertTrue(File(app, "data/dev.example.mirror").isDirectory)
            assertEquals(listOf("files"), envDir.list()!!.toList())

            PluginScriptLaunch.removeMountPoints(envDir, RuntimeKind.Termux, "dev.example.mirror")
            assertFalse(File(app, "plugins/dev.example.mirror").exists())
            assertFalse(File(app, "data/dev.example.mirror").exists())
            // The shared directories stay for the next plugin; removing twice is not an error.
            assertTrue(File(app, "plugins").isDirectory)
            PluginScriptLaunch.removeMountPoints(envDir, RuntimeKind.Termux, "dev.example.mirror")
        } finally {
            envDir.deleteRecursively()
        }
    }

    @Test
    fun termuxMountPointsRejectABadPluginId() {
        val envDir = Files.createTempDirectory("plugin-mp-termux-bad").toFile()
        try {
            assertThrows(IllegalArgumentException::class.java) {
                PluginScriptLaunch.ensureMountPoints(envDir, RuntimeKind.Termux, "../x")
            }
            assertThrows(IllegalArgumentException::class.java) {
                PluginScriptLaunch.guestPluginDir(RuntimeKind.Termux, "a/b")
            }
        } finally {
            envDir.deleteRecursively()
        }
    }

    @Test
    fun guestDirectoriesDifferBetweenTermuxAndRootfs() {
        val app = "/data/data/com.termux/files/apps/dev.zerotermux"
        assertEquals("$app/plugins/dev.example.p", PluginScriptLaunch.guestPluginDir(RuntimeKind.Termux, "dev.example.p"))
        assertEquals("$app/data/dev.example.p", PluginScriptLaunch.guestDataDir(RuntimeKind.Termux, "dev.example.p"))
        assertEquals("/opt/zerotermux/plugins/dev.example.p", PluginScriptLaunch.guestPluginDir(RuntimeKind.PRoot, "dev.example.p"))
        assertEquals("/var/lib/zerotermux/plugins/dev.example.p", PluginScriptLaunch.guestDataDir(RuntimeKind.PRoot, "dev.example.p"))
        assertEquals("$app/lib/zt.sh", ZtLib.guestFile(termux = true))
        assertEquals("/opt/zerotermux/lib/zt.sh", ZtLib.guestFile(termux = false))
    }

    // endregion

    // region PluginScriptRunner

    private fun shSpec(script: String): LaunchSpec {
        // The runner execs this path directly; hosts without a POSIX shell skip the test.
        assumeTrue("/bin/sh is required", File("/bin/sh").canExecute())
        return LaunchSpec(
            executable = "/bin/sh",
            arguments = listOf("-c", script),
            environment = emptyMap(),
            workingDirectory = System.getProperty("java.io.tmpdir"),
        )
    }

    @Test
    fun runnerReturnsTheScriptResponse() = runBlocking {
        val result = PluginScriptRunner.run(
            shSpec("""cat >/dev/null; printf '%s' '{"ok":true,"text":"hello","values":{"n":1}}'"""),
            requestJson(),
            timeoutMs = 10_000,
        )
        val responded = result as PluginScriptResult.Responded
        assertTrue(responded.response.ok)
        assertEquals("hello", responded.response.text)
        assertEquals(1, responded.response.values?.get("n"))
    }

    @Test
    fun runnerStreamsEventsAndReturnsTheResponse() = runBlocking {
        val events = mutableListOf<PluginScriptEvent>()
        val result = PluginScriptRunner.run(
            shSpec(
                """cat >/dev/null; printf '%s\n' '{"progress":0.5}' '{"status":"working"}' '{"ok":true,"message":"done"}'""",
            ),
            requestJson(),
            timeoutMs = 10_000,
            onEvent = { events += it },
        )
        assertEquals("done", (result as PluginScriptResult.Responded).response.message)
        assertEquals(
            listOf(PluginScriptEvent.Progress(0.5), PluginScriptEvent.Status("working")),
            events,
        )
    }

    @Test
    fun runnerFailsWhenDataFollowsTheResponse() = runBlocking {
        // The `ok` line is the final response and must be the last line.
        val result = PluginScriptRunner.run(
            shSpec("""cat >/dev/null; printf '%s\n' '{"ok":true}' 'trailing'"""),
            requestJson(),
            timeoutMs = 10_000,
        )
        val failed = result as PluginScriptResult.Failed
        assertEquals(ScriptFailureKind.InvalidJson, failed.failure.kind)
        assertEquals("data after the final response", failed.failure.detail)
    }

    @Test
    fun runnerDeliversTheRequestOnStandardInput() = runBlocking {
        // cat echoes the request back; it is a JSON object without "ok".
        val result = PluginScriptRunner.run(shSpec("cat"), requestJson(), timeoutMs = 10_000)
        val failed = result as PluginScriptResult.Failed
        assertEquals(ScriptFailureKind.MissingOk, failed.failure.kind)
    }

    @Test
    fun runnerKeepsAnOkFalseAnswerAsAResponse() = runBlocking {
        val result = PluginScriptRunner.run(
            shSpec("""cat >/dev/null; printf '%s' '{"ok":false,"error":"offline"}'"""),
            requestJson(),
            timeoutMs = 10_000,
        )
        val responded = result as PluginScriptResult.Responded
        assertFalse(responded.response.ok)
        assertEquals("offline", responded.response.error)
    }

    @Test
    fun runnerFailsOnTimeout() = runBlocking {
        val result = PluginScriptRunner.run(
            shSpec("sleep 30"),
            requestJson(),
            timeoutMs = 500,
        )
        val failed = result as PluginScriptResult.Failed
        assertEquals(ScriptFailureKind.Timeout, failed.failure.kind)
    }

    @Test
    fun runnerFailsOnOutputOverflow() = runBlocking {
        val result = PluginScriptRunner.run(
            shSpec("cat >/dev/null; while :; do echo x; done"),
            requestJson(),
            timeoutMs = 10_000,
            maxOutput = 1024,
        )
        val failed = result as PluginScriptResult.Failed
        assertEquals(ScriptFailureKind.OutputTooLarge, failed.failure.kind)
    }

    @Test
    fun runnerFailsOnNonZeroExitAndReadsStderr() = runBlocking {
        val result = PluginScriptRunner.run(
            shSpec("""cat >/dev/null; echo 'boom' >&2; exit 3"""),
            requestJson(),
            timeoutMs = 10_000,
        )
        val failed = result as PluginScriptResult.Failed
        assertEquals(ScriptFailureKind.ExitCode, failed.failure.kind)
        assertEquals(3, failed.failure.exitCode)
        assertTrue(failed.failure.stderrTail.contains("boom"))
        assertNull(failed.failure.response)
    }

    @Test
    fun runnerFailsOnNonZeroExitButKeepsJsonError() = runBlocking {
        val result = PluginScriptRunner.run(
            shSpec("""cat >/dev/null; printf '%s' '{"ok":false,"error":"denied"}' >&1; echo 'ignored' >&2; exit 1"""),
            requestJson(),
            timeoutMs = 10_000,
        )
        val failed = result as PluginScriptResult.Failed
        assertEquals(ScriptFailureKind.ExitCode, failed.failure.kind)
        assertEquals("denied", failed.failure.response?.error)
    }

    @Test
    fun runnerFailsOnInvalidJson() = runBlocking {
        val result = PluginScriptRunner.run(
            shSpec("""cat >/dev/null; printf 'this is not json'"""),
            requestJson(),
            timeoutMs = 10_000,
        )
        val failed = result as PluginScriptResult.Failed
        assertEquals(ScriptFailureKind.InvalidJson, failed.failure.kind)
        assertNotNull(failed.failure.detail)
    }

    @Test
    fun runnerKeepsOnlyTheStderrTail() = runBlocking {
        val script = """cat >/dev/null; for i in ${'$'}(seq 1 9000); do echo "stderrline${'$'}i" >&2; done; exit 1"""
        val result = PluginScriptRunner.run(shSpec(script), requestJson(), timeoutMs = 30_000)
        val failed = result as PluginScriptResult.Failed
        assertEquals(ScriptFailureKind.ExitCode, failed.failure.kind)
        val tail = failed.failure.stderrTail
        assertTrue(tail.length <= PluginScriptProtocol.STDERR_TAIL_BYTES)
        assertTrue(tail.contains("stderrline9000"))
        assertFalse(tail.contains("stderrline1\n"))
        assertNull(failed.failure.response)
    }

    @Test
    fun runnerTimeoutKillsTheWholeProcessTree() = runBlocking {
        // The runner finds the process tree in /proc; macOS has no such table, so only Linux can run this.
        assumeTrue("/proc is required", File("/proc/self/stat").isFile)
        // The subshell would write the marker ~2s in; killing only the engine leaves it alive.
        val marker = File.createTempFile("zt-grandchild-", null)
        marker.delete()
        val result = PluginScriptRunner.run(
            shSpec("( sleep 2; touch '${marker.path}' ) & exec sleep 30"),
            requestJson(),
            timeoutMs = 500,
        )
        val failed = result as PluginScriptResult.Failed
        assertEquals(ScriptFailureKind.Timeout, failed.failure.kind)
        // Give any surviving grandchild room to fire; the killed tree never does.
        delay(3_000)
        assertFalse(marker.exists())
    }

    @Test
    fun runnerTimeoutKillsGrandchildrenToo() = runBlocking {
        // The runner finds the process tree in /proc; macOS has no such table, so only Linux can run this.
        assumeTrue("/proc is required", File("/proc/self/stat").isFile)
        // The background sleep reports its pid; the timeout must reap it, not just
        // the engine — killing only the root would leave it running for 300s.
        val pidFile = File.createTempFile("zt-grandchild-pid-", null)
        pidFile.delete()
        val result = PluginScriptRunner.run(
            shSpec("sleep 300 & echo \$! >'${pidFile.path}'; sleep 300"),
            requestJson(),
            timeoutMs = 1_000,
        )
        val failed = result as PluginScriptResult.Failed
        assertEquals(ScriptFailureKind.Timeout, failed.failure.kind)
        val pid = pidFile.readText().trim()
        assertTrue("grandchild pid missing", pid.isNotEmpty())
        // SIGTERM lands during the kill; give the system a moment to reap it.
        val deadline = System.currentTimeMillis() + 5_000
        while (System.currentTimeMillis() < deadline && processAlive(pid)) delay(50)
        assertFalse("grandchild $pid survived the timeout kill", processAlive(pid))
    }

    /** `kill -0` exits non-zero once the pid is gone; zombies still count as alive briefly. */
    private fun processAlive(pid: String): Boolean =
        runTestProcess(listOf("kill", "-0", pid))?.exitCode == 0

    /** Whether the spawn wrapper can put the engine in its own session on this host. */
    private fun setsidAvailable(): Boolean =
        runTestProcess(listOf("sh", "-c", "command -v setsid >/dev/null 2>&1"))?.exitCode == 0

    /** The orphan's parent pid from /proc, or -1 where /proc is absent or the pid is gone. */
    private fun parentPid(pid: String): Long = runCatching {
        val stat = File("/proc/$pid/stat").readText()
        val close = stat.lastIndexOf(')')
        stat.substring(close + 1).trim().split(Regex("\\s+"))[1].toLong()
    }.getOrDefault(-1)

    @Test
    fun persistentCloseAfterEngineExitKillsSessionOrphans() = runBlocking {
        // The engine answers, lingers, then exits; the background sleep is
        // reparented to init before close() runs, so the ancestry snapshot finds
        // nothing. The session the spawn wrapper gave the engine still reaches it —
        // where setsid exists.
        assumeTrue("setsid is required", setsidAvailable())
        val pidFile = File.createTempFile("zt-orphan-pid-", null)
        pidFile.delete()
        // The engine must still be alive when the response lands — runPersistent
        // reports a supervisor that exits right after answering as a failure —
        // so it lingers a moment, then exits and leaves the orphan behind.
        val result = PluginScriptRunner.runPersistent(
            shSpec(
                "sleep 300 & echo \$! >'${pidFile.path}'; " +
                    "printf '%s\\n' '{\"ok\":true}'; sleep 2; exit 0",
            ),
            requestJson(PluginKind.RuntimeStart),
            responseTimeoutMs = 10_000,
        )
        val ready = result as PluginScriptRunner.PersistentScriptResult.Ready
        try {
            // Wait until the engine is gone and the orphan reparented — exactly the
            // state in which descendantsOf() can no longer reach it.
            val aliveDeadline = System.currentTimeMillis() + 5_000
            while (ready.call.alive && System.currentTimeMillis() < aliveDeadline) delay(20)
            assertFalse("engine still alive", ready.call.alive)
            assertTrue("orphan pid missing", pidFile.isFile)
            val orphan = pidFile.readText().trim()
            val reparentDeadline = System.currentTimeMillis() + 5_000
            while (parentPid(orphan) != 1L && System.currentTimeMillis() < reparentDeadline) delay(20)
            assertEquals("orphan was not reparented", 1L, parentPid(orphan))
            ready.call.close()
            val deadDeadline = System.currentTimeMillis() + 8_000
            while (processAlive(orphan) && System.currentTimeMillis() < deadDeadline) delay(50)
            assertFalse("orphan $orphan survived close()", processAlive(orphan))
        } finally {
            ready.call.close()
            pidFile.delete()
        }
    }

    @Test
    fun runnerReturnsWhenAGrandchildHoldsThePipes() = runBlocking {
        // The engine exits 0 at once; the background sleep inherits both pipes and would
        // keep them open for 30s. The readers give up after their grace period instead of
        // hanging the call.
        val result = PluginScriptRunner.run(
            shSpec("""printf '%s' '{"ok":true,"text":"done"}'; (sleep 30) & exit 0"""),
            requestJson(),
            timeoutMs = 10_000,
        )
        val responded = result as PluginScriptResult.Responded
        assertEquals("done", responded.response.text)
    }

    @Test
    fun runnerDeliversAnUnterminatedAnswerHeldOpenByAGrandchild() = runBlocking {
        // The answer has no trailing newline, so the reader only hands it over when the
        // pipe ends — and the grandchild keeps it open past the grace period. Judging
        // the output before that last line arrived reported MissingOk for a script
        // that had answered. Whether the grandchild ends up holding our end of the
        // pipe is itself racy — roughly half the spawns deliver an early EOF anyway —
        // so the scenario repeats until a held pipe is certain to have occurred. The
        // grandchild spawns first: forked right before `exit` it can lose the race
        // to inherit the pipes and the scenario would not exercise the bug at all.
        repeat(24) {
            val result = PluginScriptRunner.run(
                shSpec("""(sleep 30) & printf '%s' '{"ok":true,"text":"done"}'; exit 0"""),
                requestJson(),
                timeoutMs = 10_000,
            )
            val responded = result as PluginScriptResult.Responded
            assertEquals("done", responded.response.text)
        }
    }

    @Test
    fun runnerCancellationKillsTheProcess() = runBlocking {
        val job = launch {
            PluginScriptRunner.run(shSpec("sleep 30"), requestJson(), timeoutMs = 60_000)
        }
        delay(300)
        // Cancelling must unwind the wait and kill the process; a blocking waitFor would
        // swallow the cancel and hang this join forever.
        withTimeout(10_000) { job.cancelAndJoin() }
        assertTrue(job.isCancelled)
    }

    @Test
    fun spawnCancellationDuringPidReadKillsTheProcess() = runBlocking {
        // A pid path that is a directory can never receive the wrapper's pid, so
        // readPid polls for its whole window and the cancel lands inside spawn —
        // where the process used to leak.
        val pidFile = File.createTempFile("zt-test-pid-", ".txt")
        pidFile.delete()
        pidFile.mkdir()
        val pidOut = File.createTempFile("zt-test-out-", ".txt")
        pidOut.delete()
        try {
            val job = launch {
                PluginScriptRunner.spawn(
                    shSpec("echo \$\$ >'${pidOut.path}'; exec sleep 30"),
                    pidFile,
                )
            }
            val startDeadline = System.currentTimeMillis() + 5_000
            while (!pidOut.isFile && System.currentTimeMillis() < startDeadline) delay(20)
            assertTrue("engine did not start", pidOut.isFile)
            job.cancel()
            withTimeout(10_000) { job.cancelAndJoin() }
            val pid = pidOut.readText().trim()
            // The engine must be dead; a leaked one would still answer kill -0.
            val deadDeadline = System.currentTimeMillis() + 5_000
            while (processAlive(pid) && System.currentTimeMillis() < deadDeadline) delay(50)
            assertFalse("spawned engine $pid survived cancellation", processAlive(pid))
        } finally {
            pidFile.delete()
            pidOut.delete()
        }
    }

    @Test
    fun runnerHandsASuSpecItsScriptThenTheRequestOnStdin() = runBlocking {
        // A su-rooted engine is started and killed through the libztroot program, which needs /proc.
        assumeTrue("/proc is required", File("/proc/self/stat").isFile)
        // A su spec hands its command to the root shell on stdin and keeps the
        // pipe open for the request JSON; the runner must sequence the two so
        // the shell cannot read past its `exec` line and swallow the request.
        assumeTrue("/bin/sh is required", File("/bin/sh").canExecute())
        val dir = File(System.getProperty("java.io.tmpdir"), "zt-su-test-${System.nanoTime()}")
        assertTrue(dir.mkdirs())
        try {
            val responder = File(dir, "responder.sh")
            responder.writeText(
                "#!/bin/sh\ncat >/dev/null\nprintf '%s' '{\"ok\":true,\"text\":\"via-su\"}'\n",
            )
            assertTrue(responder.setExecutable(true))
            // Fake su: like the real one, it takes no arguments and reads its
            // commands from stdin.
            val su = File(dir, "su")
            su.writeText("#!/bin/sh\nexec /bin/sh\n")
            assertTrue(su.setExecutable(true))
            val spec = LaunchSpec(
                executable = su.absolutePath,
                arguments = emptyList(),
                environment = mapOf("PATH" to "/usr/bin:/bin"),
                workingDirectory = dir.absolutePath,
                stdinScript = "exec '${responder.absolutePath}'\n",
                rootProgram = ZtRootHost.program().path,
            )
            val result = PluginScriptRunner.run(spec, requestJson(), timeoutMs = 10_000)
            val responded = result as PluginScriptResult.Responded
            assertTrue(responded.response.ok)
            assertEquals("via-su", responded.response.text)
        } finally {
            dir.deleteRecursively()
        }
    }

    /**
     * A su spec whose engine sleeps forever with an orphaned background sleep:
     * the timeout sweep must reach both through a fresh su — the app's own uid
     * cannot signal root-owned processes. [suBody] is the fake su's stdin
     * filter; it sees the launch script and every kill script alike.
     */
    private fun suKillFixture(
        dir: File,
        suBody: String,
        orphanFile: File,
        engineFile: File,
    ): LaunchSpec {
        val su = File(dir, "su")
        su.writeText("#!/bin/sh\n$suBody\n")
        assertTrue(su.setExecutable(true))
        engineFile.writeText(
            "#!/bin/sh\n" +
                "sleep 300 & echo \$! >'${orphanFile.path}'\n" +
                "echo \$\$ >'${File(dir, "engine.pid").path}'\n" +
                "exec sleep 300\n",
        )
        assertTrue(engineFile.setExecutable(true))
        return LaunchSpec(
            executable = su.absolutePath,
            arguments = listOf("--mount-master"),
            environment = mapOf("PATH" to "/usr/bin:/bin"),
            workingDirectory = dir.absolutePath,
            stdinScript = "exec '${engineFile.absolutePath}'\n",
            rootProgram = ZtRootHost.program().path,
        )
    }

    private fun dirFile(dir: File, name: String): File = File(dir, name)

    private fun killPids(vararg pids: String) {
        pids.filter { it.isNotBlank() }.forEach {
            runTestProcess(listOf("kill", "-9", it))
        }
    }

    @Test
    fun suSpecTimeoutKillsTheSessionThroughSu() = runBlocking {
        // A su-rooted engine is started and killed through the libztroot program, which needs /proc.
        assumeTrue("/proc is required", File("/proc/self/stat").isFile)
        // Before the fix the timeout sweep signalled as the app uid: on a real
        // chroot the engine and its orphan are root-owned, so both survived.
        // The fake su tees every stdin script to a log — a `kill` line there
        // proves the sweep went through the root channel.
        assumeTrue("/bin/sh is required", File("/bin/sh").canExecute())
        val dir = File(System.getProperty("java.io.tmpdir"), "zt-su-kill-${System.nanoTime()}")
        assertTrue(dir.mkdirs())
        val orphanFile = dirFile(dir, "orphan.pid")
        try {
            val suLog = dirFile(dir, "su.log")
            val spec = suKillFixture(
                dir,
                "tee -a '${suLog.path}' | /bin/sh",
                orphanFile,
                dirFile(dir, "engine.sh"),
            )
            val result = PluginScriptRunner.run(spec, requestJson(), timeoutMs = 1_500)
            val failed = result as PluginScriptResult.Failed
            assertEquals(ScriptFailureKind.Timeout, failed.failure.kind)
            val orphan = orphanFile.readText().trim()
            val deadDeadline = System.currentTimeMillis() + 5_000
            while (processAlive(orphan) && System.currentTimeMillis() < deadDeadline) delay(50)
            assertFalse("orphan $orphan survived the timeout kill", processAlive(orphan))
            val logged = suLog.readText()
            assertTrue(
                "no kill script reached su:\n$logged",
                logged.contains("kill-session"),
            )
        } finally {
            killPids(
                runCatching { orphanFile.readText().trim() }.getOrDefault(""),
                runCatching { dirFile(dir, "engine.pid").readText().trim() }.getOrDefault(""),
            )
            dir.deleteRecursively()
        }
    }

    @Test
    fun suSpecKillFailureIsReportedWhenProcessesSurvive() = runBlocking {
        // The fake su swallows every kill-session line, so SIGKILL changes nothing:
        // the post-kill /proc verification must find the survivors and the
        // timeout result's stderr tail must carry the cleanup failure. The
        // verification reads /proc, so hosts without it cannot exercise it.
        assumeTrue("/bin/sh is required", File("/bin/sh").canExecute())
        assumeTrue("/proc is required", File("/proc").isDirectory)
        val dir = File(System.getProperty("java.io.tmpdir"), "zt-su-kill-${System.nanoTime()}")
        assertTrue(dir.mkdirs())
        val orphanFile = dirFile(dir, "orphan.pid")
        try {
            val spec = suKillFixture(
                dir,
                "grep -v ' kill-session ' | /bin/sh",
                orphanFile,
                dirFile(dir, "engine.sh"),
            )
            val result = PluginScriptRunner.run(spec, requestJson(), timeoutMs = 1_200)
            val failed = result as PluginScriptResult.Failed
            assertEquals(ScriptFailureKind.Timeout, failed.failure.kind)
            assertTrue(
                "cleanup failure missing from stderr tail: ${failed.failure.stderrTail}",
                failed.failure.stderrTail.contains("cleanup failed"),
            )
            val orphan = orphanFile.readText().trim()
            assertTrue("orphan $orphan should still be alive", processAlive(orphan))
        } finally {
            killPids(
                runCatching { orphanFile.readText().trim() }.getOrDefault(""),
                runCatching { dirFile(dir, "engine.pid").readText().trim() }.getOrDefault(""),
            )
            dir.deleteRecursively()
        }
    }

    @Test
    fun suSpecKillFailureIsReportedWhenSuRefuses() = runBlocking {
        // A su-rooted engine is started and killed through the libztroot program, which needs /proc.
        assumeTrue("/proc is required", File("/proc/self/stat").isFile)
        // The fake su passes the launch script through but refuses any
        // kill-session line — a revoked or broken su must surface the same
        // way, and the refusal must land on the result's stderr tail.
        assumeTrue("/bin/sh is required", File("/bin/sh").canExecute())
        val dir = File(System.getProperty("java.io.tmpdir"), "zt-su-kill-${System.nanoTime()}")
        assertTrue(dir.mkdirs())
        val orphanFile = dirFile(dir, "orphan.pid")
        try {
            val spec = suKillFixture(
                dir,
                "IFS= read -r first || exit 1\n" +
                    "case \"\$first\" in\n" +
                    "  *' kill-session '*) echo refused >&2; exit 1 ;;\n" +
                    "esac\n" +
                    "{ printf '%s\\n' \"\$first\"; cat; } | /bin/sh",
                orphanFile,
                dirFile(dir, "engine.sh"),
            )
            val result = PluginScriptRunner.run(spec, requestJson(), timeoutMs = 1_200)
            val failed = result as PluginScriptResult.Failed
            assertEquals(ScriptFailureKind.Timeout, failed.failure.kind)
            assertTrue(
                "cleanup failure missing from stderr tail: ${failed.failure.stderrTail}",
                failed.failure.stderrTail.contains("cleanup failed"),
            )
            val orphan = orphanFile.readText().trim()
            assertTrue("orphan $orphan should still be alive", processAlive(orphan))
        } finally {
            killPids(
                runCatching { orphanFile.readText().trim() }.getOrDefault(""),
                runCatching { dirFile(dir, "engine.pid").readText().trim() }.getOrDefault(""),
            )
            dir.deleteRecursively()
        }
    }

    @Test
    fun suSpecSpawnReportsTheEnginePidForTheRootKill() = runBlocking {
        // exec-record writes `<engine pid> <start time>` right before it replaces itself
        // with the engine; Spawned latches them so the root kill sweep can name the engine
        // even where the app's own /proc cannot see su-rooted processes. The
        // recorded pid must be the engine's own — engine.sh writes the same
        // number to engine.pid once it runs.
        assumeTrue("/bin/sh is required", File("/bin/sh").canExecute())
        assumeTrue("/proc is required", File("/proc").isDirectory)
        val dir = File(System.getProperty("java.io.tmpdir"), "zt-su-epid-${System.nanoTime()}")
        assertTrue(dir.mkdirs())
        val orphanFile = dirFile(dir, "orphan.pid")
        try {
            val spec = suKillFixture(dir, "/bin/sh", orphanFile, dirFile(dir, "engine.sh"))
            val spawned = PluginScriptRunner.spawn(spec)
            try {
                assertNotNull(spawned.enginePid)
                assertNotNull(spawned.engineStartTime)
                val enginePidFile = dirFile(dir, "engine.pid")
                val deadline = System.currentTimeMillis() + 5_000
                while (!enginePidFile.isFile && System.currentTimeMillis() < deadline) delay(20)
                assertEquals(
                    enginePidFile.readText().trim().toLong(),
                    spawned.enginePid,
                )
                assertTrue(processAlive(spawned.enginePid.toString()))
            } finally {
                killPids(
                    runCatching { orphanFile.readText().trim() }.getOrDefault(""),
                    runCatching { dirFile(dir, "engine.pid").readText().trim() }.getOrDefault(""),
                )
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    // endregion

    // region response fields and persistent calls

    @Test
    fun decodeResponseReadsCommandAndState() {
        val decoded = PluginScriptProtocol.decodeResponse(
            """{"ok":true,"command":"sshd -D","state":"running"}""",
        )
        val response = (decoded as DecodedResponse.Response).response
        assertEquals("sshd -D", response.command)
        assertEquals("running", response.state)
    }

    @Test
    fun runPersistentAnswersAndStaysAlive() = runBlocking {
        val result = PluginScriptRunner.runPersistent(
            shSpec("""cat >/dev/null; printf '%s\n' '{"ok":true,"command":"serve","state":"running"}'; exec sleep 30"""),
            requestJson(PluginKind.RuntimeStart),
            responseTimeoutMs = 10_000,
        )
        val ready = result as PluginScriptRunner.PersistentScriptResult.Ready
        assertTrue(ready.response.ok)
        assertEquals("serve", ready.response.command)
        assertTrue(ready.call.alive)
        assertNull(ready.call.close())
    }

    @Test
    fun runPersistentKeepsReadingPastTheResponse() = runBlocking {
        // The supervisor logs after answering; the call must still be Ready, not InvalidJson.
        val result = PluginScriptRunner.runPersistent(
            shSpec(
                """cat >/dev/null; printf '%s\n' '{"ok":true}'; echo 'still running' >&2; exec sleep 30""",
            ),
            requestJson(PluginKind.RuntimeStart),
            responseTimeoutMs = 10_000,
        )
        val ready = result as PluginScriptRunner.PersistentScriptResult.Ready
        assertTrue(ready.call.alive)
        assertNull(ready.call.close())
    }

    @Test
    fun runPersistentFailsWhenTheScriptExitsBeforeAnswering() = runBlocking {
        val result = PluginScriptRunner.runPersistent(
            shSpec("""cat >/dev/null; echo 'boom' >&2; exit 3"""),
            requestJson(PluginKind.RuntimeStart),
            responseTimeoutMs = 10_000,
        )
        val failed = result as PluginScriptRunner.PersistentScriptResult.Failed
        assertEquals(ScriptFailureKind.ExitCode, failed.failure.kind)
        assertTrue(failed.failure.stderrTail.contains("boom"))
    }

    @Test
    fun runPersistentTimesOutWhenNothingAnswers() = runBlocking {
        val result = PluginScriptRunner.runPersistent(
            shSpec("sleep 30"),
            requestJson(PluginKind.RuntimeStart),
            responseTimeoutMs = 500,
        )
        val failed = result as PluginScriptRunner.PersistentScriptResult.Failed
        assertEquals(ScriptFailureKind.Timeout, failed.failure.kind)
    }

    @Test
    fun runPersistentRejectsInvalidJson() = runBlocking {
        // A supervisor that exits without a readable response fails like a timed-out call's
        // output would; one that stays alive but never answers is a Timeout instead.
        val result = PluginScriptRunner.runPersistent(
            shSpec("""cat >/dev/null; printf 'not json'; exit 0"""),
            requestJson(PluginKind.RuntimeStart),
            responseTimeoutMs = 10_000,
        )
        val failed = result as PluginScriptRunner.PersistentScriptResult.Failed
        assertEquals(ScriptFailureKind.InvalidJson, failed.failure.kind)
    }

    @Test
    fun exitedEarlyFailureKeepsAValidAnswerAsEarlyExit() {
        // A supervisor that printed a valid response and then died did not stay up:
        // that is EarlyExit, not InvalidJson, and its own error text still survives.
        val failure = PluginScriptProtocol.exitedEarlyFailure(
            exitCode = 0,
            stdoutOverflowed = false,
            decoder = fedDecoder("""{"ok":false,"error":"port busy"}"""),
            stderrTail = "boom",
        )
        assertEquals(ScriptFailureKind.EarlyExit, failure.kind)
        assertEquals(0, failure.exitCode)
        assertEquals("port busy", failure.response?.error)
        assertEquals("boom", failure.stderrTail)
    }

    @Test
    fun exitedEarlyFailureKeepsRealExitCodesAndDecodeFailures() {
        // A non-zero exit stays ExitCode even though the output was not JSON; the
        // decode failures a dead process can produce pass through unchanged.
        val exit = PluginScriptProtocol.exitedEarlyFailure(3, false, fedDecoder("not json"), "boom")
        assertEquals(ScriptFailureKind.ExitCode, exit.kind)
        assertEquals(3, exit.exitCode)

        val invalid = PluginScriptProtocol.exitedEarlyFailure(0, false, fedDecoder("not json"), "")
        assertEquals(ScriptFailureKind.InvalidJson, invalid.kind)

        val missing = PluginScriptProtocol.exitedEarlyFailure(0, false, fedDecoder("""{"text":"hi"}"""), "")
        assertEquals(ScriptFailureKind.MissingOk, missing.kind)
    }

    @Test
    fun persistentAwaitExitReturnsPromptlyOnCancellation() = runBlocking {
        val result = PluginScriptRunner.runPersistent(
            shSpec("""cat >/dev/null; printf '%s\n' '{"ok":true}'; exec sleep 30"""),
            requestJson(PluginKind.RuntimeStart),
            responseTimeoutMs = 10_000,
        )
        val ready = result as PluginScriptRunner.PersistentScriptResult.Ready
        try {
            val waiter = launch { ready.call.awaitExit() }
            delay(150)
            // The blocking waitFor inside runInterruptible must unblock on cancel; a
            // regression to an uninterruptible wait would hang until sleep ends.
            withTimeout(5_000) { waiter.cancelAndJoin() }
        } finally {
            ready.call.close()
        }
    }

    @Test
    fun runPersistentStreamsEventsAfterTheResponse() = runBlocking {
        // A supervisor keeps reporting after its answer; the events flow carries them.
        val result = PluginScriptRunner.runPersistent(
            shSpec(
                """cat >/dev/null; printf '%s\n' '{"ok":true}'; sleep 1; printf '%s\n' '{"status":"still up"}'; exec sleep 30""",
            ),
            requestJson(PluginKind.RuntimeStart),
            responseTimeoutMs = 10_000,
        )
        val ready = result as PluginScriptRunner.PersistentScriptResult.Ready
        try {
            val event = withTimeout(5_000) { ready.call.events.first() }
            assertEquals(PluginScriptEvent.Status("still up"), event)
        } finally {
            ready.call.close()
        }
    }

    @Test
    fun runPersistentStreamsUiUpdatesToCallbackAndFlow() = runBlocking {
        // A resident ui.load script answers, then keeps pushing {"ui":...} lines;
        // they reach both the onUi callback and the call's uiEvents flow.
        val viaCallback = mutableListOf<PluginUiUpdate>()
        val result = PluginScriptRunner.runPersistent(
            shSpec(
                "cat >/dev/null\n" +
                    "printf '%s\\n' '{\"ok\":true}'\n" +
                    "sleep 1\n" +
                    "printf '%s\\n' '{\"ui\":{\"values\":{\"page\":\"stats\"},\"message\":\"half\"}}'\n" +
                    "printf '%s\\n' '{\"ui\":{\"close\":true}}'\n" +
                    "exec sleep 30",
            ),
            requestJson(PluginKind.UiLoad),
            responseTimeoutMs = 10_000,
            onUi = { viaCallback += it },
        )
        val ready = result as PluginScriptRunner.PersistentScriptResult.Ready
        try {
            val viaFlow = withTimeout(10_000) { ready.call.uiEvents.take(2).toList() }
            val deadline = System.currentTimeMillis() + 5_000
            while (viaCallback.size < 2 && System.currentTimeMillis() < deadline) delay(20)
            assertEquals(2, viaCallback.size)
            assertEquals(viaFlow, viaCallback)
            assertEquals(mapOf("page" to "stats"), viaFlow[0].values)
            assertEquals("half", viaFlow[0].message)
            assertEquals(true, viaFlow[1].close)
        } finally {
            ready.call.close()
        }
    }

    // endregion

    // region background runs

    @Test
    fun backgroundRunDeliversTheRequestAndReturnsEventsAndResult() = runBlocking {
        val events = mutableListOf<PluginScriptEvent>()
        val call = PluginScriptRunner.startBackground(
            shSpec(
                """cat >/dev/null; printf '%s\n' '{"progress":0.25}' '{"status":"half"}'; printf '%s\n' '{"ok":true,"message":"finished"}'""",
            ),
            requestJson(PluginKind.Action),
            onEvent = { events += it },
        )
        val result = call.await()
        assertEquals("finished", (result as BackgroundScriptResult.Responded).response.message)
        assertEquals(
            listOf(PluginScriptEvent.Progress(0.25), PluginScriptEvent.Status("half")),
            events,
        )
    }

    @Test
    fun backgroundCancelEndsTheRunAsCancelled() = runBlocking {
        val call = PluginScriptRunner.startBackground(shSpec("sleep 30"), requestJson(PluginKind.Action))
        delay(200)
        call.cancel()
        assertEquals(BackgroundScriptResult.Cancelled, call.await())
    }

    @Test
    fun backgroundCancelEscalatesToSigkillAfterTheGracePeriod() = runBlocking {
        // A script that ignores SIGTERM must still die: the runner escalates after
        // CANCEL_GRACE_MS and the run still reports Cancelled, not a failure.
        val call = PluginScriptRunner.startBackground(
            shSpec("trap '' TERM; while :; do sleep 5; done"),
            requestJson(PluginKind.Action),
        )
        delay(300)
        val started = System.currentTimeMillis()
        call.cancel()
        assertEquals(BackgroundScriptResult.Cancelled, call.await())
        val elapsed = System.currentTimeMillis() - started
        assertTrue(
            "cancel returned after ${elapsed}ms, before the ${PluginScriptProtocol.CANCEL_GRACE_MS}ms grace",
            elapsed >= PluginScriptProtocol.CANCEL_GRACE_MS - 1_000,
        )
    }

    @Test
    fun forcedCancelEndsAChildStartedAfterTheFirstScan() = runBlocking {
        // The runner finds the process tree in /proc; macOS has no such table, so only Linux can run this.
        assumeTrue("/proc is required", File("/proc/self/stat").isFile)
        assumeTrue("pgrep is required", File("/usr/bin/pgrep").canExecute() || File("/bin/pgrep").canExecute())
        // The loop starts a fresh `sleep` after every SIGTERM; one still holding the pipe
        // after the run ends is a child the kill missed.
        val call = PluginScriptRunner.startBackground(
            shSpec("trap '' TERM; while :; do sleep 7919; done"),
            requestJson(PluginKind.Action),
        )
        delay(300)
        call.cancel()
        assertEquals(BackgroundScriptResult.Cancelled, kotlinx.coroutines.withTimeout(60_000) { call.await() })
        val leftover = ProcessBuilder("pgrep", "-f", "sleep 7919").start().waitFor()
        assertEquals("a sleep child survived the cancel", 1, leftover)
    }

    @Test
    fun backgroundRunKeepsAFailedOutcome() = runBlocking {
        val call = PluginScriptRunner.startBackground(
            shSpec("""cat >/dev/null; echo 'boom' >&2; exit 3"""),
            requestJson(PluginKind.Action),
        )
        val result = call.await() as BackgroundScriptResult.Failed
        assertEquals(ScriptFailureKind.ExitCode, result.failure.kind)
        assertEquals(3, result.failure.exitCode)
    }

    // endregion
}
