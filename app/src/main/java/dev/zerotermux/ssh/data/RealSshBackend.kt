package dev.zerotermux.ssh.data

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import dev.zerotermux.ssh.HostKey
import dev.zerotermux.ssh.RemoteSystem
import dev.zerotermux.ssh.SshAuthFlow
import dev.zerotermux.ssh.SshHost
import dev.zerotermux.ssh.SshHostDraft
import dev.zerotermux.ssh.SshKey
import dev.zerotermux.ssh.SshPreviewState
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/**
 * The real SSH backend for hosts the person added themselves: CRUD persisted locally, sign-in
 * through [SshConnectFlow] and live sessions through [SshSessionHost]. Example hosts
 * (`example-` ids) never reach it — [SshBackends] routes those to the mock.
 *
 * Two things cross into [SshSessionHost]: a finished sign-in's [SshClientSession] waits in
 * [pendingConnections] until [open] claims it for the session record, and the password the
 * sign-in used is remembered per host so later sessions on the same host connect silently.
 */
internal class RealSshBackend(
    context: Context,
    private val keyStore: SshKeyStore,
    private val scope: CoroutineScope,
) {
    private val appContext = context.applicationContext
    private val preferences: SharedPreferences =
        appContext.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)
    private val sessions = SshSessions.host(appContext)

    private val hosts = MutableStateFlow(readHosts())
    private val pendingConnections = mutableMapOf<String, PendingConnection>()
    /** hostId -> the password its last sign-in used; memory only, like the sessions. */
    private val passwords = mutableMapOf<String, String?>()

    /** A reconnect that needs the person; the app turns it into the sign-in dialog. */
    var onReauthNeeded: (sessionId: String, hostId: String) -> Unit = { _, _ -> }

    init {
        sessions.resolveHost = { id -> hosts.value.find { it.id == id } }
        sessions.onSystem = { hostId, system -> recordSystem(hostId, system) }
        sessions.onAuthNeeded = { sessionId ->
            sessions.records.value.find { it.id == sessionId }?.hostId
                ?.let { onReauthNeeded(sessionId, it) }
        }
    }

    val snapshot: StateFlow<SshPreviewState> =
        combine(hosts, sessions.records) { hostList, sessionList ->
            SshPreviewState(hostList, sessionList)
        }.stateIn(scope, SharingStarted.Eagerly, SshPreviewState(hosts.value))

    private class PendingConnection(
        val session: SshClientSession,
        val password: String?,
    )

    /**
     * Starts a sign-in attempt for [host]; the returned flow drives the dialog's steps. With
     * [reauthSessionId] the finished connection is swapped into that live session instead of
     * waiting for a new one — the interactive half of a reconnect.
     */
    fun beginAuth(host: SshHost, key: SshKey?, reauthSessionId: String? = null): SshAuthFlow {
        // A previous attempt that connected but was never opened would leak its connection.
        pendingConnections.remove(host.id)?.session?.let { stale ->
            scope.launch { stale.disconnect() }
        }
        return SshConnectFlow(
            host = host,
            key = key,
            keyStore = keyStore,
            scope = scope,
            onTrustHostKey = { trustHostKey(host.id, it) },
            onConnected = { session, password ->
                password?.let { passwords[host.id] = it }
                val target = reauthSessionId
                if (target == null) {
                    pendingConnections[host.id] = PendingConnection(session, password)
                } else if (!sessions.adoptClient(target, session, password, keyStore)) {
                    // The session was closed while the dialog was up; the connection is useless.
                    scope.launch { session.disconnect() }
                }
            },
            currentHost = { hosts.value.find { it.id == host.id } ?: host },
        )
    }

    /**
     * The backend is going away with the view model: connections a finished sign-in produced but
     * no session ever adopted have nothing left to belong to, so they are dropped here. Live
     * sessions are process-level and deliberately untouched.
     */
    fun dispose() {
        pendingConnections.values.forEach { pending ->
            scope.launch {
                try {
                    pending.session.disconnect()
                } catch (_: Exception) {
                }
            }
        }
        pendingConnections.clear()
    }

    /**
     * Opens a session on [hostId]: adopts the connection a finished sign-in produced, or
     * connects silently with the remembered credentials. Returns the session id, or null when
     * the host is gone or a silent connection failed — the caller falls back to sign-in.
     */
    suspend fun open(hostId: String): String? {
        val host = hosts.value.find { it.id == hostId } ?: return null
        val pending = pendingConnections.remove(hostId)
        val sessionId = if (pending != null) {
            sessions.adopt(host, pending.session, pending.password, keyStore)
        } else {
            sessions.open(host, passwords[hostId], keyStore) ?: return null
        }
        recordConnected(hostId)
        return sessionId
    }

    /** The transport the workspace attaches for a real session; null for anything else. */
    fun transport(sessionId: String) = sessions.transport(sessionId)

    /** Whether [sessionId] is a live real session; synchronous, unlike the lagging snapshot. */
    fun ownsSession(sessionId: String): Boolean = sessions.transport(sessionId) != null

    fun close(sessionId: String) = sessions.close(sessionId)

    fun reconnect(sessionId: String) {
        val hostId = sessions.records.value.find { it.id == sessionId }?.hostId ?: return
        val host = hosts.value.find { it.id == hostId } ?: return
        sessions.reconnect(sessionId, host, keyStore)
    }

    fun stopReconnecting(sessionId: String) = sessions.stopReconnecting(sessionId)

    /** Remembers the host key the person accepted, replacing a changed one. */
    fun trustHostKey(hostId: String, key: HostKey) {
        updateHost(hostId) { it.copy(hostKey = key) }
    }

    /** After a key is deleted, hosts that used it ask for a sign-in method again. */
    fun forgetKey(keyId: String) {
        updateHosts { list ->
            list.map {
                if (it.authentication.keyId == keyId) {
                    it.copy(authentication = it.authentication.copy(keyId = null))
                } else {
                    it
                }
            }
        }
    }

    fun save(editedHost: String?, draft: SshHostDraft) {
        val current = hosts.value
        if (current.any {
                it.id != editedHost && it.address.equals(draft.address, ignoreCase = true) &&
                    it.username == draft.username && it.port == draft.port
            }
        ) {
            return
        }

        val previous = current.find { it.id == editedHost }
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
        updateHosts { list ->
            if (editedHost == null) list + host else list.map { if (it.id == editedHost) host else it }
        }
    }

    /** The persisted hosts as the sync file's `sshHosts` array; example hosts never leave. */
    fun exportHosts(): String = SshHostJson.encode(hosts.value.filterNot { it.id.startsWith(EXAMPLE_PREFIX) })

    /**
     * Replaces the host list with the synced [json]; the remote list wins wholesale, including
     * each host's trusted host key — the same server presents the same key on every device.
     */
    fun importHosts(json: String) {
        val imported = SshHostJson.decode(json).filterNot { it.id.startsWith(EXAMPLE_PREFIX) }
        updateHosts { imported }
    }

    /** The host's /etc/os-release, read on connect; the first answer wins for the icon. */
    private fun recordSystem(hostId: String, system: RemoteSystem) {
        updateHost(hostId) { it.copy(system = system) }
    }

    private fun recordConnected(hostId: String) {
        updateHost(hostId) { it.copy(lastConnectedAt = System.currentTimeMillis()) }
    }

    private fun updateHost(hostId: String, change: (SshHost) -> SshHost) {
        updateHosts { list -> list.map { if (it.id == hostId) change(it) else it } }
    }

    private fun updateHosts(change: (List<SshHost>) -> List<SshHost>) {
        val updated = change(hosts.value)
        hosts.value = updated
        preferences.edit { putString("hosts", SshHostJson.encode(updated)) }
    }

    private fun readHosts(): List<SshHost> {
        val saved = preferences.getString("hosts", null)
        if (!saved.isNullOrBlank()) return SshHostJson.decode(saved)
        return migrateLegacyHosts()
    }

    /**
     * Hosts the prototype's mock backend persisted under its own preferences file become real
     * hosts here, once; afterwards the mock keeps only its in-memory example hosts.
     */
    private fun migrateLegacyHosts(): List<SshHost> {
        val legacy = appContext.getSharedPreferences(LEGACY_PREFERENCES, Context.MODE_PRIVATE)
            .getString("hosts", null)
        val hosts = SshHostJson.decode(legacy).filterNot { it.id.startsWith(EXAMPLE_PREFIX) }
        if (hosts.isEmpty()) return emptyList()
        preferences.edit { putString("hosts", SshHostJson.encode(hosts)) }
        return hosts
    }

    private companion object {
        const val PREFERENCES_NAME = "ssh_hosts"
        const val LEGACY_PREFERENCES = "mock_ssh"
        const val EXAMPLE_PREFIX = "example-"
    }
}
