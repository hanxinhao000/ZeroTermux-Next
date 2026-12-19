package dev.zerotermux.sync.data

import dev.zerotermux.common.RepairMode
import dev.zerotermux.ssh.AuthStep
import dev.zerotermux.ssh.HostKey
import dev.zerotermux.ssh.HostQuestions
import dev.zerotermux.ssh.IdentityResult
import dev.zerotermux.ssh.SshConnectCallbacks
import dev.zerotermux.ssh.SshConnectException
import dev.zerotermux.ssh.SshHost
import dev.zerotermux.ssh.SshIdentity
import dev.zerotermux.ssh.SshKey
import dev.zerotermux.ssh.data.SshClientSession
import dev.zerotermux.ssh.data.SshConnectFlow
import dev.zerotermux.ssh.data.SshConnector
import dev.zerotermux.ssh.data.SshKeyStore
import dev.zerotermux.sync.AutoSync
import dev.zerotermux.sync.SyncAppConfig
import dev.zerotermux.sync.SyncAuthRequest
import dev.zerotermux.sync.SyncConfiguration
import dev.zerotermux.sync.SyncFailure
import dev.zerotermux.sync.SyncKeyMaterial
import dev.zerotermux.sync.SyncMethod
import dev.zerotermux.sync.SyncPassphrasePurpose
import dev.zerotermux.sync.SyncPassphraseRequest
import dev.zerotermux.sync.SyncConflictChoice
import dev.zerotermux.sync.SyncConflictRequest
import dev.zerotermux.sync.SyncPlan
import dev.zerotermux.sync.SyncSnapshot
import dev.zerotermux.sync.SyncSnapshotOrigin
import dev.zerotermux.sync.SyncStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * The sync feature's entry point for the app layer: owns the [SyncEngine], the passphrase
 * prompt and, for SFTP, the sign-in dialog
 * request shaped like the SSH connect flow's.
 */
internal class SyncService(
    /** The saved destination and run bookkeeping; status readers outside the engine see it too. */
    val settings: LocalSyncSettings,
    /** The sealed sync secrets; exposed for MCP credential-status flags and writes. */
    val secrets: SyncSecrets,
    private val keyStore: SshKeyStore,
    private val scope: CoroutineScope,
    private val exportConfig: () -> SyncAppConfig,
    importConfig: suspend (SyncAppConfig) -> Unit,
    private val baselineStore: SyncBaselineStore,
    private val snapshotStore: SyncSnapshotStore,
    private val connectSsh: suspend (SshHost, SshConnectCallbacks, Long) -> SshClientSession =
        { host, callbacks, timeout -> SshConnector().connect(host, callbacks, handshakeTimeoutMs = timeout) },
    private val withLocalWriteLock: suspend (suspend () -> Unit) -> Unit = { it() },
) {
    private val localWriteMutex = Mutex()

    private val engine = SyncEngine(
        settings = settings,
        baselineStore = baselineStore,
        snapshotStore = snapshotStore,
        exportConfig = exportConfig,
        importConfig = importConfig,
        exportKeys = { exportKeyMaterials() },
        importKeys = { entries ->
            keyStore.replaceSyncedKeys(entries.map { it.key to it.material })
        },
        requestPassphrase = { purpose -> requestPassphrase(purpose) },
        openStore = { config -> openStore(config) },
        openAutoStore = { config -> openAutoStore(config) },
        withLocalWriteLock = { block ->
            // The outer lock comes from the host (SyncServices) and spans the config stores; the inner one keeps this service's own applies in order.
            withLocalWriteLock {
                localWriteMutex.withLock { block() }
            }
        },
    )

    val status: StateFlow<SyncStatus> = engine.status
    val plan: StateFlow<SyncPlan?> = engine.plan
    val conflicts: StateFlow<SyncConflictRequest?> = engine.conflicts
    val passphraseRequest = MutableStateFlow<SyncPassphraseRequest?>(null)
    val authRequest = MutableStateFlow<SyncAuthRequest?>(null)

    /** The pre-overwrite backups the settings page lists, newest first. */
    val snapshots = MutableStateFlow<List<SyncSnapshot>>(emptyList())

    @Volatile private var passphraseDeferred: CompletableDeferred<String?>? = null

    init {
        refreshSnapshots()
        // A finished run may have added or pruned snapshots; the list follows the status.
        scope.launch {
            engine.status.collect { state ->
                if (!state.running && state.outcome != null) refreshSnapshots()
            }
        }
    }

    fun syncNow() {
        scope.launch { engine.syncNow() }
    }

    /**
     * Runs a sync pass and suspends until it settles — synced, conflicted, failed or
     * canceled — or parks waiting for a person: a pending plan, conflict list,
     * passphrase or SFTP sign-in means only the device can answer, so the caller gets
     * control back while the engine keeps waiting for the answer. The run itself is
     * never cancelled by this wait; a caller that walks away leaves it parked exactly
     * like a dismissed dialog does.
     */
    suspend fun syncNowAwait() {
        val run = scope.async { engine.syncNow() }
        val parked = CompletableDeferred<Unit>()
        val watcher = scope.launch {
            combine(
                status,
                plan,
                conflicts,
                passphraseRequest,
                authWaitingForPerson(),
            ) { state, plan, conflicts, passphrase, authWaiting ->
                state.running &&
                    (plan != null || conflicts != null || passphrase != null || authWaiting)
            }.first { it }
            parked.complete(Unit)
        }
        try {
            select<Unit> {
                run.onAwait { }
                parked.onAwait { }
            }
        } finally {
            watcher.cancel()
        }
    }

    /**
     * Whether the live SFTP sign-in is at a step only the person can answer. The request
     * itself spans the whole attempt — connecting and signing in resolve on their own —
     * so the step, not the request's presence, decides whether the run is parked.
     */
    private fun authWaitingForPerson() = channelFlow {
        val out = this
        var inner: Job? = null
        authRequest.collect { request ->
            // Join before answering so a stale "waiting" emission cannot land after
            // the request is already gone.
            inner?.cancel()
            inner?.join()
            inner = null
            if (request == null) {
                out.send(false)
            } else {
                inner = launch {
                    request.flow.state.collect { state ->
                        out.send(state.step in PERSON_WAITING_STEPS)
                    }
                }
            }
        }
    }

    /**
     * The app returned to the foreground: the engine decides whether the automatic check's
     * conditions hold. Nothing is scheduled for the background. Repair mode skips it: the
     * configuration being repaired is not one to upload, and the next return after the
     * session checks again.
     */
    fun onForegrounded() {
        if (RepairMode.requested) return
        scope.launch { engine.autoSync() }
    }

    fun restoreRemote() {
        scope.launch { engine.restoreRemote() }
    }

    fun confirmPlan() = engine.confirmPlan()
    fun dismissPlan() = engine.dismissPlan()
    fun resolveConflicts(choices: Map<String, SyncConflictChoice>) {
        engine.resolveConflicts(choices)
    }

    fun dismissConflicts() {
        engine.dismissConflicts()
    }

    fun refreshSnapshots() {
        scope.launch {
            snapshots.value = withContext(Dispatchers.IO) {
                snapshotStore.list().map { it.toUi() }
            }
        }
    }

    private fun SyncSnapshotStore.Snapshot.toUi() = SyncSnapshot(
        id = id,
        at = at,
        origin = if (origin == SyncSnapshotStore.Origin.Local) {
            SyncSnapshotOrigin.Local
        } else {
            SyncSnapshotOrigin.Remote
        },
        sections = sections,
    )

    /**
     * Restores a pre-overwrite backup to this device — never uploads it. Sealed keys inside
     * the snapshot need the sync passphrase; the passphrase is asked before anything changes.
     */
    fun restoreSnapshot(id: String) {
        scope.launch { engine.restoreSnapshot(id) }
    }

    /** The dialog's answer to a [SyncPassphraseRequest]; null or blank cancels the run. */
    fun answerPassphrase(passphrase: String) {
        passphraseDeferred?.complete(passphrase.ifBlank { null })
    }

    fun cancelPassphrase() {
        passphraseDeferred?.complete(null)
    }

    /** Closing the SFTP dialog also ends an unfinished connection. */
    fun clearAuthRequest() {
        val request = authRequest.value ?: return
        request.flow.cancel()
        authRequest.compareAndSet(request, null)
    }

    /**
     * Verifies the current shared passphrase against the remote keys, if present.
     * Returns null on success, or the failure for the settings page to show.
     */
    suspend fun setSyncPassphrase(passphrase: String): SyncFailure? = engine.setSyncPassphrase(passphrase)

    /** Re-seals the existing remote keys. Returns null on success. */
    suspend fun changeSyncPassphrase(oldPassphrase: String, newPassphrase: String): SyncFailure? =
        engine.changeSyncPassphrase(oldPassphrase, newPassphrase)

    /** Turns key sync off; already-synced remote keys stay where they are. */
    fun removeSyncPassphrase() = engine.removeSyncPassphrase()

    fun setWorkersToken(token: String) = secrets.write(SyncSecrets.WORKERS_TOKEN, token)
    fun clearWorkersToken() = secrets.write(SyncSecrets.WORKERS_TOKEN, null)
    fun setWebdavPassword(password: String) = secrets.write(SyncSecrets.WEB_DAV_PASSWORD, password)
    fun clearWebdavPassword() = secrets.write(SyncSecrets.WEB_DAV_PASSWORD, null)

    private suspend fun requestPassphrase(purpose: SyncPassphrasePurpose): String? {
        val deferred = CompletableDeferred<String?>()
        passphraseDeferred = deferred
        passphraseRequest.value = SyncPassphraseRequest(purpose)
        return try {
            deferred.await()
        } finally {
            passphraseDeferred = null
            passphraseRequest.value = null
        }
    }

    private suspend fun exportKeyMaterials(): List<SyncKeyMaterial> {
        val snapshot = keyStore.withWriteLock {
            // An unreadable key store reads as no keys; exporting that would sync a deletion.
            check(!keyStore.storedKeysUnreadable.value) { "the stored key list is unreadable" }
            keyStore.keys.value
        }
        return snapshot
            .mapNotNull { key -> keyStore.exportMaterial(key.id)?.let { SyncKeyMaterial(key, it) } }
    }

    private suspend fun openStore(config: SyncConfiguration): SyncFileStore =
        guardedStore(config, { openSftpStore(it) }, SshConnectException.Kind.HostKeyRefused.toSyncFailure())

    /**
     * The automatic run's opener: the HTTP transports are identical, but SFTP must never ask —
     * a configuration that would need a prompt ends as [SyncFailure.NeedsInput], and a refused
     * host key means the same because every answer is declined.
     */
    private suspend fun openAutoStore(config: SyncConfiguration): SyncFileStore =
        guardedStore(config, { openAutoSftpStore(it) }, SyncFailure.NeedsInput)

    private suspend fun guardedStore(
        config: SyncConfiguration,
        openSftp: suspend (SyncConfiguration) -> SyncFileStore,
        hostKeyRefused: SyncFailure,
    ): SyncFileStore = try {
        when (config.method) {
            SyncMethod.WebDav -> WebDavStore(
                baseUrl = config.address,
                username = config.username,
                password = secrets.read(SyncSecrets.WEB_DAV_PASSWORD),
            )
            SyncMethod.Workers -> WorkersStore(
                baseUrl = config.address,
                token = secrets.read(SyncSecrets.WORKERS_TOKEN)
                    ?: throw SyncException(SyncFailure.Auth, "no Workers token is saved"),
            )
            SyncMethod.Sftp -> openSftp(config)
        }
    } catch (e: SyncException) {
        throw e
    } catch (e: SshConnectException) {
        val failure = if (e.kind == SshConnectException.Kind.HostKeyRefused) {
            hostKeyRefused
        } else {
            e.kind.toSyncFailure()
        }
        throw SyncException(failure, e.message ?: "the sync connection failed", e)
    } catch (e: SyncSecretUnreadable) {
        throw SyncException(SyncFailure.SecretUnreadable, "a saved sync secret cannot be read", e)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        throw SyncException(SyncFailure.Local, e.message ?: "the sync destination failed", e)
    }

    /**
     * Connects over SSH with the same dialog flow host connections use, then wraps the session's
     * SFTP channel in a [SyncFileStore] rooted at the configured directory.
     */
    private suspend fun openSftpStore(config: SyncConfiguration): SyncFileStore {
        val host = syncHost(config)
        val key = keyStore.find(config.authentication.keyId)
        val session = authenticate(host, key)
        return openSyncSftpStore(session, config.directory)
    }

    /**
     * Connects for an automatic run without the sign-in dialog: configurations that would need
     * a prompt are refused up front, and [AutoSyncCallbacks] declines whatever the server still
     * asks, so the attempt fails instead of waiting for a person.
     */
    private suspend fun openAutoSftpStore(config: SyncConfiguration): SyncFileStore {
        val key = keyStore.find(config.authentication.keyId)
        if (AutoSync.sftpNeedsInput(config, key)) {
            throw SyncException(SyncFailure.NeedsInput, "the sync needs a person to answer a prompt")
        }
        val host = syncHost(config)
        val session = connectSsh(
            host, AutoSyncCallbacks(keyStore, config.authentication.keyId), AUTO_HANDSHAKE_TIMEOUT_MS,
        )
        return openSyncSftpStore(session, config.directory)
    }

    private suspend fun authenticate(host: SshHost, key: SshKey?): SshClientSession {
        val deferred = CompletableDeferred<SshClientSession>()
        val flow = SshConnectFlow(
            host = host,
            keyStore = keyStore,
            scope = scope,
            onTrustHostKey = { presented -> trustSyncHostKey(presented) },
            onConnected = { session, _, _ ->
                // A retry after the run already failed would orphan this connection.
                if (!deferred.complete(session)) scope.launch { session.disconnect() }
            },
            currentHost = { currentSyncHost() ?: host },
            connect = { target, callbacks -> connectSsh(target, callbacks, 0L) },
        )
        val request = SyncAuthRequest(host, key, flow)
        authRequest.value = request
        val watcher = scope.launch {
            flow.state.collect { state ->
                when (state.step) {
                    AuthStep.Failed -> deferred.completeExceptionally(
                        SyncException(state.failure?.toSyncFailure() ?: SyncFailure.Auth, "ssh sign-in failed"),
                    )
                    AuthStep.Canceled ->
                        deferred.completeExceptionally(CancellationException("ssh sign-in ended"))
                    else -> Unit
                }
            }
        }
        try {
            return deferred.await()
        } catch (e: CancellationException) {
            flow.cancel()
            deferred.cancel()
            // Cancellation may have interrupted await after the connection was handed off.
            if (!deferred.isCancelled) withContext(NonCancellable) { deferred.await().disconnect() }
            throw e
        } finally {
            watcher.cancel()
            authRequest.compareAndSet(request, null)
        }
    }

    private fun currentSyncHost(): SshHost? =
        settings.configuration.value?.takeIf { it.method == SyncMethod.Sftp }?.let { syncHost(it) }

    private fun trustSyncHostKey(presented: HostKey) {
        settings.configuration.value
            ?.takeIf { it.method == SyncMethod.Sftp }
            ?.let { settings.save(it.copy(hostKey = presented)) }
    }

    private fun syncHost(config: SyncConfiguration) = SshHost(
        id = SYNC_HOST_ID,
        name = config.address,
        address = config.address,
        username = config.username,
        port = config.port,
        authentication = config.authentication,
        hostKey = config.hostKey,
    )

    private companion object {
        const val SYNC_HOST_ID = "sync"
        const val AUTO_HANDSHAKE_TIMEOUT_MS = 15_000L

        /** The sign-in steps a sync run cannot pass without the person on the device. */
        val PERSON_WAITING_STEPS = setOf(
            AuthStep.HostKeyNew,
            AuthStep.HostKeyChanged,
            AuthStep.Password,
            AuthStep.Passphrase,
            AuthStep.Questions,
        )
    }
}

internal fun SshConnectException.Kind.toSyncFailure(): SyncFailure = when (this) {
    SshConnectException.Kind.Connect -> SyncFailure.Network
    SshConnectException.Kind.HostKeyRefused, SshConnectException.Kind.AuthFailed -> SyncFailure.Auth
    SshConnectException.Kind.Session -> SyncFailure.Remote
    SshConnectException.Kind.PermissionDenied -> SyncFailure.WriteDenied
}

/**
 * The answers an automatic SFTP sync gives the connector: every prompt is declined, so the
 * attempt fails rather than waits. A stored key without a passphrase still signs.
 */
private class AutoSyncCallbacks(
    private val keyStore: SshKeyStore,
    private val keyId: String?,
) : SshConnectCallbacks {
    override suspend fun confirmHostKey(presented: HostKey, known: HostKey?) = false

    override suspend fun password(): String? = null

    // Automatic sync cannot prompt for a passphrase, so only an already-unlocked key signs.
    override suspend fun publicKeys(): List<SshKey> {
        val id = keyId ?: return emptyList()
        return listOfNotNull(keyStore.find(id))
    }

    override suspend fun identity(key: SshKey): SshIdentity? {
        return (keyStore.identity(key.id, null) as? IdentityResult.Ready)?.identity
    }

    override suspend fun questions(questions: HostQuestions): List<String>? = null
}
