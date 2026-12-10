package dev.zerotermux.ssh.data

import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import dev.zerotermux.ssh.HostKey
import dev.zerotermux.ssh.HostQuestions
import dev.zerotermux.ssh.IdentityResult
import dev.zerotermux.ssh.RemoteSystem
import dev.zerotermux.ssh.SshAuthMethod
import dev.zerotermux.ssh.SshConnectCallbacks
import dev.zerotermux.ssh.SshConnectException
import dev.zerotermux.ssh.SshConnection
import dev.zerotermux.ssh.SshHost
import dev.zerotermux.ssh.SshIdentity
import dev.zerotermux.ssh.SshKey
import dev.zerotermux.ssh.SshPreviewSession
import dev.zerotermux.ssh.hasSameEndpointAs
import dev.zerotermux.terminal.TerminalTransport
import dev.zerotermux.terminal.data.TerminalSessionService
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
internal class SshSessionHost(
    private val startService: () -> Unit,
    private val connect: suspend (SshHost, SshConnectCallbacks) -> SshClientSession =
        { host, callbacks ->
            SshConnector().connect(host, callbacks, SILENT_HANDSHAKE_TIMEOUT_MS)
        },
) {

    constructor(context: Context) : this(
        startService = {
            val app = context.applicationContext
            ContextCompat.startForegroundService(app, Intent(app, TerminalSessionService::class.java))
        },
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** Set by the backend so reconnects resolve the host as it is stored now, not as it was. */
    var resolveHost: (String) -> SshHost? = { null }

    /** Called with the os-release result of a fresh connection; the backend stores it on the host. */
    var onSystem: (hostId: String, system: RemoteSystem) -> Unit = { _, _ -> }

    /** A reconnect that needs the person — credentials refused or the host key changed. */
    var onAuthNeeded: (sessionId: String) -> Unit = {}

    private val entries = linkedMapOf<String, Entry>()
    private val _records = MutableStateFlow<List<SshPreviewSession>>(emptyList())

    /** The session records the UI lists; connection state included. */
    val records: StateFlow<List<SshPreviewSession>> = _records.asStateFlow()

    private val _runningCount = MutableStateFlow(0)

    /** Sessions with connection work in flight; the service's foreground lifetime mirrors it. */
    val runningCount: StateFlow<Int> = _runningCount

    /** The count [publishLocked] last reported; the service starts on every return from zero. */
    private var publishedRunning = 0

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
        /** Set by [close] and by a remote exit: no client may be adopted or reconnected into it. */
        var finished = false
        var watchJob: Job? = null
        var reconnectJob: Job? = null
        var channelJob: Job? = null
        var exitJob: Job? = null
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
            connect(host, silentCallbacks(host, password, keyStore))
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
            // Numbers are per host and never reused, even after a session closes.
            entry.number = (entries.values.filter { it.hostId == host.id }
                .maxOfOrNull { it.number } ?: 0) + 1
            entries[id] = entry
            // The watchers start under the lock so a close() either cancels them or misses
            // the entry entirely; nothing can close an id that was never returned.
            watch(entry)
            openChannel(entry)
            fetchSystem(entry)
            watchExit(entry)
            publishLocked()
        }
        return id
    }

    /**
     * Swaps [client] in as [sessionId]'s connection — the interactive re-login path — and
     * restarts its watchers under the same lock [close] uses, so a session closed mid-handshake
     * drops the new client instead of leaking it. Returns false when the session is gone,
     * closed or ended.
     */
    fun adoptClient(
        sessionId: String,
        client: SshClientSession,
        password: String?,
        keyStore: SshKeyStore,
    ): Boolean {
        val entry = synchronized(this) { entries[sessionId] } ?: return false
        return swapClient(entry, client, password, keyStore)
    }

    /** The reconnect button: retries with the host as it is stored now. */
    fun reconnect(sessionId: String, host: SshHost, keyStore: SshKeyStore) {
        val entry = synchronized(this) {
            entries[sessionId]
                ?.takeIf {
                    it.connection != SshConnection.Connected &&
                        it.connection != SshConnection.Ended && !it.finished
                }?.also {
                    if (!it.host.hasSameEndpointAs(host)) {
                        it.password = null
                    }
                    it.host = host
                    it.keyStore = keyStore
                }
        } ?: return
        launchReconnect(entry, interactive = true)
    }

    /** Stops retrying; the session stays open, disconnected, until reconnected or closed. */
    fun stopReconnecting(sessionId: String) {
        val entry = synchronized(this) { entries[sessionId] } ?: return
        if (entry.finished || entry.connection == SshConnection.Ended) return
        entry.reconnectJob?.cancel()
        setConnection(entry, SshConnection.Disconnected)
    }

    /** Ends the session: disconnects, releases the channel and drops the record. */
    fun close(sessionId: String) {
        val client = synchronized(this) {
            val entry = entries.remove(sessionId) ?: return
            entry.finished = true
            entry.reconnectJob?.cancel()
            entry.watchJob?.cancel()
            entry.channelJob?.cancel()
            entry.exitJob?.cancel()
            entry.transport.close()
            entry.client
        }
        scope.launch {
            try {
                client.disconnect()
            } catch (_: Exception) {
            }
        }
        synchronized(this) { publishLocked() }
    }

    /** Whether [entry] can still take a client or reconnect: present in the map and unfinished. */
    private fun live(entry: Entry): Boolean = synchronized(this) {
        !entry.finished && entries[entry.id] === entry
    }

    private fun watch(entry: Entry) {
        entry.watchJob?.cancel()
        val client = entry.client
        entry.watchJob = scope.launch {
            client.disconnected.collect { launchReconnect(entry, interactive = false) }
        }
    }

    private fun launchReconnect(entry: Entry, interactive: Boolean) {
        if (!live(entry)) return
        entry.reconnectJob?.cancel()
        entry.reconnectJob = scope.launch { reconnectLoop(entry, interactive) }
    }

    /**
     * Swaps [client] in for [entry]'s dead one under the host lock — the same lock [close]
     * holds — and restarts the watchers. Returns false when the entry finished meanwhile;
     * the caller then drops [client] itself.
     */
    private fun swapClient(
        entry: Entry,
        client: SshClientSession,
        password: String?,
        keyStore: SshKeyStore,
    ): Boolean {
        val old = synchronized(this) {
            if (!live(entry)) return false
            entry.host = resolveHost(entry.hostId) ?: entry.host
            entry.password = password
            entry.keyStore = keyStore
            val replaced = entry.client
            entry.client = client
            // Restarted inside the lock so close() either cancels these jobs or rejects the swap.
            watch(entry)
            openChannel(entry)
            fetchSystem(entry)
            replaced
        }
        scope.launch {
            try {
                old.disconnect()
            } catch (_: Exception) {
            }
        }
        return true
    }

    /**
     * Retries a dropped session with growing pauses, the way a client does after a network
     * change; it gives up after [RECONNECT_ATTEMPTS] and lands on [SshConnection.Disconnected].
     * A sign-in wall — refused credentials or a changed host key — cannot succeed again
     * unchanged, so it stops at once; an interactive reconnect hands the session to the
     * sign-in dialog through [onAuthNeeded].
     */
    private suspend fun reconnectLoop(entry: Entry, interactive: Boolean) {
        for (attempt in 1..RECONNECT_ATTEMPTS) {
            if (!live(entry)) return
            setConnection(entry, SshConnection.Reconnecting(attempt))
            delay(RECONNECT_PAUSE_MS * attempt)
            if (!live(entry)) return
            val host = resolveHost(entry.hostId) ?: entry.host
            val password = synchronized(this) {
                if (!entry.host.hasSameEndpointAs(host)) {
                    entry.password = null
                    entry.host = host
                }
                entry.password
            }
            val keyStore = entry.keyStore
            val client = try {
                connect(host, silentCallbacks(host, password, keyStore))
            } catch (e: CancellationException) {
                throw e
            } catch (e: SshConnectException) {
                if (e.kind == SshConnectException.Kind.AuthFailed ||
                    e.kind == SshConnectException.Kind.HostKeyRefused
                ) {
                    setConnection(entry, SshConnection.Disconnected)
                    if (interactive) onAuthNeeded(entry.id)
                    return
                }
                null
            } catch (_: Exception) {
                null
            } ?: continue
            // Connected again: the dead client and channel give way to the live ones; the
            // transport swaps underneath and the screen keeps its content.
            if (!swapClient(entry, client, password, keyStore)) {
                scope.launch {
                    try {
                        client.disconnect()
                    } catch (_: Exception) {
                    }
                }
                return
            }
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
     * The channel's exit status is the remote shell ending; the session follows it and never
     * reconnects — the same end a local pty's exit produces.
     */
    private fun watchExit(entry: Entry) {
        entry.exitJob?.cancel()
        entry.exitJob = scope.launch {
            entry.transport.exitStatus.collect { status ->
                if (status != null) onChannelExit(entry)
            }
        }
    }

    /**
     * The remote shell exited: the session is over for good. It keeps its screen — the tab
     * shows it ended — but takes no input, never reconnects and does not count as running.
     */
    private fun onChannelExit(entry: Entry) {
        // A reconnect's fresh channel resets the status; only a live one ends the session.
        if (entry.transport.exitStatus.value == null) return
        val client = synchronized(this) {
            if (!live(entry) || entry.transport.exitStatus.value == null) return
            entry.finished = true
            entry.connection = SshConnection.Ended
            entry.reconnectJob?.cancel()
            entry.watchJob?.cancel()
            entry.channelJob?.cancel()
            entry.exitJob?.cancel()
            entry.transport.close()
            entry.client
        }
        scope.launch {
            try {
                client.disconnect()
            } catch (_: Exception) {
            }
        }
        synchronized(this) { publishLocked() }
    }

    /**
     * Answers sign-in without asking: the stored host key is the only one accepted (anything
     * else refuses the attempt), [password] covers password sign-in, and the key store's
     * unlocked identities cover key sign-in. Questions cannot be answered mid-session, so a
     * host that demands them fails the attempt.
     */
    private fun silentCallbacks(host: SshHost, password: String?, keyStore: SshKeyStore) =
        object : SshConnectCallbacks {
            // Nothing new can be supplied mid-attempt, so a rejection must not be retried.
            override val allowsAuthRetry: Boolean = false

            override suspend fun confirmHostKey(presented: HostKey, known: HostKey?): Boolean = false

            override suspend fun password(): String? = password

            // Only the key the host remembers may sign; the fallback order belongs to the
            // interactive dialog, which a silent reconnect cannot ask through.
            override suspend fun publicKeys(): List<SshKey> {
                if (host.authentication.method == SshAuthMethod.Password) return emptyList()
                return listOfNotNull(keyStore.find(host.authentication.keyId))
                    .filter { !it.type.securityKey }
            }

            override suspend fun identity(key: SshKey): SshIdentity? {
                return when (val result = keyStore.identity(key.id, null)) {
                    is IdentityResult.Ready -> result.identity
                    else -> null
                }
            }

            override suspend fun questions(questions: HostQuestions): List<String>? = null
        }

    private fun setConnection(entry: Entry, connection: SshConnection) {
        synchronized(this) {
            // A finished session takes no further state: a channel setup or reconnect
            // completing late must not overwrite the end the exit watcher already recorded.
            if (!live(entry)) return
            entry.connection = connection
            publishLocked()
        }
    }

    private fun publishLocked() {
        _records.value = entries.values.sortedBy { it.openedAt }.map { entry ->
            SshPreviewSession(entry.id, entry.hostId, entry.number, entry.openedAt, entry.connection)
        }
        val running = entries.values.count {
            it.connection == SshConnection.Connected || it.connection is SshConnection.Reconnecting
        }
        _runningCount.value = running
        // The service stops itself at zero; every return to a positive count starts it again.
        if (running > 0 && publishedRunning == 0) startService()
        publishedRunning = running
    }

    private companion object {
        // The surface reports the real size right after attach; these only cover the gap.
        const val INITIAL_COLUMNS = 80
        const val INITIAL_ROWS = 24
        const val RECONNECT_ATTEMPTS = 4
        const val RECONNECT_PAUSE_MS = 1_500L
        const val CHANNEL_ATTEMPTS = 3
        const val CHANNEL_RETRY_PAUSE_MS = 1_000L
        // Unattended connects must not hang on a peer that accepts TCP but never answers;
        // only the interactive path may wait as long as the person needs.
        const val SILENT_HANDSHAKE_TIMEOUT_MS = 15_000L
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
