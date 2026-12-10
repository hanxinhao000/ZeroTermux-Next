package dev.zerotermux.terminal

import java.io.ByteArrayOutputStream

/** `CSI ? 12 h` — DECSET private mode 12, libvterm's cursor-blink switch. */
internal val CursorBlinkOnSequence = "\u001b[?12h".toByteArray()

/** `CSI ? 12 l` — DECRST private mode 12; also what resets append after a cursor restore. */
internal val CursorBlinkOffSequence = "\u001b[?12l".toByteArray()

private const val ESC = 0x1B
private const val CAN = 0x18
private const val SUB = 0x1A
private const val LEFT_BRACKET = 0x5B
private const val INTERROGATIVE = 0x3F
private const val SPACE = 0x20
private const val EXCLAMATION = 0x21
private const val LOW_Q = 0x71
private const val LOW_H = 0x68
private const val LOW_L = 0x6C
private const val LOW_P = 0x70
private const val ESC_C = 0x63
private const val ESC_8 = 0x38
private const val MODE_CURSOR_BLINK = 12
private const val MODE_SAVE_CURSOR = 1048
private const val MODE_ALT_SCREEN_SAVE = 1049

private val INTERMED_RANGE = 0x20..0x2F
private val CSI_BODY_RANGE = 0x20..0x3F
private val ESCAPE_FINAL_RANGE = 0x30..0x7E
private val FINAL_RANGE = 0x40..0x7E
private val LEADER_RANGE = 0x3C..0x3F
private val ARG_RANGE = 0x30..0x3B

/**
 * Rewrites a session's program output before it reaches the termlib emulator so the cursor
 * stays steady while the cursor-blink setting is off. termlib 0.4.0 exposes no way to set
 * libvterm's cursor-blink property, so the sequences that would turn blinking back on are
 * rewritten on the way in:
 *
 * - DECSCUSR (`CSI Ps SP q`) blinking styles become the steady style of the same shape:
 *   0, 1 and a missing parameter map to 2, 3 to 4, 5 to 6; steady styles and values libvterm
 *   ignores pass through untouched.
 * - DECSET mode 12 (`CSI ? 12 h`) loses the 12 argument and gains a trailing `CSI ? 12 l`.
 * - DECRST (`CSI ? ... l`) restoring a saved cursor through modes 1048 or 1049, DECSTR
 *   (`CSI ! p`), RIS (`ESC c`) and DECRC (`ESC 8`) — all of which make libvterm blink again —
 *   are followed by `CSI ? 12 l`.
 *
 * Everything else passes through byte for byte. The parser is a small state machine rather
 * than a regex because escape sequences can split across output chunks; a sequence is only
 * ever rewritten once complete. [cursorBlink] is read when each sequence completes, so a
 * toggle takes effect from the next sequence on, including one that started before it.
 */
internal class CursorBlinkFilter(private val cursorBlink: () -> Boolean) {

    private enum class State { Ground, Escape, Csi }

    private var state = State.Ground
    private var escapePlain = true
    private var seqStart = 0
    private var pendingBytes = ByteArray(0)

    /** The bytes the emulator should see for this chunk of program output. */
    fun filter(bytes: ByteArray): ByteArray {
        val data = if (pendingBytes.isEmpty()) bytes else pendingBytes + bytes
        pendingBytes = ByteArray(0)
        // A sequence held over from the last chunk starts at data[0]; a fresh one gets
        // its start recorded when its ESC is seen.
        seqStart = 0
        val out = ByteArrayOutputStream(data.size + CursorBlinkOffSequence.size)
        var dirty = false
        var emitFrom = 0
        var i = 0
        while (i < data.size) {
            val b = data[i].toInt() and 0xFF
            when (state) {
                State.Ground -> {
                    if (b == ESC) {
                        out.write(data, emitFrom, i - emitFrom)
                        seqStart = i
                        escapePlain = true
                        state = State.Escape
                    }
                    i++
                }
                State.Escape -> when {
                    b == ESC -> {
                        escapePlain = true
                        i++
                    }
                    b in INTERMED_RANGE -> {
                        escapePlain = false
                        i++
                    }
                    b == LEFT_BRACKET -> {
                        state = State.Csi
                        i++
                    }
                    b in ESCAPE_FINAL_RANGE -> {
                        i++
                        if (emitEscape(data, seqStart, i, out)) dirty = true
                        emitFrom = i
                        state = State.Ground
                    }
                    b == CAN || b == SUB -> {
                        out.write(data, seqStart, i - seqStart)
                        emitFrom = i
                        state = State.Ground
                    }
                    else -> i++
                }
                State.Csi -> when {
                    b == ESC -> {
                        out.write(data, seqStart, i - seqStart)
                        emitFrom = i
                        seqStart = i
                        escapePlain = true
                        state = State.Escape
                        i++
                    }
                    b in CSI_BODY_RANGE -> i++
                    b in FINAL_RANGE -> {
                        i++
                        if (emitCsi(data, seqStart, i, out)) dirty = true
                        emitFrom = i
                        state = State.Ground
                    }
                    else -> {
                        out.write(data, seqStart, i - seqStart)
                        emitFrom = i
                        state = State.Ground
                    }
                }
            }
        }
        if (state != State.Ground) {
            pendingBytes = data.copyOfRange(seqStart, data.size)
        } else {
            out.write(data, emitFrom, data.size - emitFrom)
        }
        return if (dirty || state != State.Ground) out.toByteArray() else data
    }

    /** Unsigned byte at [i]; sequence bytes are ASCII, so this only matters for >= 0x80. */
    private fun ByteArray.u(i: Int): Int = this[i].toInt() and 0xFF

    /** Emits a complete escape sequence `data[start until end)`; true when bytes were added. */
    private fun emitEscape(data: ByteArray, start: Int, end: Int, out: ByteArrayOutputStream): Boolean {
        out.write(data, start, end - start)
        val reset = escapePlain &&
            !cursorBlink() &&
            (data.u(end - 1) == ESC_C || data.u(end - 1) == ESC_8)
        if (reset) out.write(CursorBlinkOffSequence)
        return reset
    }

    /** Emits a complete CSI sequence `data[start until end)`; true when bytes were added. */
    private fun emitCsi(data: ByteArray, start: Int, end: Int, out: ByteArrayOutputStream): Boolean {
        val finalAt = end - 1
        var p = start + 2
        while (p < finalAt && data.u(p) in LEADER_RANGE) p++
        val leaderEnd = p
        while (p < finalAt && data.u(p) in ARG_RANGE) p++
        val argsEnd = p
        var valid = true
        for (k in p until finalAt) {
            if (data.u(k) !in INTERMED_RANGE) {
                valid = false
                break
            }
        }
        if (!valid) {
            out.write(data, start, end - start)
            return false
        }
        val leaderEmpty = leaderEnd == start + 2
        val leaderQuestion = leaderEnd - (start + 2) == 1 && data.u(start + 2) == INTERROGATIVE
        val argsStart = leaderEnd
        val intermedsEmpty = argsEnd == finalAt
        val singleIntermed = finalAt - argsEnd == 1
        val intermedByte = if (singleIntermed) data.u(argsEnd) else 0
        val finalB = data.u(finalAt)
        val blink = cursorBlink()
        return when {
            leaderEmpty && singleIntermed && intermedByte == SPACE && finalB == LOW_Q ->
                rewriteCursorStyle(data, argsStart, argsEnd, start, end, out, blink)
            leaderQuestion && intermedsEmpty && finalB == LOW_H ->
                rewriteModeSet(data, argsStart, argsEnd, start, end, out, blink)
            leaderQuestion && intermedsEmpty && finalB == LOW_L ->
                rewriteModeReset(data, argsStart, argsEnd, start, end, out, blink)
            leaderEmpty && singleIntermed && intermedByte == EXCLAMATION && finalB == LOW_P -> {
                out.write(data, start, end - start)
                if (!blink) {
                    out.write(CursorBlinkOffSequence)
                    true
                } else {
                    false
                }
            }
            else -> {
                out.write(data, start, end - start)
                false
            }
        }
    }

    /** DECSCUSR: rewrite the first argument to the steady style of the same shape. */
    private fun rewriteCursorStyle(
        data: ByteArray,
        argsStart: Int,
        argsEnd: Int,
        seqStart: Int,
        seqEnd: Int,
        out: ByteArrayOutputStream,
        blink: Boolean,
    ): Boolean {
        if (blink) {
            out.write(data, seqStart, seqEnd - seqStart)
            return false
        }
        val args = String(data, argsStart, argsEnd - argsStart, Charsets.US_ASCII)
        val firstEnd = args.indexOfAny(charArrayOf(';', ':')).let { if (it < 0) args.length else it }
        val first = args.substring(0, firstEnd)
        val mapped = when {
            first.isEmpty() -> '2'
            else -> when (first.toIntOrNull()) {
                0, 1 -> '2'
                3 -> '4'
                5 -> '6'
                else -> return passThrough(data, seqStart, seqEnd, out)
            }
        }
        out.write(ESC)
        out.write(LEFT_BRACKET)
        out.write(mapped.code)
        out.write(args.substring(firstEnd).toByteArray(Charsets.US_ASCII))
        out.write(SPACE)
        out.write(LOW_Q)
        return true
    }

    /** DECSET: drop mode 12 from the argument list and append `CSI ? 12 l`. */
    private fun rewriteModeSet(
        data: ByteArray,
        argsStart: Int,
        argsEnd: Int,
        seqStart: Int,
        seqEnd: Int,
        out: ByteArrayOutputStream,
        blink: Boolean,
    ): Boolean {
        val args = String(data, argsStart, argsEnd - argsStart, Charsets.US_ASCII)
        val modes = args.split(';', ':').filter { it.isNotEmpty() }
        val kept = modes.filter { it.toIntOrNull() != MODE_CURSOR_BLINK }
        if (blink || kept.size == modes.size) {
            return passThrough(data, seqStart, seqEnd, out)
        }
        if (kept.isEmpty()) {
            out.write(CursorBlinkOffSequence)
            return true
        }
        out.write(ESC)
        out.write(LEFT_BRACKET)
        out.write(INTERROGATIVE)
        out.write(kept.joinToString(";").toByteArray(Charsets.US_ASCII))
        out.write(LOW_H)
        out.write(CursorBlinkOffSequence)
        return true
    }

    /** DECRST: a restore through modes 1048/1049 brings the saved blink state back. */
    private fun rewriteModeReset(
        data: ByteArray,
        argsStart: Int,
        argsEnd: Int,
        seqStart: Int,
        seqEnd: Int,
        out: ByteArrayOutputStream,
        blink: Boolean,
    ): Boolean {
        out.write(data, seqStart, seqEnd - seqStart)
        if (blink) return false
        val args = String(data, argsStart, argsEnd - argsStart, Charsets.US_ASCII)
        val restores = args.split(';', ':').any {
            it.toIntOrNull() == MODE_SAVE_CURSOR || it.toIntOrNull() == MODE_ALT_SCREEN_SAVE
        }
        if (restores) out.write(CursorBlinkOffSequence)
        return restores
    }

    private fun passThrough(
        data: ByteArray,
        seqStart: Int,
        seqEnd: Int,
        out: ByteArrayOutputStream,
    ): Boolean {
        out.write(data, seqStart, seqEnd - seqStart)
        return false
    }
}
