package dev.zerotermux.sync.data

import dev.zerotermux.sync.AutoSync
import dev.zerotermux.sync.SyncAppConfig
import dev.zerotermux.sync.SyncConfiguration
import dev.zerotermux.sync.SyncDirection
import dev.zerotermux.sync.SyncFailure
import dev.zerotermux.sync.SyncKeyMaterial
import dev.zerotermux.sync.SyncOutcome
import dev.zerotermux.sync.SyncPassphrasePurpose
import dev.zerotermux.sync.SyncPlan
import dev.zerotermux.sync.SyncSection
import dev.zerotermux.sync.SyncStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext

/**
 * One sync run at a time: collect the local configuration and keys, compare with the remote's
 * `config.json`, confirm the plan when it overwrites anything, then upload or restore.
 *
 * Conflict rule: whichever side changed since the last exchange wins, measured by the
 * `modifiedAt` each file carries — local edits stamp "now", a clean device reuses the timestamp
 * it last exchanged, and a device that never synced counts as oldest so the remote wins the
 * first comparison. Before anything is overwritten the plan lists the differing sections.
 *
 * SSH private keys only move when [LocalSyncSettings.keySyncEnabled] is on, and only inside the
 * passphrase-sealed `keys.ztenc`; an empty local key set never overwrites a remote keys file
 * (a fresh device must not wipe keys it never had), except to propagate a deliberate delete-all
 * after keys were previously synced.
 *
 * [autoSync] is the settings toggle's run: [AutoSync.due] gates it, it only uploads
 * `config.json` (keys always stay manual), a newer remote is reported instead of downloaded,
 * and anything that would need a person ends as [SyncFailure.NeedsInput] without a dialog.
 * [openAutoStore] is its destination opener — unlike [openStore] it must never ask anything.
 */
internal class SyncEngine(
    private val settings: LocalSyncSettings,
    private val exportConfig: () -> SyncAppConfig,
    private val importConfig: suspend (SyncAppConfig) -> Unit,
    private val exportKeys: suspend () -> List<SyncKeyMaterial>,
    private val importKeys: suspend (List<SyncKeyMaterial>) -> Unit,
    private val requestPassphrase: suspend (SyncPassphrasePurpose) -> String?,
    private val openStore: suspend (SyncConfiguration) -> SyncFileStore,
    private val openAutoStore: suspend (SyncConfiguration) -> SyncFileStore,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val _status = MutableStateFlow(initialStatus())
    val status = _status.asStateFlow()

    private val _plan = MutableStateFlow<SyncPlan?>(null)
    val plan = _plan.asStateFlow()

    private var confirmation: CompletableDeferred<Boolean>? = null

    /** Automatic direction: upload when local is newer, restore when remote is, confirm first. */
    suspend fun syncNow() = run(null)

    /** Explicit restore: the remote always wins, after the same confirmation. */
    suspend fun restoreRemote() = run(SyncDirection.Restore)

    /** The person confirmed the pending [SyncPlan]; the run continues. */
    fun confirmPlan() {
        confirmation?.complete(true)
    }

    /** The person dismissed the pending [SyncPlan]; the run ends as canceled. */
    fun dismissPlan() {
        confirmation?.complete(false)
    }

    /**
     * The automatic run, invoked only when the app returns to the foreground. [AutoSync.due]
     * applies the toggle, the 24-hour gate and the local-change check before anything runs;
     * a run that fails any of them returns silently and leaves the status untouched.
     */
    suspend fun autoSync() {
        withContext(Dispatchers.IO) {
            // A manual run may still be in flight — with its confirmation dialog waiting —
            // when the app returns; two runs must never overlap.
            if (_status.value.running) return@withContext
            val config = settings.configuration.value ?: return@withContext
            if (!settings.autoSyncEnabled.value) return@withContext
            val localConfig = exportConfig()
            val configFp = SyncFileCodec.configFingerprint(localConfig)
            val applied = settings.appliedSync()
            val changed = applied == null || applied.configFingerprint != configFp
            if (!AutoSync.due(
                    enabled = settings.autoSyncEnabled.value,
                    configured = true,
                    returnedToForeground = true,
                    now = now(),
                    lastSuccessAt = settings.lastSuccessAt,
                    configChanged = changed,
                )
            ) {
                return@withContext
            }
            _status.value = SyncStatus(running = true)
            try {
                autoExecute(config, localConfig, configFp, applied)
            } catch (e: CancellationException) {
                finish(SyncOutcome.Canceled)
                throw e
            } catch (e: SyncException) {
                finish(SyncOutcome.Failed(e.failure))
            } catch (e: Exception) {
                finish(SyncOutcome.Failed(SyncFailure.Local))
            }
        }
    }

    private suspend fun autoExecute(
        config: SyncConfiguration,
        localConfig: SyncAppConfig,
        configFp: String,
        applied: LocalSyncSettings.AppliedSync?,
    ) {
        val store = openAutoStore(config)
        try {
            val remote = store.read(SyncObject.Config)?.let { SyncFileCodec.decodeConfig(it) }
            // The same timestamp rule as a manual run, restricted to the config fingerprint:
            // edits count as now, a clean device reuses the last exchanged value, and a device
            // that never synced counts as oldest so any remote content wins.
            val localModifiedAt = when {
                remote == null -> now()
                applied == null -> 0L
                applied.configFingerprint != configFp -> now()
                else -> applied.modifiedAt
            }
            if (AutoSync.action(localModifiedAt, remote?.modifiedAt) == AutoSync.Action.RemoteNewer) {
                finish(SyncOutcome.RemoteNewer)
                return
            }
            store.makeDirectories()
            store.write(SyncObject.Config, SyncFileCodec.encodeConfig(localConfig, localModifiedAt))
            // Keys bookkeeping carries over untouched: automatic runs never read or write keys.
            settings.markApplied(configFp, applied?.keysFingerprint, localModifiedAt)
            finish(SyncOutcome.Synced)
        } finally {
            store.close()
        }
    }

    private suspend fun run(requested: SyncDirection?) {
        val config = settings.configuration.value ?: return
        _status.value = SyncStatus(running = true)
        try {
            withContext(Dispatchers.IO) { execute(config, requested) }
        } catch (e: CancellationException) {
            finish(SyncOutcome.Canceled)
            throw e
        } catch (e: SyncException) {
            finish(SyncOutcome.Failed(e.failure))
        } catch (e: Exception) {
            finish(SyncOutcome.Failed(SyncFailure.Local))
        }
    }

    private suspend fun execute(config: SyncConfiguration, requested: SyncDirection?) {
        val store = openStore(config)
        try {
            val localConfig = exportConfig()
            val keysEnabled = settings.keySyncEnabled.value
            val localKeys = if (keysEnabled) exportKeys() else emptyList()
            val configFp = SyncFileCodec.configFingerprint(localConfig)
            val keysFp = if (keysEnabled) SyncFileCodec.keysFingerprint(localKeys) else null
            val applied = settings.appliedSync()
            val localDirty = applied == null ||
                applied.configFingerprint != configFp ||
                (keysEnabled && applied.keysFingerprint != keysFp)

            val remoteBytes = store.read(SyncObject.Config)
            val remote = remoteBytes?.let { SyncFileCodec.decodeConfig(it) }
            val remoteKeysStat = if (keysEnabled) store.stat(SyncObject.Keys) else null

            // What this device's content claims as its timestamp: the last exchanged value while
            // clean, now once edited, and 0 before the first sync so the remote always wins then.
            val localModifiedAt = when {
                remote == null -> now()
                applied == null -> 0L
                localDirty -> now()
                else -> applied.modifiedAt
            }
            val remoteModifiedAt = remote?.modifiedAt
            val remoteChanged = remote != null && applied?.modifiedAt != remoteModifiedAt

            if (remote != null &&
                !localDirty &&
                !remoteChanged &&
                SyncFileCodec.configFingerprint(remote.config) == configFp
            ) {
                finish(SyncOutcome.UpToDate)
                return
            }

            val direction = when {
                requested == SyncDirection.Restore -> SyncDirection.Restore
                remote == null -> SyncDirection.Upload
                localModifiedAt >= (remoteModifiedAt ?: 0L) -> SyncDirection.Upload
                else -> SyncDirection.Restore
            }
            // An explicit restore against an empty destination is a failure, not an upload:
            // the person asked for the remote's content and there is none.
            if (direction == SyncDirection.Restore && remote == null) {
                finish(SyncOutcome.Failed(SyncFailure.Missing))
                return
            }

            // An empty local key set is never uploaded over an existing remote keys file: a
            // device that never held keys must not wipe them for the others. The one exception
            // is propagating a deliberate delete-all after keys were previously synced.
            val emptyKeysFp = SyncFileCodec.keysFingerprint(emptyList())
            val previouslyHadKeys = applied?.keysFingerprint?.let { it != emptyKeysFp } == true
            val writeKeys = keysEnabled && (
                localKeys.isNotEmpty() || (previouslyHadKeys && remoteKeysStat != null)
                )
            val keysInvolved = when (direction) {
                SyncDirection.Upload -> writeKeys
                SyncDirection.Restore -> remoteKeysStat != null
            }

            val sections = SyncFileCodec.differingSections(localConfig, remote?.config ?: SyncAppConfig())
                .toMutableSet()
            if (keysInvolved) sections += SyncSection.Keys

            if (remote != null && sections.isNotEmpty()) {
                val plan = SyncPlan(
                    direction = direction,
                    sections = sections.toList(),
                    keysCount = if (direction == SyncDirection.Upload && writeKeys) localKeys.size else 0,
                    remoteHasKeys = remoteKeysStat != null,
                    localModifiedAt = localModifiedAt,
                    remoteModifiedAt = remoteModifiedAt,
                    localNewer = direction == SyncDirection.Restore &&
                        localModifiedAt > (remoteModifiedAt ?: 0L),
                )
                if (!awaitConfirmation(plan)) {
                    finish(SyncOutcome.Canceled)
                    return
                }
            }

            when (direction) {
                SyncDirection.Upload -> upload(
                    store, localConfig, localModifiedAt, configFp, keysFp, localKeys, writeKeys,
                )
                SyncDirection.Restore -> restore(store, remote!!, remoteKeysStat, keysFp)
            }
        } finally {
            store.close()
        }
    }

    private suspend fun upload(
        store: SyncFileStore,
        config: SyncAppConfig,
        modifiedAt: Long,
        configFp: String,
        keysFp: String?,
        keys: List<SyncKeyMaterial>,
        writeKeys: Boolean,
    ) {
        // The passphrase is asked before anything is written so a declined prompt leaves the
        // remote untouched instead of half-uploaded.
        val passphrase = if (writeKeys) {
            requestPassphrase(SyncPassphrasePurpose.EncryptKeys)
                ?: throw CancellationException("the sync passphrase was declined")
        } else {
            null
        }
        store.makeDirectories()
        store.write(SyncObject.Config, SyncFileCodec.encodeConfig(config, modifiedAt))
        if (writeKeys) {
            store.write(
                SyncObject.Keys,
                SyncCipher.seal(SyncFileCodec.encodeKeys(keys), passphrase!!, modifiedAt),
            )
        }
        settings.markApplied(configFp, keysFp, modifiedAt)
        finish(SyncOutcome.Synced)
    }

    private suspend fun restore(
        store: SyncFileStore,
        remote: SyncFileCodec.RemoteConfig,
        remoteKeysStat: SyncFileStat?,
        keysFp: String?,
    ) {
        // Keys decrypt before anything local changes: a wrong passphrase must fail the run while
        // the device is still untouched.
        var syncedKeys: List<SyncKeyMaterial>? = null
        var syncedKeysFp: String? = null
        if (settings.keySyncEnabled.value && remoteKeysStat != null) {
            val passphrase = requestPassphrase(SyncPassphrasePurpose.DecryptKeys)
                ?: throw CancellationException("the sync passphrase was declined")
            val envelope = store.read(SyncObject.Keys)
                ?: throw SyncException(SyncFailure.Missing, "the keys file is gone")
            val plain = SyncCipher.open(envelope, passphrase)
            syncedKeys = SyncFileCodec.decodeKeys(plain)
            syncedKeysFp = SyncFileCodec.keysFingerprint(syncedKeys)
        }
        importConfig(remote.config)
        if (syncedKeys != null) importKeys(syncedKeys)
        settings.markApplied(
            SyncFileCodec.configFingerprint(remote.config),
            syncedKeysFp ?: keysFp,
            remote.modifiedAt,
        )
        finish(SyncOutcome.Restored)
    }

    private suspend fun awaitConfirmation(plan: SyncPlan): Boolean {
        _plan.value = plan
        val deferred = CompletableDeferred<Boolean>()
        confirmation = deferred
        try {
            return deferred.await()
        } finally {
            confirmation = null
            _plan.value = null
        }
    }

    private fun finish(outcome: SyncOutcome) {
        _status.value = SyncStatus(outcome = outcome, at = now())
        settings.recordSync(now(), outcome)
    }

    private fun initialStatus(): SyncStatus {
        val at = settings.lastSyncAt.takeIf { it > 0 } ?: return SyncStatus()
        val outcome = when (val name = settings.lastOutcome) {
            "synced" -> SyncOutcome.Synced
            "restored" -> SyncOutcome.Restored
            "up_to_date" -> SyncOutcome.UpToDate
            "canceled" -> SyncOutcome.Canceled
            "remote_newer" -> SyncOutcome.RemoteNewer
            else -> name?.removePrefix("failed:")
                ?.let { runCatching { SyncFailure.valueOf(it) }.getOrNull() }
                ?.let { SyncOutcome.Failed(it) }
        }
        return SyncStatus(outcome = outcome, at = at)
    }
}
