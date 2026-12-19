package dev.zerotermux.plugins.data

import org.json.JSONArray
import org.json.JSONObject
import dev.zerotermux.plugins.PageRules
import dev.zerotermux.plugins.LocalizedText
import dev.zerotermux.plugins.PanelOption
import dev.zerotermux.plugins.PluginButton
import dev.zerotermux.plugins.PluginButtons
import dev.zerotermux.plugins.PluginComponent
import dev.zerotermux.plugins.PluginEmpty
import dev.zerotermux.plugins.PluginHeading
import dev.zerotermux.plugins.PluginIcon
import dev.zerotermux.plugins.PluginInfo
import dev.zerotermux.plugins.PluginList
import dev.zerotermux.plugins.PluginMultiSelect
import dev.zerotermux.plugins.PluginNumberField
import dev.zerotermux.plugins.PluginPage
import dev.zerotermux.plugins.PluginPageAction
import dev.zerotermux.plugins.PluginPageProblem
import dev.zerotermux.plugins.PluginProgress
import dev.zerotermux.plugins.PluginRadio
import dev.zerotermux.plugins.PluginSlider
import dev.zerotermux.plugins.PluginTextField
import dev.zerotermux.plugins.PluginToggle
import dev.zerotermux.plugins.PluginActionRow

/**
 * Parser for plugin page files (doc/plugins.md, `pages`): `{"components": [...]}` where each
 * component is `{"type", "id", ...}`. Validation is strict — every object allows only its
 * documented keys, so style fields (colors, fonts, spacing, sizes, images) and typos are
 * rejected — and collects every problem with its location inside the file, because install
 * rejects the whole package and the author needs to know what to fix.
 */
internal object PluginPages {

    /** Outcome of [parse]: the page, or every problem found inside the file. */
    sealed interface PageResult {
        data class Success(val page: PluginPage) : PageResult
        data class Failure(val problems: List<PluginPageProblem>) : PageResult
    }

    /**
     * Reads one page file. [targets] is the set of page/panel ids the same plugin declares —
     * `page` actions may only navigate to those.
     */
    fun parse(json: String, targets: Set<String>, rules: PageRules = PageRules.Schema2): PageResult {
        val document = when (val parsed = parseJsonDocument(json)) {
            is JsonDocument.Invalid -> {
                return PageResult.Failure(
                    listOf(PluginPageProblem("", "not valid JSON: ${parsed.detail}")),
                )
            }
            is JsonDocument.Parsed -> parsed.value
        }
        if (document !is JSONObject) {
            return PageResult.Failure(
                listOf(PluginPageProblem("", "the page file must be a JSON object")),
            )
        }
        val reader = Reader(targets, componentsFor(rules))
        val page = reader.readPage(document)
        return if (reader.problems.isEmpty()) {
            PageResult.Success(page)
        } else {
            PageResult.Failure(reader.problems)
        }
    }

    /** [parse] reduced to the page-or-null shape the other data-file parsers use. */
    fun parseOrNull(json: String, targets: Set<String>): PluginPage? =
        (parse(json, targets) as? PageResult.Success)?.page

    /** Accumulates problems while reading; every helper reports and returns a fallback. */
    private class Reader(
        private val targets: Set<String>,
        private val components: Map<String, ComponentSpec>,
    ) {
        val problems = mutableListOf<PluginPageProblem>()
        private val componentIds = mutableSetOf<String>()

        fun problem(location: String, message: String) {
            problems += PluginPageProblem(location, message)
        }

        fun readPage(document: JSONObject): PluginPage {
            rejectUnknownKeys(document, setOf("components"), "")
            val componentsJson = document.opt("components")
            if (componentsJson !is JSONArray) {
                problem("components", "missing or not an array; the page file is {\"components\": [...]}")
                return PluginPage(emptyList())
            }
            if (componentsJson.length() == 0) {
                problem("components", "empty; a page needs at least one component")
            }
            val components = (0 until componentsJson.length()).mapNotNull { i ->
                readComponent(componentsJson.opt(i), "components[$i]")
            }
            return PluginPage(components)
        }

        private fun readComponent(value: Any?, location: String): PluginComponent? {
            val obj = value as? JSONObject
            if (obj == null) {
                problem(location, "must be an object with \"type\" and \"id\"")
                return null
            }
            val type = when (val raw = obj.opt("type")) {
                is String -> raw
                else -> {
                    problem("$location.type", "missing or not a string")
                    return null
                }
            }
            val spec = components[type]
            if (spec == null) {
                problem(
                    "$location.type",
                    "unknown component type \"$type\"; allowed: ${components.keys.sorted().joinToString(", ")}",
                )
                return null
            }
            rejectUnknownKeys(obj, spec.keys, location)
            val id = readId(obj, location) ?: return null
            return when (type) {
                "heading" -> PluginHeading(id, readText(obj, "text", "$location.text", required = true))
                "info" -> PluginInfo(
                    id,
                    readText(obj, "label", "$location.label", required = true),
                    readOptionalText(obj, "value", "$location.value"),
                )
                "action" -> PluginActionRow(
                    id,
                    readText(obj, "title", "$location.title", required = true),
                    readIcon(obj, "icon", "$location.icon"),
                    readAction(obj, "action", "$location.action", required = true),
                    readOptionalText(obj, "value", "$location.value"),
                )
                "text" -> readTextField(obj, id, location)
                "number" -> PluginNumberField(
                    id,
                    readText(obj, "label", "$location.label", required = true),
                    readOptionalNumber(obj, "min", "$location.min"),
                    readOptionalNumber(obj, "max", "$location.max"),
                    readOptionalNumber(obj, "step", "$location.step"),
                    readOptionalNumber(obj, "value", "$location.value"),
                )
                "toggle" -> PluginToggle(
                    id,
                    readText(obj, "label", "$location.label", required = true),
                    readOptionalBoolean(obj, "value", "$location.value") ?: false,
                )
                "radio" -> PluginRadio(
                    id,
                    readText(obj, "label", "$location.label", required = true),
                    readOptions(obj, location),
                    readOptionalString(obj, "value", "$location.value"),
                )
                "multiselect" -> PluginMultiSelect(
                    id,
                    readText(obj, "label", "$location.label", required = true),
                    readOptions(obj, location),
                    readOptionalStringList(obj, "value", "$location.value"),
                )
                "slider" -> readSlider(obj, id, location)
                "list" -> PluginList(
                    id,
                    readOptionalText(obj, "title", "$location.title"),
                    readOptionalAction(obj, "action", "$location.action"),
                )
                "buttons" -> PluginButtons(id, readButtons(obj, location))
                "progress" -> PluginProgress(
                    id,
                    readOptionalText(obj, "label", "$location.label"),
                    readOptionalNumber(obj, "value", "$location.value"),
                )
                "empty" -> PluginEmpty(id, readText(obj, "text", "$location.text", required = true))
                else -> null
            }
        }

        private fun readTextField(obj: JSONObject, id: String, location: String): PluginComponent {
            val multiline = readOptionalBoolean(obj, "multiline", "$location.multiline") ?: false
            val password = readOptionalBoolean(obj, "password", "$location.password") ?: false
            if (multiline && password) {
                problem("$location.password", "\"password\" cannot combine with \"multiline\"")
            }
            return PluginTextField(
                id = id,
                label = readText(obj, "label", "$location.label", required = true),
                multiline = multiline,
                password = password && !multiline,
                placeholder = readOptionalText(obj, "placeholder", "$location.placeholder"),
                value = readOptionalString(obj, "value", "$location.value"),
            )
        }

        private fun readSlider(obj: JSONObject, id: String, location: String): PluginComponent {
            val min = readRequiredNumber(obj, "min", "$location.min")
            val max = readRequiredNumber(obj, "max", "$location.max")
            if (min != null && max != null && min >= max) {
                problem("$location.max", "\"max\" must be greater than \"min\"")
            }
            val step = readOptionalNumber(obj, "step", "$location.step")
            if (step != null && step <= 0) {
                problem("$location.step", "\"step\" must be a positive number")
            }
            return PluginSlider(
                id = id,
                label = readText(obj, "label", "$location.label", required = true),
                min = min ?: 0.0,
                max = max ?: 1.0,
                step = step ?: 1.0,
                value = readOptionalNumber(obj, "value", "$location.value"),
            )
        }

        private fun readButtons(obj: JSONObject, location: String): List<PluginButton> {
            val array = obj.opt("buttons")
            if (array !is JSONArray || array.length() == 0) {
                problem("$location.buttons", "missing or empty; a button row needs at least one button")
                return emptyList()
            }
            return (0 until array.length()).mapNotNull { i ->
                val buttonLocation = "$location.buttons[$i]"
                val button = array.opt(i) as? JSONObject
                if (button == null) {
                    problem(buttonLocation, "must be an object with \"label\" and \"action\"")
                    return@mapNotNull null
                }
                rejectUnknownKeys(button, setOf("label", "icon", "action"), buttonLocation)
                PluginButton(
                    label = readText(button, "label", "$buttonLocation.label", required = true),
                    icon = readIcon(button, "icon", "$buttonLocation.icon"),
                    action = readAction(button, "action", "$buttonLocation.action", required = true),
                )
            }
        }

        private fun readOptions(obj: JSONObject, location: String): List<PanelOption> {
            // JSONObject.opt returns the NULL sentinel for an explicit null, not Kotlin null.
            if (!obj.has("options") || obj.isNull("options")) return emptyList()
            val array = obj.opt("options")
            if (array !is JSONArray) {
                problem("$location.options", "must be an array of {\"value\", \"label\"} objects")
                return emptyList()
            }
            return (0 until array.length()).mapNotNull { i ->
                val optionLocation = "$location.options[$i]"
                val option = array.opt(i) as? JSONObject
                if (option == null) {
                    problem(optionLocation, "must be an object with \"value\" and \"label\"")
                    return@mapNotNull null
                }
                rejectUnknownKeys(option, setOf("value", "label"), optionLocation)
                val value = option.opt("value")
                if (value !is String || value.isBlank()) {
                    problem("$optionLocation.value", "must be a non-blank string")
                    return@mapNotNull null
                }
                val label = readText(option, "label", "$optionLocation.label", required = true)
                if (label.texts.isEmpty()) return@mapNotNull null
                PanelOption(value, label)
            }
        }

        private fun readAction(
            obj: JSONObject,
            key: String,
            location: String,
            required: Boolean,
        ): PluginPageAction {
            if (!obj.has(key) || obj.isNull(key)) {
                if (required) problem(location, "missing; an action is required here")
                return PluginPageAction.Submit
            }
            return readActionValue(obj.opt(key), location)
        }

        private fun readOptionalAction(obj: JSONObject, key: String, location: String): PluginPageAction? =
            if (obj.has(key) && !obj.isNull(key)) readActionValue(obj.opt(key), location) else null

        private fun readActionValue(value: Any?, location: String): PluginPageAction {
            val obj = value as? JSONObject
            if (obj == null) {
                problem(location, "must be an action object: {\"type\": \"submit\"|\"page\"|\"back\"|\"confirm\"}")
                return PluginPageAction.Submit
            }
            val type = obj.opt("type")
            if (type !is String) {
                problem("$location.type", "missing or not a string")
                return PluginPageAction.Submit
            }
            return when (type) {
                "submit" -> {
                    rejectUnknownKeys(obj, setOf("type"), location)
                    PluginPageAction.Submit
                }
                "back" -> {
                    rejectUnknownKeys(obj, setOf("type"), location)
                    PluginPageAction.Back
                }
                "page" -> {
                    rejectUnknownKeys(obj, setOf("type", "page"), location)
                    val page = obj.opt("page")
                    if (page !is String) {
                        problem("$location.page", "missing or not a string; it names a page or panel id")
                        PluginPageAction.OpenPage("")
                    } else {
                        if (page !in targets) {
                            problem(
                                "$location.page",
                                "\"$page\" is not declared in contributes.pages or contributes.panels",
                            )
                        }
                        PluginPageAction.OpenPage(page)
                    }
                }
                "confirm" -> {
                    rejectUnknownKeys(obj, setOf("type", "text", "action"), location)
                    val text = readText(obj, "text", "$location.text", required = true)
                    PluginPageAction.Confirm(text, readAction(obj, "action", "$location.action", required = true))
                }
                else -> {
                    problem(
                        "$location.type",
                        "unknown action type \"$type\"; allowed: submit, page, back, confirm",
                    )
                    PluginPageAction.Submit
                }
            }
        }

        private fun readId(obj: JSONObject, location: String): String? {
            val value = obj.opt("id")
            if (value !is String || !COMPONENT_ID.matches(value)) {
                problem(
                    "$location.id",
                    "missing or malformed; use 1-64 letters, digits, '-' or '_'",
                )
                return null
            }
            if (!componentIds.add(value)) {
                problem("$location.id", "\"$value\" is already used by another component on this page")
            }
            return value
        }

        /** A text object: language tags to strings; `en` required and non-blank. */
        private fun readText(
            obj: JSONObject,
            key: String,
            location: String,
            required: Boolean,
        ): LocalizedText {
            if (!obj.has(key) || obj.isNull(key)) {
                if (required) problem(location, "missing; a text object like {\"en\": \"...\"} is required")
                return LocalizedText(emptyMap())
            }
            val value = obj.opt(key)
            if (value !is JSONObject) {
                problem(location, "must be a text object mapping language tags to strings")
                return LocalizedText(emptyMap())
            }
            val texts = linkedMapOf<String, String>()
            val keys = value.keys()
            while (keys.hasNext()) {
                val tag = keys.next()
                val text = value.opt(tag)
                if (tag.isBlank() || text !is String) {
                    problem("$location.$tag", "language tags must be non-blank and values strings")
                } else {
                    texts[tag] = text
                }
            }
            if (texts.entries.none { it.key.equals("en", ignoreCase = true) && it.value.isNotBlank() }) {
                problem("$location.en", "a non-blank \"en\" text is required (it is the fallback)")
            }
            return LocalizedText(texts)
        }

        private fun readOptionalText(obj: JSONObject, key: String, location: String): LocalizedText? =
            if (obj.has(key) && !obj.isNull(key)) readText(obj, key, location, required = true) else null

        private fun readOptionalString(obj: JSONObject, key: String, location: String): String? {
            if (!obj.has(key) || obj.isNull(key)) return null
            val value = obj.opt(key)
            if (value !is String) {
                problem(location, "must be a string")
                return null
            }
            return value
        }

        private fun readOptionalStringList(obj: JSONObject, key: String, location: String): List<String> {
            if (!obj.has(key) || obj.isNull(key)) return emptyList()
            val array = obj.opt(key)
            if (array !is JSONArray) {
                problem(location, "must be an array of strings")
                return emptyList()
            }
            val values = mutableListOf<String>()
            for (i in 0 until array.length()) {
                val item = array.opt(i)
                if (item is String) {
                    values += item
                } else {
                    problem("$location[$i]", "must be a string")
                }
            }
            return values
        }

        private fun readOptionalBoolean(obj: JSONObject, key: String, location: String): Boolean? {
            if (!obj.has(key) || obj.isNull(key)) return null
            val value = obj.opt(key)
            if (value !is Boolean) {
                problem(location, "must be true or false")
                return null
            }
            return value
        }

        private fun readOptionalNumber(obj: JSONObject, key: String, location: String): Double? {
            if (!obj.has(key) || obj.isNull(key)) return null
            return readNumber(obj.opt(key), location)
        }

        private fun readRequiredNumber(obj: JSONObject, key: String, location: String): Double? {
            if (!obj.has(key) || obj.isNull(key)) {
                problem(location, "missing; a number is required")
                return null
            }
            return readNumber(obj.opt(key), location)
        }

        private fun readNumber(value: Any?, location: String): Double? {
            // org.json hands decimals back as BigDecimal on newer releases; any Number is a
            // JSON number here, strings and JSONObject.NULL are not.
            val number = (value as? Number)?.toDouble()
            if (number == null || number.isNaN() || number.isInfinite()) {
                problem(location, "must be a finite number")
                return null
            }
            return number
        }

        private fun readIcon(obj: JSONObject, key: String, location: String): PluginIcon? {
            if (!obj.has(key) || obj.isNull(key)) return null
            val value = obj.opt(key)
            if (value !is String) {
                problem(location, "must be a string naming an app icon")
                return null
            }
            return PluginIcon.parse(value) ?: run {
                problem(location, "\"$value\" is not one of the app's icons")
                null
            }
        }

        /**
         * Every key must be documented: unknown keys are rejected so style fields and typos
         * fail loudly instead of being silently ignored.
         */
        private fun rejectUnknownKeys(obj: JSONObject, allowed: Set<String>, location: String) {
            val keys = obj.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                if (key !in allowed) {
                    val path = if (location.isEmpty()) key else "$location.$key"
                    problem(
                        path,
                        "unknown key \"$key\"; allowed: ${allowed.sorted().joinToString(", ")}. " +
                            "Style fields (color, font, spacing, size, image) are not allowed.",
                    )
                }
            }
        }
    }

    /** Allowed keys per component `type`; the set doubles as the strict whitelist. */
    private val COMPONENTS: Map<String, ComponentSpec> = mapOf(
        "heading" to ComponentSpec(setOf("type", "id", "text")),
        "info" to ComponentSpec(setOf("type", "id", "label", "value")),
        "action" to ComponentSpec(setOf("type", "id", "title", "icon", "action", "value")),
        "text" to ComponentSpec(setOf("type", "id", "label", "multiline", "password", "placeholder", "value")),
        "number" to ComponentSpec(setOf("type", "id", "label", "min", "max", "step", "value")),
        "toggle" to ComponentSpec(setOf("type", "id", "label", "value")),
        "radio" to ComponentSpec(setOf("type", "id", "label", "options", "value")),
        "multiselect" to ComponentSpec(setOf("type", "id", "label", "options", "value")),
        "slider" to ComponentSpec(setOf("type", "id", "label", "min", "max", "step", "value")),
        "list" to ComponentSpec(setOf("type", "id", "title", "action")),
        "buttons" to ComponentSpec(setOf("type", "id", "buttons")),
        "progress" to ComponentSpec(setOf("type", "id", "label", "value")),
        "empty" to ComponentSpec(setOf("type", "id", "text")),
    )

    private class ComponentSpec(val keys: Set<String>)

    /** Components added by schema 3; none yet, so both rule sets accept the same page files. */
    private val SCHEMA3_COMPONENTS: Map<String, ComponentSpec> = emptyMap()

    private fun componentsFor(rules: PageRules): Map<String, ComponentSpec> = when (rules) {
        PageRules.Schema2 -> COMPONENTS
        PageRules.Schema3 -> COMPONENTS + SCHEMA3_COMPONENTS
    }

    private val COMPONENT_ID = Regex("[A-Za-z0-9_-]{1,64}")
}
