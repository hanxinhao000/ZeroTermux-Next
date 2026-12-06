package io.zerotermux.next.ssh.data

import android.content.SharedPreferences
import androidx.core.content.edit
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import io.zerotermux.next.environment.data.DAY
import io.zerotermux.next.environment.data.Distribution
import io.zerotermux.next.environment.data.HOUR
import io.zerotermux.next.ssh.ui.SshAuthMethod
import io.zerotermux.next.ssh.ui.SshAuthentication
import io.zerotermux.next.ssh.ui.SshKeyStore
import io.zerotermux.next.ssh.ui.readSshAuthentication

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
)

/** `ID` and `PRETTY_NAME` from os-release. */
internal data class RemoteSystem(val id: String, val prettyName: String) {
    /** Distributions with a bundled logo; anything else shows the generic server icon. */
    val distribution: Distribution? get() = when (id) {
        "debian", "raspbian" -> Distribution.Debian
        "ubuntu" -> Distribution.Ubuntu
        "alpine" -> Distribution.Alpine
        else -> null
    }
}

internal data class SshHostDraft(
    val name: String,
    val address: String,
    val username: String,
    val port: Int,
    val authentication: SshAuthentication,
)

internal data class SshPreviewSession(
    val id: String,
    val hostId: String,
    val number: Int,
    val openedAt: Long = System.currentTimeMillis(),
)

internal data class SshPreviewState(
    val hosts: List<SshHost>,
    val sessions: List<SshPreviewSession> = emptyList(),
)

internal class MockSshBackend(private val preferences: SharedPreferences, showExamples: Boolean) {
    private val state = MutableStateFlow(SshPreviewState(readHosts()))
    val snapshot = state.asStateFlow()

    init {
        setExamples(showExamples)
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
                system = RemoteSystem("debian", "Debian GNU/Linux 12"), lastConnectedAt = now - 2 * HOUR),
            SshHost("${EXAMPLE_PREFIX}pi", "pi.local", "pi.local", "pi", 22,
                system = RemoteSystem("raspbian", "Raspberry Pi OS 12"), lastConnectedAt = now - DAY),
            SshHost("${EXAMPLE_PREFIX}build", "build.example.com", "build.example.com", "ci", 2222,
                authentication = SshAuthentication(SshAuthMethod.SecurityKey, SshKeyStore.EXAMPLE_SECURITY_KEY),
                system = RemoteSystem("fedora", "Fedora Linux 41"), lastConnectedAt = now - 3 * DAY),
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
                    .put("lastConnectedAt", entry.lastConnectedAt ?: JSONObject.NULL),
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
