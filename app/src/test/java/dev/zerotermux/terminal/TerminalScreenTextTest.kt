package dev.zerotermux.terminal

import java.nio.charset.StandardCharsets
import java.util.Random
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

    // region hostile input ---------------------------------------------------

    private fun bytes(text: String) = text.toByteArray(StandardCharsets.UTF_8)

    @Test(timeout = 10_000)
    fun hugeRepeatCountsTerminate() {
        val model = TerminalScreenText()
        // Each of these repeated its parameter without a bound: 2^31-1 iterations is a hang.
        model.feed(bytes("\u001b[2147483647S"))
        model.feed(bytes("\u001b[2147483647T"))
        model.feed(bytes("\u001b[2147483647b"))
        model.feed(bytes("\u001b[999999S\u001b[999999T\u001b[999999b"))
    }

    @Test
    fun eraseThroughCursorAtTheWrapPointStaysInBounds() {
        val model = feed("x".repeat(80))
        // The line is full, so the cursor sits one past the edge with wrap pending; both
        // erase-through-cursor forms used to index the cell after the last one.
        model.feed(bytes("\u001b[1K"))
        model.feed(bytes("\u001b[1J"))
        assertEquals("", model.text().lines().first().trim())
    }

    @Test
    fun eraseToEndAtTheWrapPointClearsTheLastCell() {
        val model = feed("x".repeat(80))
        model.feed(bytes("\u001b[K"))
        val first = model.text().lines().first()
        assertEquals(79, first.length)
        assertTrue(first.all { it == 'x' })
    }

    @Test
    fun hugeCursorForwardCannotWrapTheColumnNegative() {
        val model = feed("ab")
        model.feed(bytes("\u001b[2147483647C"))
        model.feed(bytes("x"))
        val first = model.text().lines().first()
        assertEquals('x', first.last())
        assertEquals(80, first.length)
    }

    @Test
    fun hugeCursorNextLineCannotWrapTheRowNegative() {
        val model = feed("a\r\n")
        model.feed(bytes("\u001b[2147483647E"))
        model.feed(bytes("y"))
        assertEquals('y', model.text().lines().last().last())
    }

    @Test
    fun hugeInsertLinesCannotIndexAboveTheGrid() {
        val model = feed("a\r\n")
        model.feed(bytes("\u001b[2147483647L"))
        model.feed(bytes("b"))
        assertTrue(model.text().isNotEmpty())
    }

    @Test
    fun hugeDeleteCharsCannotIndexBeforeTheLine() {
        val model = feed("hello")
        model.feed(bytes("\u001b[2147483647P"))
        model.feed(bytes("\u001b[2Gx"))
        assertTrue(model.text().isNotEmpty())
    }

    @Test
    fun hugeInsertCharsCannotIndexBeforeTheLine() {
        val model = feed("ab")
        model.feed(bytes("\u001b[2147483647@"))
        model.feed(bytes("c"))
        assertTrue(model.text().isNotEmpty())
    }

    @Test
    fun hugeEraseCharsErasesToTheEndOfTheLine() {
        val model = feed("hello")
        model.feed(bytes("\u001b[2G"))
        model.feed(bytes("\u001b[2147483647X"))
        assertEquals("h", model.text().lines().first().trimEnd())
    }

    @Test
    fun outOfRangeUtf8BecomesReplacementCharacters() {
        val model = TerminalScreenText()
        // F5 80 80 80 decodes to U+140000, past the Unicode range; Character.toChars would
        // throw on it and take the whole app down with the parse.
        model.feed(byteArrayOf(0xF5.toByte(), 0x80.toByte(), 0x80.toByte(), 0x80.toByte()))
        // ED A0 80 is a UTF-8 encoded surrogate, which is not a scalar value either.
        model.feed(byteArrayOf(0xED.toByte(), 0xA0.toByte(), 0x80.toByte()))
        assertTrue(model.text().contains(0xFFFD.toChar()))
    }

    @Test
    fun overlongCsiParameterStringIsIgnored() {
        val model = feed("ab")
        // A parameter string past the parser's cap cannot be a number any terminal honors;
        // the whole sequence is ignored instead of growing the buffer without bound.
        model.feed(bytes("\u001b[" + "1".repeat(200) + "D"))
        model.feed(bytes("x"))
        assertEquals("abx", model.text().lines().first().trimEnd())
    }

    @Test(timeout = 60_000)
    fun fuzzedBytesNeverCrashOrHang() {
        val random = Random(0x5EED)
        val model = TerminalScreenText()
        val textPool = "abcXYZ019 \t\r\n\u0007;:()#%*+-/=>@`~^\\你好🙂é"
        val paramPool = "0123456789;:?! >"
        val finalPool = "ABCDEFGHJKLMPSTUXZbfhilmnqrstuy`~d"
        repeat(3000) {
            val piece = when (random.nextInt(10)) {
                // Plain-ish text, including multibyte characters.
                in 0..3 -> buildString {
                    repeat(random.nextInt(1, 12)) { append(textPool[random.nextInt(textPool.length)]) }
                }.toByteArray(StandardCharsets.UTF_8)
                // A CSI sequence: ESC [ params final — the parser's dangerous path.
                in 4..6 -> buildString {
                    append("\u001b[")
                    repeat(random.nextInt(0, 7)) { append(paramPool[random.nextInt(paramPool.length)]) }
                    append(finalPool[random.nextInt(finalPool.length)])
                }.toByteArray(StandardCharsets.UTF_8)
                // An OSC title ended by BEL, which must be skipped whole.
                7 -> ("\u001b]2;" + "title ".repeat(random.nextInt(1, 5)) + "\u0007").toByteArray(StandardCharsets.UTF_8)
                // Raw bytes, including broken UTF-8 and lone continuation bytes.
                else -> ByteArray(random.nextInt(1, 16)) { random.nextInt(256).toByte() }
            }
            model.feed(piece)
            if (random.nextInt(40) == 0) model.text()
            if (random.nextInt(60) == 0) model.resize(1 + random.nextInt(120), 1 + random.nextInt(50))
        }
        model.text()
    }

    // endregion
}
