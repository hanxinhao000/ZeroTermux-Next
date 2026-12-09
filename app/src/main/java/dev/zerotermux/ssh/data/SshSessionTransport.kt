package dev.zerotermux.ssh.data

import dev.zerotermux.terminal.TerminalTransport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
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
 * way. Only [close] ends the collection for good.
 */
internal class SshSessionTransport(
    private val scope: CoroutineScope,
) : TerminalTransport {

    private class Channel(val transport: TerminalTransport)

    /** What the transport points at: a live shell channel, or closed for good. */
    private sealed interface Slot {
        data class Live(val channel: Channel) : Slot
        data object Closed : Slot
    }

    private val _slot = MutableStateFlow<Slot?>(null)
    private val _exitStatus = MutableStateFlow<Int?>(null)
    override val exitStatus: StateFlow<Int?> = _exitStatus

    /** Mirrors the live channel's exit status; cancelled by [close] so it cannot outlive it. */
    private var exitMirror: Job? = null

    private var pendingResize: Pair<Int, Int>? = null

    /** The shell channel; the first call attaches, later calls replace the dead one. */
    @Synchronized
    fun swapChannel(transport: TerminalTransport) {
        when (val slot = _slot.value) {
            is Slot.Closed -> transport.close()
            else -> {
                (slot as? Slot.Live)?.channel?.transport?.close()
                // The reset must precede the slot publication: exitMirror reacts to the new
                // Live channel asynchronously and mirrors its exit status back here, so a
                // reset after the publication could overwrite an exit the channel already
                // reported — a StateFlow never re-emits, and the exit would be lost.
                _exitStatus.value = null
                _slot.value = Slot.Live(Channel(transport))
                pendingResize?.let { (columns, rows) -> transport.resize(columns, rows) }
            }
        }
    }

    override val output: Flow<ByteArray> = channelFlow {
        var seen: Channel? = null
        while (true) {
            when (val slot = _slot.filterNotNull().first {
                it !is Slot.Live || it.channel !== seen
            }) {
                Slot.Closed -> return@channelFlow
                is Slot.Live -> {
                    seen = slot.channel
                    coroutineScope {
                        val collector = launch {
                            slot.channel.transport.output.collect { chunk -> send(chunk) }
                        }
                        // The channel's output ended or the slot moved on — a swap or a close.
                        _slot.first { it !is Slot.Live || it.channel !== slot.channel }
                        collector.cancel()
                    }
                }
            }
        }
    }

    init {
        exitMirror = scope.launch {
            _slot.filterNotNull().collectLatest { slot ->
                // A close keeps the last reported status: the ended session still shows it.
                // collectLatest joins the previous channel's block before this one runs, so
                // this reset also drops a status the dead channel managed to mirror late.
                if (slot is Slot.Live) {
                    _exitStatus.value = null
                    slot.channel.transport.exitStatus.collect { status ->
                        if (status != null) _exitStatus.value = status
                    }
                }
            }
        }
    }

    override suspend fun write(bytes: ByteArray) {
        // The channel opens asynchronously after the session appears; a short grace keeps
        // early keystrokes instead of dropping them into the gap. A closed transport ends
        // the wait at once instead of sitting out the grace.
        val slot = withTimeoutOrNull(CHANNEL_GRACE_MS) {
            _slot.filterNotNull().first { it is Slot.Live || it is Slot.Closed }
        } ?: return
        val channel = (slot as? Slot.Live)?.channel ?: return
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
        (_slot.value as? Slot.Live)?.channel?.transport?.resize(columns, rows)
    }

    @Synchronized
    override fun close() {
        exitMirror?.cancel()
        val slot = _slot.value
        _slot.value = Slot.Closed
        (slot as? Slot.Live)?.channel?.transport?.close()
    }

    private companion object {
        const val CHANNEL_GRACE_MS = 15_000L
    }
}
