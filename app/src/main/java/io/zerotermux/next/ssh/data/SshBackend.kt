package io.zerotermux.next.ssh.data

import android.content.SharedPreferences
import androidx.core.content.edit
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import io.zerotermux.next.common.DAY
import io.zerotermux.next.common.HOUR
import io.zerotermux.next.ssh.HostKey
import io.zerotermux.next.ssh.RemoteSystem
import io.zerotermux.next.ssh.SshConnection
import io.zerotermux.next.ssh.SshAuthentication
import io.zerotermux.next.ssh.SshAuthMethod
import io.zerotermux.next.ssh.SshHost
import io.zerotermux.next.ssh.SshHostDraft
import io.zerotermux.next.ssh.SshPreviewSession
import io.zerotermux.next.ssh.SshPreviewState
import io.zerotermux.next.ssh.readSshAuthentication

internal class MockSshBackend(
    private val preferences: SharedPreferences,
    showExamples: Boolean,
    private val scope: CoroutineScope,
) {
    private val state = MutableStateFlow(SshPreviewState(readHosts()))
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

    /** Remembers the host key the person accepted, replacing a changed one. */
    fun trustHostKey(hostId: String, key: HostKey) {
        val current = state.value
        val hosts = current.hosts.map { if (it.id == hostId) it.copy(hostKey = key) else it }
        persist(hosts)
        state.value = current.copy(hosts = hosts)
    }

    /**
     * Example hosts cover each icon case: a known distribution, Raspberry Pi OS, a system without a
     * bundled logo and a host that was never connected. They are kept out of saved preferences.
     */
    fun setExamples(show: Boolean) {
        val now = System.currentTimeMillis()
        val current = state.value
        val own = current.hosts.filterNot { it.id.startsWith(EXAMPLE_PREFIX) }
        val ownSessions = current.sessions.filterNot { it.hostId.startsWith(EXAMPLE_PREFIX) }
        if (!show) {
            state.value = SshPreviewState(own, ownSessions)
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
        state.value = SshPreviewState(examples + own, sessions + ownSessions)
    }

    /** After a key is deleted, hosts that used it ask for a sign-in method again. */
    fun forgetKey(keyId: String) {
        val current = state.value
        val hosts = current.hosts.map {
            if (it.authentication.keyId == keyId) it.copy(authentication = it.authentication.copy(keyId = null)) else it
        }
        persist(hosts)
        state.value = current.copy(hosts = hosts)
    }

    fun save(editedHost: String?, draft: SshHostDraft) {
        val current = state.value
        if (current.hosts.any {
                it.id != editedHost && it.address.equals(draft.address, ignoreCase = true) &&
                    it.username == draft.username && it.port == draft.port
            }
        ) return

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
        val hosts = if (editedHost == null) current.hosts + host
        else current.hosts.map { if (it.id == editedHost) host else it }
        persist(hosts)
        state.value = current.copy(hosts = hosts)
    }

    private fun persist(hosts: List<SshHost>) {
        val data = JSONArray()
        hosts.filterNot { it.id.startsWith(EXAMPLE_PREFIX) }.forEach { entry ->
            data.put(
                JSONObject()
                    .put("id", entry.id)
                    .put("name", entry.name)
                    .put("address", entry.address)
                    .put("username", entry.username)
                    .put("port", entry.port)
                    .put("authentication", entry.authentication.method.name)
                    .put("keyId", entry.authentication.keyId)
                    .put("systemId", entry.system?.id)
                    .put("systemName", entry.system?.prettyName)
                    .put("lastConnectedAt", entry.lastConnectedAt ?: JSONObject.NULL)
                    .put("hostKeyAlgorithm", entry.hostKey?.algorithm)
                    .put("hostKeyFingerprint", entry.hostKey?.fingerprint),
            )
        }
        preferences.edit { putString("hosts", data.toString()) }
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
        persist(hosts)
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

    private fun readHosts(): List<SshHost> {
        val data = runCatching { JSONArray(preferences.getString("hosts", "[]")) }.getOrNull()
            ?: return emptyList()
        return (0 until data.length()).mapNotNull { index ->
            val entry = data.optJSONObject(index) ?: return@mapNotNull null
            val id = entry.optString("id")
            val address = entry.optString("address")
            val username = entry.optString("username")
            val port = entry.optInt("port")
            if (id.isBlank() || address.isBlank() || username.isBlank() || port !in 1..65535) {
                return@mapNotNull null
            }
            SshHost(
                id,
                entry.optString("name", address),
                address,
                username,
                port,
                readSshAuthentication(entry.optString("authentication"), entry.optString("keyId")),
                system = entry.optString("systemId").takeIf { it.isNotBlank() }
                    ?.let { RemoteSystem(it, entry.optString("systemName", it)) },
                lastConnectedAt = entry.optLong("lastConnectedAt", 0L).takeIf { it > 0L },
                hostKey = entry.optString("hostKeyFingerprint").takeIf { it.isNotBlank() }
                    ?.let { HostKey(entry.optString("hostKeyAlgorithm"), it) },
            )
        }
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
