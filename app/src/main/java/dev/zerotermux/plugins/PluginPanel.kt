package dev.zerotermux.plugins

/**
 * The parsed panel schema file (doc/plugins.md): a form collects values the script
 * receives on panel.submit, a list shows the items panel.load returned and submits
 * the tapped item's id.
 */
internal data class PanelSchema(
    val kind: PanelKind,
    val fields: List<PanelField>,
    /** Label of the submit button; null uses the app's default submit text. */
    val submitLabel: LocalizedText?,
)

internal enum class PanelKind { Form, List }

internal enum class PanelFieldType { Text, Toggle, Choice }

internal data class PanelOption(val value: String, val label: LocalizedText)

internal data class PanelField(
    val key: String,
    val label: LocalizedText,
    val type: PanelFieldType,
    val options: List<PanelOption>,
)

/** One row of a list panel: what the script put in the item's id/title/subtitle fields. */
internal data class PanelItem(val id: String, val title: String, val subtitle: String?)

/** The items panel.load returned, as rows of a list panel. Items without a usable title are skipped. */
internal fun panelItems(items: List<Any?>?): List<PanelItem> {
    if (items == null) return emptyList()
    return items.mapIndexedNotNull { index, item ->
        val map = item as? Map<*, *> ?: return@mapIndexedNotNull null
        fun text(key: String) = (map[key] as? String)?.takeIf { it.isNotBlank() }
        val title = text("title") ?: text("name") ?: text("label") ?: text("id")
            ?: return@mapIndexedNotNull null
        PanelItem(
            id = text("id") ?: index.toString(),
            title = title,
            subtitle = text("subtitle") ?: text("summary") ?: text("description"),
        )
    }
}

/** The form value [field] gets from a panel.load or panel.submit payload, coerced to its type. */
internal fun panelFieldValue(field: PanelField, values: Map<String, Any?>): Any? {
    val raw = values[field.key] ?: return null
    return when (field.type) {
        PanelFieldType.Text -> raw as? String ?: raw.toString()
        PanelFieldType.Toggle -> when (raw) {
            is Boolean -> raw
            is String -> raw.equals("true", ignoreCase = true)
            is Number -> raw.toInt() != 0
            else -> null
        }
        PanelFieldType.Choice -> (raw as? String)?.takeIf { value ->
            field.options.any { it.value == value }
        }
    }
}

/**
 * What a form field submits when neither panel.load nor the user gave it a value: the same
 * value the field shows before any input, so an untouched field never submits null. Choice
 * fields always have at least one option (the schema parser rejects empty ones).
 */
internal fun panelFieldDefault(field: PanelField): Any = when (field.type) {
    PanelFieldType.Text -> ""
    PanelFieldType.Toggle -> false
    PanelFieldType.Choice -> field.options.first().value
}
