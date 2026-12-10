package dev.zerotermux.plugins.data

import org.json.JSONArray
import org.json.JSONObject
import dev.zerotermux.plugins.LocalizedText
import dev.zerotermux.plugins.PanelField
import dev.zerotermux.plugins.PanelFieldType
import dev.zerotermux.plugins.PanelKind
import dev.zerotermux.plugins.PanelOption
import dev.zerotermux.plugins.PanelSchema
import dev.zerotermux.plugins.PluginTerminalColors

/**
 * Parsers for the pure-data files plugin contributions point at: terminal color schemes,
 * extra-keys layouts and panel schemas (doc/plugins.md). Each returns null on any problem —
 * install rejects the whole package on null, while a scan of an already installed plugin
 * drops only that one contribution.
 */
internal object PluginDataFiles {

    // Layout caps keep one plugin from taking over the whole screen; documented in plugins.md.
    private const val MAX_KEY_ROWS = 5
    private const val MAX_KEYS_PER_ROW = 14
    private const val MAX_KEY_LABEL = 64
    private const val ANSI_COLOR_COUNT = 16

    /**
     * A color scheme file: `{"foreground","background","cursor"?,"ansi":[16 colors]}` where
     * every color is "#RRGGBB" or "#AARRGGBB". Returns null when a required part is missing
     * or malformed.
     */
    fun parseColorScheme(json: String): PluginTerminalColors? {
        val obj = (parseJsonDocument(json) as? JsonDocument.Parsed)?.value as? JSONObject ?: return null
        return runCatching {
            val foreground = parseColor(obj.opt("foreground")) ?: return null
            val background = parseColor(obj.opt("background")) ?: return null
            val cursor = if (obj.has("cursor") && !obj.isNull("cursor")) {
                parseColor(obj.get("cursor")) ?: return null
            } else {
                null
            }
            val ansiJson = obj.optJSONArray("ansi")?.takeIf { it.length() == ANSI_COLOR_COUNT }
                ?: return null
            val ansi = (0 until ANSI_COLOR_COUNT).map { parseColor(ansiJson.opt(it)) ?: return null }
            PluginTerminalColors(foreground, background, cursor, ansi)
        }.getOrNull()
    }

    /**
     * An extra-keys file: `{"rows":[[key,...],...]}` or a bare array of rows. A key is a
     * non-blank string of at most [MAX_KEY_LABEL] characters; rows and keys per row are
     * capped. Termux's `{key, popup}` objects are not a key here — a non-string entry
     * rejects the whole file rather than showing raw JSON as the label.
     */
    fun parseKeyLayout(json: String): List<List<String>>? {
        val value = (parseJsonDocument(json) as? JsonDocument.Parsed)?.value ?: return null
        val rowsJson = when (value) {
            is JSONObject -> value.optJSONArray("rows")
            is JSONArray -> value
            else -> null
        } ?: return null

        val rows = mutableListOf<List<String>>()
        for (i in 0 until rowsJson.length()) {
            val rowJson = rowsJson.optJSONArray(i) ?: return null
            if (rowJson.length() > MAX_KEYS_PER_ROW) return null
            val row = mutableListOf<String>()
            for (j in 0 until rowJson.length()) {
                val key = (rowJson.opt(j) as? String)?.trim() ?: return null
                if (key.isEmpty() || key.length > MAX_KEY_LABEL || key.any(Char::isISOControl)) {
                    return null
                }
                row += key
            }
            if (row.isNotEmpty()) rows += row
            if (rows.size > MAX_KEY_ROWS) return null
        }
        return rows.takeIf { it.isNotEmpty() }
    }

    /**
     * A panel schema file: `{"kind":"form"|"list","submit"?,"confirm"?,"fields":[...]}`.
     * A form needs at least one field; a list ignores fields and shows the items
     * panel.load returns. A choice field's `options` may be omitted — panel.load then
     * supplies them in its response.
     */
    fun parsePanelSchema(json: String): PanelSchema? {
        val obj = (parseJsonDocument(json) as? JsonDocument.Parsed)?.value as? JSONObject
            ?: return null
        return runCatching {
            val kind = when (obj.optString("kind")) {
                "form" -> PanelKind.Form
                "list" -> PanelKind.List
                else -> return null
            }
            val fieldsJson = obj.optJSONArray("fields") ?: JSONArray()
            val fields = (0 until fieldsJson.length()).map {
                parseField(fieldsJson.optJSONObject(it)) ?: return null
            }
            if (kind == PanelKind.Form && fields.isEmpty()) return null
            PanelSchema(kind, fields, parseLocalized(obj.opt("submit")), parseLocalized(obj.opt("confirm")))
        }.getOrNull()
    }

    private fun parseField(obj: JSONObject?): PanelField? {
        obj ?: return null
        val key = obj.optString("key")
        if (!FIELD_KEY.matches(key)) return null
        val label = parseLocalized(obj.opt("label")) ?: return null
        val type = when (obj.optString("type", "text")) {
            "text" -> PanelFieldType.Text
            "toggle" -> PanelFieldType.Toggle
            "choice" -> PanelFieldType.Choice
            else -> return null
        }
        val optionsJson = obj.optJSONArray("options")
        val options = if (type == PanelFieldType.Choice) {
            // Options are optional in the schema; a missing or empty list means panel.load
            // must supply them, and the load fails when it does not.
            if (optionsJson == null || optionsJson.length() == 0) {
                emptyList()
            } else {
                (0 until optionsJson.length()).map {
                    val option = optionsJson.optJSONObject(it) ?: return null
                    val value = option.optString("value")
                    val optionLabel = parseLocalized(option.opt("label")) ?: return null
                    if (value.isBlank()) return null
                    PanelOption(value, optionLabel)
                }
            }
        } else {
            emptyList()
        }
        return PanelField(key, label, type, options)
    }

    private fun parseColor(value: Any?): Int? {
        val text = value as? String ?: return null
        val hex = text.removePrefix("#")
        if (hex.length != 6 && hex.length != 8) return null
        val parsed = hex.toLongOrNull(16) ?: return null
        return if (hex.length == 6) (parsed or 0xFF000000L).toInt() else parsed.toInt()
    }

    /** A panel-schema text object: any BCP 47 keys, `en` required — same rule as the manifest's. */
    private fun parseLocalized(value: Any?): LocalizedText? {
        val obj = value as? JSONObject ?: return null
        val texts = linkedMapOf<String, String>()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val tag = keys.next()
            val text = obj.opt(tag) as? String ?: return null
            texts[tag] = text
        }
        if (texts.entries.none { it.key.equals("en", ignoreCase = true) && it.value.isNotBlank() }) {
            return null
        }
        return LocalizedText(texts)
    }

    private val FIELD_KEY = Regex("[A-Za-z0-9_-]{1,64}")
}
