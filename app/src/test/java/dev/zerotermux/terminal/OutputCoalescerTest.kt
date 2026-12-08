package dev.zerotermux.terminal

import java.util.Random
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The merge buffer behind frame-rate terminal writes: order, bounds and backpressure. */
class OutputCoalescerTest {

    private fun bytes(vararg values: Int): ByteArray =
        ByteArray(values.size) { values[it].toByte() }

    @Test
    fun drainMergesChunksInOrder() {
        val coalescer = OutputCoalescer(1024)
        assertTrue(coalescer.append(bytes(1, 2, 3), 0, 3))
        assertTrue(coalescer.append(bytes(9, 8, 7, 6), 1, 2))
        assertEquals(5, coalescer.pendingBytes)
        assertArrayEquals(bytes(1, 2, 3, 8, 7), coalescer.drain())
        assertNull(coalescer.drain())
        assertEquals(0, coalescer.pendingBytes)
    }

    @Test
    fun appendBeyondCapacityIsRefusedUntilDrained() {
        val coalescer = OutputCoalescer(8)
        assertTrue(coalescer.append(ByteArray(8) { 1 }, 0, 8))
        assertFalse(coalescer.append(bytes(2), 0, 1))
        // A single write larger than the whole capacity never fits; callers slice it.
        assertFalse(coalescer.append(ByteArray(16), 0, 16))
        coalescer.drain()
        assertTrue(coalescer.append(ByteArray(8) { 2 }, 0, 8))
        assertArrayEquals(ByteArray(8) { 2 }, coalescer.drain())
    }

    @Test
    fun offsetLengthAppendTakesASlice() {
        val coalescer = OutputCoalescer(64)
        val source = ByteArray(100) { it.toByte() }
        assertTrue(coalescer.append(source, 10, 20))
        val drained = coalescer.drain()!!
        assertEquals(20, drained.size)
        assertArrayEquals(source.copyOfRange(10, 30), drained)
    }

    @Test
    fun rejectsBadRanges() {
        val coalescer = OutputCoalescer(64)
        val source = ByteArray(4)
        assertTrue(runCatching { coalescer.append(source, 3, 2) }.isFailure)
        assertTrue(runCatching { coalescer.append(source, -1, 1) }.isFailure)
        assertTrue(runCatching { coalescer.append(source, 0, 5) }.isFailure)
    }

    @Test
    fun randomAppendsSurviveDrainVerbatim() {
        val random = Random(7)
        val coalescer = OutputCoalescer(4096)
        val chunks = List(200) {
            ByteArray(1 + random.nextInt(300)) { random.nextInt(256).toByte() }
        }
        val drainedParts = mutableListOf<ByteArray>()
        fun drainInto() {
            coalescer.drain()?.let(drainedParts::add)
        }
        for (chunk in chunks) {
            // Mirror the caller's slicing: writes larger than capacity go in capacity-sized
            // pieces, and a full buffer is drained — order preserved — before retrying.
            var offset = 0
            while (offset < chunk.size) {
                val length = minOf(chunk.size - offset, coalescer.capacity)
                while (!coalescer.append(chunk, offset, length)) drainInto()
                offset += length
            }
        }
        drainInto()
        val expected = chunks.fold(ByteArray(0)) { acc, chunk -> acc + chunk }
        val actual = drainedParts.fold(ByteArray(0)) { acc, part -> acc + part }
        assertArrayEquals(expected, actual)
    }
}
