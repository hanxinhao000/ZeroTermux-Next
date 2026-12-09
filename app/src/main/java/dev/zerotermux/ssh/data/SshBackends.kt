package dev.zerotermux.ssh.data

import dev.zerotermux.ssh.SshAuthFlow
import dev.zerotermux.ssh.SshHost
import dev.zerotermux.ssh.SshHostDraft
import dev.zerotermux.ssh.SshKey
import dev.zerotermux.ssh.SshPreviewState
import dev.zerotermux.ssh.SshReauthRequest
import dev.zerotermux.terminal.TerminalTransport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn

/**
 * The one SSH backend the app talks to: example hosts (`example-` ids) and their sessions go
 * to [mock] so the debug page's switches keep every state reachable; everything the person
 * added goes to [real], which connects through cbssh. Host and session ids never collide —
 * the mock only ever holds `example-` ids — so routing is a prefix check plus a session lookup.
 */
internal class SshBackends(
    private val mock: MockSshBackend,
    private val real: RealSshBackend,
    private val scope: CoroutineScope,
) {
    val snapshot: StateFlow<SshPreviewState> =
        combine(mock.snapshot, real.snapshot) { mockState, realState ->
            SshPreviewState(
                hosts = mockState.hosts + realState.hosts,
                sessions = mockState.sessions + realState.sessions,
            )
        }.stateIn(scope, SharingStarted.Eagerly, SshPreviewState(emptyList()))

    /** The debug page's network switch belongs to the mock; real sessions ignore it. */
    val networkDown: MutableStateFlow<Boolean> get() = mock.networkDown

    /** The running sign-in attempt, if the dialog is open; survives rotation via the view model. */
    val authFlow = MutableStateFlow<SshAuthFlow?>(null)

    /** A session waiting for the person to sign in again; the app turns it into [authFlow]. */
    val reauthRequest = MutableStateFlow<SshReauthRequest?>(null)
    private var reauthSeq = 0L

    /** The host the running [authFlow] signs in to, so deleting that host can end the attempt. */
    private var authHostId: String? = null

    init {
        real.onReauthNeeded = { sessionId, hostId ->
            reauthRequest.value = SshReauthRequest(sessionId, hostId, ++reauthSeq)
        }
    }

    fun setExamples(show: Boolean) = mock.setExamples(show)

    /** Starts sign-in for [host]; the flow drives the dialog's steps. */
    fun beginAuth(host: SshHost, key: SshKey?) {
        // Only one attempt runs at a time; a stale one would keep connecting unseen.
        authFlow.value?.cancel()
        authHostId = host.id
        authFlow.value = if (host.id.startsWith(EXAMPLE_PREFIX)) {
            mock.authFlow(host, key)
        } else {
            real.beginAuth(host)
        }
    }

    /**
     * The interactive half of a reconnect: sign in again for [host] and swap the connection
     * into [sessionId] when it succeeds, keeping the session's screen and history.
     */
    fun beginReauth(host: SshHost, key: SshKey?, sessionId: String) {
        authFlow.value?.cancel()
        authHostId = host.id
        authFlow.value = if (host.id.startsWith(EXAMPLE_PREFIX)) {
            mock.authFlow(host, key)
        } else {
            real.beginAuth(host, sessionId)
        }
    }

    /** The view model is going away: pending sign-in connections are dropped, sessions stay. */
    fun dispose() = real.dispose()

    /** Ends the attempt and drops the flow; safe to call when nothing is running. */
    fun clearAuth() {
        authFlow.value?.cancel()
        authFlow.value = null
        authHostId = null
    }

    /**
     * Deletes [hostId] on the backend that owns it, then drops the sign-in state aimed at
     * it: an open dialog's attempt is cancelled and a pending re-auth forgotten, since
     * both would otherwise finish into a host that no longer exists. The attempt ends
     * first so a connection completing mid-delete cannot slip a pending connection past
     * the backend's sweep.
     */
    fun delete(hostId: String) {
        if (authHostId == hostId) clearAuth()
        if (reauthRequest.value?.hostId == hostId) reauthRequest.value = null
        if (hostId.startsWith(EXAMPLE_PREFIX)) mock.delete(hostId) else real.delete(hostId)
    }

    /**
     * Saves a host draft. A new host ([editedHost] null) is always a real host; editing routes
     * by id — example hosts stay in the mock, everything else is persisted for real.
     */
    fun save(editedHost: String?, draft: SshHostDraft) {
        when {
            editedHost == null -> real.save(null, draft)
            editedHost.startsWith(EXAMPLE_PREFIX) -> mock.save(editedHost, draft)
            else -> real.save(editedHost, draft)
        }
    }

    /**
     * Opens a session on [hostId]. Example hosts open instantly; real hosts connect first —
     * silently with the remembered credentials, or by adopting the connection a finished
     * sign-in produced — and return null when a silent connect fails, so the caller can show
     * the sign-in dialog instead.
     */
    suspend fun open(hostId: String): String? =
        if (hostId.startsWith(EXAMPLE_PREFIX)) mock.open(hostId) else real.open(hostId)

    /**
     * The workspace transport for a real session; null for anything else, so the caller falls
     * back to the mock shell. Reads the session host directly — the snapshot lags a just-opened
     * session by a frame, which is exactly when this is called.
     */
    fun transport(sessionId: String): TerminalTransport? = real.transport(sessionId)

    /** Whether [hostId] is one of the mock's example hosts. */
    fun isExampleHost(hostId: String): Boolean = hostId.startsWith(EXAMPLE_PREFIX)

    fun close(sessionId: String) {
        if (real.ownsSession(sessionId)) real.close(sessionId) else mock.close(sessionId)
    }

    fun reconnect(sessionId: String) {
        if (real.ownsSession(sessionId)) real.reconnect(sessionId) else mock.reconnect(sessionId)
    }

    fun stopReconnecting(sessionId: String) {
        if (real.ownsSession(sessionId)) real.stopReconnecting(sessionId) else mock.stopReconnecting(sessionId)
    }

    fun forgetKey(keyId: String) {
        mock.forgetKey(keyId)
        real.forgetKey(keyId)
    }

    /** Sync export/import covers only real hosts; example hosts stay on this device. */
    fun exportHosts(): String = real.exportHosts()

    fun importHosts(json: String) = real.importHosts(json)

    private companion object {
        const val EXAMPLE_PREFIX = "example-"
    }
}
