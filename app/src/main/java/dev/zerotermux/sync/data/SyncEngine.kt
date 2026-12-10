package dev.zerotermux.sync.data

import dev.zerotermux.ssh.SshConnectException
import dev.zerotermux.sync.AutoSync
import dev.zerotermux.sync.SyncAppConfig
import dev.zerotermux.sync.SyncConflictChoice
import dev.zerotermux.sync.SyncConflictRequest
import dev.zerotermux.sync.SyncConfiguration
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
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * One sync run at a time: collect the local configuration and keys, read the remote's two
 * objects, three-way merge both sides against the [SyncBaselineStore] content kept for this
 * target, confirm or resolve conflicts, then conditionally write and apply.
 *
 * Direction is no longer a timestamp comparison: each item — one host, profile, plugin, key,
 * or a whole settings section — is merged by which side changed since the baseline. A side
 * that did not change never loses the other's edit; an item both sides changed differently
 * becomes a [SyncConflictRequest] the person resolves per item before anything is written.
 * An absent remote file claims the baseline's content, so a missing object never reads as
 * "the remote deleted everything".
 *
 * Every write is conditional on the version token the earlier read returned; a remote that
 * moved in between is re-read and re-merged once, and a second rejection fails the run.
 * Before either side is overwritten its current content goes to [SyncSnapshotStore].
 *
 * SSH private keys only move when [LocalSyncSettings.keySyncEnabled] is on, and only inside
 * the passphrase-sealed `keys.ztenc`; an item both devices never exchanged stays absent.
 *
 * [autoSync] is the settings toggle's run: [AutoSync.due] gates it, it only uploads when the
 * remote still matches the baseline — a changed remote is reported as newer-or-conflicted
 * instead of downloaded — and anything that would need a person ends as
 * [SyncFailure.NeedsInput] without a dialog. [openAutoStore] is its destination opener —
 * unlike [openStore] it must never ask anything.
 */
internal class SyncEngine(
    private val settings: LocalSyncSettings,
    private val baselineStore: SyncBaselineStore,
    private val snapshotStore: SyncSnapshotStore,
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

    private val _conflicts = MutableStateFlow<SyncConflictRequest?>(null)
    val conflicts: StateFlow<SyncConflictRequest?> = _conflicts.asStateFlow()

    private val syncLock = Mutex()
    @Volatile private var confirmation: CompletableDeferred<Boolean>? = null
    @Volatile private var conflictAnswer: CompletableDeferred<Map<String, SyncConflictChoice>?>? = null
    @Volatile private var cachedPassphrase: String? = null

    private suspend fun runIfIdle(action: suspend () -> Unit) {
        if (!syncLock.tryLock()) return
        try {
            action()
        } finally {
            syncLock.unlock()
        }
    }

    fun removeSyncPassphrase() {
        settings.setKeySyncEnabled(false)
        cachedPassphrase = null
    }

    private fun rememberPassphrase(passphrase: String) {
        if (settings.keySyncEnabled.value) cachedPassphrase = passphrase
    }

    private suspend fun passphrase(purpose: SyncPassphrasePurpose): String =
        cachedPassphrase ?: requestPassphrase(purpose)
            ?: throw CancellationException("the sync passphrase was declined")

    private suspend fun openKeys(envelope: ByteArray, passphrase: String): ByteArray = try {
        withContext(Dispatchers.Default) { SyncCipher.open(envelope, passphrase) }
    } catch (e: SyncException) {
        if (e.failure == SyncFailure.Passphrase) cachedPassphrase = null
        throw e
    }

    suspend fun restoreSnapshot(id: String) = runIfIdle {
        val entry = withContext(Dispatchers.IO) { snapshotStore.read(id) } ?: return@runIfIdle
        val keys = try {
            entry.keysEnvelope?.let { envelope ->
                val passphrase = passphrase(SyncPassphrasePurpose.DecryptKeys)
                // A snapshot can still be sealed with a previous remote passphrase.
                SyncFileCodec.decodeKeys(openKeys(envelope, passphrase))
            }
        } catch (e: SyncException) {
            finish(SyncOutcome.Failed(e.failure))
            return@runIfIdle
        }
        entry.config?.let { importConfig(it) }
        keys?.let { importKeys(it) }
    }

    suspend fun setSyncPassphrase(passphrase: String): SyncFailure? = updatePassphrase(passphrase) {
        val config = settings.configuration.value ?: return@updatePassphrase
        val store = openStore(config)
        try {
            store.read(SyncObject.Keys)?.let { openKeys(it.data, passphrase) }
        } finally {
            store.close()
        }
    }

    suspend fun changeSyncPassphrase(oldPassphrase: String, newPassphrase: String): SyncFailure? =
        updatePassphrase(newPassphrase) {
            if (oldPassphrase.isBlank()) throw SyncException(SyncFailure.Passphrase, "empty old passphrase")
            val config = settings.configuration.value
                ?: throw SyncException(SyncFailure.Missing, "no sync destination")
            val store = openStore(config)
            try {
                val keys = store.read(SyncObject.Keys)
                    ?: throw SyncException(SyncFailure.Missing, "the remote holds no keys file")
                val sealed = withContext(Dispatchers.Default) {
                    val plain = SyncCipher.open(keys.data, oldPassphrase)
                    SyncCipher.seal(plain, newPassphrase, now())
                }
                store.write(SyncObject.Keys, sealed, expectFor(keys))
            } finally {
                store.close()
            }
        }

    private suspend fun updatePassphrase(
        passphrase: String,
        updateRemote: suspend () -> Unit,
    ): SyncFailure? = syncLock.withLock {
        if (passphrase.isBlank()) return@withLock SyncFailure.Passphrase
        try {
            withContext(Dispatchers.IO) { updateRemote() }
            settings.setKeySyncEnabled(true)
            rememberPassphrase(passphrase)
            null
        } catch (e: SyncException) {
            e.failure
        } catch (e: SshConnectException) {
            e.kind.toSyncFailure()
        }
    }

    /** Automatic direction: merge and exchange, confirm or resolve first. */
    suspend fun syncNow() = run(false)

    /** Explicit restore: the remote config wins wholesale, after the same confirmation. */
    suspend fun restoreRemote() = run(true)

    /** The person confirmed the pending [SyncPlan]; the run continues. */
    fun confirmPlan() {
        confirmation?.complete(true)
    }

    /** The person dismissed the pending [SyncPlan]; the run ends as canceled. */
    fun dismissPlan() {
        confirmation?.complete(false)
    }

    /** The person picked a side for every pending conflict; the run continues with them. */
    fun resolveConflicts(choices: Map<String, SyncConflictChoice>) {
        conflictAnswer?.complete(choices)
    }

    /** The person dismissed the pending conflicts; the run ends as canceled. */
    fun dismissConflicts() {
        conflictAnswer?.complete(null)
    }

    /**
     * The automatic run, invoked only when the app returns to the foreground. [AutoSync.due]
     * applies the toggle, the 24-hour gate and the local-change check before anything runs;
     * a run that fails any of them returns silently and leaves the status untouched.
     */
    suspend fun autoSync() = runIfIdle {
        withContext(Dispatchers.IO) {
            val config = settings.configuration.value ?: return@withContext
            if (!settings.autoSyncEnabled.value) return@withContext
            val localConfig = exportConfig()
            val baseline = baselineStore.read(config)
            val baseConfig = baseline?.config ?: SyncAppConfig()
            val changed = SyncFileCodec.configFingerprint(localConfig) !=
                SyncFileCodec.configFingerprint(baseConfig)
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
                autoExecute(config, localConfig, baseline)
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
        baseline: SyncBaselineStore.Baseline?,
    ) {
        val store = openAutoStore(config)
        try {
            val baseConfig = baseline?.config ?: SyncAppConfig()
            val remoteRead = store.read(SyncObject.Config)
            val remote = remoteRead?.let { SyncFileCodec.decodeConfig(it.data) }
            // An absent remote file claims the baseline's content, like the manual merge.
            val remoteConfig = remote?.config ?: baseConfig
            val remoteChanged = SyncFileCodec.configFingerprint(remoteConfig) !=
                SyncFileCodec.configFingerprint(baseConfig)
            val conflicts = remoteChanged &&
                SyncMerge.mergeConfig(baseline?.config, localConfig, remoteConfig).conflicts.isNotEmpty()
            when (AutoSync.action(localChanged = true, remoteChanged = remoteChanged, conflicts = conflicts)) {
                AutoSync.Action.UpToDate -> finish(SyncOutcome.UpToDate)
                AutoSync.Action.RemoteNewer -> finish(SyncOutcome.RemoteNewer)
                AutoSync.Action.Conflicts -> finish(SyncOutcome.Conflicts)
                AutoSync.Action.Upload -> {
                    store.makeDirectories()
                    store.write(
                        SyncObject.Config,
                        SyncFileCodec.encodeConfig(localConfig, now()),
                        expectFor(remoteRead),
                    )
                    // Keys bookkeeping carries over untouched: automatic runs never touch keys.
                    baselineStore.write(
                        config,
                        SyncBaselineStore.Baseline(
                            config = localConfig,
                            keyFingerprints = baseline?.keyFingerprints.orEmpty(),
                            savedAt = now(),
                            keyRestorePending = baseline?.keyRestorePending == true,
                        ),
                        now(),
                    )
                    finish(SyncOutcome.Synced)
                }
            }
        } finally {
            store.close()
        }
    }

    private suspend fun run(restore: Boolean) = runIfIdle {
        val config = settings.configuration.value ?: return@runIfIdle
        _status.value = SyncStatus(running = true)
        try {
            withContext(Dispatchers.IO) {
                // A conditional write rejected because the remote moved gets one fresh
                // read-compare-write cycle; a second rejection fails the run.
                var rejected = false
                while (true) {
                    try {
                        if (restore) restore(config) else merge(config)
                        return@withContext
                    } catch (e: SyncException) {
                        if (e.failure != SyncFailure.RemoteChanged || rejected) throw e
                        rejected = true
                    }
                }
            }
        } catch (e: CancellationException) {
            finish(SyncOutcome.Canceled)
            throw e
        } catch (e: SyncException) {
            finish(SyncOutcome.Failed(e.failure))
        } catch (e: Exception) {
            finish(SyncOutcome.Failed(SyncFailure.Local))
        }
    }

    /** Reads both sides, merges them against the baseline, writes and applies the result. */
    private suspend fun merge(config: SyncConfiguration) {
        val store = openStore(config)
        try {
            val localConfig = exportConfig()
            val keysEnabled = settings.keySyncEnabled.value
            val localKeys = if (keysEnabled) exportKeys() else emptyList()
            val localKeyFps = keyFingerprints(localKeys)
            val baseline = baselineStore.read(config)
            val baseKeyFps = baseline?.keyFingerprints.orEmpty()

            val configRead = store.read(SyncObject.Config)
            val remote = configRead?.let { SyncFileCodec.decodeConfig(it.data) }
            // An absent config file claims whatever the baseline last exchanged.
            val remoteConfig = remote?.config ?: baseline?.config ?: SyncAppConfig()

            val keysRead = if (keysEnabled) store.read(SyncObject.Keys) else null
            val verifiedPassphrase = keysRead?.let { passphrase(SyncPassphrasePurpose.DecryptKeys) }
            val remoteKeys = keysRead?.let { read ->
                val verified = checkNotNull(verifiedPassphrase)
                SyncFileCodec.decodeKeys(openKeys(read.data, verified)).also { rememberPassphrase(verified) }
            }
            // An absent keys file claims the baseline's key set; a present one is authoritative
            // even when it decodes to zero keys.
            val remoteKeyFps = remoteKeys?.let { keyFingerprints(it) }
                ?: if (keysRead == null) baseKeyFps else emptyMap()

            val configMerge = SyncMerge.mergeConfig(baseline?.config, localConfig, remoteConfig)
            val keyRestorePending = baseline?.keyRestorePending == true
            val keysMerge = if (keysEnabled && !keyRestorePending) {
                SyncMerge.mergeKeys(baseline?.keyFingerprints, localKeys, remoteKeys)
            } else {
                null
            }
            val allConflicts = configMerge.conflicts + (keysMerge?.conflicts ?: emptyList())
            val choices = if (allConflicts.isEmpty()) {
                null
            } else {
                val sections = SyncFileCodec.differingSections(localConfig, remoteConfig)
                    .toMutableSet()
                if (keysEnabled && localKeyFps != remoteKeyFps) sections += SyncSection.Keys
                awaitConflicts(
                    SyncConflictRequest(
                        conflicts = allConflicts,
                        sections = SyncSection.entries.filter { it in sections },
                    ),
                ) ?: run {
                    finish(SyncOutcome.Canceled)
                    return
                }
            }
            val sideFor = { key: String -> choices?.getValue(key) ?: SyncConflictChoice.Local }

            val mergedConfig = configMerge.config(sideFor)
            // A past restore left the local keys behind. Apply the remote set before treating
            // any local fingerprints as edits, including when the remote set is empty.
            val mergedKeyFps = if (keyRestorePending) {
                remoteKeys?.let { remoteKeyFps }
            } else {
                keysMerge?.fingerprints(sideFor)
            }
            val incoming = SyncFileCodec.differingSections(localConfig, mergedConfig)
            val outgoing = SyncFileCodec.differingSections(remoteConfig, mergedConfig)
            val keysIncoming = mergedKeyFps != null && mergedKeyFps != localKeyFps
            val keysOutgoing = !keyRestorePending && mergedKeyFps != null && mergedKeyFps != remoteKeyFps
            val restoreStillPending = keyRestorePending && remoteKeys == null

            if (incoming.isEmpty() && outgoing.isEmpty() && !keysIncoming && !keysOutgoing) {
                // Nothing to exchange; still refresh the baseline so a first sync that found
                // both sides identical stops counting as "never synced".
                baselineStore.write(
                    config,
                    SyncBaselineStore.Baseline(
                        config = mergedConfig,
                        keyFingerprints = mergedKeyFps ?: baseKeyFps,
                        savedAt = now(),
                        keyRestorePending = restoreStillPending,
                    ),
                    now(),
                )
                finish(SyncOutcome.UpToDate)
                return
            }

            if (choices == null) {
                val plan = SyncPlan(
                    incoming = incoming.toList(),
                    outgoing = outgoing.toList(),
                    keysIncoming = if (keysIncoming) mergedKeyFps!!.size else null,
                    keysOutgoing = if (keysOutgoing) mergedKeyFps!!.size else null,
                    remoteHasKeys = keysRead != null,
                    restore = false,
                )
                if (!awaitConfirmation(plan)) {
                    finish(SyncOutcome.Canceled)
                    return
                }
            }

            // The merged key materials are needed both for the remote write and for the local
            // import; fingerprints alone cannot carry secrets, so resolve them once here.
            val mergedKeys = when {
                keyRestorePending -> remoteKeys
                keysIncoming || keysOutgoing -> keysMerge!!.keys(sideFor)
                else -> null
            }
            // The passphrase seals what leaves this device — the remote keys file and the
            // local-keys snapshot — and is asked before anything is written, so a declined
            // prompt leaves both sides untouched.
            val snapshotKeysPlain = if (keysIncoming && localKeys.isNotEmpty()) {
                SyncFileCodec.encodeKeys(localKeys)
            } else {
                null
            }
            val passphrase = if (keysOutgoing || snapshotKeysPlain != null) {
                verifiedPassphrase ?: passphrase(SyncPassphrasePurpose.EncryptKeys).also(::rememberPassphrase)
            } else {
                null
            }
            val at = now()
            // An absent remote file claims the baseline, so the write decision compares the
            // merged content with that claim — equal means the file stays absent.
            val writeConfig = SyncFileCodec.configFingerprint(mergedConfig) !=
                SyncFileCodec.configFingerprint(remoteConfig)
            val writeKeys = keysOutgoing

            // Remote snapshot: only content actually there to lose, and only what this run
            // overwrites — the config object when it is rewritten, the sealed keys file when
            // it is.
            if ((writeConfig && remote != null) || (writeKeys && keysRead != null)) {
                val sections = outgoing.toMutableSet()
                if (writeKeys) sections += SyncSection.Keys
                snapshotStore.write(
                    SyncSnapshotStore.Origin.Remote,
                    at = at,
                    sections = sections,
                    config = remote?.config,
                    keysEnvelope = if (writeKeys) keysRead?.data else null,
                )
            }
            if (incoming.isNotEmpty() || keysIncoming) {
                val sections = incoming.toMutableSet()
                if (keysIncoming) sections += SyncSection.Keys
                snapshotStore.write(
                    SyncSnapshotStore.Origin.Local,
                    at = at,
                    sections = sections,
                    config = localConfig,
                    keysEnvelope = snapshotKeysPlain?.let { SyncCipher.seal(it, passphrase!!, at) },
                )
            }

            store.makeDirectories()
            if (writeConfig) {
                store.write(
                    SyncObject.Config,
                    SyncFileCodec.encodeConfig(mergedConfig, at),
                    expectFor(configRead),
                )
            }
            if (writeKeys) {
                store.write(
                    SyncObject.Keys,
                    SyncCipher.seal(SyncFileCodec.encodeKeys(mergedKeys!!), passphrase!!, at),
                    expectFor(keysRead),
                )
            }
            if (incoming.isNotEmpty()) importConfig(mergedConfig)
            if (keysIncoming) importKeys(mergedKeys!!)
            baselineStore.write(
                config,
                SyncBaselineStore.Baseline(
                    config = mergedConfig,
                    keyFingerprints = mergedKeyFps ?: baseKeyFps,
                    savedAt = at,
                    keyRestorePending = restoreStillPending,
                ),
                at,
            )
            finish(SyncOutcome.Synced)
        } finally {
            store.close()
        }
    }

    private fun keyFingerprints(keys: List<SyncKeyMaterial>): Map<String, String> =
        keys.associate { it.key.id to SyncFileCodec.keyFingerprint(it) }

    /** Explicit restore: the remote's config.json wins wholesale, keys only when present. */
    private suspend fun restore(config: SyncConfiguration) {
        val store = openStore(config)
        try {
            val localConfig = exportConfig()
            val keysEnabled = settings.keySyncEnabled.value
            val localKeys = if (keysEnabled) exportKeys() else emptyList()
            val baseline = baselineStore.read(config)

            val configRead = store.read(SyncObject.Config)
            val remote = configRead?.let { SyncFileCodec.decodeConfig(it.data) }
                ?: throw SyncException(SyncFailure.Missing, "the remote holds no sync data")
            val keysRead = if (keysEnabled) store.read(SyncObject.Keys) else null
            val passphrase = keysRead?.let { passphrase(SyncPassphrasePurpose.DecryptKeys) }
            val remoteKeys = try {
                keysRead?.let { read ->
                    val verified = checkNotNull(passphrase)
                    SyncFileCodec.decodeKeys(openKeys(read.data, verified)).also { rememberPassphrase(verified) }
                }
            } catch (e: SyncException) {
                if (e.failure != SyncFailure.Passphrase) throw e
                null
            }
            val keysSkipped = keysRead != null && remoteKeys == null

            val incoming = SyncFileCodec.differingSections(localConfig, remote.config)
                .toMutableSet()
            if (remoteKeys != null) incoming += SyncSection.Keys
            if (incoming.isNotEmpty()) {
                val plan = SyncPlan(
                    incoming = incoming.toList(),
                    outgoing = emptyList(),
                    keysIncoming = remoteKeys?.size,
                    keysOutgoing = null,
                    remoteHasKeys = keysRead != null,
                    restore = true,
                )
                if (!awaitConfirmation(plan)) {
                    finish(SyncOutcome.Canceled)
                    return
                }
            }

            val snapshotKeys = if (remoteKeys != null && localKeys.isNotEmpty()) {
                SyncFileCodec.encodeKeys(localKeys)
            } else {
                null
            }
            val at = now()
            if (incoming.isNotEmpty()) {
                snapshotStore.write(
                    SyncSnapshotStore.Origin.Local,
                    at = at,
                    sections = incoming,
                    config = localConfig,
                    keysEnvelope = snapshotKeys?.let { plain ->
                        SyncCipher.seal(plain, passphrase!!, at)
                    },
                )
            }
            // Record the incomplete restore before either local import can fail or be interrupted.
            if (keysRead != null) {
                baselineStore.write(
                    config,
                    SyncBaselineStore.Baseline(
                        config = baseline?.config ?: SyncAppConfig(),
                        keyFingerprints = baseline?.keyFingerprints.orEmpty(),
                        savedAt = at,
                        keyRestorePending = true,
                    ),
                    at,
                )
            }
            importConfig(remote.config)
            if (remoteKeys != null) importKeys(remoteKeys)
            baselineStore.write(
                config,
                SyncBaselineStore.Baseline(
                    config = remote.config,
                    keyFingerprints = remoteKeys?.let(::keyFingerprints)
                        ?: baseline?.keyFingerprints.orEmpty(),
                    savedAt = at,
                    keyRestorePending = remoteKeys == null &&
                        (keysSkipped || baseline?.keyRestorePending == true),
                ),
                at,
            )
            val outcome = if (keysSkipped) SyncOutcome.Failed(SyncFailure.Passphrase) else SyncOutcome.Restored
            finish(outcome, keysSkippedForPassphrase = keysSkipped)
        } finally {
            store.close()
        }
    }

    /** The conditional-write precondition matching what [read] saw: absent, or the same version. */
    private fun expectFor(read: SyncFileRead?): SyncExpectation =
        if (read == null) {
            SyncExpectation.Absent
        } else {
            SyncExpectation.Match(read.version)
        }

    private suspend fun awaitConfirmation(plan: SyncPlan): Boolean {
        val deferred = CompletableDeferred<Boolean>()
        confirmation = deferred
        _plan.value = plan
        try {
            return deferred.await()
        } finally {
            confirmation = null
            _plan.value = null
        }
    }

    private suspend fun awaitConflicts(request: SyncConflictRequest): Map<String, SyncConflictChoice>? {
        val deferred = CompletableDeferred<Map<String, SyncConflictChoice>?>()
        conflictAnswer = deferred
        _conflicts.value = request
        try {
            return deferred.await()
        } finally {
            conflictAnswer = null
            _conflicts.value = null
        }
    }

    private fun finish(outcome: SyncOutcome, keysSkippedForPassphrase: Boolean = false) {
        val at = now()
        settings.recordSync(at, outcome, keysSkippedForPassphrase)
        _status.value = SyncStatus(outcome = outcome, at = at, keysSkippedForPassphrase = keysSkippedForPassphrase)
    }

    private fun initialStatus(): SyncStatus {
        val at = settings.lastSyncAt.takeIf { it > 0 } ?: return SyncStatus()
        val outcome = when (val name = settings.lastOutcome) {
            "synced" -> SyncOutcome.Synced
            "restored" -> SyncOutcome.Restored
            "up_to_date" -> SyncOutcome.UpToDate
            "canceled" -> SyncOutcome.Canceled
            "remote_newer" -> SyncOutcome.RemoteNewer
            "conflicts" -> SyncOutcome.Conflicts
            else -> name?.removePrefix("failed:")
                ?.let { runCatching { SyncFailure.valueOf(it) }.getOrNull() }
                ?.let { SyncOutcome.Failed(it) }
        }
        return SyncStatus(
            outcome = outcome,
            at = at,
            keysSkippedForPassphrase = settings.lastKeysSkippedForPassphrase,
        )
    }
}
