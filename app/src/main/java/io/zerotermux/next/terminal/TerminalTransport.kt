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

/**
 * A [TerminalTransport] driven by a script rather than a real program: the mock shell the
 * prototype runs on, and anything else that can stage program output itself. The terminal agent
 * uses it to mark the line it is typing on and to print each step's canned output a line at a
 * time; a real pty or SSH channel never implements it, so those hooks simply do not fire there.
 */
internal interface ScriptedTransport : TerminalTransport {
    /** Marks the prompt the AI is about to type on, so its commands read differently on screen. */
    fun markAiInput()

    /** Prints [text] as if the running program wrote it, followed by a line break. */
    fun programOutput(text: String)
}
