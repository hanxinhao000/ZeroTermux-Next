package dev.zerotermux.ssh.data

import dev.zerotermux.common.HOUR
import dev.zerotermux.common.DAY
import dev.zerotermux.ssh.HostKey
import dev.zerotermux.ssh.RemoteSystem
import dev.zerotermux.ssh.SshAuthFlow
import dev.zerotermux.ssh.SshConnection
import dev.zerotermux.ssh.SshAuthentication
import dev.zerotermux.ssh.SshAuthMethod
import dev.zerotermux.ssh.SshHost
import dev.zerotermux.ssh.SshHostDraft
import dev.zerotermux.ssh.SshKey
import dev.zerotermux.ssh.SshPreviewSession
import dev.zerotermux.ssh.SshPreviewState
import dev.zerotermux.ssh.hasSameEndpoint
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.asStateFlow

/**
 * The prototype's SSH backend, kept for example data only: the `example-` hosts the debug
 * page's switches exercise and their mock sessions. Everything a person adds goes to
 * [RealSshBackend] through [SshBackends]; nothing here is persisted.
 */
internal class MockSshBackend(
    showExamples: Boolean,
    private val scope: CoroutineScope,
) {
    private val state = MutableStateFlow(SshPreviewState(emptyList()))
    val snapshot = state.asStateFlow()

    /** Debug switch: the network is gone, so open sessions drop and reconnecting fails. */
    val networkDown = MutableStateFlow(false)
    private val reconnecting = mutableMapOf<String, Job>()

    init {
        setExamples(showExamples)
        // Losing the network drops every open session at once, as it would on a phone.
        scope.launch {
            networkDown.collect { down ->
                if (down) state.value.sessions.filter { it.connection == SshConnection.Connected }.forEach { reconnect(it.id) }
            }
        }
    }

    /**
     * Retries a dropped session with growing pauses, the way a client does after a network
     * change; it succeeds as soon as the network is back and gives up after [RECONNECT_ATTEMPTS].
     */
    fun reconnect(sessionId: String) {
        reconnecting.remove(sessionId)?.cancel()
        reconnecting[sessionId] = scope.launch {
            for (attempt in 1..RECONNECT_ATTEMPTS) {
                setConnection(sessionId, SshConnection.Reconnecting(attempt))
                delay(RECONNECT_PAUSE_MS * attempt)
                if (!networkDown.value) {
                    setConnection(sessionId, SshConnection.Connected)
                    return@launch
                }
            }
            setConnection(sessionId, SshConnection.Disconnected)
        }
    }

    /** Stops retrying; the session stays open, disconnected, until reconnected or closed. */
    fun stopReconnecting(sessionId: String) {
        reconnecting.remove(sessionId)?.cancel()
        setConnection(sessionId, SshConnection.Disconnected)
    }

    private fun setConnection(sessionId: String, connection: SshConnection) {
        val current = state.value
        state.value = current.copy(
            sessions = current.sessions.map { if (it.id == sessionId) it.copy(connection = connection) else it },
        )
    }

    /** Remembers the host key the person accepted on this example host. */
    fun trustHostKey(hostId: String, key: HostKey) {
        val current = state.value
        state.value = current.copy(
            hosts = current.hosts.map { if (it.id == hostId) it.copy(hostKey = key) else it },
        )
    }

    /** Starts the mock sign-in for an example host; the flow drives the dialog's steps. */
    fun authFlow(host: SshHost, key: SshKey?): SshAuthFlow = MockSshAuthFlow(
        host = host,
        key = key,
        authenticator = MockSshAuthenticator,
        scope = scope,
        onTrustHostKey = { trustHostKey(host.id, it) },
        currentHost = { state.value.hosts.find { it.id == host.id } ?: host },
    )

    /**
     * Example hosts cover each icon case: a known distribution, Raspberry Pi OS, a system without a
     * bundled logo and a host that was never connected. They live only in memory; real hosts are
     * [RealSshBackend]'s.
     */
    fun setExamples(show: Boolean) {
        val now = System.currentTimeMillis()
        if (!show) {
            state.value = SshPreviewState(emptyList())
            return
        }
        val examples = listOf(
            SshHost("${EXAMPLE_PREFIX}nas", "NAS", "nas.local", "admin", 22,
                authentication = SshAuthentication(SshAuthMethod.Key, SshKeyStore.EXAMPLE_KEY),
                system = RemoteSystem("debian", "Debian GNU/Linux 12"), lastConnectedAt = now - 2 * HOUR,
                hostKey = mockHostKey("nas.local")),
            SshHost("${EXAMPLE_PREFIX}pi", "pi.local", "pi.local", "pi", 22,
                system = RemoteSystem("raspbian", "Raspberry Pi OS 12"), lastConnectedAt = now - DAY,
                hostKey = mockHostKey("pi.local")),
            SshHost("${EXAMPLE_PREFIX}build", "build.example.com", "build.example.com", "ci", 2222,
                authentication = SshAuthentication(SshAuthMethod.SecurityKey, SshKeyStore.EXAMPLE_SECURITY_KEY),
                system = RemoteSystem("fedora", "Fedora Linux 41"), lastConnectedAt = now - 3 * DAY,
                hostKey = mockHostKey("build.example.com")),
            SshHost("${EXAMPLE_PREFIX}router", "router", "192.168.1.1", "root", 22),
        )
        val sessions = listOf(SshPreviewSession("${EXAMPLE_PREFIX}session", "${EXAMPLE_PREFIX}nas", 1, now - 2 * HOUR))
        state.value = SshPreviewState(examples, sessions)
    }

    /** After a key is deleted, example hosts that used it ask for a sign-in method again. */
    fun forgetKey(keyId: String) {
        val current = state.value
        state.value = current.copy(
            hosts = current.hosts.map {
                if (it.authentication.keyId == keyId) it.copy(authentication = it.authentication.copy(keyId = null)) else it
            },
        )
    }

    fun save(editedHost: String?, draft: SshHostDraft) {
        val current = state.value
        if (current.hosts.hasSameEndpoint(editedHost, draft.address, draft.username, draft.port)) return

        val previous = current.hosts.find { it.id == editedHost }
        val sameTarget = previous != null && previous.address == draft.address && previous.port == draft.port
        val host = SshHost(
            id = editedHost ?: UUID.randomUUID().toString(),
            name = draft.name.ifBlank { draft.address },
            address = draft.address,
            username = draft.username,
            port = draft.port,
            authentication = draft.authentication,
            system = previous?.system.takeIf { sameTarget },
            lastConnectedAt = previous?.lastConnectedAt.takeIf { sameTarget },
            hostKey = previous?.hostKey.takeIf { sameTarget },
        )
        state.value = current.copy(
            hosts = if (editedHost == null) current.hosts + host
            else current.hosts.map { if (it.id == editedHost) host else it },
        )
    }

    fun open(hostId: String): String? {
        val current = state.value
        val target = current.hosts.find { it.id == hostId } ?: return null
        // A real connection reads os-release once connected; the prototype picks a stable sample.
        val connected = target.copy(
            system = target.system ?: sampleSystem(target.address),
            lastConnectedAt = System.currentTimeMillis(),
        )
        val hosts = current.hosts.map { if (it.id == hostId) connected else it }
        val session = SshPreviewSession(
            id = UUID.randomUUID().toString(),
            hostId = hostId,
            number = (current.sessions.filter { it.hostId == hostId }.maxOfOrNull { it.number } ?: 0) + 1,
        )
        state.value = current.copy(hosts = hosts, sessions = current.sessions + session)
        return session.id
    }

    fun close(sessionId: String) {
        reconnecting.remove(sessionId)?.cancel()
        val current = state.value
        state.value = current.copy(sessions = current.sessions.filterNot { it.id == sessionId })
    }

    /** Deletes an example host with its sessions and their retries; nothing here is persisted. */
    fun delete(hostId: String) {
        val current = state.value
        current.sessions.filter { it.hostId == hostId }.forEach { reconnecting.remove(it.id)?.cancel() }
        state.value = current.copy(
            hosts = current.hosts.filterNot { it.id == hostId },
            sessions = current.sessions.filterNot { it.hostId == hostId },
        )
    }
}

private fun sampleSystem(address: String): RemoteSystem = when {
    "pi" in address.lowercase() -> RemoteSystem("raspbian", "Raspberry Pi OS 12")
    "nas" in address.lowercase() -> RemoteSystem("debian", "Debian GNU/Linux 12")
    else -> listOf(
        RemoteSystem("ubuntu", "Ubuntu 24.04 LTS"),
        RemoteSystem("alpine", "Alpine Linux 3.20"),
        RemoteSystem("fedora", "Fedora Linux 41"),
    )[(address.hashCode() and 0x7fffffff) % 3]
}

private const val EXAMPLE_PREFIX = "example-"
private const val RECONNECT_ATTEMPTS = 4
private const val RECONNECT_PAUSE_MS = 1_500L
