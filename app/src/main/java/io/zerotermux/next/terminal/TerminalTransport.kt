package io.zerotermux.next.terminal

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/**
 * The byte stream behind one terminal session, whatever produces it: a local pseudo-terminal
 * running a shell in an environment, or an SSH shell channel. The terminal surface only draws
 * what comes out and sends what the person types, so local and remote sessions share one surface.
 */
internal interface TerminalTransport {
    /** Bytes the program writes, in order; completes when the program ends or the channel closes. */
    val output: Flow<ByteArray>

    /** Null while running; the exit status once the program has ended. */
    val exitStatus: StateFlow<Int?>

    /** Sends typed or pasted bytes to the program. */
    suspend fun write(bytes: ByteArray)

    /** Tells the program the visible size changed, as a terminal resize does. */
    fun resize(columns: Int, rows: Int)

    /** Ends the session: hangs up the terminal or closes the channel. */
    fun close()
}
