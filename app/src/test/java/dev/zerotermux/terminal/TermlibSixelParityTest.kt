package dev.zerotermux.terminal

import org.connectbot.terminal.SixelDecoder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A Sixel picture must come out of termlib pixel for pixel as the official Termux emulator
 * (`TerminalSixel` of the pinned termux-app commit, upstream/termux-app.json) draws it: the same
 * size, the same pixels, and the cursor in the same place afterwards. Each case runs on a fresh
 * pair of terminals. The official side keeps the picture in an android.graphics.Bitmap, which the
 * unit tests get from a test-only copy (app/src/test/java/android/graphics/Bitmap.java).
 */
class TermlibSixelParityTest {

    private class Case(val name: String, val input: String, val row: Int = 0, val column: Int = 0)

    private fun dcs(data: String, intro: String = "q") = "\u001bP$intro$data\u001b\\"

    private fun rows(count: Int, width: Int, color: Int = 1): String =
        (0 until count).joinToString("-") { "#$color!$width~" }

    private fun cases(): List<Case> {
        val list = ArrayList<Case>()
        fun add(name: String, input: String, row: Int = 0, column: Int = 0) =
            list.add(Case(name, if (row == 0 && column == 0) input else "\u001b[${row + 1};${column + 1}H$input", row, column))

        add("one column", dcs("#1;2;100;0;0~"))
        add("one sixel line in red", dcs("#1;2;100;0;0!10~"))
        add("introducer with parameters", dcs("#1;2;0;100;0!10~", "0;0;0q"))
        add("introducer with one parameter", dcs("#1;2;0;100;0!10~", "9q"))
        add("introducer with a transparent background", dcs("#1;2;0;100;0!10~", "0;1;0q"))
        add("two sixel lines", dcs("#1;2;0;0;100!15~-#2;2;100;100;0!15~"))
        add("multiple of a cell in both directions", dcs("#1;2;100;0;0" + rows(10, 10)))
        add("multiple of a cell in both directions and wide", dcs("#1;2;100;0;0" + rows(10, 30)))
        add("width a multiple of the cell, height not", dcs("#1;2;100;0;0!20~-!20~"))
        add("height a multiple of the cell, width not", dcs("#1;2;100;0;0" + rows(10, 13)))
        add("default colour is black", dcs("!8~"))
        add("palette colours 0 to 15", dcs((0..15).joinToString("") { "#$it~" }))
        add("palette colours past the sixteenth are transparent", dcs("#16~~~~#200~~~~#255~~"))
        add("colour defined in percent", dcs("#5;2;50;25;75!6~"))
        add("colour at 100 percent", dcs("#5;2;100;100;100!6~"))
        add("colour redefined", dcs("#5;2;100;0;0!3~#5;2;0;0;100!3~"))
        add("select without defining", dcs("#3!4~#4!4~#3!4~"))
        add("every bit pattern", dcs("#2;2;100;100;100" + (63..126).map { it.toChar() }.joinToString("")))
        add("graphics carriage return overprints", dcs("#1;2;100;0;0!8~\$#2;2;0;100;0!4N"))
        add("graphics new line only", dcs("-"))
        add("carriage return only", dcs("\$"))
        add("empty data", dcs(""))
        add("question marks only", dcs("!12?"))
        add("repeat of zero", dcs("#1;2;100;0;0!0~~"))
        add("repeat without a count", dcs("#1;2;100;0;0!~"))
        add("repeat at the limit", dcs("#1;2;100;0;0!8192~"))
        add("repeat over the limit", dcs("#1;2;100;0;0!8193~~"))
        add("raster attributes with a size", dcs("\"1;1;30;12#1;2;100;0;0!30~-!30~"))
        add("raster attributes larger than the data", dcs("\"1;1;200;100#1;2;100;0;0!10~"))
        add("raster attributes smaller than the data", dcs("\"1;1;4;4#1;2;100;0;0!25~-!25~"))
        add("raster attributes with a zero size", dcs("\"1;1;0;0#1;2;100;0;0!10~"))
        add("raster attributes with three fields", dcs("\"1;1;30#1;2;100;0;0!10~"))
        add("raster attributes with a trailing separator", dcs("\"1;1;30;12;#1;2;100;0;0!10~"))
        add("colour above 255", dcs("#256~~"))
        add("colour at 255", dcs("#255;2;10;20;30!4~"))
        add("colour with HLS is dropped", dcs("#1;1;120;50;100!10~"))
        add("colour with an unknown type", dcs("#1;3;1;2;3!10~"))
        add("colour with a short definition", dcs("#1;2;100;0!10~"))
        add("colour with a trailing separator", dcs("#1;2;100;0;0;!10~"))
        add("colour component over 100", dcs("#1;2;101;0;0!10~"))
        add("hue over 360", dcs("#1;1;361;0;0!10~"))
        add("an invalid character", dcs("#1;2;100;0;0!10~%~"))
        add("a multi-byte character", dcs("#1;2;100;0;0!10~\u00c3\u00a9"))
        add("spaces are ignored", dcs("#1;2;100;0;0 !10 ~ ~ "))
        add("a tab is white space", dcs("#1;2;100;0;0!10\t~"))
        add("carriage returns and line feeds are ignored", dcs("#1;2;100;0;0\r\n!10~\r\n~"))
        add("form feeds are ignored", dcs("#1;2;100;0;0!10~\u000c~"))
        add("a vertical tab is invalid", dcs("#1;2;100;0;0\u000b!10~"))
        add("a backspace is invalid", dcs("#1;2;100;0;0!10~\b~"))
        add("line ends inside the string", "\u001bPq#1;2;100;0;0\n!10~\r\n-\n!10~\u001b\\")
        add("at the cursor", dcs("#1;2;100;0;0!10~-!10~"), row = 4, column = 3)
        add("at the last columns", dcs("#1;2;100;0;0!100~-!100~"), row = 2, column = 75)
        add("wider than the screen", dcs("#1;2;100;0;0!900~"), row = 1, column = 0)
        add("wider than the rest of the line", dcs("#1;2;100;0;0!200~-!200~"), row = 3, column = 70)
        add("at the bottom", dcs("#1;2;100;0;0" + rows(3, 20)), row = 22, column = 5)
        add("taller than the screen", dcs("#1;2;100;0;0" + rows(100, 20)), row = 0, column = 0)
        add("taller than the screen from the middle", dcs("#1;2;100;0;0" + rows(100, 20)), row = 12, column = 10)
        add("one row at the last line", dcs("#1;2;100;0;0!10~"), row = 23, column = 0)
        val big = StringBuilder("\"1;1;300;120")
        for (line in 0 until 20) {
            for (color in 1..8) {
                big.append("#$color;2;${color * 10};${100 - color * 10};${line * 5}")
                big.append("!${20 + color}${(63 + (line + color) % 64).toChar()}")
                big.append("\$")
            }
            big.append("-")
        }
        add("a long picture split into parts", dcs(big.toString()))
        // An invalid string stops where the official emulator found out, and what follows is text.
        add("an error in the first part is followed by text", dcs("#1;2;100;0!10~-!5~ and more text"))
        add("an error in the first part, next command a raster", dcs("#1;9;1;2;3\"1;1;10;10#1;2;100;0;0!10~ tail"))
        add("an error found at the end is silent", dcs("#1;2;100;0;0!10~%"))
        add("an error in a later part is silent", dcs("#1;2;100;0;0" + "~".repeat(8200) + "#2;2;100;0!5~tail"))
        add("a valid long first part and an error in the second", dcs("#1;2;100;0;0" + "~".repeat(8200) + "#2;2;100;0;0!5~%tail#3!2~more"))
        add("an error and a line break in the text", dcs("#300!10~ one\r\ntwo\r\nthree"))
        add("an error with wide text", dcs("#300!10~\u00c3\u00a9\u00c3\u00a9 abc"))
        add("text after the error scrolls the screen", dcs("#300!10~" + "line\r\n".repeat(30)), row = 20)
        add("a string without a command start overflows", dcs("~".repeat(20000)))
        add("a string with a command start overflows", dcs("#1;2;100;0;0" + "~".repeat(17000)))
        add("a string at the overflow limit", dcs("#1;2;100;0;0" + "~".repeat(16384 - 12)))
        val many = StringBuilder()
        for (i in 0 until 3000) many.append("#${i % 16}!${1 + i % 7}${(63 + i % 64).toChar()}")
        add("many short commands", dcs(many.toString()))
        list += Case("a picture after text", "abc" + dcs("#1;2;100;0;0!10~-!10~") + "def", row = 0, column = 3)
        list += Case("a picture after a line break", "abc\r\n" + dcs("#1;2;100;0;0!10~-!10~"), row = 1, column = 0)
        return list
    }

    @Test
    fun picturesMatchThePixelsOfTheOfficialEmulator() {
        val mismatches = ArrayList<String>()
        for (case in cases()) {
            val official = OfficialTerminal(columns = 80, rows = 24)
            val termlib = TermlibTerminal(columns = 80, rows = 24, termux = true)
            try {
                val input = case.input.toByteArray(Charsets.ISO_8859_1)
                official.feed(input)
                termlib.feed(input)
                val expected = official.sixelAnywhere()
                val actual = termlib.sixel
                when {
                    expected == null && actual == null -> Unit
                    expected == null -> mismatches += "${case.name}: official drew nothing, termlib ${actual!!.width}x${actual.height}"
                    actual == null -> mismatches += "${case.name}: official ${expected.first}x${expected.second}, termlib drew nothing"
                    expected.first != actual.width || expected.second != actual.height ->
                        mismatches += "${case.name}: official ${expected.first}x${expected.second}, termlib ${actual.width}x${actual.height}"
                    !expected.third.contentEquals(actual.pixels) -> {
                        val index = expected.third.indices.first { expected.third[it] != actual.pixels[it] }
                        mismatches += "${case.name}: pixel ${index % actual.width},${index / actual.width} " +
                            "official=%08x termlib=%08x".format(expected.third[index], actual.pixels[index])
                    }
                    else -> Unit
                }
                if (official.cursorRow() != termlib.cursorRow() || official.cursorColumn() != termlib.cursorColumn()) {
                    mismatches += "${case.name}: cursor official=${official.cursorRow()},${official.cursorColumn()} " +
                        "termlib=${termlib.cursorRow()},${termlib.cursorColumn()}"
                }
                val sent = official.takeReplies()
                if (!sent.contentEquals(termlib.takeReplies())) mismatches += "${case.name}: the replies differ"
            } finally {
                termlib.close()
                official.close()
            }
        }
        assertEquals(mismatches.joinToString("\n"), emptyList<String>(), mismatches)
    }

    @Test
    fun theDecoderRejectsWhatItCannotDraw() {
        fun decode(data: String, maxPixels: Long = 16L * 1024 * 1024) =
            data.toByteArray(Charsets.ISO_8859_1).let { SixelDecoder.decode(it, it.size, 10, 20, 80, maxPixels).image }
        assertNotNull(decode("#1;2;100;0;0!10~"))
        assertNull(decode("#1;1;120;50;100!10~"))
        assertNull(decode("!8193~"))
        assertNull(decode("\u0001"))
        // Growing past the limit drops the picture; the first 100 by 100 pixels are not counted, as there.
        assertNull(decode("#1;2;100;0;0!200~", maxPixels = 5000))
    }

    @Test
    fun theDecodedPictureCoversWholeCells() {
        val data = "#1;2;100;0;0!13~-!13~".toByteArray()
        val image = SixelDecoder.decode(data, data.size, 10, 20, 80, 16L * 1024 * 1024).image
        assertNotNull(image)
        image!!
        assertEquals(20, image.width)
        assertEquals(20, image.height)
        assertEquals(2, image.columns)
        assertEquals(1, image.rows)
        assertTrue(image.movement and 1L != 0L)
    }
}
