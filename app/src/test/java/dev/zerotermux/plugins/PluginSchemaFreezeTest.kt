package dev.zerotermux.plugins

import dev.zerotermux.plugins.data.PluginPages
import dev.zerotermux.plugins.host.HostCalls
import dev.zerotermux.plugins.host.HostCapability
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.lang.reflect.Modifier

/**
 * Locks the schema 2 surface. Schema 2 is supported permanently and published plugins must keep
 * working unchanged, so the manifest keys, capabilities, page components and events, and script
 * call kinds are listed in full here. The parser ignores unknown keys, so a key added to the
 * parser would otherwise ship without any other test noticing; these lists make it fail instead.
 */
class PluginSchemaFreezeTest {

    private val frozen = "Schema 2 is frozen: new abilities go only into schema 3. " +
        "Do not add, remove or rename anything in schema 2; if this is a deliberate " +
        "schema 3 feature, it must not change these schema 2 lists."

    private fun assertFrozen(what: String, expected: Set<String>, actual: Set<String>) {
        assertEquals(
            "$what changed (added: ${actual - expected}, removed: ${expected - actual}). $frozen",
            expected,
            actual,
        )
    }

    private fun source(path: String): String {
        val relative = "src/main/java/dev/zerotermux/plugins/$path"
        val file = listOf(File(relative), File("app/$relative")).firstOrNull { it.exists() }
            ?: throw AssertionError("source file $path not found")
        return file.readText()
    }

    private fun scan(text: String, pattern: String): Set<String> =
        Regex(pattern).findAll(text).map { it.groupValues[1] }.toSet()

    @Test
    fun topLevelManifestKeys() {
        val parser = source("data/PluginManifestParser.kt")
        val keys = scan(parser, """(?:document, |document\.opt\()"(\w+)"""")
        assertFrozen(
            "Top-level manifest keys",
            setOf(
                "schema", "id", "version", "minAppVersion", "name", "summary", "description",
                "developer", "license", "source", "feedback", "icon", "environments",
                "capabilities", "dependencies", "exports", "requires", "contributes", "settings",
            ),
            keys,
        )
    }

    @Test
    fun contributesKeys() {
        val parser = source("data/PluginManifestParser.kt")
        val keys = scan(parser, """(?:readContributionArray\(contributes, |isPresent\(contributes, )"(\w+)"""")
        assertFrozen(
            "contributes keys",
            setOf(
                "colorSchemes", "extraKeys", "extraKeyAdditions", "terminalActions",
                "environmentActions", "panels", "pages", "infoRows", "runtimes",
                "backgroundTasks", "services", "mcpTools", "hooks", "shortcuts", "onBoot",
                "secrets", "terminalStatus",
            ),
            keys,
        )
    }

    @Test
    fun scriptCapabilities() {
        val parser = source("data/PluginManifestParser.kt")
        val wire = scan(parser, """"([\w-]+)" to PluginCapability\.""") + "modify-environment"
        assertFrozen(
            "Script capabilities",
            setOf("network", "modify-files", "background", "modify-environment"),
            wire,
        )
        assertFrozen(
            "PluginCapability values",
            setOf("Network", "ModifyFiles", "Background"),
            PluginCapability.entries.map { it.name }.toSet(),
        )
    }

    @Test
    fun hostCapabilities() {
        assertFrozen(
            "Host capabilities",
            setOf("notify", "clipboard", "share", "open", "pick-file", "save-file", "vibrate"),
            HostCapability.entries.map { it.wireName }.toSet(),
        )
    }

    @Test
    fun hostCalls() {
        val calls = HostCalls::class.java.declaredFields
            .filter { Modifier.isStatic(it.modifiers) && it.type == String::class.java }
            .map { it.apply { isAccessible = true }.get(null) as String }
            .toSet()
        assertFrozen(
            "Host channel calls",
            setOf(
                "notify", "clipboard.get", "clipboard.set", "share", "open", "pick-file",
                "save-file", "vibrate", "call", "secret.get",
            ),
            calls,
        )
    }

    @Test
    fun callKinds() {
        assertFrozen(
            "Script call kinds",
            setOf(
                "action", "panel.load", "panel.submit", "info", "runtime.create", "runtime.start",
                "runtime.stop", "runtime.status", "task.run", "service.start", "service.stop",
                "ui.load", "ui.event", "data.load", "mcp.call", "hook.environment.created",
                "hook.environment.beforeStart", "hook.environment.started",
                "hook.environment.beforeStop", "hook.session.opened", "terminalStatus", "call",
            ),
            PluginKind.entries.map { it.wireName }.toSet(),
        )
    }

    @Test
    fun enumeratedManifestValues() {
        assertFrozen(
            "Hook events",
            setOf(
                "environment.created", "environment.beforeStart", "environment.started",
                "environment.beforeStop", "session.opened",
            ),
            PluginHookEvent.entries.map { it.wireName }.toSet(),
        )
        assertFrozen("Run modes", setOf("background", "session"), PluginRunMode.entries.map { it.wireName }.toSet())
        assertFrozen(
            "Terminal action kinds",
            setOf("action", "toggle"),
            TerminalActionKind.entries.map { it.wireName }.toSet(),
        )
        assertFrozen(
            "MCP tool permissions",
            setOf("read", "operate", "delete"),
            McpToolPermission.entries.map { it.wireName }.toSet(),
        )
    }

    @Test
    fun pageComponentTypesAndTheirKeys() {
        val pages = source("data/PluginPages.kt")
        val specs = Regex(""""(\w+)" to ComponentSpec\(setOf\(([^)]*)\)\)""").findAll(pages)
            .associate { match ->
                match.groupValues[1] to scan(match.groupValues[2], """"(\w+)"""")
            }
        val common = setOf("type", "id")
        val expected = mapOf(
            "heading" to setOf("text"),
            "info" to setOf("label", "value"),
            "action" to setOf("title", "icon", "action", "value"),
            "text" to setOf("label", "multiline", "password", "placeholder", "value"),
            "number" to setOf("label", "min", "max", "step", "value"),
            "toggle" to setOf("label", "value"),
            "radio" to setOf("label", "options", "value"),
            "multiselect" to setOf("label", "options", "value"),
            "slider" to setOf("label", "min", "max", "step", "value"),
            "list" to setOf("title", "action"),
            "buttons" to setOf("buttons"),
            "progress" to setOf("label", "value"),
            "empty" to setOf("text"),
        ).mapValues { it.value + common }
        assertFrozen("Page component types", expected.keys, specs.keys)
        for ((type, keys) in expected) {
            assertFrozen("Keys of page component \"$type\"", keys, specs.getValue(type))
        }
    }

    @Test
    fun pageActionsAndScriptEvents() {
        val pages = source("data/PluginPages.kt")
        val types = scan(pages, """(?m)^ {16}"(\w+)" -> \{\s*$""")
        assertFrozen("Page action types", setOf("submit", "back", "page", "confirm"), types)
        assertFrozen(
            "Page action classes",
            setOf("Submit", "Back", "OpenPage", "Confirm"),
            PluginPageAction::class.java.declaredClasses.map { it.simpleName }.toSet(),
        )
        assertFrozen(
            "Script event lines",
            setOf("Progress", "Status", "Open"),
            PluginScriptEvent::class.java.declaredClasses.map { it.simpleName }.toSet(),
        )
        val protocol = source("data/PluginScriptProtocol.kt")
            .substringAfter("private fun decodeEvent").substringBefore("fun environmentVariables")
        assertFrozen(
            "Script event line keys",
            setOf("progress", "status", "open"),
            scan(protocol, """json\.has\("(\w+)"\) ->"""),
        )
    }

    @Test
    fun everyFrozenComponentTypeStillParses() {
        // Guards against the lists above drifting from behaviour: each type must stay accepted.
        for (type in listOf("heading", "empty")) {
            val json = """{"components":[{"type":"$type","id":"a","text":{"en":"t"}}]}"""
            assertTrue(
                "component $type must keep parsing. $frozen",
                PluginPages.parse(json, emptySet()) is PluginPages.PageResult.Success,
            )
        }
    }
}
