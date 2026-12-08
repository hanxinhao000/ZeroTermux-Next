package dev.zerotermux.terminal

/**
 * A small VT100 text model that mirrors what the terminal emulator draws, kept as plain text so
 * the AI can read the screen and its scrollback. It understands the escape sequences programs
 * actually emit — cursor motion, erase in display and line, insert/delete lines and characters,
 * scroll regions, the alternate screen and the private modes shells use — and ignores everything
 * else (colors, hyperlinks, images).
 *
 * [TerminalRuntime] feeds it the same output bytes as the emulator while the assistant is on —
 * it is the only reader, so an off switch means no second parse; [text] returns the scrollback
 * followed by the visible rows, which is what a person would scroll back to read.
 */
internal class TerminalScreenText {

    private var cols = 80
    private var rows = 24
    private var screen: Array<Array<String>> = blankScreen(80, 24)
    private var alternate: Array<Array<String>>? = null
    private var usingAlternate = false
    private val scrollback = ArrayDeque<String>()

    private var cx = 0
    private var cy = 0
    private var pendingWrap = false
    private var autowrap = true
    private var scrollTop = 0
    private var scrollBottom = 23
    private var savedCx = 0
    private var savedCy = 0
    private var savedWrap = false
    private var lastChar = ""

    private var state = State.Ground
    private var csiParams = StringBuilder()
    private var csiPrivate = false
    private var skipSt = false
    private var utf8Tail = ByteArray(0)

    /** Folds one chunk of program output into the model. Bytes may split anywhere, including inside a UTF-8 sequence. */
    fun feed(bytes: ByteArray) {
        val data = if (utf8Tail.isEmpty()) bytes else utf8Tail + bytes
        utf8Tail = ByteArray(0)
        var i = 0
        while (i < data.size) {
            val b = data[i].toInt() and 0xFF
            val need = when {
                b < 0x80 -> 1
                b and 0xE0 == 0xC0 -> 2
                b and 0xF0 == 0xE0 -> 3
                b and 0xF8 == 0xF0 -> 4
                else -> {
                    accept(0xFFFD)
                    i++
                    continue
                }
            }
            if (i + need > data.size) {
                utf8Tail = data.copyOfRange(i, data.size)
                break
            }
            // A multibyte lead byte carries 7 - need payload bits; ASCII is the byte itself.
            val leadMask = if (need == 1) 0xFF else 0xFF shr (need + 1)
            var cp = 0
            var valid = true
            for (k in 0 until need) {
                val bb = data[i + k].toInt() and 0xFF
                if (k == 0) {
                    cp = bb and leadMask
                } else {
                    if (bb and 0xC0 != 0x80) {
                        valid = false
                        break
                    }
                    cp = (cp shl 6) or (bb and 0x3F)
                }
            }
            // Overlong forms, surrogates and values past U+10FFFF are not scalar values;
            // Character.toChars would throw on them and take the app down with the parse.
            val scalar = valid && when (need) {
                1 -> true
                2 -> cp >= 0x80
                3 -> cp >= 0x800 && cp !in 0xD800..0xDFFF
                else -> cp in 0x10000..0x10FFFF
            }
            accept(if (scalar) cp else 0xFFFD)
            i += if (scalar) need else 1
        }
    }

    /** The terminal's new cell size; lines are cropped or padded, never reflowed, like libvterm. */
    fun resize(newCols: Int, newRows: Int) {
        cols = newCols.coerceAtLeast(1)
        rows = newRows.coerceAtLeast(1)
        screen = rescale(screen)
        alternate = alternate?.let(::rescale)
        scrollTop = 0
        scrollBottom = rows - 1
        cx = cx.coerceIn(0, cols - 1)
        cy = cy.coerceIn(0, rows - 1)
        pendingWrap = false
    }

    /** Everything the person could read: retained scrollback, then the rows on screen. */
    fun text(): String {
        val out = StringBuilder()
        scrollback.forEach { out.append(it).append('\n') }
        active().forEach { row -> out.append(row.joinToString("").trimEnd()).append('\n') }
        return out.toString().trimEnd('\n')
    }

    // region ---------------------------------------------------------------

    private fun active(): Array<Array<String>> = alternate?.takeIf { usingAlternate } ?: screen

    private fun row(index: Int): Array<String> = active()[index]

    /**
     * The cursor column as a valid cell index. Filling the last column leaves [cx] one past
     * the edge with [pendingWrap] set — real terminals keep cursor position and the wrap
     * flag separate the same way — so cell indexing goes through this instead.
     */
    private val cursorCol: Int get() = cx.coerceAtMost(cols - 1)

    private fun blankRow(): Array<String> = Array(cols) { " " }

    private fun blankScreen(w: Int, h: Int): Array<Array<String>> =
        Array(h) { Array(w) { " " } }

    private fun rescale(old: Array<Array<String>>): Array<Array<String>> =
        Array(rows) { r ->
            if (r < old.size) {
                Array(cols) { c -> old[r].getOrElse(c) { " " } }
            } else {
                blankRow()
            }
        }

    // input handling ---------------------------------------------------------

    /** One decoded code point: ASCII feeds the escape state machine, the rest is cell text. */
    private fun accept(cp: Int) {
        if (state != State.Ground) {
            // Inside an escape or string sequence only ASCII continues the state machine;
            // multibyte content there is swallowed like a real parser would.
            if (cp < 0x80) byte(cp)
            return
        }
        when {
            cp < 0x80 -> byte(cp)
            cp in 0x80..0x9F -> c1(cp)
            else -> putChar(cp)
        }
    }

    /** C1 controls arrive UTF-8 encoded; they mirror the ESC forms. */
    private fun c1(cp: Int) {
        when (cp) {
            0x84 -> lineFeed() // IND
            0x85 -> { // NEL
                cx = 0
                lineFeed()
            }
            0x88 -> Unit // HTS
            0x8D -> { // RI
                if (cy == scrollTop) scrollDown() else cy = (cy - 1).coerceAtLeast(scrollTop)
                pendingWrap = false
            }
            0x8F -> state = State.Ss3
            0x90, 0x98, 0x9E, 0x9F -> { // DCS, SOS, PM, APC
                state = State.SkipString
                skipSt = false
            }
            0x9B -> { // CSI
                state = State.CsiParam
                csiParams = StringBuilder()
                csiPrivate = false
            }
            0x9C -> state = State.Ground // ST
            0x9D -> { // OSC
                state = State.SkipString
                skipSt = false
            }
            else -> Unit
        }
    }

    private fun byte(b: Int) {
        when (state) {
            State.Ground -> if (b == 0x1B) state = State.Escape else putChar(b)
            State.Escape -> escapeByte(b)
            State.CsiParam -> csiParamByte(b)
            State.CsiIgnore -> if (b in 0x40..0x7E) state = State.Ground
            State.SkipString -> when {
                skipSt && b == '\\'.code -> {
                    skipSt = false
                    state = State.Ground
                }
                // BEL ends an OSC the way ST does; zsh and most shells terminate titles with it.
                b == 0x07 || b == 0x9C -> state = State.Ground
                b == 0x1B -> skipSt = true
                else -> skipSt = false
            }
            State.Ss3 -> {
                state = State.Ground
                if (b in 0x40..0x7E) csiFinal(b.toChar(), "")
            }
            State.ConsumeOne -> state = State.Ground
        }
    }

    private fun putChar(cp: Int) {
        if (cp < 0x20 || cp == 0x7F) {
            when (cp) {
                0x08 -> {
                    pendingWrap = false
                    cx = (cx - 1).coerceAtLeast(0)
                }
                0x09 -> {
                    pendingWrap = false
                    cx = ((cx / TAB_STOP + 1) * TAB_STOP).coerceAtMost(cols - 1)
                }
                0x0A -> lineFeed()
                0x0D -> {
                    pendingWrap = false
                    cx = 0
                }
                // Other C0 controls (bell, SO/SI charset shifts, ...) have no text effect.
            }
            return
        }
        val text = String(Character.toChars(cp))
        val width = cellWidth(cp)
        if (width == 0) {
            // Combining marks join the cell before the cursor instead of taking one of their own.
            if (cx > 0 && row(cy)[cx - 1].isNotEmpty()) row(cy)[cx - 1] += text
            return
        }
        if (pendingWrap) {
            lineFeed()
            cx = 0
            pendingWrap = false
        }
        if (cx >= cols) {
            lineFeed()
            cx = 0
        }
        if (width == 2 && cols >= 2) {
            if (cx >= cols - 1) {
                lineFeed()
                cx = 0
            }
            row(cy)[cx] = text
            row(cy)[cx + 1] = ""
            cx += 2
        } else {
            row(cy)[cx] = text
            if (cx + 1 < cols && row(cy)[cx + 1].isEmpty()) row(cy)[cx + 1] = " "
            cx++
        }
        lastChar = text
        if (cx >= cols) {
            cx = cols
            pendingWrap = autowrap
        }
    }

    private fun lineFeed() {
        pendingWrap = false
        if (cy >= scrollBottom) {
            scrollUp()
            cy = scrollBottom
        } else {
            cy++
        }
    }

    private fun scrollUp() {
        val grid = active()
        if (scrollTop == 0 && scrollBottom == rows - 1 && !usingAlternate) {
            scrollback.addLast(row(0).joinToString("").trimEnd())
            if (scrollback.size > SCROLLBACK_LIMIT) scrollback.removeFirst()
        }
        for (r in scrollTop until scrollBottom) grid[r] = grid[r + 1]
        grid[scrollBottom] = blankRow()
    }

    private fun scrollDown() {
        val grid = active()
        for (r in scrollBottom downTo scrollTop + 1) grid[r] = grid[r - 1]
        grid[scrollTop] = blankRow()
    }

    private fun saveCursor() {
        savedCx = cx
        savedCy = cy
        savedWrap = pendingWrap
    }

    private fun restoreCursor() {
        cx = savedCx.coerceIn(0, cols - 1)
        cy = savedCy.coerceIn(0, rows - 1)
        pendingWrap = savedWrap
    }

    private fun reset() {
        screen = blankScreen(cols, rows)
        alternate = null
        usingAlternate = false
        cx = 0
        cy = 0
        pendingWrap = false
        autowrap = true
        scrollTop = 0
        scrollBottom = rows - 1
        scrollback.clear()
        state = State.Ground
    }

    private fun switchAlternate(clear: Boolean) {
        if (!usingAlternate) {
            usingAlternate = true
            if (alternate == null || clear) alternate = blankScreen(cols, rows)
            cx = 0
            cy = 0
            pendingWrap = false
            scrollTop = 0
            scrollBottom = rows - 1
        }
    }

    // escape sequences ---------------------------------------------------------

    private fun escapeByte(b: Int) {
        state = State.Ground
        when (b) {
            '['.code -> {
                state = State.CsiParam
                csiParams = StringBuilder()
                csiPrivate = false
            }
            ']'.code, 'P'.code, 'X'.code, '^'.code, '_'.code -> {
                state = State.SkipString
                skipSt = false
            }
            'O'.code -> state = State.Ss3
            '7'.code -> saveCursor()
            '8'.code -> restoreCursor()
            'M'.code -> { // reverse index
                if (cy == scrollTop) scrollDown() else cy = (cy - 1).coerceAtLeast(scrollTop)
                pendingWrap = false
            }
            'D'.code -> lineFeed()
            'E'.code -> {
                cx = 0
                lineFeed()
            }
            'c'.code -> reset()
            '('.code, ')'.code, '*'.code, '+'.code, '#'.code, '%'.code -> state = State.ConsumeOne
            // '=', '>', ' ' and anything else: ignore the sequence.
        }
    }

    private fun csiParamByte(b: Int) {
        when {
            b == '?'.code -> csiPrivate = true
            b in '0'.code..'9'.code || b == ';'.code || b == ':'.code -> {
                // The list is bounded: past the cap the whole sequence is ignored, so a
                // runaway parameter string cannot grow the buffer without limit.
                if (csiParams.length >= CSI_PARAMS_LIMIT) {
                    state = State.CsiIgnore
                } else {
                    csiParams.append(b.toChar())
                }
            }
            b == ' '.code || b == '>'.code || b == '!'.code -> state = State.CsiIgnore
            b in 0x20..0x2F -> state = State.CsiIgnore
            b in 0x40..0x7E -> {
                state = State.Ground
                csiFinal(b.toChar(), csiParams.toString())
            }
        }
    }

    private fun csiFinal(final: Char, params: String) {
        if (final == 'h' || final == 'l') {
            csiMode(final == 'h', params)
            return
        }
        // A count saturates at the screen's size: cursor motion clamps to the edges anyway,
        // and repeat, insert, delete and scroll loops stay bounded however large a program
        // makes the parameter. Modes never reach this far ('h' and 'l' return above).
        val limit = maxOf(rows, cols)
        val args = params.split(';').map {
            (it.substringBefore(':').toIntOrNull() ?: 0).coerceAtMost(limit)
        }
        val p1 = args.getOrElse(0) { 0 }
        val p2 = args.getOrElse(1) { 0 }
        when (final) {
            'A' -> moveCursor(-p1.coerceAtLeast(1), 0)
            'B' -> moveCursor(p1.coerceAtLeast(1), 0)
            'C' -> {
                cx = (cx + p1.coerceAtLeast(1)).coerceAtMost(cols - 1)
                pendingWrap = false
            }
            'D' -> {
                cx = (cx - p1.coerceAtLeast(1)).coerceAtLeast(0)
                pendingWrap = false
            }
            'E' -> {
                cy = (cy + p1.coerceAtLeast(1)).coerceAtMost(scrollBottom)
                cx = 0
                pendingWrap = false
            }
            'F' -> {
                cy = (cy - p1.coerceAtLeast(1)).coerceAtLeast(scrollTop)
                cx = 0
                pendingWrap = false
            }
            'G', '`' -> {
                cx = (p1 - 1).coerceIn(0, cols - 1)
                pendingWrap = false
            }
            'd' -> {
                cy = (p1 - 1).coerceIn(0, rows - 1)
                pendingWrap = false
            }
            'H', 'f' -> {
                cy = if (p1 > 0) (p1 - 1).coerceIn(0, rows - 1) else 0
                cx = if (p2 > 0) (p2 - 1).coerceIn(0, cols - 1) else 0
                pendingWrap = false
            }
            'J' -> eraseDisplay(p1)
            'K' -> eraseLine(p1)
            'L' -> insertLines(p1.coerceAtLeast(1))
            'M' -> deleteLines(p1.coerceAtLeast(1))
            'P' -> deleteChars(p1.coerceAtLeast(1))
            '@' -> insertChars(p1.coerceAtLeast(1))
            'X' -> eraseChars(p1.coerceAtLeast(1))
            'S' -> repeat(p1.coerceAtLeast(1)) { scrollUp() }
            'T' -> if (args.size <= 1) repeat(p1.coerceAtLeast(1)) { scrollDown() }
            'r' -> {
                scrollTop = if (p1 > 0) (p1 - 1).coerceIn(0, rows - 1) else 0
                scrollBottom = if (p2 > 0) (p2 - 1).coerceIn(scrollTop, rows - 1) else rows - 1
                cx = 0
                cy = 0
                pendingWrap = false
            }
            's' -> saveCursor()
            'u' -> restoreCursor()
            'b' -> repeat(p1.coerceAtLeast(1)) {
                if (lastChar.isNotEmpty()) putChar(lastChar.codePointAt(0))
            }
            // 'm' colors, 'q' cursor style, 't' window ops and the rest carry no text.
        }
    }

    private fun moveCursor(dy: Int, dx: Int) {
        cy = (cy + dy).coerceIn(scrollTop, scrollBottom)
        cx = (cx + dx).coerceIn(0, cols - 1)
        pendingWrap = false
    }

    private fun csiMode(set: Boolean, params: String) {
        val private = csiPrivate || params.startsWith('?')
        params.removePrefix("?").split(';').forEach { raw ->
            val mode = raw.trim().toIntOrNull() ?: return@forEach
            when {
                private && mode == 7 -> autowrap = set
                private && set && mode == 1049 -> {
                    saveCursor()
                    switchAlternate(clear = true)
                }
                private && set && mode == 1047 -> switchAlternate(clear = true)
                private && set && mode == 47 -> switchAlternate(clear = false)
                private && set && mode == 1048 -> saveCursor()
                private && !set && mode == 1049 -> {
                    usingAlternate = false
                    restoreCursor()
                }
                private && !set && (mode == 47 || mode == 1047) -> usingAlternate = false
                private && !set && mode == 1048 -> restoreCursor()
            }
        }
    }

    private fun eraseDisplay(mode: Int) {
        when (mode) {
            0 -> {
                for (c in cursorCol until cols) row(cy)[c] = " "
                for (r in cy + 1 until rows) row(r).fill(" ")
            }
            1 -> {
                for (r in 0 until cy) row(r).fill(" ")
                for (c in 0..cursorCol) row(cy)[c] = " "
            }
            2 -> active().forEach { it.fill(" ") }
            3 -> {
                active().forEach { it.fill(" ") }
                scrollback.clear()
            }
        }
    }

    private fun eraseLine(mode: Int) {
        when (mode) {
            0 -> for (c in cursorCol until cols) row(cy)[c] = " "
            1 -> for (c in 0..cursorCol) row(cy)[c] = " "
            2 -> row(cy).fill(" ")
        }
    }

    private fun copyRow(src: Int, dst: Int) {
        val from = row(src)
        val to = row(dst)
        for (c in 0 until cols) to[c] = from[c]
    }

    private fun insertLines(count: Int) {
        for (r in scrollBottom downTo cy + count) copyRow(r - count, r)
        for (r in cy until (cy + count).coerceAtMost(scrollBottom + 1)) row(r).fill(" ")
    }

    private fun deleteLines(count: Int) {
        for (r in cy..scrollBottom - count) copyRow(r + count, r)
        for (r in (scrollBottom - count + 1).coerceAtLeast(cy)..scrollBottom) row(r).fill(" ")
    }

    private fun deleteChars(count: Int) {
        val line = row(cy)
        for (c in cursorCol until cols) {
            val src = c + count
            line[c] = if (src < cols) line[src] else " "
        }
    }

    private fun insertChars(count: Int) {
        val line = row(cy)
        for (c in cols - 1 downTo cursorCol + count) line[c] = line[c - count]
        for (c in cursorCol until (cursorCol + count).coerceAtMost(cols)) line[c] = " "
    }

    private fun eraseChars(count: Int) {
        for (c in cursorCol until (cursorCol + count).coerceAtMost(cols)) row(cy)[c] = " "
    }

    private enum class State { Ground, Escape, CsiParam, CsiIgnore, SkipString, Ss3, ConsumeOne }

    private companion object {
        const val TAB_STOP = 8
        const val SCROLLBACK_LIMIT = 1000
        /** CSI parameter strings longer than this are not real sequences; the rest is ignored. */
        const val CSI_PARAMS_LIMIT = 128

        /** wcwidth-lite: 0 for combining/zero-width, 2 for wide CJK and emoji, else 1. */
        fun cellWidth(cp: Int): Int = when (cp) {
            in 0x0300..0x036F, in 0x1AB0..0x1AFF, in 0x1DC0..0x1DFF, in 0x20D0..0x20FF,
            in 0xFE20..0xFE2F, 0x200B, 0x200C, 0x200D, 0xFEFF -> 0
            in 0x1100..0x115F, in 0x2E80..0x303E, in 0x3041..0x33FF, in 0x3400..0x4DBF,
            in 0x4E00..0x9FFF, in 0xA000..0xA4CF, in 0xAC00..0xD7A3, in 0xF900..0xFAFF,
            in 0xFE30..0xFE6F, in 0xFF00..0xFF60, in 0xFFE0..0xFFE6, in 0x1F300..0x1FAFF,
            in 0x20000..0x3FFFD -> 2
            else -> 1
        }
    }
}
