package dev.zerotermux.terminal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * What a Termux session's terminal sends back to a program, and which modes it takes, must match
 * the official Termux emulator byte for byte. Each case runs on a fresh pair of terminals, so one
 * case cannot leave state behind for the next; the replies are compared as raw bytes, which keeps
 * the terminator (BEL or ST) and the zero padding of each field visible, and so are the window
 * title and the texts put on the clipboard.
 *
 * The official side is the pinned termux-app source (upstream/termux-app.json); the termlib side
 * is switched to the Termux variant with TerminalNative.setTermux, which is what a Termux
 * environment's sessions do (decision D6 in termux-parity.md). The distribution variant is
 * covered by [distributionVariantKeepsItsOwnAnswers]: the switch must not change it.
 *
 * Not byte-comparable and so not in here: OSC 4 colour changes (the official emulator never
 * answers them, the palette is only visible on the screen), and the characters that follow an
 * overlong OSC string, which the official emulator then prints as text.
 */
class TermlibResponseParityTest {

    private sealed interface Step
    private class Feed(val bytes: ByteArray) : Step
    private class Mouse(val button: Int, val column: Int, val row: Int, val pressed: Boolean) : Step

    private class Case(val name: String, val steps: List<Step>)

    private class Builder {
        val list = ArrayList<Case>()
        fun add(name: String, text: String) {
            list += Case(name, listOf(Feed(text.toByteArray(Charsets.UTF_8))))
        }

        fun add(name: String, vararg steps: Step) {
            list += Case(name, steps.toList())
        }
    }

    private fun feed(text: String): Step = Feed(text.toByteArray(Charsets.UTF_8))

    /** The queries whose answers do not depend on the Termux switch: both variants answer them alike. */
    private fun commonCases(): List<Case> {
        val b = Builder()
        b.add("DA1 with no argument", "\u001b[c")
        b.add("DA1 with zero", "\u001b[0c")
        b.add("DA1 with one is not answered", "\u001b[1c")
        b.add("DA2", "\u001b[>c")
        b.add("DA2 with zero", "\u001b[>0c")
        b.add("DSR operating status", "\u001b[5n")
        b.add("CPR from the origin", "\u001b[6n")
        b.add("CPR after moving", "\u001b[5;7H\u001b[6n")
        b.add("DECXCPR", "\u001b[?6n")
        for (mode in listOf(1, 3, 4, 5, 6, 7, 12, 25, 40, 45, 47, 69, 1000, 1002, 1004, 1006, 1047, 1049, 2004, 2026, 9999)) {
            b.add("DECRQM $mode reset", "\u001b[?${mode}\$p")
        }
        b.add("DECRQM 1000 after set", "\u001b[?1000h\u001b[?1000\$p")
        b.add("DECRQM 1004 after set", "\u001b[?1004h\u001b[?1004\$p")
        b.add("DECRQM 2004 after set", "\u001b[?2004h\u001b[?2004\$p")
        b.add("DECRQM 1049 after set", "\u001b[?1049h\u001b[?1049\$p")
        b.add("DECRQSS DECSCL", "\u001bP\$q\"p\u001b\\")
        return b.list
    }

    private fun dec(text: String) = "\u001b[?$text"

    private fun cases(): List<Case> {
        val b = Builder()
        b.list += commonCases()

        // DEC private modes: the ones that are not modes there, the independent mouse bits, DECNKM.
        for (mode in listOf(8, 9, 66, 1001, 1003, 1005, 1015, 1034, 1048)) {
            b.add("DECRQM $mode reset", dec("${mode}\$p"))
            b.add("DECRQM $mode after set", dec("${mode}h") + dec("${mode}\$p"))
            b.add("DECRQM $mode after set and reset", dec("${mode}h") + dec("${mode}l") + dec("${mode}\$p"))
        }
        for (mode in listOf(1, 5, 6, 7, 25, 69, 1004, 1006, 2004, 47, 1047, 1049)) {
            b.add("DECRQM $mode after reset", dec("${mode}h") + dec("${mode}l") + dec("${mode}\$p"))
        }
        val mouseModes = listOf(1000, 1002)
        val query = mouseModes.joinToString("") { dec("${it}\$p") }
        b.add("1000 then 1002 excludes 1000", dec("1000h") + dec("1002h") + query)
        b.add("1002 then 1000 excludes 1002", dec("1002h") + dec("1000h") + query)
        b.add("1000 set and reset", dec("1000h") + dec("1000l") + query)
        b.add("1002 reset leaves 1000 alone", dec("1000h") + dec("1002l") + query)
        b.add("1000 reset leaves 1002 alone", dec("1002h") + dec("1000l") + query)
        b.add("1000 and 1002 both reset", dec("1002h") + dec("1000h") + dec("1000l") + dec("1002l") + query)
        b.add("ESC = sets DECNKM", "\u001b=" + dec("66\$p"))
        b.add("ESC > resets DECNKM", "\u001b=\u001b>" + dec("66\$p"))
        b.add("DECSET 66 then ESC >", dec("66h") + "\u001b>" + dec("66\$p"))
        b.add("RIS resets the mouse modes", dec("1002h") + "\u001bc" + query)
        b.add("DECSET of several modes at once", dec("1000;1006;2004h") + query + dec("1006\$p") + dec("2004\$p"))

        // The mouse itself: the reports of the modes that exist, and silence for those that do not.
        b.add("1000 X10 press and release", feed(dec("1000h")), Mouse(0, 5, 5, true), Mouse(0, 5, 5, false))
        b.add("1000 SGR press and release", feed(dec("1000h") + dec("1006h")), Mouse(0, 5, 5, true), Mouse(0, 5, 5, false))
        b.add("1000 SGR right button", feed(dec("1000h") + dec("1006h")), Mouse(2, 40, 12, true), Mouse(2, 40, 12, false))
        b.add("1000 reports no motion", feed(dec("1000h") + dec("1006h")), Mouse(0, 5, 5, true), Mouse(32, 6, 5, true))
        b.add("1002 SGR reports motion", feed(dec("1002h") + dec("1006h")), Mouse(0, 5, 5, true), Mouse(32, 6, 5, true), Mouse(32, 7, 5, true), Mouse(0, 7, 5, false))
        b.add("1002 X10 reports motion", feed(dec("1002h")), Mouse(0, 5, 5, true), Mouse(32, 6, 5, true), Mouse(0, 6, 5, false))
        b.add("1003 sends no motion", feed(dec("1003h") + dec("1006h")), Mouse(32, 6, 5, true), Mouse(32, 7, 5, true))
        b.add("1003 with 1000 sends no motion", feed(dec("1000h") + dec("1003h") + dec("1006h")), Mouse(0, 5, 5, true), Mouse(32, 6, 5, true))
        b.add("1005 keeps the X10 encoding", feed(dec("1000h") + dec("1005h")), Mouse(0, 5, 5, true), Mouse(0, 5, 5, false))
        b.add("1015 keeps the X10 encoding", feed(dec("1000h") + dec("1015h")), Mouse(0, 5, 5, true), Mouse(0, 5, 5, false))
        b.add("1006 reset goes back to X10", feed(dec("1000h") + dec("1006h") + dec("1006l")), Mouse(0, 5, 5, true))

        // DECRQSS: only the conformance level is answered.
        for ((name, text) in listOf(
            "SGR" to "m", "DECSTBM" to "r", "DECSLRM" to "s", "DECSCUSR" to " q", "DECSCA" to "\"q", "unknown" to "x",
        )) {
            b.add("DECRQSS $name", "\u001bP\$q$text\u001b\\")
            b.add("DECRQSS $name after SGR", "\u001b[1;31m\u001bP\$q$text\u001b\\")
        }

        // DSR, XTVERSION, kitty graphics and other queries the official emulator does not answer.
        b.add("DSR DEC operating status", "\u001b[?5n")
        b.add("DSR DEC printer", "\u001b[?15n")
        b.add("DSR DEC keyboard", "\u001b[?26n")
        b.add("DSR plain 15", "\u001b[15n")
        b.add("XTVERSION", "\u001b[>q")
        b.add("XTVERSION with zero", "\u001b[>0q")
        b.add("kitty graphics query", "\u001b_Ga=q,i=31,s=1,v=1,f=24;AAAA\u001b\\")
        b.add("kitty graphics query with the e key", "\u001b_Ga=q,i=1,e=1\u001b\\")
        b.add("kitty graphics transmit", "\u001b_Ga=T,f=24,s=1,v=1,i=7;AAAA\u001b\\")
        b.add("focus events are not sent", dec("1004h") + dec("1004\$p"))

        // CSI t: the window reports, and the ones the official emulator ignores.
        for (op in listOf(0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 17, 18, 19, 20, 21, 24, 25, 99)) {
            b.add("CSI $op t", "\u001b[${op}t")
        }
        b.add("CSI t without argument", "\u001b[t")
        b.add("CSI 8 ; 30 ; 100 t is only a request", "\u001b[8;30;100t\u001b[18t")
        b.add("CSI 14 t after moving", "\u001b[5;7H\u001b[14t")
        b.add("CSI 11 ; 1 t", "\u001b[11;1t")

        // Window title and the title stack.
        b.add("OSC 0 sets the title", "\u001b]0;first\u0007")
        b.add("OSC 2 sets the title", "\u001b]2;second\u001b\\")
        b.add("OSC 1 sets the title too", "\u001b]1;icon\u0007")
        b.add("OSC 2 with UTF-8", "\u001b]2;h\u00e9llo \u65e5\u672c\u8a9e \ud83d\ude00\u0007")
        b.add("OSC 2 empty", "\u001b]2;first\u0007\u001b]2;\u0007")
        b.add("OSC 2 twice", "\u001b]2;one\u0007\u001b]2;two\u0007")
        b.add("title push and pop", "\u001b]2;A\u0007\u001b[22t\u001b]2;B\u0007\u001b[23t")
        b.add("title pop without push", "\u001b]2;A\u0007\u001b[23t")
        b.add("title push before any title", "\u001b[22t\u001b]2;X\u0007\u001b[23t")
        b.add("title pop twice", "\u001b]2;A\u0007\u001b[22;0t\u001b]2;B\u0007\u001b[22;2t\u001b]2;C\u0007\u001b[23t\u001b[23t\u001b[23t")
        b.add("title push with icon argument", "\u001b]2;A\u0007\u001b[22;1t\u001b]2;B\u0007\u001b[23;1t")
        val many = StringBuilder()
        for (i in 1..25) many.append("\u001b]2;t$i\u0007\u001b[22t")
        for (i in 1..4) many.append("\u001b[23t")
        b.add("title stack keeps twenty", many.toString())
        val drain = StringBuilder(many)
        for (i in 1..30) drain.append("\u001b[23t")
        b.add("title stack drained", drain.toString())
        b.add("title at the limit", "\u001b]2;" + "a".repeat(16384 - 2) + "\u0007")
        b.add("title over the limit", "\u001b]2;seed\u0007\u001b]2;" + "a".repeat(16384 - 1) + "\u0007")
        b.add("title over the limit in UTF-16 units", "\u001b]2;seed\u0007\u001b]2;" + "\ud83d\ude00".repeat(8192) + "\u0007")
        b.add("title at the limit in UTF-16 units", "\u001b]2;" + "\ud83d\ude00".repeat(8191) + "\u0007")

        // OSC colour queries and changes.
        for (end in listOf("\u0007", "\u001b\\")) {
            val shown = if (end == "\u0007") "BEL" else "ST"
            for (n in listOf(10, 11, 12)) {
                b.add("OSC $n query ended by $shown", "\u001b]$n;?$end")
            }
            b.add("OSC 10 two queries ended by $shown", "\u001b]10;?;?$end")
            b.add("OSC 10 three queries ended by $shown", "\u001b]10;?;?;?$end")
            b.add("OSC 11 two queries ended by $shown", "\u001b]11;?;?$end")
            b.add("OSC 12 two queries ended by $shown", "\u001b]12;?;?$end")
            b.add("OSC 10 set then query ended by $shown", "\u001b]10;#102030$end\u001b]10;?$end")
        }
        b.add("OSC 10 sets foreground", "\u001b]10;rgb:ff/80/00\u0007\u001b]10;?\u0007")
        b.add("OSC 10 sets foreground with 4 digits", "\u001b]10;rgb:ffff/8080/0000\u0007\u001b]10;?\u0007")
        b.add("OSC 10 sets foreground with 3 digits", "\u001b]10;rgb:fff/800/000\u0007\u001b]10;?\u0007")
        b.add("OSC 10 sets foreground with 1 digit", "\u001b]10;rgb:f/8/0\u0007\u001b]10;?\u0007")
        b.add("OSC 11 sets background", "\u001b]11;#123456\u0007\u001b]11;?\u0007")
        b.add("OSC 11 sets background with 12 digits", "\u001b]11;#123456789abc\u0007\u001b]11;?\u0007")
        b.add("OSC 11 sets background with 9 digits", "\u001b]11;#123456789\u0007\u001b]11;?\u0007")
        b.add("OSC 11 sets background with 3 digits", "\u001b]11;#abc\u0007\u001b]11;?\u0007")
        b.add("OSC 12 sets cursor", "\u001b]12;#abcdef\u0007\u001b]12;?\u0007")
        b.add("OSC 10 sets foreground and background", "\u001b]10;#112233;#445566\u0007\u001b]10;?;?\u0007")
        b.add("OSC 10 sets three colours", "\u001b]10;#112233;#445566;#778899\u0007\u001b]10;?;?;?\u0007\u001b]12;?\u0007")
        b.add("OSC 10 skips with a query between", "\u001b]10;?;#445566\u0007\u001b]11;?\u0007")
        b.add("OSC 11 sets background and cursor", "\u001b]11;#112233;#445566\u0007\u001b]11;?;?\u0007")
        b.add("OSC 10 with a name is ignored", "\u001b]10;blue\u0007\u001b]10;?\u0007")
        b.add("OSC 10 with a short value is ignored", "\u001b]10;#12\u0007\u001b]10;?\u0007")
        b.add("OSC 10 with a bad digit is ignored", "\u001b]10;#12345g\u0007\u001b]10;?\u0007")
        b.add("OSC 10 with rgb: and unequal parts", "\u001b]10;rgb:ff/ff/f\u0007\u001b]10;?\u0007")
        b.add("OSC 10 with uppercase digits", "\u001b]10;#ABCDEF\u0007\u001b]10;?\u0007")
        b.add("OSC 10 with an empty value", "\u001b]10;\u0007\u001b]10;?\u0007")
        b.add("OSC 10 with just a hash", "\u001b]10;#\u0007\u001b]10;?\u0007")
        b.add("OSC 110 resets foreground", "\u001b]10;#102030\u0007\u001b]110\u0007\u001b]10;?\u0007")
        b.add("OSC 111 resets background", "\u001b]11;#102030\u0007\u001b]111\u0007\u001b]11;?\u0007")
        b.add("OSC 112 resets cursor", "\u001b]12;#102030\u0007\u001b]112\u0007\u001b]12;?\u0007")
        b.add("OSC 110 with a parameter", "\u001b]10;#102030\u0007\u001b]110;\u0007\u001b]10;?\u0007")
        b.add("OSC 110 leaves the background", "\u001b]10;#102030\u0007\u001b]11;#405060\u0007\u001b]110\u0007\u001b]10;?;?\u0007")
        b.add("OSC 104 resets everything", "\u001b]10;#102030\u0007\u001b]11;#405060\u0007\u001b]12;#708090\u0007\u001b]104\u0007\u001b]10;?;?;?\u0007")
        b.add("OSC 104 with 256 resets foreground", "\u001b]10;#102030\u0007\u001b]11;#405060\u0007\u001b]104;256\u0007\u001b]10;?;?\u0007")
        b.add("OSC 104 with 257 and 258", "\u001b]11;#405060\u0007\u001b]12;#708090\u0007\u001b]104;257;258\u0007\u001b]11;?;?\u0007")
        b.add("OSC 104 with palette indexes leaves the colours", "\u001b]10;#102030\u0007\u001b]104;1;2;3\u0007\u001b]10;?\u0007")
        b.add("OSC 119 does nothing", "\u001b]10;#102030\u0007\u001b]119\u0007\u001b]10;?\u0007")
        b.add("OSC 119 with a parameter", "\u001b]10;#102030\u0007\u001b]119;1\u0007\u001b]10;?\u0007")
        b.add("RIS keeps the colour answers", "\u001b]10;#102030\u0007\u001bc\u001b]10;?\u0007")

        // OSC 4: never answered, whatever it is given.
        b.add("OSC 4 query is not answered", "\u001b]4;1;?\u0007")
        b.add("OSC 4 sets a colour", "\u001b]4;1;#ff0000\u0007\u001b]4;1;?\u0007")
        b.add("OSC 4 sets several", "\u001b]4;1;rgb:ff/00/00;2;#00ff00;15;#abc\u0007")
        b.add("OSC 4 with a high index", "\u001b]4;200;#abcdef\u0007\u001b]4;200;?\u0007")
        b.add("OSC 4 with an index out of range", "\u001b]4;300;#abcdef\u0007")
        b.add("OSC 4 with a bad index", "\u001b]4;x;#abcdef\u0007")
        b.add("OSC 104 resets a palette entry", "\u001b]4;1;#ff0000\u0007\u001b]104;1\u0007\u001b]4;1;?\u0007")

        // OSC 52: the clipboard, and the size the official emulator accepts.
        b.add("OSC 52 with c", "\u001b]52;c;SGVsbG8=\u0007")
        b.add("OSC 52 with several selections", "\u001b]52;cp;SGVsbG8=\u0007")
        b.add("OSC 52 with an empty selection", "\u001b]52;;SGVsbG8=\u0007")
        b.add("OSC 52 ended by ST", "\u001b]52;c;SGVsbG8=\u001b\\")
        b.add("OSC 52 with UTF-8", "\u001b]52;c;5pel5pys6Kqe\u0007")
        b.add("OSC 52 without padding", "\u001b]52;c;SGVsbA\u0007")
        b.add("OSC 52 query", "\u001b]52;c;?\u0007")
        b.add("OSC 52 with bad base64", "\u001b]52;c;!!!!\u0007")
        b.add("OSC 52 empty", "\u001b]52;c;\u0007")
        b.add("OSC 52 twice", "\u001b]52;c;SGVsbG8=\u0007\u001b]52;c;V29ybGQ=\u0007")
        val atLimit = "QUJD".repeat(102404 / 4)
        b.add("OSC 52 exactly at the limit", "\u001b]52;cp;$atLimit\u0007")
        b.add("OSC 52 one group over the limit", "\u001b]52;cpq;$atLimit\u0007")
        b.add("OSC 52 well under the limit", "\u001b]52;c;" + "QUJD".repeat(1000) + "\u0007")
        b.add("OSC 52 far over the limit", "\u001b]52;c;" + "QUJD".repeat(50000) + "\u0007")
        b.add("OSC 52 after an over-long one", "\u001b]52;cpq;$atLimit\u0007\u001b]52;c;SGVsbG8=\u0007")

        // An OSC string over its limit ends at the character that overflowed, and the rest is text.
        for (end in listOf("\u0007", "\u001b\\")) {
            val shown = if (end == "\u0007") "BEL" else "ST"
            b.add("title over the limit followed by text, $shown", "\u001b]2;" + "a".repeat(16384 - 2) + "XYZ tail" + end + "after")
            b.add("title one over the limit, $shown", "\u001b]2;" + "a".repeat(16384 - 1) + "T" + end + "after")
            b.add("title at the limit with a tail, $shown", "\u001b]2;" + "a".repeat(16384 - 2) + end + "after")
            b.add("OSC 52 over the limit followed by text, $shown", "\u001b]52;cpq;$atLimit and some text" + end + "after")
            b.add("an unknown OSC over the limit, $shown", "\u001b]777;" + "n".repeat(16384 - 4) + "text here" + end + "after")
            b.add("OSC 8 over the limit, $shown", "\u001b]8;;" + "h".repeat(16384 - 4) + "link text" + end + "after")
        }
        b.add("OSC over the limit with line breaks in the tail", "\u001b]2;" + "a".repeat(16384 - 2) + "XY\r\none\r\ntwo" + "\u0007")
        b.add("OSC over the limit with colour in the tail", "\u001b]2;" + "a".repeat(16384 - 2) + "XY\u001b[31mred\u001b[0m" + "\u0007")
        b.add("OSC over the limit with an escape only in the tail", "\u001b]2;" + "a".repeat(16384 - 2) + "XY\u001b[31m" + "\u0007")
        b.add("OSC over the limit with an escape and text in the tail", "\u001b]2;" + "a".repeat(16384 - 2) + "XY\u001b[31mred" + "\u0007")
        b.add("OSC over the limit with a text before an escape in the tail", "\u001b]2;" + "a".repeat(16384 - 2) + "XYZ\u001b[Cred" + "\u0007")
        b.add("OSC over the limit with wide text in the tail", "\u001b]2;" + "a".repeat(16384 - 2) + "X\u65e5\u672c\u8a9e" + "\u0007")
        b.add("OSC over the limit by a character outside the plane", "\u001b]2;" + "a".repeat(16384 - 3) + "\ud83d\ude00tail" + "\u0007")
        b.add("OSC over the limit by a pair at the end", "\u001b]2;" + "a".repeat(16384 - 2) + "\ud83d\ude00tail" + "\u0007")
        b.add("OSC over the limit near the line end", "\u001b[1;70H\u001b]2;" + "a".repeat(16384 - 2) + "X" + "z".repeat(30) + "\u0007")
        b.add("two OSC strings over the limit", "\u001b]2;" + "a".repeat(16384 - 2) + "XY\u0007\u001b]2;" + "b".repeat(16384 - 2) + "XYZ\u0007")

        // DCS + q, XTGETTCAP.
        fun hex(text: String) = text.map { "%02x".format(it.code) }.joinToString("")
        fun tcap(vararg names: String) = "\u001bP+q" + names.joinToString(";") { hex(it) } + "\u001b\\"
        val names = listOf(
            "%i", "#2", "#4", "*7", "k1", "k2", "k3", "k4", "k5", "k6", "k7", "k8", "k9", "k;", "F1", "F2", "F3", "F4", "F5",
            "F6", "F7", "F8", "F9", "FA", "FB", "FC", "FD", "FE", "kb", "kd", "kh", "kl", "kr", "ku", "K1", "K3", "K4", "K5",
            "kB", "kD", "kDN", "kF", "kI", "kP", "kN", "kR", "kUP", "@7", "@8", "Co", "colors", "TN", "name",
            "%1", "&8", "kx", "xx", "TERM", "co", "tn", "",
        )
        for (name in names) {
            b.add("XTGETTCAP ${name.ifEmpty { "(empty name)" }}", tcap(name))
            b.add("XTGETTCAP ${name.ifEmpty { "(empty name)" }} in application cursor mode", dec("1h") + tcap(name))
            b.add("XTGETTCAP ${name.ifEmpty { "(empty name)" }} in application keypad mode", "\u001b=" + tcap(name))
        }
        b.add("XTGETTCAP several names", tcap("kd", "ku", "xx", "TN", "Co"))
        b.add("XTGETTCAP upper case hex", "\u001bP+q" + hex("kb").uppercase() + "\u001b\\")
        b.add("XTGETTCAP a part of odd length", "\u001bP+q6b6\u001b\\")
        b.add("XTGETTCAP odd and even parts", "\u001bP+q6b6;" + hex("kb") + "\u001b\\")
        b.add("XTGETTCAP a pair that is not hex", "\u001bP+qzz" + hex("kb") + "\u001b\\")
        b.add("XTGETTCAP a pair that is not hex in a name", "\u001bP+q6bzz\u001b\\")
        b.add("XTGETTCAP no names", "\u001bP+q\u001b\\")
        b.add("XTGETTCAP only a separator", "\u001bP+q;\u001b\\")
        b.add("XTGETTCAP a trailing separator", "\u001bP+q" + hex("kb") + ";\u001b\\")
        b.add("XTGETTCAP an empty part in the middle", "\u001bP+q" + hex("kb") + ";;" + hex("kd") + "\u001b\\")
        b.add("XTGETTCAP a leading separator", "\u001bP+q;" + hex("kb") + "\u001b\\")
        b.add("XTGETTCAP a NUL in a name", "\u001bP+q00\u001b\\")
        b.add("XTGETTCAP followed by a CPR", tcap("kb") + "\u001b[6n")
        b.add("XTGETTCAP over the limit with text after", "\u001bP+q" + "6b".repeat(8190) + "tail text\u001b\\after")
        b.add("XTGETTCAP at the limit", "\u001bP+q" + "6b".repeat(8191) + "\u001b\\")
        b.add("XTGETTCAP many names", "\u001bP+q" + (1..300).joinToString(";") { hex("kd") } + "\u001b\\")

        // Emoji sequences are not joined: each character takes its own cells, and only zero-width ones join the cell before.
        val emoji = listOf(
            "family" to "\ud83d\udc68\u200d\ud83d\udc69\u200d\ud83d\udc67",
            "family with a boy" to "\ud83d\udc68\u200d\ud83d\udc69\u200d\ud83d\udc67\u200d\ud83d\udc66",
            "heart with a selector" to "\u2764\ufe0f",
            "heart with a text selector" to "\u2764\ufe0e",
            "heart alone" to "\u2764",
            "thumbs up with skin tone" to "\ud83d\udc4d\ud83c\udffd",
            "flag" to "\ud83c\uddef\ud83c\uddf5",
            "two flags" to "\ud83c\uddef\ud83c\uddf5\ud83c\uddfa\ud83c\uddf8",
            "keycap" to "1\ufe0f\u20e3",
            "keycap hash" to "#\ufe0f\u20e3",
            "rainbow flag" to "\ud83c\udff3\ufe0f\u200d\ud83c\udf08",
            "couple with heart" to "\ud83d\udc69\u200d\u2764\ufe0f\u200d\ud83d\udc68",
            "woman technologist" to "\ud83d\udc69\ud83c\udffb\u200d\ud83d\udcbb",
            "sun with a selector" to "\u2600\ufe0f",
            "snowman with a selector" to "\u2603\ufe0f",
            "camera" to "\ud83d\udcf7",
            "joiner alone" to "a\u200db",
            "joiner after a wide character" to "\u65e5\u200d\u672c",
            "selector after a letter" to "a\ufe0f",
            "combining accent" to "e\u0301",
            "two combining accents" to "e\u0301\u0302",
            "a joiner at the start of a line" to "\u200d",
            "hand with a selector" to "\u270b\ufe0f",
            "eye in speech bubble" to "\ud83d\udc41\ufe0f\u200d\ud83d\udde8\ufe0f",
        )
        for ((name, text) in emoji) {
            b.add("emoji $name", text)
            b.add("emoji $name and text after", "[" + text + "]x")
            b.add("emoji $name at the line end", "\u001b[1;78H" + text + "tail")
            b.add("emoji $name at the last column", "\u001b[1;80H" + text + "tail")
            b.add("emoji $name repeated", text.repeat(12))
        }
        return b.list
    }

    /** What both terminals gave after the steps of a case. */
    private class Outcome(val replies: ByteArray, val title: String, val clipboard: List<String>, val cursor: Pair<Int, Int>)

    private fun run(terminal: ParityTerminal, case: Case): Outcome {
        for (step in case.steps) {
            when (step) {
                is Feed -> terminal.feed(step.bytes)
                is Mouse -> terminal.mouse(step.button, step.column, step.row, step.pressed)
            }
        }
        return Outcome(terminal.takeReplies(), terminal.title(), terminal.takeClipboard(), terminal.cursorRow() to terminal.cursorColumn())
    }

    private fun mismatches(termux: Boolean, list: List<Case>): List<String> {
        val found = ArrayList<String>()
        for (case in list) {
            val official = OfficialTerminal(columns = 80, rows = 24)
            val termlib = TermlibTerminal(columns = 80, rows = 24, termux = termux)
            try {
                val expected = run(official, case)
                val actual = run(termlib, case)
                if (!expected.replies.contentEquals(actual.replies)) {
                    found += "${case.name}: replies official=${render(expected.replies)} termlib=${render(actual.replies)}"
                }
                if (expected.title != actual.title) {
                    found += "${case.name}: title official=${shorten(expected.title)} termlib=${shorten(actual.title)}"
                }
                if (expected.cursor != actual.cursor) {
                    found += "${case.name}: cursor official=${expected.cursor} termlib=${actual.cursor}"
                }
                if (expected.clipboard != actual.clipboard) {
                    found += "${case.name}: clipboard official=${expected.clipboard.map { shorten(it) }} termlib=${actual.clipboard.map { shorten(it) }}"
                }
            } finally {
                termlib.close()
                official.close()
            }
        }
        return found
    }

    @Test
    fun aTermuxSessionAnswersLikeTheOfficialEmulator() {
        val found = mismatches(termux = true, list = cases())
        assertEquals(found.joinToString("\n"), emptyList<String>(), found)
    }

    @Test
    fun theSharedAnswersAlsoHoldInTheDistributionVariant() {
        val found = mismatches(termux = false, list = commonCases())
        assertEquals(found.joinToString("\n"), emptyList<String>(), found)
    }

    /**
     * The switch must leave the distribution variant as it was: it still treats DECSET 1003 as a
     * mode, answers DECRQSS SGR and the kitty graphics query, and the DEC status report.
     */
    @Test
    fun distributionVariantKeepsItsOwnAnswers() {
        fun replies(input: String): String {
            val terminal = TermlibTerminal(columns = 80, rows = 24, termux = false)
            try {
                terminal.feed(input.toByteArray(Charsets.ISO_8859_1))
                return render(terminal.takeReplies())
            } finally {
                terminal.close()
            }
        }
        assertEquals("\"\\e[?1003;1\$y\"", replies(dec("1003h") + dec("1003\$p")))
        assertEquals("\"\\e[?1005;1\$y\"", replies(dec("1005h") + dec("1005\$p")))
        assertEquals("\"\\e[?1015;1\$y\"", replies(dec("1015h") + dec("1015\$p")))
        assertEquals("\"\\e[?1000;2\$y\"", replies(dec("1003h") + dec("1000\$p")))
        assertEquals("\"\\e[?66;0\$y\"", replies(dec("66\$p")))
        assertTrue(replies("\u001bP\$qm\u001b\\").startsWith("\"\\eP1\$r"))
        assertTrue(replies("\u001bP\$qx\u001b\\").startsWith("\"\\eP0\$r"))
        assertEquals("\"\\e[?0n\"", replies("\u001b[?5n"))
        assertTrue(replies("\u001b[>q").startsWith("\"\\eP>|libvterm"))
        // No window report, no colour answer: those are the Termux variant's.
        assertEquals("\"\"", replies("\u001b[18t\u001b]10;?\u0007"))
    }

    /** A joined emoji sequence is one two-cell glyph in the distribution variant and separate glyphs in a Termux session. */
    @Test
    fun emojiSequencesAreJoinedOnlyOutsideATermuxSession() {
        val family = "\ud83d\udc68\u200d\ud83d\udc69\u200d\ud83d\udc67".toByteArray(Charsets.UTF_8)
        for ((termux, columns) in listOf(false to 2, true to 6)) {
            val terminal = TermlibTerminal(columns = 80, rows = 24, termux = termux)
            try {
                terminal.feed(family)
                assertEquals("termux=$termux", columns, terminal.cursorColumn())
            } finally {
                terminal.close()
            }
        }
    }

    /** The Termux variant leaves Kitty graphics to nobody, like the official emulator; iTerm images stay. */
    @Test
    fun kittyGraphicsReachTheHostOnlyOutsideATermuxSession() {
        val kitty = "\u001b_Ga=q,i=31,s=1,v=1,f=24;AAAA\u001b\\"
        val iterm = "\u001b]1337;File=inline=1:AAAA\u0007"
        for ((termux, kittyExpected) in listOf(false to true, true to false)) {
            val terminal = TermlibTerminal(columns = 80, rows = 24, termux = termux)
            try {
                terminal.feed(kitty.toByteArray(Charsets.ISO_8859_1))
                assertEquals("kitty, termux=$termux", kittyExpected, terminal.imageFragments > 0)
                val before = terminal.imageFragments
                terminal.feed(iterm.toByteArray(Charsets.ISO_8859_1))
                assertTrue("iTerm image, termux=$termux", terminal.imageFragments > before)
            } finally {
                terminal.close()
            }
        }
    }

    private fun shorten(text: String): String =
        if (text.length > 40) "\"${text.take(20)}...${text.takeLast(10)}\" (${text.length} chars)" else "\"$text\""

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
