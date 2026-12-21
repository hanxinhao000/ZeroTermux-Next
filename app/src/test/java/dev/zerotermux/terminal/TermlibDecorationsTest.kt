package dev.zerotermux.terminal

import androidx.compose.ui.graphics.Color
import dev.zerotermux.common.DecorationPattern
import org.connectbot.terminal.SemanticSegment
import org.connectbot.terminal.SemanticType
import org.connectbot.terminal.TerminalDecorationClick
import org.connectbot.terminal.TerminalDecorationRule
import org.connectbot.terminal.TerminalDecorationStyle
import org.connectbot.terminal.TerminalDecorations
import org.connectbot.terminal.TerminalLine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Decoration rules from upstream/patches/termlib/10-decorations-and-rendering.patch: what
 * termlib decides to draw for each cell, and that deciding it leaves the lines (what the screen
 * reader, copying and the assistant read) exactly as they were. The drawing itself needs an
 * Android canvas; these run on the plain JVM.
 */
class TermlibDecorationsTest {
    private val fg = Color.White
    private val bg = Color.Black
    private val red = TerminalDecorationStyle(foreground = Color.Red, bold = true)
    private val blue = TerminalDecorationStyle(background = Color.Blue)

    private fun line(
        text: String,
        width: Int = 20,
        softWrapped: Boolean = false,
        segments: List<SemanticSegment> = emptyList(),
    ): TerminalLine {
        // A wide cell takes two columns; PackedCells adds its continuation column itself.
        val cells = text.map { ch -> TerminalLine.Cell(ch, fgColor = fg, bgColor = bg, width = if (ch.code >= 0x2E80) 2 else 1) }
            .toMutableList()
        repeat(width - cells.sumOf { it.width }) { cells += TerminalLine.Cell(' ', fgColor = fg, bgColor = bg) }
        return TerminalLine(row = 0, cells = cells, semanticSegments = segments, softWrapped = softWrapped)
    }

    private fun pattern(id: String, regex: String, style: TerminalDecorationStyle, clickable: Boolean = false) =
        TerminalDecorationRule.Pattern(id, DecorationPattern.compile(regex), style, clickable)

    /** Columns of [row] each match covers, as one string per cell: '.' for none, else the rule id's first letter. */
    private fun cover(decorations: TerminalDecorations, lines: List<TerminalLine>): List<String> {
        val viewport = decorations.decorate(lines)
        return lines.indices.map { row ->
            val decorated = viewport.row(row)
            (0 until lines[row].cells.size).joinToString("") { col ->
                decorated?.matchAt(col)?.ruleId?.take(1) ?: "."
            }
        }
    }

    @Test
    fun `a pattern decorates exactly the cells it matches`() {
        val rules = TerminalDecorations.of(listOf(pattern("err", "(?i)error", red)))
        assertEquals(listOf("..eeeee.............", "...................."),
            cover(rules, listOf(line("a error b"), line("nothing here"))))
        val viewport = rules.decorate(listOf(line("a error b")))
        assertEquals(red, viewport.row(0)?.styleAt(2))
        assertNull(viewport.row(0)?.styleAt(0))
    }

    @Test
    fun `a match across a soft wrap spans both rows`() {
        val rules = TerminalDecorations.of(listOf(pattern("url", "https?://\\S+", blue, clickable = true)))
        val lines = listOf(
            line("go https://exa", width = 14, softWrapped = true),
            line("mple.com/x now", width = 14),
        )
        assertEquals(listOf("...uuuuuuuuuuu", "uuuuuuuuuu...."), cover(rules, lines))
        assertEquals(
            TerminalDecorationClick("url", "https://example.com/x"),
            rules.decorate(lines).clickAt(1, 2),
        )
    }

    @Test
    fun `wide characters match once and cover both of their columns`() {
        val rules = TerminalDecorations.of(listOf(pattern("cjk", "错误", red)))
        assertEquals(listOf("..cccc.............."), cover(rules, listOf(line("a 错误 b"))))
    }

    @Test
    fun `earlier rules win where matches overlap`() {
        val rules = TerminalDecorations.of(
            listOf(pattern("first", "bc", red), pattern("second", "abcd", blue)),
        )
        assertEquals(listOf("sffs................"), cover(rules, listOf(line("abcd"))))
    }

    @Test
    fun `osc 8 links and prompt marks come from shell output, not from text`() {
        val link = SemanticSegment(2, 6, SemanticType.HYPERLINK, metadata = "https://zt.dev")
        val prompt = SemanticSegment(0, 2, SemanticType.PROMPT, promptId = 1)
        val rules = TerminalDecorations.of(
            listOf(
                TerminalDecorationRule.Osc8Links("osc", blue, clickable = true),
                TerminalDecorationRule.PromptMarks("prompt", Color.Green),
            ),
        )
        val lines = listOf(line("$ docs", segments = listOf(prompt, link)), line("$ plain"))
        val viewport = rules.decorate(lines)
        assertEquals(listOf("..oooo..............", "...................."), cover(rules, lines))
        assertEquals(TerminalDecorationClick("osc", "https://zt.dev"), viewport.clickAt(0, 3))
        assertEquals(Color.Green, viewport.row(0)?.marker)
        // Without OSC 133 from the shell a row that only looks like a prompt gets no mark.
        assertNull(viewport.row(1))
    }

    @Test
    fun `only clickable rules answer taps`() {
        val rules = TerminalDecorations.of(listOf(pattern("err", "error", red)))
        assertNull(rules.decorate(listOf(line("error"))).clickAt(0, 1))
    }

    @Test
    fun `decorating leaves every line as it was`() {
        val segments = listOf(SemanticSegment(0, 2, SemanticType.PROMPT, promptId = 1))
        val lines = listOf(line("$ echo error https://x.org", width = 30, segments = segments), line("中文错误", width = 30))
        val before = lines.map { Triple(it.text, it.cells.toList(), it.semanticSegments) }
        val rules = TerminalDecorations.of(
            listOf(
                pattern("err", "error|错误", red),
                pattern("url", "https?://\\S+", blue, clickable = true),
                TerminalDecorationRule.PromptMarks("prompt", Color.Green),
            ),
        )
        repeat(3) { rules.decorate(lines) }
        assertEquals(before, lines.map { Triple(it.text, it.cells.toList(), it.semanticSegments) })
    }

    @Test
    fun `new lines past the frame budget wait for the next frame, seen lines never do`() {
        val rules = TerminalDecorations.of(listOf(pattern("err", "error", red)))
        val lines = (0 until 5).map { line("error $it") }
        var now = 0L
        // Each clock read advances time, so only the first uncached line fits the budget.
        val first = rules.decorate(lines, budgetNanos = 2, clock = { now++ })
        assertFalse(first.complete)
        assertEquals(1, (0 until 5).count { first.row(it) != null })
        val later = rules.decorate(lines, budgetNanos = 1_000_000_000L, clock = { now })
        assertTrue(later.complete)
        assertEquals(5, (0 until 5).count { later.row(it) != null })
        // Every line is cached now: an exhausted budget no longer leaves any behind.
        val cached = rules.decorate(lines, budgetNanos = 0, clock = { now++ })
        assertTrue(cached.complete)
    }

    @Test
    fun `rule count and ids are checked`() {
        val many = (0..TerminalDecorations.MAX_RULES).map { pattern("r$it", "a", red) }
        assertThrows(IllegalArgumentException::class.java) { TerminalDecorations.of(many) }
        TerminalDecorations.of(many.dropLast(1))
        assertThrows(IllegalArgumentException::class.java) {
            TerminalDecorations.of(listOf(pattern("same", "a", red), pattern("same", "b", red)))
        }
    }

    @Test
    fun `a pattern draws at most the per-line match limit`() {
        val rules = TerminalDecorations.of(listOf(pattern("a", "a", red)))
        val width = TerminalDecorations.MAX_MATCHES_PER_LINE + 10
        val viewport = rules.decorate(listOf(line("a".repeat(width), width = width)))
        assertEquals(TerminalDecorations.MAX_MATCHES_PER_LINE, viewport.matches.size)
    }
}
