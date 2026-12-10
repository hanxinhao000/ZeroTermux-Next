package dev.zerotermux.terminal

import org.junit.Assert.assertArrayEquals
import org.junit.Test

class CursorBlinkFilterTest {

    private fun check(input: String, expected: String, blink: Boolean = false) {
        val filter = CursorBlinkFilter { blink }
        assertArrayEquals(expected.toByteArray(), filter.filter(input.toByteArray()))
    }

    private fun checkChunks(chunks: List<String>, expected: String, blink: () -> Boolean) {
        val filter = CursorBlinkFilter(blink)
        val out = chunks.flatMap { filter.filter(it.toByteArray()).toList() }.toByteArray()
        assertArrayEquals(expected.toByteArray(), out)
    }

    @Test
    fun blinkAllowedLeavesEverythingUntouched() {
        for (sequence in listOf(
            "plain text\n",
            "\u001b[1 q",
            "\u001b[?12h",
            "\u001b[?12;25h",
            "\u001b[?1049l",
            "\u001b[!p",
            "\u001bc",
            "\u001b8",
            "\u001b]0;title\u0007",
        )) {
            check(sequence, sequence, blink = true)
        }
    }

    @Test
    fun decscusrBlinkingStylesBecomeSteadyOnes() {
        check("\u001b[0 q", "\u001b[2 q")
        check("\u001b[1 q", "\u001b[2 q")
        check("\u001b[ q", "\u001b[2 q")
        check("\u001b[;5 q", "\u001b[2;5 q")
        check("\u001b[1;5 q", "\u001b[2;5 q")
        check("\u001b[1:2 q", "\u001b[2:2 q")
        check("\u001b[3 q", "\u001b[4 q")
        check("\u001b[5 q", "\u001b[6 q")
    }

    @Test
    fun decscusrSteadyAndIgnoredStylesPassThrough() {
        for (sequence in listOf("\u001b[2 q", "\u001b[4 q", "\u001b[6 q", "\u001b[7 q", "\u001b[12 q", "\u001b[?1 q")) {
            check(sequence, sequence)
        }
    }

    @Test
    fun decsetMode12IsTurnedOff() {
        check("\u001b[?12h", "\u001b[?12l")
        check("\u001b[?12;25h", "\u001b[?25h\u001b[?12l")
        check("\u001b[?25;12h", "\u001b[?25h\u001b[?12l")
        check("\u001b[?12:25h", "\u001b[?25h\u001b[?12l")
        check("\u001b[?;12h", "\u001b[?12l")
    }

    @Test
    fun decsetWithoutMode12PassesThrough() {
        for (sequence in listOf("\u001b[?25h", "\u001b[?12l", "\u001b[?12;25l", "\u001b[?2004h", "\u001b[?12 h")) {
            check(sequence, sequence)
        }
    }

    @Test
    fun cursorRestoresAndResetsAppendMode12Off() {
        check("\u001b[?1049l", "\u001b[?1049l\u001b[?12l")
        check("\u001b[?1048l", "\u001b[?1048l\u001b[?12l")
        check("\u001b[?1048;25l", "\u001b[?1048;25l\u001b[?12l")
        check("\u001b[!p", "\u001b[!p\u001b[?12l")
        check("\u001b[1!p", "\u001b[1!p\u001b[?12l")
        check("\u001bc", "\u001bc\u001b[?12l")
        check("\u001b8", "\u001b8\u001b[?12l")
    }

    @Test
    fun savesAndNonRestoresPassThrough() {
        for (sequence in listOf(
            "\u001b[?1049h",
            "\u001b[?1048h",
            "\u001b[?47l",
            "\u001b[?1047l",
            "\u001b7",
            "\u001b(c",
            "\u001b\$c",
        )) {
            check(sequence, sequence)
        }
    }

    @Test
    fun nonTargetOutputPassesThrough() {
        val input = "hello \u001b[31mred\u001b[0m \u001b[1;2H\u001b]0;title\u0007" +
            "\u001bP1\$r\u001b\\tail héllo→"
        check(input, input)
    }

    @Test
    fun escapeInsideStringStillAbortsLikeLibvterm() {
        // libvterm cancels a string sequence on ESC+non-ST and parses the CSI that follows;
        // the filter mirrors that instead of tracking string state itself.
        check("\u001b]0;x\u001b[1 q\u0007", "\u001b]0;x\u001b[2 q\u0007")
    }

    @Test
    fun malformedCsiPassesThrough() {
        for (sequence in listOf("\u001b[1 2q", "\u001b[?12 h", "\u001b[1\tq", "\u001b[1\u001b[2q")) {
            check(sequence, sequence)
        }
    }

    @Test
    fun sequencesSplitAcrossChunksAreRewritten() {
        // Every possible split point, not just one: a sequence must survive however the
        // transport happens to chunk the byte stream.
        checkChunks("\u001b[1 q".chunked(1), "\u001b[2 q", blink = { false })
        checkChunks("\u001b[?12h".chunked(2), "\u001b[?12l", blink = { false })
        checkChunks("\u001b[?25;12h".chunked(3), "\u001b[?25h\u001b[?12l", blink = { false })
        checkChunks("abc\u001b[1 qdef".chunked(4), "abc\u001b[2 qdef", blink = { false })
        checkChunks("\u001bc".chunked(1), "\u001bc\u001b[?12l", blink = { false })
        checkChunks("\u001b[?1049l".chunked(2), "\u001b[?1049l\u001b[?12l", blink = { false })
    }

    @Test
    fun incompleteSequenceIsHeldUntilItCompletes() {
        val filter = CursorBlinkFilter { false }
        assertArrayEquals("abc".toByteArray(), filter.filter("abc\u001b[1".toByteArray()))
        assertArrayEquals("\u001b[2 q".toByteArray(), filter.filter(" q".toByteArray()))
    }

    @Test
    fun toggleAppliesFromTheNextCompletedSequence() {
        var blink = true
        val filter = CursorBlinkFilter { blink }
        // The sequence starts while blinking is allowed and completes after it was turned off.
        assertArrayEquals("x".toByteArray(), filter.filter("x\u001b[1".toByteArray()))
        blink = false
        assertArrayEquals("\u001b[2 q".toByteArray(), filter.filter(" q".toByteArray()))
        // And the other way around.
        blink = true
        assertArrayEquals("\u001b[1 q".toByteArray(), filter.filter("\u001b[1 q".toByteArray()))
    }
}
