package dev.zerotermux.ssh.data

import android.content.Context
import dev.zerotermux.ssh.HostKey
import dev.zerotermux.ssh.RemoteSystem
import dev.zerotermux.ssh.SshAuthFlow
import dev.zerotermux.ssh.SshAuthMethod
import dev.zerotermux.ssh.SshConnectCallbacks
import dev.zerotermux.ssh.SshHost
import dev.zerotermux.ssh.SshHostDraft
import dev.zerotermux.ssh.SshPreviewState
import dev.zerotermux.ssh.hasSameEndpoint
import dev.zerotermux.ssh.hasSameEndpointAs
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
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
    private val hostStore: SshHostStore,
    private val keyStore: SshKeyStore,
    private val sessions: SshSessionHost,
    private val scope: CoroutineScope,
    private val connectInteractive: suspend (SshHost, SshConnectCallbacks) -> SshClientSession =
        { host, callbacks -> SshConnector().connect(host, callbacks) },
) {
    constructor(context: Context, keyStore: SshKeyStore, scope: CoroutineScope) : this(
        SshHostStore(
            PreferencesKeyValueStorage(
                context.applicationContext.getSharedPreferences(
                    SshHostStore.PREFERENCES_NAME,
                    Context.MODE_PRIVATE,
                ),
            ),
            PreferencesKeyValueStorage(
                context.applicationContext.getSharedPreferences(
                    SshHostStore.LEGACY_PREFERENCES,
                    Context.MODE_PRIVATE,
                ),
            ),
        ),
        keyStore,
        SshSessions.host(context.applicationContext),
        scope,
    )

    private val hosts = hostStore.hosts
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
    fun beginAuth(host: SshHost, reauthSessionId: String? = null): SshAuthFlow {
        // A previous attempt that connected but was never opened would leak its connection.
        pendingConnections.remove(host.id)?.session?.let { stale ->
            scope.launch { stale.disconnect() }
        }
        return SshConnectFlow(
            host = host,
            keyStore = keyStore,
            scope = scope,
            onTrustHostKey = { trustHostKey(host.id, it) },
            onConnected = { session, password, key ->
                password?.let { passwords[host.id] = it }
                // A fallback key that signed in becomes the host's key for next time.
                key?.let { hostStore.adoptKey(host.id, it.id) }
                val target = reauthSessionId
                if (target == null) {
                    pendingConnections[host.id] = PendingConnection(session, password)
                } else if (!sessions.adoptClient(target, session, password, keyStore)) {
                    // The session was closed while the dialog was up; the connection is useless.
                    scope.launch { session.disconnect() }
                }
            },
            currentHost = { hosts.value.find { it.id == host.id } ?: host },
            connect = connectInteractive,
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
        // A delete can land while the connect above was in flight; the session it produced
        // belongs to a host that is gone, so it is dropped like a refused adoption.
        if (hosts.value.none { it.id == hostId }) {
            sessions.close(sessionId)
            return null
        }
        recordConnected(hostId)
        return sessionId
    }

    /**
     * Deletes [hostId] and what belongs to it: its sessions close — the record leaves and
     * the connection drops — a finished sign-in's unclaimed connection and the remembered
     * password go, and the host record itself, trusted host key included, leaves the
     * store. A key the host signed in with stays in the key store for the hosts and the
     * SFTP sync that still use it.
     */
    fun delete(hostId: String) {
        sessions.records.value.filter { it.hostId == hostId }.forEach { sessions.close(it.id) }
        clearCachedAuth(hostId)
        hostStore.update { list -> list.filterNot { it.id == hostId } }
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
        hostStore.update { list ->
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
        var invalidateCredentials = false
        hostStore.update { current ->
            // A host is identified by its endpoint triple; a duplicate is refused inside the
            // same atomic update so two saves cannot both pass the check.
            if (current.hasSameEndpoint(editedHost, draft.address, draft.username, draft.port)) {
                current
            } else {
                val previous = current.find { it.id == editedHost }
                val sameTarget =
                    previous != null && previous.address.equals(draft.address, ignoreCase = true) && previous.port == draft.port
                val sameEndpoint =
                    previous != null && previous.hasSameEndpointAs(draft.address, draft.username, draft.port)
                if (editedHost != null && previous != null &&
                    (!sameEndpoint || draft.authentication.method != SshAuthMethod.Password)
                ) {
                    invalidateCredentials = true
                }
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
                if (editedHost == null) current + host
                else current.map { if (it.id == editedHost) host else it }
            }
        }
        if (invalidateCredentials && editedHost != null) {
            clearCachedAuth(editedHost)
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
        val importedById = imported.associateBy { it.id }
        var previousHosts: List<SshHost> = emptyList()
        hostStore.update { current ->
            previousHosts = current
            imported
        }
        for (old in previousHosts) {
            val next = importedById[old.id]
            if (next == null || !old.hasSameEndpointAs(next)) {
                clearCachedAuth(old.id)
            }
        }
    }

    /** Drops any remembered password and unclaimed connection for [hostId] when its endpoint changes. */
    private fun clearCachedAuth(hostId: String) {
        passwords.remove(hostId)
        pendingConnections.remove(hostId)?.session?.let { stale ->
            scope.launch {
                try {
                    stale.disconnect()
                } catch (_: Exception) {
                }
            }
        }
    }

    /** The host's /etc/os-release, read on connect; the first answer wins for the icon. */
    private fun recordSystem(hostId: String, system: RemoteSystem) {
        updateHost(hostId) { it.copy(system = system) }
    }

    private fun recordConnected(hostId: String) {
        updateHost(hostId) { it.copy(lastConnectedAt = System.currentTimeMillis()) }
    }

    private fun updateHost(hostId: String, change: (SshHost) -> SshHost) {
        hostStore.update { list -> list.map { if (it.id == hostId) change(it) else it } }
    }

    companion object {
        const val EXAMPLE_PREFIX = "example-"
    }
}
