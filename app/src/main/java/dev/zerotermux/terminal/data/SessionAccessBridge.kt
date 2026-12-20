package dev.zerotermux.terminal.data

import dev.zerotermux.terminal.ObservableTransport
import dev.zerotermux.terminal.SessionObserver
import dev.zerotermux.terminal.SessionObserverEnd
import dev.zerotermux.terminal.TerminalSize
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** Why a plugin's access to a session stopped. */
internal sealed interface SessionAccessEnd {
    /** The session's process ended with [status]; every output byte reached the plugin first. */
    data class Exited(val status: Int) : SessionAccessEnd

    /** The plugin stopped reading and the session's fan-out cut it off; the process still runs. */
    data object Overflowed : SessionAccessEnd

    /** The plugin closed its end of the stream or went away. */
    data object Detached : SessionAccessEnd
}

/**
 * Joins one session's [SessionObserver] to a byte stream a plugin reads and writes: the
 * retained screen first, then every later output byte, in order; the plugin's bytes go back
 * through the observer's write, the same ordered path the app surface types through. The
 * stream is one blocking socket, so a plugin that reads slowly pushes back here and the
 * fan-out's own bounded buffer cuts it off alone, as it does for the remote terminal.
 *
 * [closeStreams] must unblock a read waiting on [input]; [onEnded] runs once, whichever side
 * ends first, and never after [close].
 */
internal class SessionAccessBridge(
    private val transport: ObservableTransport,
    private val input: InputStream,
    private val output: OutputStream,
    private val scope: CoroutineScope,
    private val closeStreams: () -> Unit,
    private val onEnded: (SessionAccessEnd) -> Unit,
) {
    private val ended = AtomicBoolean(false)
    private val observer: SessionObserver = transport.attachObserver()
    private val jobs = mutableListOf<Job>()

    fun start() {
        jobs += scope.launch { pumpOutput() }
        jobs += scope.launch { pumpInput() }
    }

    /** The size the plugin's view settled on; the session has one size for everyone. */
    fun resize(size: TerminalSize) = transport.resize(size)

    /** Ends the plugin's access without calling [onEnded]; the session itself is not touched. */
    fun close() {
        ended.set(true)
        release()
    }

    private suspend fun pumpOutput() {
        try {
            if (observer.snapshot.isNotEmpty()) {
                output.write(observer.snapshot)
                output.flush()
            }
            observer.output.collect { chunk ->
                output.write(chunk)
                output.flush()
            }
        } catch (_: IOException) {
            // The plugin closed its end while output was still flowing.
            finish(SessionAccessEnd.Detached)
            return
        }
        when (observer.endReason.value) {
            SessionObserverEnd.SessionEnded -> {
                // The status is published right after the output channel closes.
                val status = withTimeoutOrNull(EXIT_WAIT_MS) { observer.exitStatus.first { it != null } }
                finish(SessionAccessEnd.Exited(status ?: 0))
            }
            SessionObserverEnd.Overflowed -> finish(SessionAccessEnd.Overflowed)
            SessionObserverEnd.Detached, null -> finish(SessionAccessEnd.Detached)
        }
    }

    private suspend fun pumpInput() {
        val buffer = ByteArray(INPUT_CHUNK_BYTES)
        try {
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                observer.write(buffer.copyOf(read))
            }
        } catch (_: IOException) {
            // A stream closed from our side or by the plugin's death ends the read the same way.
        }
        finish(SessionAccessEnd.Detached)
    }

    private fun finish(end: SessionAccessEnd) {
        if (!ended.compareAndSet(false, true)) return
        release()
        onEnded(end)
    }

    private fun release() {
        observer.close()
        closeStreams()
        jobs.forEach { it.cancel() }
    }

    private companion object {
        const val INPUT_CHUNK_BYTES = 4096
        const val EXIT_WAIT_MS = 3_000L
    }
}
