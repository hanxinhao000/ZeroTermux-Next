package dev.zerotermux.terminal

import java.nio.charset.StandardCharsets
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TerminalScreenTextTest {

    private fun feed(text: String): TerminalScreenText {
        val model = TerminalScreenText()
        model.feed(text.toByteArray(StandardCharsets.UTF_8))
        return model
    }

    @Test
    fun plainLinesAppearInOrder() {
        val model = feed("hello\r\nworld\r\n")
        val text = model.text()
        assertTrue(text.lines().take(2).containsAll(listOf("hello", "world")))
    }

    @Test
    fun linesScrolledOffTheTopMoveToScrollback() {
        val model = TerminalScreenText()
        // 30 rows of output on a 24-row screen: the first lines must survive in scrollback.
        val output = (1..30).joinToString("") { "line$it\r\n" }
        model.feed(output.toByteArray(StandardCharsets.UTF_8))
        val text = model.text()
        assertTrue(text.contains("line1"))
        assertTrue(text.contains("line30"))
        assertTrue(text.indexOf("line1") < text.indexOf("line30"))
    }

    @Test
    fun eraseDisplayClearsTheVisibleRows() {
        val model = feed("before\r\n")
        model.feed("\u001b[2J".toByteArray(StandardCharsets.UTF_8))
        model.feed("after\r\n".toByteArray(StandardCharsets.UTF_8))
        val text = model.text()
        assertTrue(text.contains("after"))
        assertTrue(!text.contains("before"))
    }

    @Test
    fun carriageReturnAndCursorMotionRewriteTheLine() {
        val model = feed("abc\rX")
        val text = model.text()
        assertTrue(text.lines().first().startsWith("Xbc"))
    }

    @Test
    fun resizeKeepsWhatFits() {
        val model = feed("wide content here\r\n")
        model.resize(newCols = 10, newRows = 24)
        val text = model.text()
        assertTrue(text.lines().first().startsWith("wide conte"))
    }

    @Test
    fun fullResetClearsScrollbackToo() {
        val model = TerminalScreenText()
        model.feed((1..30).joinToString("") { "line$it\r\n" }.toByteArray(StandardCharsets.UTF_8))
        model.feed("\u001bc".toByteArray(StandardCharsets.UTF_8))
        assertEquals("", model.text())
    }

    @Test
    fun oscTitleEndedByBellDoesNotSwallowFollowingText() {
        // zsh ends its title-bar OSC with BEL, not ST; text after it must still reach the model.
        val model = feed("prompt\u001b]2;title\u0007command output\r\n")
        assertTrue(model.text().contains("command output"))
    }
}
