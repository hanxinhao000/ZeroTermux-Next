package dev.zerotermux.ssh.data

import dev.zerotermux.ssh.RemoteSystem
import dev.zerotermux.terminal.TerminalTransport
import kotlinx.coroutines.flow.Flow

/**
 * An established SSH connection. It opens shell channels as [TerminalTransport]s and reports
 * when the connection drops on its own; reconnecting is the caller's decision, made by calling
 * `connect` on the same `SshConnector` again.
 */
internal interface SshClientSession {
    /**
     * Emits when the connection drops without [disconnect] being called: the value is the
     * cause, or null when the server closed the connection cleanly. Does not emit for a
     * disconnect this side asked for.
     */
    val disconnected: Flow<Throwable?>

    /**
     * Opens a shell channel with a pseudo-terminal (`TERM=xterm-256color`, the given initial
     * size in characters). Throws [SshConnectException] when the server refuses.
     */
    suspend fun openTerminal(columns: Int, rows: Int): TerminalTransport

    /**
     * Reads `/etc/os-release` on the host and returns its `ID` and `PRETTY_NAME`; null when
     * the file cannot be read or parsed. Runs on its own exec channel, not the shell.
     */
    suspend fun readOsRelease(): RemoteSystem?

    /**
     * Opens an SFTP channel on this connection for file transfer, e.g. configuration sync.
     * Throws [SshConnectException] when the server refuses the subsystem.
     */
    suspend fun openSftp(): SshFileStore

    /** Hangs up the connection and releases its resources. */
    suspend fun disconnect()
}
