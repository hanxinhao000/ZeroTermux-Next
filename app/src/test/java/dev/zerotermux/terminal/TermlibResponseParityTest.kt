package dev.zerotermux.terminal

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * What the terminal sends back for queries must match the official Termux emulator byte for
 * byte. Each case runs on a fresh pair of terminals, so one case cannot leave state behind
 * for the next; the replies are compared as raw bytes, which keeps the terminator (BEL or ST)
 * and the zero padding of each field visible.
 *
 * Not covered yet, because termlib still differs and the difference is not a plain reply
 * change: DECSET 1003, 1005 and 1015 report as recognised modes (the official emulator treats
 * them as no-ops, see decision D6 in termux-parity.md), DECRQM 66, DECRQSS SGR (the official
 * emulator sends nothing), the CSI t window reports, the title stack, the OSC colour queries,
 * and the focus and motion events. They need the Termux session switch before they can be
 * aligned without changing distribution environments.
 */
class TermlibResponseParityTest {

    private fun esc(text: String) = text.toByteArray(Charsets.ISO_8859_1)

    /** A case feeds [input] to both terminals and expects identical replies. */
    private class Case(val name: String, val input: ByteArray)

    private fun cases(): List<Case> {
        val list = ArrayList<Case>()
        fun add(name: String, text: String) = list.add(Case(name, esc(text)))

        // Primary, secondary and status reports.
        add("DA1 with no argument", "\u001b[c")
        add("DA1 with zero", "\u001b[0c")
        add("DA1 with one is not answered", "\u001b[1c")
        add("DA2", "\u001b[>c")
        add("DA2 with zero", "\u001b[>0c")
        add("DSR operating status", "\u001b[5n")
        add("CPR from the origin", "\u001b[6n")
        add("CPR after moving", "\u001b[5;7H\u001b[6n")
        add("DECXCPR", "\u001b[?6n")

        // DECRQM for private modes: recognised ones report set or reset, others 0.
        for (mode in listOf(1, 3, 4, 5, 6, 7, 12, 25, 40, 45, 47, 69, 1000, 1002, 1004,
            1006, 1047, 1049, 2004, 2026, 9999)) {
            add("DECRQM $mode reset", "\u001b[?${mode}\$p")
        }
        add("DECRQM 1000 after set", "\u001b[?1000h\u001b[?1000\$p")
        add("DECRQM 1004 after set", "\u001b[?1004h\u001b[?1004\$p")
        add("DECRQM 2004 after set", "\u001b[?2004h\u001b[?2004\$p")
        add("DECRQM 1049 after set", "\u001b[?1049h\u001b[?1049\$p")

        // DECSCL is answered with a fixed string by the official emulator.
        add("DECRQSS DECSCL", "\u001bP\$q\"p\u001b\\")
        return list
    }

    @Test
    fun repliesMatchTheOfficialEmulatorByteForByte() {
        val mismatches = ArrayList<String>()
        for (case in cases()) {
            val official = OfficialTerminal(columns = 80, rows = 24)
            val termlib = TermlibTerminal(columns = 80, rows = 24)
            try {
                official.feed(case.input)
                termlib.feed(case.input)
                val expected = official.takeReplies()
                val actual = termlib.takeReplies()
                if (!expected.contentEquals(actual)) {
                    mismatches += "${case.name}: official=${render(expected)} termlib=${render(actual)}"
                }
            } finally {
                termlib.close()
                official.close()
            }
        }
        assertEquals(mismatches.joinToString("\n"), emptyList<String>(), mismatches)
    }

    private fun render(bytes: ByteArray): String =
        bytes.joinToString("", prefix = "\"", postfix = "\"") { b ->
            val c = b.toInt() and 0xFF
            when {
                c == 0x1B -> "\\e"
                c == 0x07 -> "\\a"
                c < 0x20 || c >= 0x7F -> "\\x%02x".format(c)
                else -> c.toChar().toString()
            }
        }
}
