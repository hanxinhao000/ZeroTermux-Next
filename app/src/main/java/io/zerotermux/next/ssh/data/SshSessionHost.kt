package io.zerotermux.next.ssh.data

import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import io.zerotermux.next.ssh.HostKey
import io.zerotermux.next.ssh.HostQuestions
import io.zerotermux.next.ssh.IdentityResult
import io.zerotermux.next.ssh.RemoteSystem
import io.zerotermux.next.ssh.SshAuthMethod
import io.zerotermux.next.ssh.SshConnectCallbacks
import io.zerotermux.next.ssh.SshConnection
import io.zerotermux.next.ssh.SshHost
import io.zerotermux.next.ssh.SshIdentity
import io.zerotermux.next.ssh.SshPreviewSession
import io.zerotermux.next.terminal.TerminalTransport
import io.zerotermux.next.terminal.data.TerminalSessionService
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Owns the live side of real SSH sessions: one [SshClientSession] and one
 * [SshSessionTransport] per session record, reconnects after drops with growing pauses, and
 * the running count [TerminalSessionService] mirrors into its foreground notification — the
 * SSH counterpart of terminal/data's SessionHost sharing the same service, not a parallel one.
 *
 * A session appears in [records] as soon as it is opened and leaves on [close]; the
 * [SshConnection] on its record is what the terminal's reconnect bar shows. Reconnects answer
 * sign-in silently from what the last interactive connection supplied: the stored host key,
 * the cached password and the key store's unlocked identities. A host that needs anything more
 * (a changed key, keyboard-interactive questions, a locked passphrase) fails the attempt and
 * lands on [SshConnection.Disconnected], where the person reconnects through the sign-in
 * dialog instead.
 */
internal class SshSessionHost(context: Context) {

    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val connector = SshConnector()

    /** Set by the backend so reconnects resolve the host as it is stored now, not as it was. */
    var resolveHost: (String) -> SshHost? = { null }

    /** Called with the os-release result of a fresh connection; the backend stores it on the host. */
    var onSystem: (hostId: String, system: RemoteSystem) -> Unit = { _, _ -> }

    private val entries = linkedMapOf<String, Entry>()
    private val _records = MutableStateFlow<List<SshPreviewSession>>(emptyList())

    /** The session records the UI lists; connection state included. */
    val records: StateFlow<List<SshPreviewSession>> = _records.asStateFlow()

    private val _runningCount = MutableStateFlow(0)

    /** Sessions with connection work in flight; the service's foreground lifetime mirrors it. */
    val runningCount: StateFlow<Int> = _runningCount

    private var serviceStarted = false

    private class Entry(
        val id: String,
        val hostId: String,
        var host: SshHost,
        var client: SshClientSession,
        val transport: SshSessionTransport,
        var password: String?,
        var keyStore: SshKeyStore,
        var number: Int,
        val openedAt: Long,
    ) {
        var connection: SshConnection = SshConnection.Connected
        var watchJob: Job? = null
        var reconnectJob: Job? = null
        var channelJob: Job? = null
    }

    /** The transport the workspace attaches; the shell channel inside opens asynchronously. */
    fun transport(sessionId: String): TerminalTransport? = synchronized(this) { entries[sessionId]?.transport }

    /**
     * Connects silently — stored host key, [password] for password sign-in, the key store for
     * key sign-in — and registers the session. Returns its id, or null when the connection
     * itself failed, so the caller can fall back to the interactive sign-in.
     */
    suspend fun open(host: SshHost, password: String?, keyStore: SshKeyStore): String? {
        val client = try {
            connector.connect(host, silentCallbacks(host, password, keyStore))
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return null
        }
        return adopt(host, client, password, keyStore)
    }

    /** Registers an already-authenticated connection, as the sign-in flow just produced it. */
    fun adopt(host: SshHost, client: SshClientSession, password: String?, keyStore: SshKeyStore): String {
        val id = UUID.randomUUID().toString()
        val entry = Entry(
            id = id,
            hostId = host.id,
            host = host,
            client = client,
            transport = SshSessionTransport(scope),
            password = password,
            keyStore = keyStore,
            number = 0,
            openedAt = System.currentTimeMillis(),
        )
        synchronized(this) {
            entry.number = entries.values.count { it.hostId == host.id } + 1
            entries[id] = entry
            publishLocked()
        }
        watch(entry)
        openChannel(entry)
        fetchSystem(entry)
        return id
    }

    /** The reconnect button: retries with the host as it is stored now. */
    fun reconnect(sessionId: String, host: SshHost, keyStore: SshKeyStore) {
        val entry = synchronized(this) { entries[sessionId] } ?: return
        if (entry.connection == SshConnection.Connected) return
        entry.host = host
        entry.keyStore = keyStore
        launchReconnect(entry)
    }

    /** Stops retrying; the session stays open, disconnected, until reconnected or closed. */
    fun stopReconnecting(sessionId: String) {
        val entry = synchronized(this) { entries[sessionId] } ?: return
        entry.reconnectJob?.cancel()
        setConnection(entry, SshConnection.Disconnected)
    }

    /** Ends the session: disconnects, releases the channel and drops the record. */
    fun close(sessionId: String) {
        val entry = synchronized(this) {
            entries.remove(sessionId) ?: return
        }
        entry.reconnectJob?.cancel()
        entry.watchJob?.cancel()
        entry.channelJob?.cancel()
        entry.transport.close()
        scope.launch {
            try {
                entry.client.disconnect()
            } catch (_: Exception) {
            }
        }
        synchronized(this) { publishLocked() }
    }

    /** Drops every session — the service calls this only if it is being torn down. */
    fun closeAll() {
        val ids = synchronized(this) { entries.keys.toList() }
        ids.forEach(::close)
    }

    private fun watch(entry: Entry) {
        entry.watchJob?.cancel()
        entry.watchJob = scope.launch {
            entry.client.disconnected.collect { launchReconnect(entry) }
        }
    }

    private fun launchReconnect(entry: Entry) {
        entry.reconnectJob?.cancel()
        entry.reconnectJob = scope.launch { reconnectLoop(entry) }
    }

    /**
     * Retries a dropped session with growing pauses, the way a client does after a network
     * change; it gives up after [RECONNECT_ATTEMPTS] and lands on [SshConnection.Disconnected].
     */
    private suspend fun reconnectLoop(entry: Entry) {
        for (attempt in 1..RECONNECT_ATTEMPTS) {
            setConnection(entry, SshConnection.Reconnecting(attempt))
            delay(RECONNECT_PAUSE_MS * attempt)
            val host = resolveHost(entry.hostId) ?: entry.host
            val client = try {
                connector.connect(host, silentCallbacks(host, entry.password, entry.keyStore))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            } ?: continue
            // Connected again: the dead client and channel give way to the live ones; the
            // transport swaps underneath and the screen keeps its content.
            scope.launch {
                try {
                    entry.client.disconnect()
                } catch (_: Exception) {
                }
            }
            entry.client = client
            entry.host = host
            watch(entry)
            openChannel(entry)
            fetchSystem(entry)
            return
        }
        setConnection(entry, SshConnection.Disconnected)
    }

    /**
     * Opens the shell channel on the current client. A channel that refuses to open right after
     * a fresh connect is retried a few times before the session lands on
     * [SshConnection.Disconnected]; a channel lost mid-session is the disconnect watch's job.
     */
    private fun openChannel(entry: Entry) {
        entry.channelJob?.cancel()
        entry.channelJob = scope.launch {
            repeat(CHANNEL_ATTEMPTS) { attempt ->
                try {
                    val transport = entry.client.openTerminal(INITIAL_COLUMNS, INITIAL_ROWS)
                    entry.transport.swapChannel(transport)
                    setConnection(entry, SshConnection.Connected)
                    return@launch
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (attempt == CHANNEL_ATTEMPTS - 1) {
                        setConnection(entry, SshConnection.Disconnected)
                    } else {
                        delay(CHANNEL_RETRY_PAUSE_MS)
                    }
                }
            }
        }
    }

    /** Reads /etc/os-release once per connection so the host icon can pick a distribution. */
    private fun fetchSystem(entry: Entry) {
        scope.launch {
            val system = entry.client.readOsRelease() ?: return@launch
            onSystem(entry.hostId, system)
        }
    }

    /**
     * Answers sign-in without asking: the stored host key is the only one accepted (anything
     * else refuses the attempt), [password] covers password sign-in, and the key store's
     * unlocked identities cover key sign-in. Questions cannot be answered mid-session, so a
     * host that demands them fails the attempt.
     */
    private fun silentCallbacks(host: SshHost, password: String?, keyStore: SshKeyStore) =
        object : SshConnectCallbacks {
            override suspend fun confirmHostKey(presented: HostKey, known: HostKey?): Boolean = false

            override suspend fun password(): String? = password

            override suspend fun identity(): SshIdentity? {
                if (host.authentication.method == SshAuthMethod.Password) return null
                val keyId = host.authentication.keyId ?: return null
                return when (val result = keyStore.identity(keyId, null)) {
                    is IdentityResult.Ready -> result.identity
                    else -> null
                }
            }

            override suspend fun questions(questions: HostQuestions): List<String>? = null
        }

    private fun setConnection(entry: Entry, connection: SshConnection) {
        synchronized(this) {
            entry.connection = connection
            publishLocked()
        }
    }

    private fun publishLocked() {
        _records.value = entries.values.sortedBy { it.openedAt }.map { entry ->
            SshPreviewSession(entry.id, entry.hostId, entry.number, entry.openedAt, entry.connection)
        }
        val running = entries.values.count { it.connection != SshConnection.Disconnected }
        _runningCount.value = running
        if (running > 0 && !serviceStarted) {
            serviceStarted = true
            ContextCompat.startForegroundService(
                appContext,
                Intent(appContext, TerminalSessionService::class.java),
            )
        }
    }

    private companion object {
        // The surface reports the real size right after attach; these only cover the gap.
        const val INITIAL_COLUMNS = 80
        const val INITIAL_ROWS = 24
        const val RECONNECT_ATTEMPTS = 4
        const val RECONNECT_PAUSE_MS = 1_500L
        const val CHANNEL_ATTEMPTS = 3
        const val CHANNEL_RETRY_PAUSE_MS = 1_000L
    }
}

/**
 * The process-wide [SshSessionHost]; the app opens sessions through it and
 * [TerminalSessionService] reads [SshSessionHost.runningCount] for its notification. Created
 * on first use and kept for the process's life, like [RealSessions].
 */
internal object SshSessions {
    @Volatile
    private var instance: SshSessionHost? = null

    fun host(context: Context): SshSessionHost = instance ?: synchronized(this) {
        instance ?: SshSessionHost(context.applicationContext).also { instance = it }
    }
}
