package dev.zerotermux.plugins.region

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ArrayNode
import com.fasterxml.jackson.databind.node.ObjectNode

/**
 * Renders a [RegionContract] as the machine-readable document kept in doc/schema/regions.
 * It lives with the tests because only the consistency check and the export need it; the
 * app never reads these files.
 */
internal object RegionContractJson {
    private val mapper = ObjectMapper()

    fun fileName(contract: RegionContract): String = "${contract.id}.json"

    fun toNode(contract: RegionContract): ObjectNode = mapper.createObjectNode().apply {
        put("\$schema", "../region-contract.schema.json")
        put("region", contract.id.toString())
        put("name", contract.id.name)
        put("major", contract.id.major)
        put("category", contract.category.wireName)
        put("experimental", contract.experimental)
        put("sensitivity", contract.sensitivity.wireName)
        set<ObjectNode>(
            "behaviors",
            mapper.createObjectNode().also { behaviors ->
                RegionBehavior.entries.filter { it in contract.behaviors }.forEach { behavior ->
                    val terms = contract.behaviors.getValue(behavior)
                    behaviors.putObject(behavior.wireName).apply {
                        put("sensitivity", terms.sensitivity.wireName)
                        put("experimental", terms.experimental)
                    }
                }
            },
        )
        set<ArrayNode>("args", fields(contract.args))
        set<ArrayNode>("result", fields(contract.result))
        set<ArrayNode>(
            "invariants",
            mapper.createArrayNode().also { list ->
                contract.invariants.forEach { invariant ->
                    list.addObject().apply {
                        put("id", invariant.name.replaceFirstChar { it.lowercase() })
                        put("text", invariant.text)
                    }
                }
            },
        )
    }

    fun toText(contract: RegionContract): String = mapper.writer(prettyPrinter())
        .writeValueAsString(toNode(contract)) + "\n"

    private fun prettyPrinter() = com.fasterxml.jackson.core.util.DefaultPrettyPrinter().also {
        // Fixed LF so a checkout on any platform exports byte-identical files.
        val indenter = com.fasterxml.jackson.core.util.DefaultIndenter("  ", "\n")
        it.indentObjectsWith(indenter)
        it.indentArraysWith(indenter)
    }

    private fun fields(fields: List<RegionField>): ArrayNode = mapper.createArrayNode().also { list ->
        fields.forEach { list.add(field(it)) }
    }

    private fun field(field: RegionField): ObjectNode = mapper.createObjectNode().apply {
        put("name", field.name)
        set<JsonNode>("type", type(field.type))
        put("description", field.description)
        put("required", field.required)
        put("access", field.access.wireName)
    }

    private fun type(type: RegionType): ObjectNode = mapper.createObjectNode().apply {
        when (type) {
            RegionType.Text -> put("kind", "text")
            RegionType.Integer -> put("kind", "integer")
            RegionType.Flag -> put("kind", "flag")
            RegionType.Bytes -> put("kind", "bytes")
            RegionType.Localized -> put("kind", "localized")
            RegionType.TextMap -> put("kind", "textMap")
            is RegionType.Choice -> {
                put("kind", "choice")
                set<ArrayNode>("values", mapper.createArrayNode().also { list -> type.values.forEach(list::add) })
            }
            is RegionType.ListOf -> {
                put("kind", "list")
                set<JsonNode>("item", type(type.item))
            }
            is RegionType.Record -> {
                put("kind", "record")
                set<ArrayNode>("fields", fields(type.fields))
            }
            is RegionType.Document -> {
                put("kind", "document")
                put("format", type.format)
            }
        }
    }
}
