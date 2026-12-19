package dev.zerotermux.plugins.data.rpc

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets

/** Longest protocol 3 line in bytes, newline excluded. */
internal const val RPC_MAX_LINE_BYTES = 1_048_576

/** Why a line was dropped before it could be a message. */
internal enum class RpcViolationKind { TooLong, InvalidUtf8 }

/**
 * Splits a byte stream into protocol 3 lines: one JSON message per `\n`, a trailing `\r`
 * removed, UTF-8 checked strictly. A line past [maxLineBytes] is discarded up to the next
 * newline, so a runaway writer costs one violation, not memory. Input arrives from the
 * drain thread; the reader is not shared across threads.
 */
internal class RpcLineReader(
    private val maxLineBytes: Int = RPC_MAX_LINE_BYTES,
    private val onLine: (String) -> Unit,
    private val onViolation: (RpcViolationKind) -> Unit,
) {
    private val pending = ByteArrayOutputStream()
    private var skipping = false

    fun accept(chunk: ByteArray, offset: Int, length: Int) {
        var start = offset
        val end = offset + length
        for (i in offset until end) {
            if (chunk[i] != NEWLINE) continue
            append(chunk, start, i)
            finishLine()
            start = i + 1
        }
        append(chunk, start, end)
    }

    /** The stream ended; a last line without a newline still counts. */
    fun finish() {
        if (pending.size() > 0 || skipping) finishLine()
    }

    private fun append(chunk: ByteArray, from: Int, to: Int) {
        if (skipping || to <= from) return
        if (pending.size() + (to - from) > maxLineBytes + 1) {
            // One byte of slack keeps a CR before the newline from counting against the cap.
            skipping = true
            pending.reset()
            return
        }
        pending.write(chunk, from, to - from)
    }

    private fun finishLine() {
        if (skipping) {
            skipping = false
            pending.reset()
            onViolation(RpcViolationKind.TooLong)
            return
        }
        var bytes = pending.toByteArray()
        pending.reset()
        if (bytes.isNotEmpty() && bytes.last() == CR) bytes = bytes.copyOf(bytes.size - 1)
        if (bytes.size > maxLineBytes) {
            onViolation(RpcViolationKind.TooLong)
            return
        }
        if (bytes.isEmpty()) return
        val text = try {
            StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
                .toString()
        } catch (e: CharacterCodingException) {
            onViolation(RpcViolationKind.InvalidUtf8)
            return
        }
        onLine(text)
    }

    private companion object {
        const val NEWLINE = '\n'.code.toByte()
        const val CR = '\r'.code.toByte()
    }
}
