package io.zerotermux.next.ssh.data

import io.zerotermux.next.terminal.TerminalTransport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.connectbot.sshlib.SessionExit
import org.connectbot.sshlib.SshSession

/**
 * A shell channel as a [TerminalTransport]: stdout and stderr both feed [output], typed
 * bytes go to the channel's stdin, [resize] sends `window-change`, and [exitStatus] carries
 * the remote exit code. The channel belongs to one [SshClientSession]; closing it does not
 * close the connection.
 */
internal class SshTerminalTransport(
    private val session: SshSession,
    private val scope: CoroutineScope,
) : TerminalTransport {

    // stdout and stderr are separate channels; their interleaving is whatever the network
    // delivered. Collected once, like any ReceiveChannel-backed stream.
    override val output: Flow<ByteArray> = channelFlow {
        launch { for (chunk in session.stdout) send(chunk) }
        launch { for (chunk in session.stderr) send(chunk) }
    }

    private val _exitStatus = MutableStateFlow<Int?>(null)
    override val exitStatus: StateFlow<Int?> = _exitStatus

    private val resizeLock = Mutex()

    init {
        scope.launch {
            _exitStatus.value = when (val exit = session.exitInfo.await()) {
                is SessionExit.Status -> exit.code.coerceIn(0, Int.MAX_VALUE.toLong()).toInt()
                is SessionExit.Signal -> SIGNAL_EXIT_BASE + signalNumber(exit.signalName)
                // The server closed the channel without reporting how the process ended.
                null -> null
            }
        }
    }

    override suspend fun write(bytes: ByteArray) {
        session.write(bytes)
    }

    override fun resize(columns: Int, rows: Int) {
        // Serialized so window-change requests reach the server in order; only the last one
        // matters, but sending each keeps the logic obvious.
        scope.launch {
            resizeLock.withLock {
                if (session.isOpen) session.resizeTerminal(columns, rows, 0, 0)
            }
        }
    }

    override fun close() {
        session.close()
    }
}

private const val SIGNAL_EXIT_BASE = 128

/** The exit status a shell reports for a signal-killed process: 128 plus the signal number. */
private fun signalNumber(name: String): Int = when (name) {
    "HUP" -> 1
    "INT" -> 2
    "QUIT" -> 3
    "ILL" -> 4
    "TRAP" -> 5
    "ABRT" -> 6
    "BUS" -> 7
    "FPE" -> 8
    "KILL" -> 9
    "USR1" -> 10
    "SEGV" -> 11
    "USR2" -> 12
    "PIPE" -> 13
    "ALRM" -> 14
    "TERM" -> 15
    "CHLD" -> 17
    "CONT" -> 18
    "STOP" -> 19
    "TSTP" -> 20
    "TTIN" -> 21
    "TTOU" -> 22
    "URG" -> 23
    "XCPU" -> 24
    "XFSZ" -> 25
    "VTALRM" -> 26
    "PROF" -> 27
    "WINCH" -> 28
    "IO" -> 29
    "PWR" -> 30
    "SYS" -> 31
    else -> 0
}
