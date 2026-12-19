package dev.zerotermux.plugins.data

import dev.zerotermux.plugins.LocalizedText
import dev.zerotermux.plugins.layout.LANDSCAPE
import dev.zerotermux.plugins.layout.LayoutContainer
import dev.zerotermux.plugins.layout.LayoutElement
import dev.zerotermux.plugins.layout.LayoutLeaf
import dev.zerotermux.plugins.layout.LayoutNode
import dev.zerotermux.plugins.layout.LayoutNodeTypes
import dev.zerotermux.plugins.layout.LayoutTab
import dev.zerotermux.plugins.layout.LayoutTabs
import dev.zerotermux.plugins.layout.MAX_LAYOUT_PROBLEMS
import dev.zerotermux.plugins.layout.PORTRAIT
import dev.zerotermux.plugins.layout.TERMINAL_LAYOUT_FORMAT
import dev.zerotermux.plugins.layout.TerminalLayout
import dev.zerotermux.plugins.layout.TerminalLayoutCheck
import dev.zerotermux.plugins.layout.TerminalLayoutProblem
import dev.zerotermux.plugins.layout.TerminalLayoutProblem.Kind
import dev.zerotermux.plugins.layout.TerminalLayoutTargets
import dev.zerotermux.plugins.layout.childPath
import dev.zerotermux.plugins.layout.drawingProblems
import dev.zerotermux.plugins.layout.isLayoutNodeId
import dev.zerotermux.plugins.layout.isLayoutWeight
import org.json.JSONArray
import org.json.JSONObject

/**
 * Reads and checks terminal layouts in the terminal-layout@1 format (protocol 3 spec 6.1,
 * doc/schema/terminal-layout.schema.json). Reading is strict, as for plugin pages: every
 * object allows only its documented keys and no value may be null, so style keys and typos
 * fail instead of being silently ignored. A document that reads cleanly is then checked for
 * whether it can be drawn ([drawingProblems]); reading problems come first because a broken
 * document has no trustworthy structure to check.
 */
internal object TerminalLayouts {

    /** Checks a layout file's text, such as a `terminalLayouts[].file` from the plugin's package. */
    fun check(json: String, targets: TerminalLayoutTargets): TerminalLayoutCheck =
        when (val parsed = parseJsonDocument(json)) {
            is JsonDocument.Invalid -> TerminalLayoutCheck.Invalid(listOf(TerminalLayoutProblem(Kind.InvalidJson, "")))
            is JsonDocument.Parsed -> checkDocument(parsed.value, targets)
        }

    /**
     * Checks a layout that arrived inside a message already read through [parseJsonDocument],
     * such as a `layouts[].tree` of a terminal.layout@1 `surface/update`.
     */
    fun checkDocument(document: Any?, targets: TerminalLayoutTargets): TerminalLayoutCheck {
        val reader = Reader(targets)
        val layout = reader.readDocument(document)
        if (reader.problems.isNotEmpty()) return TerminalLayoutCheck.Invalid(reader.problems)
        // A document that read with no problem always yields a layout.
        val drawing = checkNotNull(layout).drawingProblems()
        return if (drawing.isEmpty()) TerminalLayoutCheck.Valid(layout) else TerminalLayoutCheck.Invalid(drawing)
    }

    private class Reader(private val targets: TerminalLayoutTargets) {
        val problems = mutableListOf<TerminalLayoutProblem>()

        private fun problem(kind: Kind, path: String) {
            if (problems.size < MAX_LAYOUT_PROBLEMS) problems += TerminalLayoutProblem(kind, path)
        }

        fun readDocument(value: Any?): TerminalLayout? {
            val obj = value as? JSONObject
            if (obj == null) {
                problem(Kind.WrongType, "")
                return null
            }
            rejectUnknownKeys(obj, "", DOCUMENT_KEYS)
            readFormat(obj)
            val portrait = if (obj.has(PORTRAIT)) {
                readNode(obj.opt(PORTRAIT), PORTRAIT, inTabs = false)
            } else {
                problem(Kind.MissingField, PORTRAIT)
                null
            }
            val landscape = if (obj.has(LANDSCAPE)) readNode(obj.opt(LANDSCAPE), LANDSCAPE, inTabs = false) else null
            return portrait?.let { TerminalLayout(it, landscape) }
        }

        private fun readFormat(obj: JSONObject) {
            if (!obj.has("format")) {
                problem(Kind.MissingField, "format")
                return
            }
            when (val format = obj.opt("format")) {
                !is String -> problem(Kind.WrongType, "format")
                TERMINAL_LAYOUT_FORMAT -> Unit
                else -> problem(Kind.UnknownFormat, "format")
            }
        }

        /**
         * One node. A tab set's children also carry the tab's label, read by [readTab]; a label
         * anywhere else is an unknown key.
         */
        private fun readNode(value: Any?, path: String, inTabs: Boolean): LayoutNode? {
            val obj = value as? JSONObject
            if (obj == null) {
                problem(Kind.WrongType, path)
                return null
            }
            val type = readString(obj, "type", path) ?: return null
            val container = LayoutNodeTypes.containers[type]
            val keys = when {
                container != null || type == LayoutNodeTypes.TABS -> COMMON_KEYS + "children"
                type == LayoutNodeTypes.KEYS -> COMMON_KEYS + "followKeyboard"
                type == LayoutNodeTypes.PLUGIN_PAGE -> COMMON_KEYS + "page"
                type in LayoutNodeTypes.plainLeaves -> COMMON_KEYS
                else -> {
                    problem(Kind.UnknownNodeType, at(path, "type"))
                    return null
                }
            }
            rejectUnknownKeys(obj, path, if (inTabs) keys + "label" else keys)
            val id = readId(obj, path)
            val weight = readWeight(obj, path)
            return when {
                container != null -> readChildren(obj, path)?.let { children ->
                    id?.let { LayoutContainer(container, it, children, weight) }
                }
                type == LayoutNodeTypes.TABS -> readTabs(obj, path)?.let { tabs ->
                    id?.let { LayoutTabs(it, tabs, weight) }
                }
                else -> readElement(obj, path, type)?.let { element ->
                    id?.let { LayoutLeaf(element, it, weight) }
                }
            }
        }

        private fun readElement(obj: JSONObject, path: String, type: String): LayoutElement? = when (type) {
            LayoutNodeTypes.KEYS -> if (obj.has("followKeyboard")) {
                when (val follow = obj.opt("followKeyboard")) {
                    is Boolean -> LayoutElement.Keys(follow)
                    else -> {
                        problem(Kind.WrongType, at(path, "followKeyboard"))
                        null
                    }
                }
            } else {
                LayoutElement.Keys()
            }
            LayoutNodeTypes.PLUGIN_PAGE -> readString(obj, "page", path)?.let { page ->
                if (page in targets.pages) {
                    LayoutElement.PluginPage(page)
                } else {
                    problem(Kind.UnknownTarget, at(path, "page"))
                    null
                }
            }
            else -> LayoutNodeTypes.plainLeaves.getValue(type)
        }

        /** The children that read; any that failed are reported and left out. */
        private fun readChildren(obj: JSONObject, path: String): List<LayoutNode>? {
            val array = readArray(obj, path) ?: return null
            return (0 until array.length()).mapNotNull { index ->
                readNode(array.opt(index), childPath(path, index), inTabs = false)
            }
        }

        private fun readTabs(obj: JSONObject, path: String): List<LayoutTab>? {
            val array = readArray(obj, path) ?: return null
            return (0 until array.length()).mapNotNull { index -> readTab(array.opt(index), childPath(path, index)) }
        }

        private fun readTab(value: Any?, path: String): LayoutTab? {
            val node = readNode(value, path, inTabs = true)
            // Read only once the child is an object; readNode has reported anything else.
            val label = (value as? JSONObject)?.let { readLabel(it, path) }
            return if (node != null && label != null) LayoutTab(label, node) else null
        }

        private fun readArray(obj: JSONObject, path: String): JSONArray? {
            val location = at(path, "children")
            if (!obj.has("children")) {
                problem(Kind.MissingField, location)
                return null
            }
            return obj.opt("children") as? JSONArray ?: run {
                problem(Kind.WrongType, location)
                null
            }
        }

        private fun readId(obj: JSONObject, path: String): String? {
            val id = readString(obj, "id", path) ?: return null
            if (!isLayoutNodeId(id)) {
                problem(Kind.InvalidId, at(path, "id"))
                return null
            }
            return id
        }

        private fun readWeight(obj: JSONObject, path: String): Float? {
            if (!obj.has("weight")) return null
            val location = at(path, "weight")
            // org.json hands decimals back as BigDecimal on newer releases; any Number is a JSON
            // number here, strings and the null sentinel are not.
            val number = (obj.opt("weight") as? Number)?.toDouble()
            if (number == null || number.isNaN() || number.isInfinite()) {
                problem(Kind.WrongType, location)
                return null
            }
            val weight = number.toFloat()
            if (!isLayoutWeight(weight)) {
                problem(Kind.InvalidWeight, location)
                return null
            }
            return weight
        }

        /**
         * A tab's label: a text object whose non-blank `en` (any letter case, as elsewhere in
         * plugin documents) is the fallback for every other language.
         */
        private fun readLabel(obj: JSONObject, path: String): LocalizedText? {
            val location = at(path, "label")
            if (!obj.has("label")) {
                problem(Kind.MissingLabel, location)
                return null
            }
            val value = obj.opt("label") as? JSONObject
            if (value == null) {
                problem(Kind.WrongType, location)
                return null
            }
            val texts = linkedMapOf<String, String>()
            var malformed = false
            val tags = value.keys()
            while (tags.hasNext()) {
                val tag = tags.next()
                val text = value.opt(tag)
                if (tag.isBlank() || text !is String) {
                    problem(Kind.WrongType, at(location, tag))
                    malformed = true
                } else {
                    texts[tag] = text
                }
            }
            if (texts.entries.none { it.key.equals("en", ignoreCase = true) && it.value.isNotBlank() }) {
                problem(Kind.MissingLabel, at(location, "en"))
                return null
            }
            return if (malformed) null else LocalizedText(texts)
        }

        /** A required string value; an absent key, a null or another type is reported. */
        private fun readString(obj: JSONObject, key: String, path: String): String? {
            val location = at(path, key)
            if (!obj.has(key)) {
                problem(Kind.MissingField, location)
                return null
            }
            return obj.opt(key) as? String ?: run {
                problem(Kind.WrongType, location)
                null
            }
        }

        private fun rejectUnknownKeys(obj: JSONObject, path: String, allowed: Set<String>) {
            val keys = obj.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                if (key !in allowed) problem(Kind.UnknownKey, at(path, key))
            }
        }
    }

    private fun at(path: String, key: String): String = if (path.isEmpty()) key else "$path.$key"

    private val DOCUMENT_KEYS = setOf("format", PORTRAIT, LANDSCAPE)
    private val COMMON_KEYS = setOf("type", "id", "weight")
}
