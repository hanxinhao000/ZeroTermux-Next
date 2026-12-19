package dev.zerotermux.terminal.data

import android.content.Context
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import dev.zerotermux.terminal.DecorationPattern
import dev.zerotermux.terminal.TerminalRendering
import java.io.File
import java.util.regex.PatternSyntaxException
import org.connectbot.terminal.TerminalCursorShape
import org.connectbot.terminal.TerminalDecorationRule
import org.connectbot.terminal.TerminalDecorationStyle
import org.connectbot.terminal.TerminalDecorations
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * The internal test entry for terminal rendering, read by debug builds only and not open to
 * plugins: a JSON file in the app's private files that the workspace applies to every session
 * when the process starts. It drives the same [TerminalRendering] the terminal.render@1 and
 * terminal.decorations@1 regions will fill, so the drawing can be checked before those regions
 * open. doc/development.md says how to put the file on a device.
 *
 * Rules take the region's shape, `{id, match, pattern?, style}`, plus four fields only this entry
 * has, for trying every way termlib can draw a match: `foreground`, `background` (`#RRGGBB` or
 * `#AARRGGBB`), `bold` and `underline`. Prompt marks take `color`. A `link` is underlined and a
 * tap opens its text. Unknown keys are refused so a typo does not pass for a rule.
 */
internal object TerminalRenderingFile {
    const val NAME = "terminal-rendering.json"

    /** The file exists but cannot be applied: bad JSON, an unknown key or value, or a pattern outside the syntax. */
    class Invalid(message: String, cause: Throwable? = null) : Exception(message, cause)

    /** Where the file goes; `adb shell run-as dev.zerotermux` can write it on a debug build. */
    fun file(context: Context): File = File(context.filesDir, NAME)

    /**
     * The file's rendering, or null when there is no file.
     *
     * @throws Invalid when the file cannot be applied
     * @throws java.io.IOException when it cannot be read
     */
    fun read(context: Context): TerminalRendering? {
        val file = file(context)
        if (!file.isFile) return null
        return parse(file.readText())
    }

    /** @throws Invalid when [json] cannot be applied */
    fun parse(json: String): TerminalRendering {
        val root = try {
            JSONObject(json)
        } catch (e: JSONException) {
            throw Invalid("not a JSON object: ${e.message}", e)
        }
        root.onlyKeys("the file", "cursorShape", "padding", "scrollbar", "rules")
        val padding = if (root.has("padding")) root.int("padding") else TerminalRendering.DEFAULT_PADDING.value.toInt()
        if (padding !in TerminalRendering.PADDING_RANGE) throw Invalid("padding $padding is outside ${TerminalRendering.PADDING_RANGE}")
        val rules = if (root.has("rules")) root.array("rules") else JSONArray()
        val parsed = (0 until rules.length()).map { index ->
            val rule = rules.opt(index) as? JSONObject ?: throw Invalid("rule ${index + 1} is not an object")
            rule(rule)
        }
        val decorations = try {
            TerminalDecorations.of(parsed)
        } catch (e: IllegalArgumentException) {
            throw Invalid(e.message ?: "the rules break a limit", e)
        }
        return TerminalRendering(
            cursorShape = if (root.has("cursorShape")) cursorShape(root.text("cursorShape")) else null,
            padding = padding.dp,
            scrollbar = root.has("scrollbar") && root.flag("scrollbar"),
            decorations = decorations,
        )
    }

    private fun cursorShape(value: String): TerminalCursorShape = when (value) {
        "block" -> TerminalCursorShape.Block
        "underline" -> TerminalCursorShape.Underline
        "bar" -> TerminalCursorShape.Bar
        else -> throw Invalid("cursorShape $value is not block, underline or bar")
    }

    private fun rule(json: JSONObject): TerminalDecorationRule {
        val id = json.text("id")
        json.onlyKeys("rule $id", "id", "match", "pattern", "style", "foreground", "background", "bold", "underline", "color")
        val match = json.text("match")
        val style = json.text("style")
        if (match == "prompt") {
            if (style != "marker") throw Invalid("rule $id: prompt rules take the marker style")
            json.onlyKeys("rule $id", "id", "match", "style", "color")
            return TerminalDecorationRule.PromptMarks(id, if (json.has("color")) color(json, "color") else PROMPT_MARK)
        }
        val look = style(id, style, json)
        return when (match) {
            "pattern" -> {
                val pattern = try {
                    DecorationPattern.compile(json.text("pattern"))
                } catch (e: PatternSyntaxException) {
                    throw Invalid("rule $id: ${e.description} in ${e.pattern} at ${e.index}", e)
                }
                TerminalDecorationRule.Pattern(id, pattern, look, clickable = style == "link")
            }
            "osc8-link" -> {
                if (json.has("pattern")) throw Invalid("rule $id: only pattern rules take a pattern")
                TerminalDecorationRule.Osc8Links(id, look, clickable = style == "link")
            }
            else -> throw Invalid("rule $id: match $match is not pattern, osc8-link or prompt")
        }
    }

    /** The host's look for [style], with this entry's own fields on top. */
    private fun style(id: String, style: String, json: JSONObject): TerminalDecorationStyle {
        if (json.has("color")) throw Invalid("rule $id: only prompt rules take a color")
        val base = when (style) {
            "link", "underline" -> TerminalDecorationStyle(underline = true)
            "highlight" -> TerminalDecorationStyle(background = HIGHLIGHT)
            "marker" -> throw Invalid("rule $id: the marker style is for prompt rules")
            else -> throw Invalid("rule $id: style $style is not link, highlight, underline or marker")
        }
        return TerminalDecorationStyle(
            foreground = if (json.has("foreground")) color(json, "foreground") else base.foreground,
            background = if (json.has("background")) color(json, "background") else base.background,
            bold = if (json.has("bold")) json.flag("bold") else base.bold,
            underline = if (json.has("underline")) json.flag("underline") else base.underline,
        )
    }

    private fun color(json: JSONObject, key: String): Color {
        val value = json.text(key)
        val digits = value.removePrefix("#")
        val argb = when {
            !value.startsWith("#") -> null
            digits.length == 6 -> digits.toLongOrNull(16)?.or(0xFF000000)
            digits.length == 8 -> digits.toLongOrNull(16)
            else -> null
        } ?: throw Invalid("$key $value is not #RRGGBB or #AARRGGBB")
        return Color(argb.toInt())
    }

    private fun JSONObject.onlyKeys(what: String, vararg allowed: String) {
        val unknown = keys().asSequence().filter { it !in allowed }.toList()
        if (unknown.isNotEmpty()) throw Invalid("$what has unknown keys: ${unknown.joinToString()}")
    }

    private fun JSONObject.text(key: String): String = opt(key) as? String ?: throw Invalid("$key must be text")

    private fun JSONObject.flag(key: String): Boolean = opt(key) as? Boolean ?: throw Invalid("$key must be true or false")

    private fun JSONObject.int(key: String): Int = (opt(key) as? Int) ?: throw Invalid("$key must be a whole number")

    private fun JSONObject.array(key: String): JSONArray = opt(key) as? JSONArray ?: throw Invalid("$key must be a list")

    /** The host's highlight: a marker-pen yellow translucent enough for the text's own color to read. */
    private val HIGHLIGHT = Color(0x59FFD54F)

    /** The host's prompt mark, a calm accent on the always-dark terminal. */
    private val PROMPT_MARK = Color(0xFF7FB6FF)
}
