package dev.zerotermux.plugins.host.data

import android.util.Log
import java.io.Closeable
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import dev.zerotermux.plugins.host.HostCallException
import dev.zerotermux.plugins.host.PluginHostChannelConfig

/**
 * Serves one script run's host calls: reads request lines from [transport], answers
 * each on its own coroutine so a slow call (a file picker waiting on the person)
 * never blocks the rest, and writes responses back through the same transport.
 * Response order does not matter — the `id` field correlates them.
 *
 * The channel's lifetime is the run's: the owner closes it when the script ends or
 * times out, which cancels in-flight calls and closes the transport. [close] is
 * idempotent. Serving starts in the constructor on a private supervisor scope, so a
 * failing call can never take the channel down with it.
 */
internal class PluginHostChannel(
    private val config: PluginHostChannelConfig,
    private val transport: HostTransport,
    /**
     * Runs once when [close] completes — the owner attaches whatever outlives the
     * transport itself, like the FIFO channel directory [transport] cannot see.
     */
    private val onClosed: (() -> Unit)? = null,
) : Closeable {

    private val calls = PluginHostCalls(config)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val writeMutex = Mutex()
    private val closed = AtomicBoolean(false)

    init {
        scope.launch { serve() }
    }

    /** Whether [close] ran; after it no further responses are written. */
    val isClosed: Boolean get() = closed.get()

    /** Whether this run's `notify` was refused because notifications are off; see [PluginHostCalls]. */
    val notifyRefused: Boolean get() = calls.notifyRefused

    private suspend fun serve() {
        try {
            while (!closed.get()) {
                val line = try {
                    transport.readLine(PluginHostProtocol.MAX_LINE_BYTES)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: IOException) {
                    // A dead transport ends serving like an end of stream.
                    break
                } catch (e: Exception) {
                    Log.w(TAG, "host channel read failed", e)
                    break
                } ?: break
                if (line.overflowed) {
                    respond(null, error = "request too large")
                    continue
                }
                scope.launch { handle(line.text) }
            }
        } finally {
            closed.set(true)
            closeTransport()
        }
    }

    private suspend fun handle(line: String) {
        when (val decoded = PluginHostProtocol.decodeRequest(line)) {
            is PluginHostProtocol.HostDecode.Invalid ->
                respond(decoded.id, error = decoded.detail)
            is PluginHostProtocol.HostDecode.Request -> {
                val request = decoded.request
                try {
                    respond(request.id, result = calls.handle(request))
                } catch (e: HostCallException) {
                    respond(request.id, error = e.message ?: "call failed")
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // Capability bugs must not kill the channel; the script sees a
                    // plain failure and the detail stays in logcat.
                    Log.w(TAG, "host call ${request.call} failed", e)
                    respond(request.id, error = "internal error")
                }
            }
        }
    }

    private suspend fun respond(id: Any?, result: Any? = null, error: String? = null) {
        if (closed.get()) return
        var line = if (error == null) {
            PluginHostProtocol.encodeResponse(id, result)
        } else {
            PluginHostProtocol.encodeError(id, error)
        }
        // A result that does not fit the line cap becomes an explicit error rather
        // than a truncated, unparseable response (e.g. an oversized clipboard).
        if (line.toByteArray(Charsets.UTF_8).size > PluginHostProtocol.MAX_LINE_BYTES) {
            line = PluginHostProtocol.encodeError(id, "response too large")
        }
        try {
            writeMutex.withLock { transport.writeLine(line) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // The guest is gone or the transport died; nothing left to answer, but the
            // failed write is still a fact worth a log line — a run that cannot reach
            // its host calls should not look identical to one that never made them.
            Log.w(TAG, "host channel response could not be written", e)
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        closeTransport()
        scope.cancel()
        onClosed?.invoke()
    }

    /**
     * Closes the transport during teardown. A dead transport's close failure —
     * the guest is gone, the fd already closed — changes nothing the run can
     * still observe, so only the [IOException] contract is absorbed here.
     */
    private fun closeTransport() {
        try {
            transport.close()
        } catch (e: IOException) {
            // ignored on purpose
        }
    }

    private companion object {
        const val TAG = "PluginHostChannel"
    }
}
