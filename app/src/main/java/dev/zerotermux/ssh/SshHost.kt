package dev.zerotermux.ssh

import dev.zerotermux.environment.Distribution
import dev.zerotermux.environment.distributionOfId

internal data class SshHost(
    val id: String,
    val name: String,
    val address: String,
    val username: String,
    val port: Int,
    val authentication: SshAuthentication = SshAuthentication(),
    /** Read from the host's /etc/os-release on the first successful connection. */
    val system: RemoteSystem? = null,
    val lastConnectedAt: Long? = null,
    /** The host key accepted on the first connection; later connections must present the same one. */
    val hostKey: HostKey? = null,
)

/** A server's host key as people compare it: the algorithm and the SHA-256 fingerprint. */
internal data class HostKey(val algorithm: String, val fingerprint: String)

/**
 * One round of keyboard-interactive sign-in. The server writes [name], [instruction] and the
 * prompts, usually in English; the app shows them as sent and does not translate them.
 */
internal data class HostQuestions(val name: String, val instruction: String, val prompts: List<HostPrompt>)

/** [echo] false means the answer is secret, such as a password or a one-time code. */
internal data class HostPrompt(val text: String, val echo: Boolean)

/** Where an SSH session's connection stands; only a connected session takes input. */
internal sealed interface SshConnection {
    data object Connected : SshConnection
    /** Retrying on its own after the connection dropped; [attempt] counts from 1. */
    data class Reconnecting(val attempt: Int) : SshConnection
    /** Retries ran out or were stopped; the person reconnects or closes the session. */
    data object Disconnected : SshConnection
    /** The remote shell exited; the session keeps its screen but is over for good. */
    data object Ended : SshConnection
}

/** `ID` and `PRETTY_NAME` from os-release. */
internal data class RemoteSystem(val id: String, val prettyName: String) {
    /**
     * The shared id table's bucket for the host's os-release `ID`; ids it does not know stay
     * unmarked, and a remote host is never Termux — that bucket belongs to environments.
     */
    val distribution: Distribution? get() =
        distributionOfId(id)?.takeUnless { it == Distribution.Termux }
}

internal data class SshHostDraft(
    val name: String,
    val address: String,
    val username: String,
    val port: Int,
    val authentication: SshAuthentication,
)

/**
 * Whether the list already holds a different host — [editedId] names the one being edited,
 * null for a new one — with this address, username and port. The address compares
 * case-insensitively, as host names do; the triple is what makes two entries the same server
 * account, so saving a duplicate would only confuse the list.
 */
internal fun List<SshHost>.hasSameEndpoint(
    editedId: String?,
    address: String,
    username: String,
    port: Int,
): Boolean = any {
    it.id != editedId && it.hasSameEndpointAs(address, username, port)
}

/** Whether this host shares the same server account endpoint (case-insensitive host, username, port). */
internal fun SshHost.hasSameEndpointAs(address: String, username: String, port: Int): Boolean =
    this.address.equals(address, ignoreCase = true) &&
        this.username == username &&
        this.port == port

internal fun SshHost.hasSameEndpointAs(other: SshHost): Boolean =
    hasSameEndpointAs(other.address, other.username, other.port)

internal data class SshPreviewSession(
    val id: String,
    val hostId: String,
    val number: Int,
    val openedAt: Long = System.currentTimeMillis(),
    val connection: SshConnection = SshConnection.Connected,
)

internal data class SshPreviewState(
    val hosts: List<SshHost>,
    val sessions: List<SshPreviewSession> = emptyList(),
)

/**
 * A live session whose reconnect hit a sign-in wall — refused credentials or a changed host
 * key — and is waiting for the person. [seq] makes every request distinct so repeated asks
 * for the same session still emit.
 */
internal data class SshReauthRequest(
    val sessionId: String,
    val hostId: String,
    val seq: Long,
)
