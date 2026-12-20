package dev.zerotermux.terminal

import com.termux.terminal.WcWidth
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Every printable code point gets the column width of Termux's WcWidth.width (the table
 * the official emulator uses, copied into termlib by termux-wcwidth.inc). The width is
 * measured on the screen: "\r" then "x" puts the code point at column 1, a trailing "|"
 * always moves the cursor, so the column after the bar is 2 + width. The bar matters
 * because termlib publishes cursor moves only for the last change in an input batch; a
 * zero-width code point moves nothing and would otherwise leave an old position behind.
 *
 * C0 controls and DEL are not printed; both emulators execute them as controls, and the
 * response tests cover that path instead.
 */
class TermlibWidthParityTest {
    private var termlib: ParityTerminal? = null
    private var official: ParityTerminal? = null

    @Before
    fun setUp() {
        termlib = TermlibTerminal(columns = 80, rows = 24)
        official = OfficialTerminal(columns = 80, rows = 24)
    }

    @After
    fun tearDown() {
        termlib?.close()
        official?.close()
    }

    private fun measure(terminal: ParityTerminal, codePoint: Int): Int {
        val text = "\rx" + String(Character.toChars(codePoint)) + "|"
        terminal.feed(text.toByteArray(Charsets.UTF_8))
        return terminal.cursorColumn() - 2
    }

    private fun printable(codePoint: Int) = codePoint != 0x7F && codePoint !in 0xD800..0xDFFF

    @Test
    fun everyPrintableCodePointHasTheWcWidthWidthInTermlib() {
        val terminal = checkNotNull(termlib)
        val mismatches = ArrayList<String>()
        var checked = 0
        for (codePoint in 0x20..0x10FFFF) {
            if (!printable(codePoint)) continue
            checked++
            val expected = WcWidth.width(codePoint)
            val actual = measure(terminal, codePoint)
            if (expected != actual && mismatches.size < 20) {
                mismatches += "U+%04X wcwidth=%d termlib=%d".format(codePoint, expected, actual)
            }
        }
        assertEquals("width differences: $mismatches", emptyList<String>(), mismatches)
        // 0x20..0x10FFFF less DEL and the 2048 surrogates.
        assertEquals(1_112_031, checked)
    }

    @Test
    fun theOfficialEmulatorMatchesWcWidthOnThisRuntime() {
        // The official emulator passes every code point the JVM calls UNASSIGNED through
        // U+FFFD (Character.getType in its input path), so those are not comparable here:
        // on a device they follow the device's Unicode data. Everything else must agree.
        val terminal = checkNotNull(official)
        val mismatches = ArrayList<String>()
        var checked = 0
        var replaced = 0
        for (codePoint in 0x20..0x10FFFF) {
            // C1 controls arrive as UTF-8 but the official input path drops them unprinted.
            if (!printable(codePoint) || codePoint in 0x80..0x9F) continue
            if (Character.getType(codePoint) == Character.UNASSIGNED.toInt()) {
                replaced++
                continue
            }
            checked++
            val expected = WcWidth.width(codePoint)
            val actual = measure(terminal, codePoint)
            if (expected != actual && mismatches.size < 20) {
                mismatches += "U+%04X wcwidth=%d official=%d".format(codePoint, expected, actual)
            }
        }
        assertEquals("width differences: $mismatches", emptyList<String>(), mismatches)
        // The JVM's Unicode data (JDK 17) leaves a large share unassigned; the rest is compared.
        assertTrue("compared $checked, replaced $replaced", checked > 250_000)
    }

    @Test
    fun anchorsFromTheSpecAgreeWithTheOfficialEmulator() {
        // Latin, a combining mark, a CJK ideograph, an emoji presentation character, a text
        // presentation symbol, zero-width joiner, soft hyphen, and an Arabic letter mark.
        val expected = mapOf(
            0x61 to 1, 0x0301 to 0, 0x4E00 to 2, 0x1F600 to 2,
            0x2764 to 1, 0x200D to 0, 0x00AD to 1, 0x061C to 1,
        )
        for ((codePoint, width) in expected) {
            assertEquals("termlib U+%04X".format(codePoint), width, measure(checkNotNull(termlib), codePoint))
            assertEquals("official U+%04X".format(codePoint), width, measure(checkNotNull(official), codePoint))
        }
    }
}
