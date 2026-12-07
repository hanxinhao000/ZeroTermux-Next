package io.zerotermux.next.ssh.data

import io.zerotermux.next.terminal.TerminalTransport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The one [TerminalTransport] the workspace attaches per SSH session. The shell channel inside
 * it is replaced on every reconnect — [swapChannel] — while the emulator and the screen buffer
 * keep running untouched, so a dropped connection resumes on a fresh channel with the screen
 * preserved, per doc/design.md's reconnect rules.
 *
 * [output] never completes on a channel swap: a channel whose output ends is either a remote
 * exit (the transport is over, [exitStatus] says how) or a drop whose replacement is on its
 * way, and only [close] ends the collection for good.
 */
internal class SshSessionTransport(
    private val scope: CoroutineScope,
) : TerminalTransport {

    private class Channel(val transport: TerminalTransport)

    private val _channel = MutableStateFlow<Channel?>(null)
    private val _exitStatus = MutableStateFlow<Int?>(null)
    override val exitStatus: StateFlow<Int?> = _exitStatus

    private var closed = false
    private var pendingResize: Pair<Int, Int>? = null

    /** The shell channel; the first call attaches, later calls replace the dead one. */
    fun swapChannel(transport: TerminalTransport) {
        if (closed) {
            transport.close()
            return
        }
        _channel.value?.transport?.close()
        _channel.value = Channel(transport)
        _exitStatus.value = null
        pendingResize?.let { (columns, rows) -> transport.resize(columns, rows) }
    }

    override val output: Flow<ByteArray> = channelFlow {
        var seen: Channel? = null
        while (true) {
            val channel = _channel.filterNotNull().first { it !== seen }
            seen = channel
            channel.transport.output.collect { chunk -> send(chunk) }
            // The channel ended; its replacement, if any, is a different Channel instance.
            _channel.filterNotNull().first { it !== channel }
        }
    }

    init {
        scope.launch {
            _channel.filterNotNull().collectLatest { channel ->
                _exitStatus.value = null
                channel.transport.exitStatus.collect { status ->
                    if (status != null) _exitStatus.value = status
                }
            }
        }
    }

    override suspend fun write(bytes: ByteArray) {
        // The channel opens asynchronously after the session appears; a short grace keeps
        // early keystrokes instead of dropping them into the gap.
        val channel = withTimeoutOrNull(CHANNEL_GRACE_MS) {
            _channel.filterNotNull().first()
        } ?: return
        try {
            channel.transport.write(bytes)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            // A write into a channel that is already gone is the reconnect path's problem.
        }
    }

    override fun resize(columns: Int, rows: Int) {
        pendingResize = columns to rows
        _channel.value?.transport?.resize(columns, rows)
    }

    override fun close() {
        closed = true
        _channel.value?.transport?.close()
    }

    private companion object {
        const val CHANNEL_GRACE_MS = 15_000L
    }
}
