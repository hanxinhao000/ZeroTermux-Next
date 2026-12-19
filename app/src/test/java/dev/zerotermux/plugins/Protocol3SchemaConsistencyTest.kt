package dev.zerotermux.plugins

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.networknt.schema.JsonSchemaFactory
import com.networknt.schema.SpecVersion
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.URI

/**
 * Keeps doc/schema/protocol3 in step with the protocol 3 method list. Every file must be a valid
 * JSON Schema (its params and result too), and there must be exactly one file per method, named
 * after it, with the kind the protocol gives it. The list is the protocol specification's method
 * table (section 2.12), with the host API (4.3) and the contribution calls (3.8) it summarizes.
 */
class Protocol3SchemaConsistencyTest {

    private fun repoFile(vararg candidates: String): File =
        candidates.map(::File).firstOrNull { it.exists() }
            ?: throw AssertionError("none of ${candidates.joinToString()} found")

    private fun docDir(path: String): File = repoFile("../doc/$path", "doc/$path")

    private val mapper = ObjectMapper()
    private val factory = JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012)

    /** The 2020-12 meta-schema, bundled with the validator, so a schema is checked offline. */
    private val metaSchema by lazy {
        factory.getSchema(URI.create("https://json-schema.org/draft/2020-12/schema"))
    }

    /** Method name to its kind: request (needs a response) or notification. */
    private val methods: Map<String, String> = mapOf(
        "initialize" to "request",
        "initialized" to "notification",
        "host/changed" to "notification",
        "shutdown" to "request",
        "exit" to "notification",
        "\$/cancel" to "notification",
        "hook/invoke" to "request",
        "hook/next" to "request",
        "intercept/before" to "request",
        "intercept/after" to "request",
        "region/notify" to "notification",
        "region/suspended" to "notification",
        "region/resumed" to "notification",
        "region/register" to "request",
        "region/unregister" to "request",
        "surface/update" to "request",
        "surface/activate" to "request",
        "stream/chunk" to "notification",
        "stream/ended" to "notification",
        "action/run" to "request",
        "info/get" to "request",
        "panel/load" to "request",
        "panel/submit" to "request",
        "ui/load" to "request",
        "ui/event" to "request",
        "ui/update" to "request",
        "ui/closed" to "notification",
        "data/load" to "request",
        "mcp/call" to "request",
        "export/call" to "request",
        "runtime/create" to "request",
        "runtime/start" to "request",
        "runtime/stop" to "request",
        "runtime/status" to "request",
        "task/run" to "request",
        "service/start" to "request",
        "service/stop" to "request",
        "status/start" to "request",
        "run/progress" to "notification",
        "run/status" to "notification",
        "run/open" to "notification",
        "status/line" to "notification",
        "environment/get" to "request",
        "environment/list" to "request",
        "session/get" to "request",
        "session/list" to "request",
        "phone/notify" to "request",
        "phone/readClipboard" to "request",
        "phone/writeClipboard" to "request",
        "phone/share" to "request",
        "phone/open" to "request",
        "phone/pickFile" to "request",
        "phone/saveFile" to "request",
        "phone/vibrate" to "request",
        "secret/get" to "request",
        "storage/get" to "request",
        "storage/set" to "request",
        "storage/delete" to "request",
        "storage/list" to "request",
        "plugin/call" to "request",
        "event/subscribe" to "request",
        "event/unsubscribe" to "request",
        "event/notify" to "notification",
        "event/dropped" to "notification",
        "log/write" to "notification",
    )

    /** The file name of a method: `$/` is dropped and each `/` becomes a `.`. */
    private fun fileNameFor(method: String): String =
        method.removePrefix("\$/").replace("/", ".") + ".json"

    private fun protocolFiles(): List<File> =
        docDir("schema/protocol3").listFiles { file -> file.name.endsWith(".json") }!!.sortedBy { it.name }

    private fun assertValidSchema(name: String, node: JsonNode) {
        val errors = metaSchema.validate(node)
        assertTrue("$name is not a valid JSON Schema: $errors", errors.isEmpty())
    }

    @Test
    fun everyFileIsAValidSchemaIncludingParamsAndResult() {
        val files = protocolFiles()
        assertTrue("doc/schema/protocol3 has no files", files.isNotEmpty())
        for (file in files) {
            val document = mapper.readTree(file.readText())
            assertValidSchema(file.name, document)
            for (part in listOf("params", "result")) {
                val node = document.get(part) ?: continue
                assertValidSchema("${file.name} $part", node)
            }
        }
    }

    @Test
    fun filesAreExactlyTheProtocolMethods() {
        val files = protocolFiles()
        val expectedNames = methods.keys.map(::fileNameFor).sorted()
        assertEquals(
            "doc/schema/protocol3 must hold exactly one file per method",
            expectedNames,
            files.map { it.name },
        )
        for (file in files) {
            val document = mapper.readTree(file.readText())
            val method = document.get("method").asText()
            assertEquals("${file.name} names the wrong method", fileNameFor(method), file.name)
            val kind = methods[method] ?: throw AssertionError("${file.name} names unknown method $method")
            assertEquals("${file.name} has the wrong kind", kind, document.get("kind").asText())
            assertEquals(
                "${file.name} must carry a result only when it is a request",
                kind == "request",
                document.has("result"),
            )
            assertTrue("${file.name} has no params", document.has("params"))
        }
    }
}
