package dev.zerotermux.sync.data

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
import dev.zerotermux.ssh.data.SshFileStore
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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The sync feature's entry point for the app layer: owns the [SyncEngine], the passphrase
 * prompt (cached in memory only — it is never persisted) and, for SFTP, the sign-in dialog
 * request shaped like the SSH connect flow's.
 */
internal class SyncService(
    private val settings: LocalSyncSettings,
    private val secrets: SyncSecrets,
    private val keyStore: SshKeyStore,
    private val scope: CoroutineScope,
    private val exportConfig: () -> SyncAppConfig,
    private val importConfig: suspend (SyncAppConfig) -> Unit,
    private val baselineStore: SyncBaselineStore,
    private val snapshotStore: SyncSnapshotStore,
) {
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
    )

    val status: StateFlow<SyncStatus> = engine.status
    val plan: StateFlow<SyncPlan?> = engine.plan
    val conflicts: StateFlow<SyncConflictRequest?> = engine.conflicts
    val passphraseRequest = MutableStateFlow<SyncPassphraseRequest?>(null)
    val authRequest = MutableStateFlow<SyncAuthRequest?>(null)

    /** The pre-overwrite backups the settings page lists, newest first. */
    val snapshots = MutableStateFlow<List<SyncSnapshot>>(emptyList())

    /**
     * Example conflict and snapshot rows for the debug tools' mock-data switch: they render the
     * same dialogs and list as a real run but never touch stores or the network.
     */
    val exampleConflicts = MutableStateFlow<SyncConflictRequest?>(null)
    val exampleSnapshots = MutableStateFlow<List<SyncSnapshot>>(emptyList())

    private var passphraseDeferred: CompletableDeferred<String?>? = null
    private var cachedPassphrase: String? = null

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
     * The app returned to the foreground: the engine decides whether the automatic check's
     * conditions hold. Nothing is scheduled for the background.
     */
    fun onForegrounded() {
        scope.launch { engine.autoSync() }
    }

    fun restoreRemote() {
        scope.launch { engine.restoreRemote() }
    }

    fun confirmPlan() = engine.confirmPlan()
    fun dismissPlan() = engine.dismissPlan()
    // The example dialog stands in for a paused run, so answering it either way only closes it.
    fun resolveConflicts(choices: Map<String, SyncConflictChoice>) {
        exampleConflicts.value = null
        engine.resolveConflicts(choices)
    }

    fun dismissConflicts() {
        exampleConflicts.value = null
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
     * The debug tools' mock-data switch: example conflicts and snapshots render the same
     * dialogs and list as real ones. Choosing in an example dialog only dismisses it.
     */
    fun setExamples(show: Boolean) {
        exampleConflicts.value = if (show) SyncExamples.conflictRequest() else null
        exampleSnapshots.value = if (show) SyncExamples.snapshots() else emptyList()
    }

    /**
     * Restores a pre-overwrite backup to this device — never uploads it. Sealed keys inside
     * the snapshot need the sync passphrase; the passphrase is asked before anything changes.
     */
    fun restoreSnapshot(id: String) {
        scope.launch {
            val entry = withContext(Dispatchers.IO) { snapshotStore.read(id) } ?: return@launch
            val keys = entry.keysEnvelope?.let { envelope ->
                val passphrase = requestPassphrase(SyncPassphrasePurpose.DecryptKeys)
                    ?: return@launch
                SyncFileCodec.decodeKeys(SyncCipher.open(envelope, passphrase))
            }
            entry.config?.let { importConfig(it) }
            if (keys != null) {
                keyStore.replaceSyncedKeys(keys.map { it.key to it.material })
            }
        }
    }

    /** The dialog's answer to a [SyncPassphraseRequest]; null or blank cancels the run. */
    fun answerPassphrase(passphrase: String) {
        passphraseDeferred?.complete(passphrase.ifBlank { null })
    }

    fun cancelPassphrase() {
        passphraseDeferred?.complete(null)
    }

    /** The SFTP dialog finished; drops the request so the page stops rendering it. */
    fun clearAuthRequest() {
        authRequest.value = null
    }

    /**
     * Verifies [passphrase] by sealing and opening a probe, then turns key sync on and keeps the
     * passphrase in memory for the rest of the process so the next run does not ask again.
     */
    suspend fun setSyncPassphrase(passphrase: String): Boolean {
        if (passphrase.isEmpty()) return false
        val probe = "zerotermux-sync-passphrase-probe".toByteArray()
        val ok = runCatching {
            SyncCipher.open(SyncCipher.seal(probe, passphrase, 0L), passphrase).contentEquals(probe)
        }.getOrDefault(false)
        if (!ok) return false
        settings.setKeySyncEnabled(true)
        cachedPassphrase = passphrase
        return true
    }

    /** Turns key sync off; already-synced remote keys stay where they are. */
    fun removeSyncPassphrase() {
        settings.setKeySyncEnabled(false)
        cachedPassphrase = null
    }

    fun setWorkersToken(token: String) = secrets.write(SyncSecrets.WORKERS_TOKEN, token)
    fun clearWorkersToken() = secrets.write(SyncSecrets.WORKERS_TOKEN, null)
    fun setWebdavPassword(password: String) = secrets.write(SyncSecrets.WEB_DAV_PASSWORD, password)
    fun clearWebdavPassword() = secrets.write(SyncSecrets.WEB_DAV_PASSWORD, null)

    private suspend fun requestPassphrase(purpose: SyncPassphrasePurpose): String? {
        cachedPassphrase?.let { return it }
        val deferred = CompletableDeferred<String?>()
        passphraseDeferred = deferred
        passphraseRequest.value = SyncPassphraseRequest(purpose)
        return try {
            deferred.await().also {
                if (it != null) cachedPassphrase = it
            }
        } finally {
            passphraseDeferred = null
            passphraseRequest.value = null
        }
    }

    private suspend fun exportKeyMaterials(): List<SyncKeyMaterial> =
        keyStore.keys.value
            .filter { !it.type.securityKey }
            .mapNotNull { key -> keyStore.exportMaterial(key.id)?.let { SyncKeyMaterial(key, it) } }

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
        val files = session.openSftp()
        val base = resolveBaseDirectory(files, config.directory)
        return SftpSyncStore(files, base, onClose = { session.disconnect() })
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
        val session = SshConnector().connect(host, AutoSyncCallbacks(keyStore, config.authentication.keyId))
        val files = session.openSftp()
        val base = resolveBaseDirectory(files, config.directory)
        return SftpSyncStore(files, base, onClose = { session.disconnect() })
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
        )
        val request = SyncAuthRequest(host, key, flow)
        authRequest.value = request
        val watcher = scope.launch {
            flow.state.collect { state ->
                when (state.step) {
                    AuthStep.Failed -> deferred.completeExceptionally(
                        SyncException(state.failure?.toSyncFailure() ?: SyncFailure.Auth, "ssh sign-in failed"),
                    )
                    AuthStep.Canceled, AuthStep.TimedOut ->
                        deferred.completeExceptionally(CancellationException("ssh sign-in ended"))
                    else -> Unit
                }
            }
        }
        try {
            return deferred.await()
        } finally {
            watcher.cancel()
            if (authRequest.value === request) authRequest.value = null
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

    private suspend fun resolveBaseDirectory(files: SshFileStore, directory: String): String {
        val trimmed = directory.trim().trimEnd('/')
        if (trimmed.isNotEmpty()) {
            if (trimmed.startsWith('/')) return trimmed
            val home = runCatching { files.realpath(".") }.getOrDefault("/")
            return "$home/$trimmed"
        }
        return runCatching { files.realpath(".") }.getOrDefault("/")
    }

    private fun SshConnectException.Kind.toSyncFailure(): SyncFailure = when (this) {
        SshConnectException.Kind.Connect -> SyncFailure.Network
        SshConnectException.Kind.HostKeyRefused, SshConnectException.Kind.AuthFailed -> SyncFailure.Auth
        SshConnectException.Kind.Session -> SyncFailure.Remote
    }

    private companion object {
        const val SYNC_HOST_ID = "sync"
    }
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
        return listOfNotNull(keyStore.find(id)).filter { !it.type.securityKey }
    }

    override suspend fun identity(key: SshKey): SshIdentity? {
        return (keyStore.identity(key.id, null) as? IdentityResult.Ready)?.identity
    }

    override suspend fun questions(questions: HostQuestions): List<String>? = null
}
