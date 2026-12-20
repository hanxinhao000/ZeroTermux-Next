package dev.zerotermux.terminal.data

import dev.zerotermux.terminal.TermuxPropertyKeys
import dev.zerotermux.terminal.TermuxExtraKey
import dev.zerotermux.terminal.TermuxExtraKeyDisplays
import dev.zerotermux.terminal.TermuxExtraKeysStyle
import dev.zerotermux.terminal.TermuxProperties
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * Reads the `extra-keys` value the way termux-app e61a5be does (`ExtraKeysInfo`, `ExtraKeyButton`):
 * a JSON array of rows, each a list of key names or `{key|macro, display, popup}` objects, with
 * aliases resolved and the display taken from the style unless the file gives one.
 *
 * Throws [JSONException] for a value Termux refuses; the caller keeps the default layout then.
 */
internal fun parseTermuxExtraKeys(json: String, style: TermuxExtraKeysStyle): List<List<TermuxExtraKey>> {
    val displays = TermuxExtraKeyDisplays.forStyle(style)
    val rows = JSONArray(json)
    return List(rows.length()) { i ->
        val row = rows.getJSONArray(i)
        List(row.length()) { j -> button(row.get(j), displays) }
    }
}

/**
 * The extra keys rows the file wrote, or null when it did not write `extra-keys` or wrote a value
 * Termux refuses: the app's own rows stay then, since only what the file says applies.
 */
internal fun termuxExtraKeyRows(properties: TermuxProperties): List<List<TermuxExtraKey>>? {
    if (TermuxPropertyKeys.EXTRA_KEYS !in properties.explicitKeys) return null
    val style = TermuxExtraKeysStyle.parse(properties.extraKeysStyle)
    return try {
        parseTermuxExtraKeys(properties.extraKeys, style)
    } catch (_: JSONException) {
        null
    }
}

private fun button(item: Any?, displays: Map<String, String>): TermuxExtraKey {
    val config = asObject(item)
    // Termux reads a popup as a key of its own and gives a popup no popup of its own.
    val popup = if (config.has(POPUP)) buttonFrom(asObject(config.get(POPUP)), displays, popup = null) else null
    return buttonFrom(config, displays, popup)
}

private fun buttonFrom(config: JSONObject, displays: Map<String, String>, popup: TermuxExtraKey?): TermuxExtraKey {
    val key = textOf(config, KEY)
    val macro = textOf(config, MACRO)
    if (key != null && macro != null) {
        throw JSONException("Both key and macro can't be set for the same key: \"$key\", macro: \"$macro\"")
    }
    val isMacro = macro != null
    val names = if (macro != null) {
        // Java's split drops trailing empty pieces, so a macro ending in spaces names no extra key.
        macro.split(" ").dropLastWhile { it.isEmpty() }.map(::alias)
    } else {
        listOf(alias(key ?: throw JSONException("All keys have to specify either key or macro")))
    }
    val display = textOf(config, DISPLAY) ?: names.joinToString(" ") { displays[it] ?: it }
    return TermuxExtraKey(keys = names, display = display, macro = isMacro, popup = popup)
}

private fun alias(name: String): String = TermuxExtraKeyDisplays.aliases[name] ?: name

private fun asObject(item: Any?): JSONObject = when (item) {
    is String -> JSONObject().put(KEY, item)
    is JSONObject -> item
    else -> throw JSONException("A key in the extra-keys matrix must be a string or an object")
}

/** A string value as Termux takes it: numbers and booleans count, anything else reads as absent. */
private fun textOf(config: JSONObject, name: String): String? = when (val value = config.opt(name)) {
    is String -> value
    is Number, is Boolean -> value.toString()
    else -> null
}

private const val KEY = "key"
private const val MACRO = "macro"
private const val DISPLAY = "display"
private const val POPUP = "popup"
