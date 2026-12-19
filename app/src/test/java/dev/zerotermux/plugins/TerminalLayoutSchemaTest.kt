package dev.zerotermux.plugins

import com.fasterxml.jackson.databind.ObjectMapper
import com.networknt.schema.JsonSchema
import com.networknt.schema.JsonSchemaFactory
import com.networknt.schema.SpecVersion
import com.networknt.schema.ValidationMessage
import dev.zerotermux.plugins.data.TerminalLayouts
import dev.zerotermux.plugins.data.TerminalLayoutsTest
import dev.zerotermux.plugins.layout.LayoutNodeTypes
import dev.zerotermux.plugins.layout.MAX_LAYOUT_DEPTH
import dev.zerotermux.plugins.layout.MAX_LAYOUT_NODES
import dev.zerotermux.plugins.layout.MAX_LINE_CHILDREN
import dev.zerotermux.plugins.layout.MAX_TABS
import dev.zerotermux.plugins.layout.TERMINAL_LAYOUT_FORMAT
import dev.zerotermux.plugins.layout.TerminalLayoutCheck
import dev.zerotermux.plugins.layout.TerminalLayoutProblem.Kind
import dev.zerotermux.plugins.layout.TerminalLayoutTargets
import dev.zerotermux.plugins.region.RegionContracts
import dev.zerotermux.plugins.region.RegionType
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Keeps doc/schema/terminal-layout.schema.json honest against the layout reader it mirrors and
 * the region contract that carries layouts: the example and the default terminal pass both,
 * documents the app rejects as malformed fail the schema too, the rules JSON Schema cannot
 * express are pinned as the app's alone, and the names and limits the schema lists are the code's.
 */
class TerminalLayoutSchemaTest {

    private fun docFile(path: String): File =
        listOf(File("../doc/$path"), File("doc/$path")).firstOrNull { it.exists() }
            ?: throw AssertionError("doc/$path not found")

    private val schemaFile = docFile("schema/terminal-layout.schema.json")

    private val schema: JsonSchema by lazy {
        JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012).getSchema(schemaFile.inputStream())
    }

    private val mapper = ObjectMapper()

    private fun schemaErrors(json: String): Set<ValidationMessage> = schema.validate(mapper.readTree(json))

    private val targets = TerminalLayoutTargets(pages = setOf("dashboard"))

    private fun check(json: String): TerminalLayoutCheck = TerminalLayouts.check(json, targets)

    private fun document(portrait: String) = """{"format":"terminal-layout@1","portrait":$portrait}"""

    /** A column holding a terminal and [node], so only [node] can be wrong. */
    private fun withTerminal(node: String) =
        document("""{"type":"column","id":"root","children":[{"type":"terminal","id":"term"},$node]}""")

    private fun tabs(child: String) = withTerminal("""{"type":"tabs","id":"side","children":[$child]}""")

    @Test
    fun `the example and the default terminal pass the app and the schema`() {
        listOf(
            "example" to docFile("schema/examples/terminal-layout.example.json").readText(),
            "default terminal" to TerminalLayoutsTest.DEFAULT_TERMINAL,
        ).forEach { (name, json) ->
            val result = check(json)
            assertTrue("$name: the app rejected it: $result", result is TerminalLayoutCheck.Valid)
            assertTrue("$name: the schema rejected it: ${schemaErrors(json)}", schemaErrors(json).isEmpty())
        }
    }

    private val malformed = mapOf(
        "no format" to """{"portrait":{"type":"terminal","id":"t"}}""",
        "later format" to """{"format":"terminal-layout@2","portrait":{"type":"terminal","id":"t"}}""",
        "no portrait" to """{"format":"terminal-layout@1"}""",
        "unknown top-level key" to """{"format":"terminal-layout@1","portrait":{"type":"terminal","id":"t"},"tablet":{}}""",
        "unknown node type" to withTerminal("""{"type":"split","id":"s","children":[{"type":"toolbar","id":"b"}]}"""),
        "style key" to withTerminal("""{"type":"toolbar","id":"b","color":"red"}"""),
        "node not an object" to withTerminal("\"toolbar\""),
        "missing type" to withTerminal("""{"id":"x"}"""),
        "missing id" to withTerminal("""{"type":"toolbar"}"""),
        "uppercase id" to withTerminal("""{"type":"toolbar","id":"Bar"}"""),
        "null id" to withTerminal("""{"type":"toolbar","id":null}"""),
        "container without children" to withTerminal("""{"type":"row","id":"r"}"""),
        "children on a leaf" to withTerminal("""{"type":"toolbar","id":"b","children":[{"type":"spacer","id":"s"}]}"""),
        "zero weight" to withTerminal("""{"type":"spacer","id":"s","weight":0}"""),
        "weight over the limit" to withTerminal("""{"type":"spacer","id":"s","weight":101}"""),
        "null weight" to withTerminal("""{"type":"spacer","id":"s","weight":null}"""),
        "followKeyboard on another leaf" to withTerminal("""{"type":"statusLines","id":"s","followKeyboard":true}"""),
        "followKeyboard not a boolean" to withTerminal("""{"type":"keys","id":"k","followKeyboard":1}"""),
        "pluginPage without page" to withTerminal("""{"type":"pluginPage","id":"p"}"""),
        "label outside tabs" to withTerminal("""{"type":"toolbar","id":"b","label":{"en":"Bar"}}"""),
        "tab without label" to tabs("""{"type":"toolbar","id":"b"}"""),
        "tab label without en" to tabs("""{"type":"toolbar","id":"b","label":{"zh":"工具栏"}}"""),
        "tab label with blank en" to tabs("""{"type":"toolbar","id":"b","label":{"en":" "}}"""),
        "AI bar as a node" to withTerminal("""{"type":"assistantBar","id":"ai"}"""),
    )

    /** The schema never accepts a document the app rejects as malformed. */
    @Test
    fun `what the app rejects as malformed the schema rejects too`() {
        malformed.forEach { (name, json) ->
            assertTrue("$name: the app accepted it", check(json) is TerminalLayoutCheck.Invalid)
            assertTrue("$name: the schema accepted it", schemaErrors(json).isNotEmpty())
        }
    }

    /** A column of [count] nodes in all (at least 3): itself, a terminal, and rows of spacers. */
    private fun many(count: Int): String {
        val children = JSONArray().put(JSONObject().put("type", "terminal").put("id", "term"))
        var remaining = count - 2
        var spacer = 0
        while (remaining > 0) {
            if (remaining == 1) {
                children.put(JSONObject().put("type", "spacer").put("id", "s${spacer++}"))
                remaining = 0
            } else {
                val inRow = minOf(MAX_LINE_CHILDREN, remaining - 1)
                val row = JSONArray()
                repeat(inRow) { row.put(JSONObject().put("type", "spacer").put("id", "s${spacer++}")) }
                children.put(JSONObject().put("type", "row").put("id", "r${children.length()}").put("children", row))
                remaining -= inRow + 1
            }
        }
        return document(JSONObject().put("type", "column").put("id", "root").put("children", children).toString())
    }

    /** A terminal inside columns, [depth] nodes deep counting the terminal. */
    private fun nested(depth: Int): String = document(
        (1 until depth).fold(JSONObject().put("type", "terminal").put("id", "term")) { inner, level ->
            JSONObject().put("type", "column").put("id", "c$level").put("children", JSONArray().put(inner))
        }.toString(),
    )

    /**
     * Rules that need the whole tree, both trees or the plugin's other declarations stay with
     * the app: the schema accepts these documents, the app does not, and for this reason.
     */
    @Test
    fun `rules the schema cannot express are the app's alone`() {
        val appOnly = mapOf(
            Kind.NoTerminal to document("""{"type":"column","id":"root","children":[{"type":"toolbar","id":"b"}]}"""),
            Kind.ExtraTerminal to withTerminal("""{"type":"terminal","id":"term2"}"""),
            Kind.TerminalInTabs to document("""{"type":"tabs","id":"t","children":[{"type":"terminal","id":"term","label":{"en":"Shell"}}]}"""),
            Kind.RepeatedElement to withTerminal("""{"type":"row","id":"r","children":[{"type":"toolbar","id":"a"},{"type":"toolbar","id":"b"}]}"""),
            Kind.DuplicateId to withTerminal("""{"type":"toolbar","id":"root"}"""),
            Kind.IdKindMismatch to """{"format":"terminal-layout@1","portrait":{"type":"column","id":"root","children":[{"type":"terminal","id":"term"},{"type":"toolbar","id":"x"}]},
                "landscape":{"type":"row","id":"root","children":[{"type":"terminal","id":"term"},{"type":"statusLines","id":"x"}]}}""",
            Kind.KeysNotLast to document("""{"type":"column","id":"root","children":[{"type":"keys","id":"k","followKeyboard":true},{"type":"terminal","id":"term"}]}"""),
            Kind.UnknownTarget to withTerminal("""{"type":"pluginPage","id":"p","page":"elsewhere"}"""),
            Kind.TooDeep to nested(MAX_LAYOUT_DEPTH + 1),
            Kind.TooManyNodes to many(MAX_LAYOUT_NODES + 1),
        )
        appOnly.forEach { (kind, json) ->
            val result = check(json)
            assertTrue("$kind: the app accepted it", result is TerminalLayoutCheck.Invalid)
            assertEquals("$kind", listOf(kind), (result as TerminalLayoutCheck.Invalid).problems.map { it.kind })
            assertTrue("$kind: the schema rejected it: ${schemaErrors(json)}", schemaErrors(json).isEmpty())
        }
        assertTrue("the node count fits exactly", check(many(MAX_LAYOUT_NODES)) is TerminalLayoutCheck.Valid)
    }

    /** The schema steers authors to the canonical lowercase `en`, which the app accepts in any case. */
    @Test
    fun `the schema asks for a lowercase en`() {
        val upper = tabs("""{"type":"toolbar","id":"b","label":{"EN":"Bar"}}""")
        assertTrue(check(upper) is TerminalLayoutCheck.Valid)
        assertTrue(schemaErrors(upper).isNotEmpty())
    }

    private val root: JSONObject by lazy { JSONObject(schemaFile.readText()) }

    private fun shapes(): List<JSONObject> = root.getJSONObject("\$defs").getJSONObject("shape").getJSONArray("oneOf").let { array ->
        (0 until array.length()).map(array::getJSONObject)
    }

    private fun JSONObject.typeNames(): List<String> = getJSONObject("properties").getJSONObject("type").let { type ->
        if (type.has("const")) listOf(type.getString("const")) else type.getJSONArray("enum").let { e -> (0 until e.length()).map(e::getString) }
    }

    @Test
    fun `the schema lists the code's format, node types and limits`() {
        assertTrue(schemaFile.readText().contains("2020-12"))
        assertEquals(TERMINAL_LAYOUT_FORMAT, root.getJSONObject("properties").getJSONObject("format").getString("const"))
        assertEquals(LayoutNodeTypes.all, shapes().flatMap { it.typeNames() })
        val counts = shapes().filter { it.getJSONObject("properties").has("children") }.associate { shape ->
            shape.typeNames().first() to shape.getJSONObject("properties").getJSONObject("children").getInt("maxItems")
        }
        assertEquals(mapOf("column" to MAX_LINE_CHILDREN, "tabs" to MAX_TABS), counts)
    }

    @Test
    fun `the region contract carries layouts in this format`() {
        val layouts = RegionContracts.TerminalLayout.result.single { it.name == "layouts" }
        val record = (layouts.type as RegionType.ListOf).item as RegionType.Record
        assertEquals(RegionType.Document(TERMINAL_LAYOUT_FORMAT), record.fields.single { it.name == "tree" }.type)
    }
}
