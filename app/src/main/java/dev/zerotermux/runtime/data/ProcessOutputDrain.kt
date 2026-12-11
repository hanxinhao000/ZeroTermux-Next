package dev.zerotermux.runtime.data

import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Drains a child process' output stream without relying on end of file: a
 * descendant can keep the pipe open after the child exits, so EOF may never
 * arrive — and closing our end does not reliably wake a reader already blocked
 * on it (POSIX close() does not interrupt an in-progress read()). The drain
 * thread therefore never blocks in read(): it polls [InputStream.available],
 * which never blocks, and reads only as many bytes as are already there.
 * [finish] asks the thread to stop after its current sweep, waits a bounded
 * time, sweeps whatever is still buffered, and closes the stream — whatever
 * the child wrote is delivered whole.
 *
 * Bytes reach [onBytes] in read order; collecting them into bounded text is
 * [OutputBuffer]'s job, splitting them into lines is the caller's.
 */
internal class ProcessOutputDrain(
    private val input: InputStream,
    private val onBytes: (ByteArray, Int, Int) -> Unit,
) {
    private val done = CountDownLatch(1)
    @Volatile private var finishing = false

    /** Starts the daemon drain thread; [finish] stops it. */
    fun start() {
        Thread({ drain() }, "process-output-drain").apply {
            isDaemon = true
            start()
        }
    }

    private fun drain() {
        val chunk = ByteArray(CHUNK_BYTES)
        try {
            while (true) {
                var idle = true
                while (true) {
                    val avail = try {
                        input.available()
                    } catch (e: IOException) {
                        // The stream died under the drain — finish() closed it or the
                        // pipe broke; nothing more can arrive on this path.
                        Log.w(TAG, "process output drain ended early: ${e.message}")
                        return
                    }
                    if (avail <= 0) break
                    val read = try {
                        input.read(chunk, 0, minOf(chunk.size, avail))
                    } catch (e: IOException) {
                        Log.w(TAG, "process output drain read failed: ${e.message}")
                        return
                    }
                    if (read <= 0) break
                    idle = false
                    onBytes(chunk, 0, read)
                }
                if (finishing) return
                if (idle) Thread.sleep(POLL_MS)
            }
        } finally {
            done.countDown()
        }
    }

    /**
     * Stops draining and delivers whatever is still buffered. The drain thread
     * gets [DRAIN_WAIT_MS] to notice [finishing] — a live drain notices within
     * one poll — then this thread sweeps the stream itself, bounded by
     * [MAX_DRAIN_SWEEPS] so a flooding descendant cannot spin here forever.
     */
    fun finish() {
        finishing = true
        done.await(DRAIN_WAIT_MS, TimeUnit.MILLISECONDS)
        drainRemaining()
        try {
            input.close()
        } catch (e: IOException) {
            // The stream is already closed or its pipe broke; the drain ended either way.
        }
    }

    /**
     * Takes whatever the drain thread has not consumed yet; safe beside it — a
     * byte read once is delivered once.
     */
    private fun drainRemaining() {
        val chunk = ByteArray(CHUNK_BYTES)
        var sweeps = 0
        while (sweeps++ < MAX_DRAIN_SWEEPS) {
            val avail = try {
                input.available()
            } catch (e: IOException) {
                // finish() may run twice, or the pipe broke; either way nothing is left.
                return
            }
            if (avail <= 0) return
            val read = try {
                input.read(chunk, 0, minOf(chunk.size, avail))
            } catch (e: IOException) {
                return
            }
            if (read <= 0) return
            onBytes(chunk, 0, read)
        }
    }

    private companion object {
        const val TAG = "ProcessOutputDrain"
        const val CHUNK_BYTES = 8 * 1024
        /** Idle poll cadence: prompt enough that a finished process' tail lands quickly, cheap enough to leave running. */
        const val POLL_MS = 10L
        /** The bound the plugin runner's reader grace used: far above one poll interval. */
        const val DRAIN_WAIT_MS = 2_000L
        /** Sweep cap for finish()'s catch-up read against a pipe a descendant keeps flooding. */
        const val MAX_DRAIN_SWEEPS = 64
    }
}

/**
 * Collects the bytes a [ProcessOutputDrain] delivers into bounded text: with
 * [keepTail] the last [limit] bytes win — an error tail — otherwise the first
 * [limit] bytes do — a full transcript. Bytes past the cap are dropped.
 */
internal class OutputBuffer(
    private val limit: Int,
    private val keepTail: Boolean = false,
) {
    private val buffer = ByteArrayOutputStream()

    @Synchronized
    fun accept(chunk: ByteArray, offset: Int, length: Int) {
        if (keepTail) {
            buffer.write(chunk, offset, length)
            val size = buffer.size()
            if (size > limit) {
                val all = buffer.toByteArray()
                buffer.reset()
                buffer.write(all, size - limit, limit)
            }
        } else {
            val room = limit - buffer.size()
            if (room > 0) buffer.write(chunk, offset, minOf(length, room))
        }
    }

    @Synchronized
    fun text(): String = String(buffer.toByteArray(), Charsets.UTF_8)
}
