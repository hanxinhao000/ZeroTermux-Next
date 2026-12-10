package dev.zerotermux.ai

/**
 * The characters no AI command may contain, as the one rule every gate asks for: the reply
 * parser in `ai/data/AiApi.kt` rejects a reply whose command carries them (the model then has
 * to write a readable command), and the checks in `ReadOnlyCommands.kt` count them like control
 * characters. The rule is Unicode's categories that render nothing a person could compare with
 * what would run: control (Cc, which includes C0, DEL and the C1 range U+0080–U+009F), format
 * (Cf: zero-width spaces and joiners, the bidi controls behind Trojan Source CVE-2021-42574,
 * the byte-order mark, tag characters), surrogate (Cs), private use (Co), unassigned (Cn), and
 * the line and paragraph separators (Zl, Zp), which break the displayed line while the shell
 * reads them as ordinary letters. A carriage return is the one exception: it is the only
 * control character the confirmation bar can show, as ␍, and every approval mode asks before
 * such a command runs. Readable text of every script, including emoji, stays allowed, and so
 * do visible blanks such as U+00A0: they cannot hide content — the shell treats them as part
 * of one word, so a command built on them fails loudly instead of running something else.
 */
internal fun containsForbiddenCommandChars(command: String): Boolean {
    var index = 0
    while (index < command.length) {
        val codePoint = command.codePointAt(index)
        if (isForbiddenCommandChar(codePoint)) return true
        index += Character.charCount(codePoint)
    }
    return false
}

/**
 * Judged by code point, not by UTF-16 unit: an emoji is a surrogate pair, and only the
 * unpaired halves — invalid alone, and silently typed as `?` — are category Cs.
 */
private fun isForbiddenCommandChar(codePoint: Int): Boolean =
    codePoint != 0x0D && Character.getType(codePoint) in FORBIDDEN_COMMAND_CATEGORIES

private val FORBIDDEN_COMMAND_CATEGORIES = setOf(
    Character.CONTROL, Character.FORMAT, Character.SURROGATE, Character.PRIVATE_USE,
    Character.UNASSIGNED, Character.LINE_SEPARATOR, Character.PARAGRAPH_SEPARATOR,
).map { it.toInt() }
