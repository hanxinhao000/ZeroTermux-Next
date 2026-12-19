package dev.zerotermux.terminal

import java.util.regex.PatternSyntaxException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The decoration pattern engine against java.util.regex, which it must agree with on the
 * syntax it accepts, and against the patterns that make a backtracking engine take
 * exponential time, which it must finish in linear time.
 */
class DecorationPatternTest {

    /** Every non-empty match from [from] on, as the termlib decoration loop collects them. */
    private fun ours(pattern: String, text: String): List<String> {
        val compiled = DecorationPattern.compile(pattern)
        val out = ArrayList<String>()
        var from = 0
        while (from <= text.length) {
            val range = compiled.find(text, from) ?: break
            if (range.isEmpty()) {
                from = range.first + 1
                continue
            }
            out += text.substring(range.first, range.last + 1)
            from = range.last + 1
        }
        return out
    }

    private fun javas(pattern: String, text: String): List<String> =
        Regex(pattern).findAll(text).map { it.value }.filter { it.isNotEmpty() }.toList()

    private val corpus = listOf(
        "see https://example.com/a?b=1, then http://x.org.",
        "error: build failed (exit 2); Warning: retry; ERROR again",
        "commit 3f2a9c1d7e  HEAD -> main, tag v1.2.3",
        "192.0.2.10:22 and 10.0.0.1 and 999.1.1",
        "aaa aab abab abba baab",
        "user@host:~/src$ ls -la  /tmp/file_1.txt:42:7",
        "",
        "x",
        "tab\there  and\u00a0nbsp ümlaut 中文错误",
    )

    private val patterns = listOf(
        "https?://[^\\s,]+",
        "(?i)\\b(error|warning|fail(ed)?)\\b",
        "\\b[0-9a-f]{7,40}\\b",
        "v\\d+(\\.\\d+)*",
        "\\b(?:\\d{1,3}\\.){3}\\d{1,3}\\b",
        "a+b",
        "a*?b",
        "(ab|a)(ba|b)?",
        "ab{1,2}?",
        "[^a-c ]+",
        "[\\w.-]+@[\\w-]+",
        "\\S+:\\d+(:\\d+)?",
        "^\\w+",
        "\\w+$",
        "\\Bb+",
        "x|",
        "\\x41|\\u0061+|\\t",
        "\\Q(a)\\E|ab",
        "(?<word>ab)+",
        "[A-Z][a-z]+",
        "(?i)[a-c]{2}",
        "错误",
        ".",
    )

    @Test
    fun `matches agree with java util regex on the accepted syntax`() {
        for (pattern in patterns) {
            for (text in corpus) {
                assertEquals("/$pattern/ on \"$text\"", javas(pattern, text), ours(pattern, text))
            }
        }
    }

    @Test
    fun `find starts at the given index`() {
        val pattern = DecorationPattern.compile("ab")
        assertEquals(4 until 6, pattern.find("ab, ab", 1))
        assertNull(pattern.find("ab, ab", 5))
    }

    @Test
    fun `exponential patterns finish in linear time`() {
        val text = "a".repeat(DecorationPatternLimits.LONG_LINE)
        for (pattern in listOf("(a+)+b", "(a|a)*b", "(a*)*b", "(a|aa)+\$x", "(\\w+\\s?)+!")) {
            val started = System.nanoTime()
            assertNull(pattern, DecorationPattern.compile(pattern).find(text, 0))
            val millis = (System.nanoTime() - started) / 1_000_000
            // A backtracking engine needs longer than the age of the universe here.
            assertTrue("/$pattern/ took $millis ms", millis < 2_000)
        }
    }

    @Test
    fun `constructs outside the syntax are refused rather than misread`() {
        val refused = listOf(
            "(a)\\1", "\\k<x>", "a(?=b)", "a(?!b)", "(?<=a)b", "(?<!a)b", "a*+", "a++",
            "(?s).", "a(?i)b", "\\p{L}", "[a[b]]", "[a&&b]", "a**", "*a", "{2}", "a{2", "a{3,2}",
            "a{101}", "(ab", "ab)", "[ab", "[]", "\\y", "\\", "", "\\b*",
        )
        for (pattern in refused) {
            assertThrows("/$pattern/ was accepted", PatternSyntaxException::class.java) {
                DecorationPattern.compile(pattern)
            }
        }
    }

    @Test
    fun `patterns are capped in length and program size`() {
        assertThrows(PatternSyntaxException::class.java) {
            DecorationPattern.compile("a".repeat(DecorationPattern.MAX_PATTERN_LENGTH + 1))
        }
        DecorationPattern.compile("a".repeat(DecorationPattern.MAX_PATTERN_LENGTH - 1))
        assertThrows(PatternSyntaxException::class.java) { DecorationPattern.compile("(a{50}){50}") }
        assertTrue(DecorationPattern.compile("\\b[0-9a-f]{7,40}\\b").programSize <= DecorationPattern.MAX_PROGRAM_SIZE)
    }
}

private object DecorationPatternLimits {
    /** The longest logical line termlib hands a pattern. */
    const val LONG_LINE = org.connectbot.terminal.TerminalDecorations.MAX_SCAN_LENGTH
}
