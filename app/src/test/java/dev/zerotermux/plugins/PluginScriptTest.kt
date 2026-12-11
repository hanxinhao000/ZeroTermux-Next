package dev.zerotermux.plugins

import java.io.File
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
import org.junit.Test
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import dev.zerotermux.environment.OsReleaseInfo
import dev.zerotermux.environment.RuntimeKind
import dev.zerotermux.plugins.data.DecodedResponse
import dev.zerotermux.plugins.data.PluginScriptLaunch
import dev.zerotermux.plugins.data.PluginScriptProtocol
import dev.zerotermux.plugins.data.PluginScriptRunner
import dev.zerotermux.runtime.LaunchSpec
import dev.zerotermux.runtime.RuntimePaths
import dev.zerotermux.runtime.data.ChrootNgLaunch
import dev.zerotermux.runtime.data.ProotLaunch
import dev.zerotermux.runtime.data.ZtLib

class PluginScriptTest {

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
    ) = PluginRequest(
        kind = kind,
        locale = locale,
        environment = environment,
        values = values,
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
            ),
            PluginKind.entries.map { it.wireName }.toSet(),
        )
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

    // endregion

    // region timeouts and failure messages

    @Test
    fun defaultTimeoutsFollowTheProtocol() {
        assertEquals(10_000L, PluginScriptProtocol.defaultTimeoutMs(PluginKind.Info))
        assertEquals(30_000L, PluginScriptProtocol.defaultTimeoutMs(PluginKind.PanelLoad))
        // User-triggered contributions run in the background registry or a session: no cap.
        for (kind in listOf(
            PluginKind.Action, PluginKind.PanelSubmit,
            PluginKind.RuntimeCreate, PluginKind.RuntimeStart, PluginKind.RuntimeStop,
            PluginKind.RuntimeStatus, PluginKind.TaskRun,
            PluginKind.ServiceStart, PluginKind.ServiceStop,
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
        val guestPlugin = "$prefix/opt/zerotermux/plugins/dev.example.mirror"
        val guestData = "$prefix/var/lib/zerotermux/plugins/dev.example.mirror"

        // The plugin binds follow the bind containing them — the Termux prefix —
        // and precede the session's own binds: a later ancestor mount would cover
        // them, and a later sibling under opt/zerotermux would shadow zt.sh the
        // way PRoot's parent materialization exposed the real rootfs directory.
        val prefixBind = "$filesDir/environments/7/usr:$prefix"
        val prefixBindIndex = args.indexOf(prefixBind)
        assertTrue(prefixBindIndex > 0)
        assertEquals(
            listOf(
                "-b", "${plugin().dir}:$guestPlugin",
                "-b", "${plugin().dataDir}:$guestData",
            ),
            args.subList(prefixBindIndex + 1, prefixBindIndex + 5),
        )
        val ztBind = "$filesDir/zerotermux/lib:$prefix/opt/zerotermux/lib"
        assertTrue(args.indexOf(ztBind) > prefixBindIndex + 4)
        // PRoot has no read-only bind, so the plugin directory is bound plainly.
        assertFalse(bindSpecs(args).any { it.endsWith(":ro") })
        // The ZT_PLUGIN_* pairs join the environment after the standard pairs.
        assertEquals(
            listOf(
                "ZT_PLUGIN_DIR=$guestPlugin",
                "ZT_PLUGIN_DATA=$guestData",
                "ZT_PLUGIN_ID=dev.example.mirror",
            ),
            args.subList(args.size - 5, args.size - 2),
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
    private fun processAlive(pid: String): Boolean = runCatching {
        ProcessBuilder("kill", "-0", pid).start().waitFor() == 0
    }.getOrDefault(false)

    /** Whether the spawn wrapper can put the engine in its own session on this host. */
    private fun setsidAvailable(): Boolean = runCatching {
        ProcessBuilder("sh", "-c", "command -v setsid >/dev/null 2>&1")
            .start().waitFor() == 0
    }.getOrDefault(false)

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
        )
    }

    private fun dirFile(dir: File, name: String): File = File(dir, name)

    private fun killPids(vararg pids: String) {
        pids.filter { it.isNotBlank() }.forEach {
            ProcessBuilder("kill", "-9", it).start().waitFor()
        }
    }

    @Test
    fun suSpecTimeoutKillsTheSessionThroughSu() = runBlocking {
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
                logged.contains("kill -15") || logged.contains("kill -9"),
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
        // The fake su swallows every `kill` line, so SIGKILL changes nothing:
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
                "grep -v '^kill ' | /bin/sh",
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
        // The fake su passes the launch script through but refuses anything
        // starting with `kill` — a revoked or broken su must surface the same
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
                    "  kill*) echo refused >&2; exit 1 ;;\n" +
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
        // The su shell's preamble records `<engine pid> <start time>` before its
        // `exec`; Spawned latches them so the root kill sweep can name the engine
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
