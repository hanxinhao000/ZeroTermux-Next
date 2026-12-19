package dev.zerotermux.plugins

import dev.zerotermux.environment.OsReleaseInfo
import dev.zerotermux.environment.RuntimeKind
import dev.zerotermux.plugins.data.PluginLifecycleHooks
import dev.zerotermux.plugins.data.PluginPackages
import dev.zerotermux.plugins.data.PluginPackages.PackageResult
import dev.zerotermux.plugins.data.PluginScriptProtocol
import dev.zerotermux.plugins.data.SERVICE_START_RESPONSE_TIMEOUT_MS
import dev.zerotermux.plugins.data.SERVICE_STOP_TIMEOUT_MS
import dev.zerotermux.plugins.data.parsePluginManifest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeFalse
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.lang.reflect.Modifier

/**
 * Compatibility golden test (plugin v3 plan, P0-3): every package in the compatibility
 * corpus (`plugin-compat/official`, `plugin-compat/regression`) is parsed, and four things
 * are compared with the files under `plugin-compat/golden`, one file per package:
 *
 * 1. `manifest`: the parsed manifest as a stable tree (fields sorted by name, sets sorted).
 * 2. `declaredChanges`: the output of `declaredChanges` item by item (what the install
 *    dialog lists), plus `hasScriptContributions` and `dataOnly`.
 * 3. `requests`: for every call kind the package can trigger, the protocol 2 request JSON
 *    (compared as a parsed structure, because org.json on the JVM does not keep key order;
 *    the byte order on a device is a job for an instrumented test) and the `ZT_*` variables,
 *    built from a fixed fake environment and fixed fake terminal settings.
 * 4. `limits`: the default timeout of each triggered kind and the output limits.
 *
 * `_protocol-limits.json` holds the whole timeout table and every limit constant once.
 *
 * Default runs only compare. A difference means schema 2 behavior changed; an intended
 * change must update the golden files in the same commit and say why in the message.
 *
 * Regenerating the golden files (rewrites the files in the source tree, then review the diff):
 *
 *     ZT_COMPAT_WRITE_GOLDEN=1 ./gradlew :app:cleanTestDebugUnitTest :app:testDebugUnitTest \
 *         --tests 'dev.zerotermux.plugins.PluginCompatibilityTest'
 *
 * The system property `zt.compat.writeGolden=true` does the same when the test JVM gets it
 * (for example from an IDE run configuration). Gradle does not forward `-D` from the command
 * line to test workers, which is why the environment variable exists. `cleanTest...` is
 * needed because the variable is not a Gradle input and an up-to-date test task would skip.
 */
class PluginCompatibilityTest {

    private val writeMode: Boolean =
        System.getenv("ZT_COMPAT_WRITE_GOLDEN") == "1" || System.getProperty("zt.compat.writeGolden") == "true"

    private val compatRoot: File = File(
        checkNotNull(javaClass.classLoader?.getResource("plugin-compat")) {
            "plugin-compat is missing from the test resources"
        }.toURI(),
    )

    private class Corpus(val name: String, val file: File)

    private val corpus: List<Corpus> by lazy {
        val official = File(compatRoot, "official").listFiles { f -> f.isDirectory }.orEmpty()
            .flatMap { dir -> dir.listFiles { f -> f.extension == "ztplugin" }.orEmpty().map { dir.name to it } }
            .map { (id, file) -> Corpus("$id-${file.nameWithoutExtension}", file) }
        val regression = File(compatRoot, "regression").listFiles { f -> f.extension == "ztplugin" }.orEmpty()
            .map { Corpus(it.nameWithoutExtension, it) }
        (official + regression).sortedBy { it.name }
    }

    private class Built(val manifest: PluginManifest, val sections: Map<String, Any?>)

    private fun build(entry: Corpus): Built {
        val result = PluginPackages.inspect(entry.file) { parsePluginManifest(it, APP_VERSION) }
        assertTrue("${entry.name} was rejected by the package check: $result", result is PackageResult.Success)
        val manifest = (result as PackageResult.Success).manifest
        val kinds = triggeredCalls(manifest)
        val sections = linkedMapOf<String, Any?>(
            "manifest" to dump(manifest),
            "declaredChanges" to changesTree(manifest),
            "requests" to kinds.associate { it.key to requestTree(manifest, it) },
            "limits" to limitsTree(kinds),
        )
        return Built(manifest, sections)
    }

    private fun goldenText(entry: Corpus): String = renderSections(build(entry).sections)

    // --- Tests ---

    @Test
    fun corpusHasEveryPackage() {
        assertEquals(
            listOf(
                "dev.zerotermux.locale-1.0.2", "dev.zerotermux.locale-1.0.3",
                "dev.zerotermux.mirrors-1.2.0", "dev.zerotermux.mirrors-1.2.1",
                "dev.zerotermux.shell-1.0.0", "dev.zerotermux.shell-1.0.1",
                "dev.zerotermux.termux-config-1.0.0", "dev.zerotermux.termux-config-1.0.1",
                "dev.zerotermux.test.dependency-1.0.0", "dev.zerotermux.test.everything-1.0.0",
            ),
            corpus.map { it.name },
        )
    }

    @Test
    fun goldenFilesMatchTheCorpus() {
        assumeFalse("regenerating golden files", writeMode)
        val expected = (corpus.map { "${it.name}.json" } + LIMITS_FILE).sorted()
        val actual = goldenDir()?.listFiles { f -> f.extension == "json" }.orEmpty().map { it.name }.sorted()
        assertEquals(
            "golden files do not match the corpus (a package without a golden file, or a golden file without a " +
                "package). Regenerate as described at the top of PluginCompatibilityTest.",
            expected,
            actual,
        )
    }

    @Test
    fun parsedManifestsMatchGolden() = compareSection("manifest")

    @Test
    fun declaredChangesMatchGolden() = compareSection("declaredChanges")

    @Test
    fun requestsAndEnvironmentVariablesMatchGolden() = compareSection("requests")

    @Test
    fun timeoutsAndOutputLimitsMatchGolden() {
        compareSection("limits")
        assumeFalse("regenerating golden files", writeMode)
        val differences = diff("limits", readGolden(LIMITS_FILE), normalize(JSONObject(renderTree(protocolLimitsTree()))))
        if (differences.isNotEmpty()) fail(failureMessage(LIMITS_FILE, differences))
    }

    @Test
    fun regenerateGoldenFiles() {
        assumeTrue("set ZT_COMPAT_WRITE_GOLDEN=1 to rewrite the golden files", writeMode)
        val dir = File("src/test/resources/plugin-compat/golden")
        assertTrue("run from the app module so the source tree is found: ${dir.absolutePath}", dir.parentFile.isDirectory)
        dir.mkdirs()
        dir.listFiles { f -> f.extension == "json" }.orEmpty().forEach { it.delete() }
        for (entry in corpus) File(dir, "${entry.name}.json").writeText(goldenText(entry), Charsets.UTF_8)
        File(dir, LIMITS_FILE).writeText(renderTree(protocolLimitsTree()), Charsets.UTF_8)
    }

    private fun compareSection(section: String) {
        assumeFalse("regenerating golden files", writeMode)
        val problems = mutableListOf<String>()
        for (entry in corpus) {
            val golden = goldenFile("${entry.name}.json")
            if (golden == null) {
                problems += "${entry.name}: no golden file; regenerate as described in PluginCompatibilityTest"
                continue
            }
            val actual = normalize(JSONObject(goldenText(entry))) as Map<*, *>
            val expected = (normalize(JSONObject(golden.readText(Charsets.UTF_8))) as Map<*, *>)[section]
            val differences = diff(section, expected, actual[section])
            if (differences.isNotEmpty()) problems += failureMessage(entry.name, differences)
        }
        if (problems.isNotEmpty()) fail(problems.joinToString("\n\n"))
    }

    // --- Golden files ---

    private fun goldenDir(): File? =
        javaClass.classLoader?.getResource("plugin-compat/golden")?.let { File(it.toURI()) }

    private fun goldenFile(name: String): File? = goldenDir()?.let { File(it, name) }?.takeIf { it.isFile }

    private fun readGolden(name: String): Any? {
        val file = goldenFile(name) ?: throw AssertionError("no golden file $name; regenerate as described in PluginCompatibilityTest")
        return normalize(JSONObject(file.readText(Charsets.UTF_8)))
    }

    private fun failureMessage(name: String, differences: List<Difference>): String = buildString {
        append("Compatibility golden mismatch for package $name: ${differences.size} difference(s).\n")
        for (d in differences.take(MAX_REPORTED)) {
            append("  item ${d.path}\n    expected: ${d.expected}\n    actual:   ${d.actual}\n")
        }
        if (differences.size > MAX_REPORTED) append("  ... ${differences.size - MAX_REPORTED} more\n")
        append("If the change is intended, regenerate the golden files and explain why in the commit message.")
    }

    // --- Sections ---

    private fun changesTree(manifest: PluginManifest): Any? {
        val changes = declaredChanges(manifest)
        return linkedMapOf(
            "ui" to changes.ui.map { it.name },
            "exec" to changes.exec.map { it.name },
            "hostCapabilities" to changes.hostCapabilities.map { it.name },
            "hasScriptContributions" to manifest.hasScriptContributions,
            "dataOnly" to manifest.dataOnly,
        )
    }

    /** One request the package can cause: [key] names it in the golden file. */
    private class Call(val key: String, val kind: PluginKind, val terminal: Boolean, val session: Boolean)

    /** The call kinds the manifest's contributions can cause, mirroring the app's call sites. */
    private fun triggeredCalls(manifest: PluginManifest): List<Call> {
        val c = manifest.contributions
        val calls = mutableListOf<Call>()
        fun add(kind: PluginKind, terminal: Boolean = false, session: Boolean = false, key: String = kind.wireName) {
            calls += Call(key, kind, terminal, session)
        }
        if (c.colorSchemes.any { it.script != null } || c.extraKeys.any { it.script != null }) {
            add(PluginKind.DataLoad, terminal = true, session = true)
        }
        if (c.terminalActions.any { it.script != null } ||
            c.extraKeyAdditions.any { a -> a.keys.any { it is ExtraKeySpec.Script } }
        ) {
            add(PluginKind.Action, terminal = true, session = true)
        }
        if (c.environmentActions.any { it.script != null }) add(PluginKind.Action, key = "action@environment")
        if (c.panels.isNotEmpty()) {
            add(PluginKind.PanelLoad)
            add(PluginKind.PanelSubmit)
        }
        if (c.pages.isNotEmpty()) {
            add(PluginKind.UiLoad)
            add(PluginKind.UiEvent)
        }
        if (c.infoRows.isNotEmpty()) add(PluginKind.Info)
        if (c.runtimes.isNotEmpty()) {
            add(PluginKind.RuntimeCreate)
            add(PluginKind.RuntimeStart)
            add(PluginKind.RuntimeStop)
            add(PluginKind.RuntimeStatus)
        }
        if (c.backgroundTasks.isNotEmpty() || c.onBoot.isNotEmpty()) add(PluginKind.TaskRun)
        if (c.services.isNotEmpty()) {
            add(PluginKind.ServiceStart)
            add(PluginKind.ServiceStop)
        }
        if (c.mcpTools.isNotEmpty()) add(PluginKind.McpCall)
        for (event in PluginHookEvent.entries) {
            if (event !in c.hooks) continue
            add(hookKind(event), session = event == PluginHookEvent.SessionOpened)
        }
        if (c.terminalStatus != null) add(PluginKind.TerminalStatus, session = true)
        if (manifest.exports.isNotEmpty()) add(PluginKind.Call)
        return calls
    }

    private fun hookKind(event: PluginHookEvent): PluginKind = when (event) {
        PluginHookEvent.EnvironmentCreated -> PluginKind.HookEnvironmentCreated
        PluginHookEvent.EnvironmentBeforeStart -> PluginKind.HookEnvironmentBeforeStart
        PluginHookEvent.EnvironmentStarted -> PluginKind.HookEnvironmentStarted
        PluginHookEvent.EnvironmentBeforeStop -> PluginKind.HookEnvironmentBeforeStop
        PluginHookEvent.SessionOpened -> PluginKind.HookSessionOpened
    }

    private fun requestTree(manifest: PluginManifest, call: Call): Any? {
        val request = PluginRequest(
            kind = call.kind,
            locale = FAKE_LOCALE,
            environment = fakeEnvironment(manifest),
            values = sampleValues(call.kind),
            terminal = if (call.terminal) FAKE_TERMINAL else null,
            session = if (call.session) FAKE_SESSION else null,
        )
        return linkedMapOf(
            "json" to JSONObject(PluginScriptProtocol.encodeRequest(request)),
            "env" to PluginScriptProtocol.environmentVariables(request),
        )
    }

    /** The environment a package's scripts run in: Termux for Termux-only plugins, PRoot otherwise. */
    private fun fakeEnvironment(manifest: PluginManifest): PluginEnvironmentInfo {
        val words = manifest.environments
        if (words != null && words == setOf("termux")) {
            return PluginEnvironmentInfo(FAKE_ENV_ID, OsReleaseInfo.TERMUX, RuntimeKind.Termux, root = false)
        }
        val osId = words.orEmpty().filter { it != "termux" }.minOrNull() ?: "debian"
        return PluginEnvironmentInfo(
            FAKE_ENV_ID,
            OsReleaseInfo(id = osId, idLike = listOf("fake-like"), versionId = "1.0"),
            RuntimeKind.PRoot,
            root = true,
        )
    }

    /** Values per kind in the shapes the app's call sites pass; one entry exercises the `ZT_VALUE_` rules. */
    private fun sampleValues(kind: PluginKind): Map<String, Any?> = when (kind) {
        PluginKind.PanelSubmit -> linkedMapOf(
            "name" to "demo",
            "enabled" to true,
            "count" to 3,
            "ratio" to 1.5,
            "nested" to mapOf("a" to listOf(1, 2)),
            "bad-key" to "ignored by ZT_VALUE",
            "empty" to null,
        )
        PluginKind.UiEvent -> pluginPageEvent("save", mapOf("name" to "demo", "enabled" to false), "row-1")
        PluginKind.McpCall -> linkedMapOf("query" to "demo", "limit" to 5)
        PluginKind.Call -> linkedMapOf("text" to "hello")
        else -> emptyMap()
    }

    private fun limitsTree(calls: List<Call>): Any? = linkedMapOf(
        "defaultTimeoutMsByKind" to calls.associate { it.key to PluginScriptProtocol.defaultTimeoutMs(it.kind) },
        "maxOutputBytes" to PluginScriptProtocol.DEFAULT_MAX_OUTPUT,
        "stderrTailBytes" to PluginScriptProtocol.STDERR_TAIL_BYTES,
        "protocolVersion" to PluginScriptProtocol.PROTOCOL_VERSION,
    )

    /**
     * The whole timeout table and every limit constant. The private ones are read by name so a
     * rename or a changed value fails here instead of passing unnoticed.
     */
    private fun protocolLimitsTree(): Any? = linkedMapOf(
        "protocolVersion" to PluginScriptProtocol.PROTOCOL_VERSION,
        "defaultTimeoutMsByKind" to PluginKind.entries.associate { it.wireName to PluginScriptProtocol.defaultTimeoutMs(it) },
        "constants" to linkedMapOf(
            "DEFAULT_MAX_OUTPUT" to PluginScriptProtocol.DEFAULT_MAX_OUTPUT.toLong(),
            "STDERR_TAIL_BYTES" to PluginScriptProtocol.STDERR_TAIL_BYTES.toLong(),
            "KILL_GRACE_MS" to PluginScriptProtocol.KILL_GRACE_MS,
            "CANCEL_GRACE_MS" to PluginScriptProtocol.CANCEL_GRACE_MS,
            "HOOK_TIMEOUT_MS" to PluginLifecycleHooks.HOOK_TIMEOUT_MS,
            "SERVICE_START_RESPONSE_TIMEOUT_MS" to SERVICE_START_RESPONSE_TIMEOUT_MS,
            "SERVICE_STOP_TIMEOUT_MS" to SERVICE_STOP_TIMEOUT_MS,
            "BOOT_SCRIPT_TIMEOUT_MS" to privateLong("dev.zerotermux.plugins.data.PluginBoot", "BOOT_SCRIPT_TIMEOUT_MS"),
            "TASK_TIMEOUT_MS" to privateLong("dev.zerotermux.plugins.data.PluginTasks", "TASK_TIMEOUT_MS"),
            "INTER_PLUGIN_CALL_TIMEOUT_MS" to
                privateLong("dev.zerotermux.plugins.data.PluginRuntime", "INTER_PLUGIN_CALL_TIMEOUT_MS"),
            "ROOT_KILL_TIMEOUT_MS" to privateLong("dev.zerotermux.plugins.data.PluginScriptRunner", "ROOT_KILL_TIMEOUT_MS"),
        ),
    )

    private fun privateLong(className: String, field: String): Long {
        val f = Class.forName(className).getDeclaredField(field)
        f.isAccessible = true
        return (f.get(null) as Number).toLong()
    }

    // --- Stable tree of a manifest ---

    /**
     * A manifest value as a JSON-like tree: data classes by their fields sorted by name (a
     * sealed variant also names its type), enums by name, sets sorted. A type this does not
     * know fails, so a new kind of field cannot slip out of the golden files.
     */
    private fun dump(value: Any?): Any? = when (value) {
        null -> null
        is String, is Boolean, is Int, is Long -> value
        is Double, is Float -> (value as Number).toDouble()
        is Enum<*> -> value.name
        is Map<*, *> -> value.entries.associate { (k, v) -> keyName(k) to dump(v) }
        is Set<*> -> value.map { dump(it) }.sortedBy { renderTree(it) }
        is Iterable<*> -> value.map { dump(it) }
        else -> {
            val type = value.javaClass
            check(type.declaredMethods.any { it.name == "copy" }) { "PluginCompatibilityTest cannot dump ${type.name}" }
            val fields = linkedMapOf<String, Any?>()
            if (type.interfaces.isNotEmpty()) fields["@type"] = type.simpleName
            for (field in type.declaredFields.filter { !Modifier.isStatic(it.modifiers) && !it.isSynthetic }) {
                field.isAccessible = true
                fields[field.name] = dump(field.get(value))
            }
            fields
        }
    }

    private fun keyName(key: Any?): String = if (key is Enum<*>) key.name else key.toString()

    // --- Canonical text and comparison ---

    private fun renderSections(sections: Map<String, Any?>): String = renderTree(sections)

    /** Indented JSON with sorted keys; arrays of scalars stay on one line so diffs are short. */
    private fun renderTree(value: Any?): String = StringBuilder().also { render(value, 0, it) }.append('\n').toString()

    private fun render(value: Any?, depth: Int, out: StringBuilder) {
        val pad = "  ".repeat(depth + 1)
        val closePad = "  ".repeat(depth)
        when (value) {
            null, JSONObject.NULL -> out.append("null")
            is String -> out.append(JSONObject.quote(value))
            is Boolean, is Int, is Long -> out.append(value.toString())
            is Number -> out.append(JSONObject.numberToString(value))
            is JSONObject -> render(normalize(value), depth, out)
            is JSONArray -> render(normalize(value), depth, out)
            is Map<*, *> -> {
                if (value.isEmpty()) {
                    out.append("{}")
                    return
                }
                out.append("{\n")
                val keys = value.keys.map { it.toString() }.sorted()
                keys.forEachIndexed { index, key ->
                    out.append(pad).append(JSONObject.quote(key)).append(": ")
                    render(value.entries.first { it.key.toString() == key }.value, depth + 1, out)
                    out.append(if (index < keys.lastIndex) ",\n" else "\n")
                }
                out.append(closePad).append('}')
            }
            is Iterable<*> -> {
                val items = value.toList()
                if (items.isEmpty()) {
                    out.append("[]")
                } else if (items.all { it == null || it is String || it is Number || it is Boolean }) {
                    out.append('[')
                    items.forEachIndexed { i, item ->
                        if (i > 0) out.append(", ")
                        render(item, depth + 1, out)
                    }
                    out.append(']')
                } else {
                    out.append("[\n")
                    items.forEachIndexed { index, item ->
                        out.append(pad)
                        render(item, depth + 1, out)
                        out.append(if (index < items.lastIndex) ",\n" else "\n")
                    }
                    out.append(closePad).append(']')
                }
            }
            else -> error("cannot render ${value.javaClass.name}")
        }
    }

    /** Parsed JSON as plain maps, lists, longs, doubles, strings and null, so both sides compare by value. */
    private fun normalize(value: Any?): Any? = when (value) {
        null, JSONObject.NULL -> null
        is JSONObject -> value.keys().asSequence().toList().sorted().associateWith { normalize(value.get(it)) }
        is JSONArray -> (0 until value.length()).map { normalize(value.get(it)) }
        is Int, is Long -> (value as Number).toLong()
        is Number -> value.toDouble()
        else -> value
    }

    private class Difference(val path: String, val expected: String, val actual: String)

    @Suppress("UNCHECKED_CAST")
    private fun diff(path: String, expected: Any?, actual: Any?): List<Difference> {
        if (expected is Map<*, *> && actual is Map<*, *>) {
            expected as Map<String, Any?>
            actual as Map<String, Any?>
            return (expected.keys + actual.keys).distinct().sorted()
                .flatMap { key ->
                    val e = expected[key]
                    val a = actual[key]
                    when {
                        !expected.containsKey(key) -> listOf(Difference("$path.$key", "(absent)", show(a)))
                        !actual.containsKey(key) -> listOf(Difference("$path.$key", show(e), "(absent)"))
                        else -> diff("$path.$key", e, a)
                    }
                }
        }
        if (expected is List<*> && actual is List<*>) {
            val common = (0 until minOf(expected.size, actual.size)).flatMap { diff("$path[$it]", expected[it], actual[it]) }
            val extra = when {
                expected.size > actual.size ->
                    (actual.size until expected.size).map { Difference("$path[$it]", show(expected[it]), "(absent)") }
                actual.size > expected.size ->
                    (expected.size until actual.size).map { Difference("$path[$it]", "(absent)", show(actual[it])) }
                else -> emptyList()
            }
            return common + extra
        }
        return if (expected == actual) emptyList() else listOf(Difference(path, show(expected), show(actual)))
    }

    private fun show(value: Any?): String {
        val text = renderTree(value).trim()
        return if (text.length > MAX_SHOWN) text.take(MAX_SHOWN) + "..." else text
    }

    private companion object {
        /** Large enough for every package in the corpus; the real version code is irrelevant here. */
        const val APP_VERSION = 10_000
        const val FAKE_LOCALE = "en-US"
        const val FAKE_ENV_ID = 7L
        const val LIMITS_FILE = "_protocol-limits.json"
        const val MAX_REPORTED = 25
        const val MAX_SHOWN = 300

        val FAKE_TERMINAL = PluginTerminalContext(
            colorScheme = PluginTerminalColors(
                foreground = 0xFFD0D0D0.toInt(),
                background = 0xFF101010.toInt(),
                cursor = 0xFFFFFFFF.toInt(),
                // The first entry is translucent so the #AARRGGBB form is covered too.
                ansi = List(16) { if (it == 0) 0x80102030.toInt() else 0xFF000000.toInt() or (it * 0x101010) },
            ),
            extraKeys = listOf(listOf("ESC", "TAB", "CTRL", "ALT"), listOf("UP", "DOWN")),
            fontSize = 14,
            cursorBlink = true,
            scrollbackLines = 2000,
            bellVibrate = false,
        )
        val FAKE_SESSION = PluginSessionContext(title = "Fake session", environmentId = FAKE_ENV_ID)
    }
}
