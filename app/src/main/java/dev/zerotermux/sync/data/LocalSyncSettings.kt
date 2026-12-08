package dev.zerotermux.sync.data

import android.content.SharedPreferences
import androidx.core.content.edit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import dev.zerotermux.ssh.HostKey
import dev.zerotermux.ssh.readSshAuthentication
import dev.zerotermux.sync.SyncConfiguration
import dev.zerotermux.sync.SyncMethod
import dev.zerotermux.sync.SyncOutcome

/**
 * The saved sync destination plus the bookkeeping a sync run leaves behind: whether key sync is
 * on, the fingerprints of the content as last exchanged, and the last run's outcome for the
 * status line. Secrets live in [SyncSecrets], never here.
 */
internal class LocalSyncSettings(private val preferences: SharedPreferences) {
    private val state = MutableStateFlow(readConfiguration())
    val configuration = state.asStateFlow()

    private val keySync = MutableStateFlow(preferences.getBoolean("key_sync", false))
    val keySyncEnabled = keySync.asStateFlow()

    private val autoSync = MutableStateFlow(preferences.getBoolean("auto_sync", false))
    val autoSyncEnabled = autoSync.asStateFlow()

    /** Content fingerprints and timestamp of the last completed exchange. */
    data class AppliedSync(val configFingerprint: String, val keysFingerprint: String?, val modifiedAt: Long)

    fun appliedSync(): AppliedSync? {
        val fingerprint = preferences.getString("applied_config_fp", null) ?: return null
        return AppliedSync(
            configFingerprint = fingerprint,
            keysFingerprint = preferences.getString("applied_keys_fp", null),
            modifiedAt = preferences.getLong("applied_modified_at", 0L),
        )
    }

    fun markApplied(configFingerprint: String, keysFingerprint: String?, modifiedAt: Long) {
        preferences.edit {
            putString("applied_config_fp", configFingerprint)
            keysFingerprint?.let { putString("applied_keys_fp", it) } ?: remove("applied_keys_fp")
            putLong("applied_modified_at", modifiedAt)
        }
    }

    val lastSyncAt: Long get() = preferences.getLong("last_sync_at", 0L)
    val lastOutcome: String? get() = preferences.getString("last_outcome", null)

    /**
     * When the last run that answered definitively finished — synced, restored, up to date or
     * "remote has updates". Failed and canceled runs do not count, so the automatic check's
     * 24-hour gate keeps looking at the last real answer.
     */
    val lastSuccessAt: Long get() = preferences.getLong("last_success_at", 0L)

    fun recordSync(at: Long, outcome: SyncOutcome) {
        val name = when (outcome) {
            SyncOutcome.Synced -> "synced"
            SyncOutcome.Restored -> "restored"
            SyncOutcome.UpToDate -> "up_to_date"
            SyncOutcome.Canceled -> "canceled"
            SyncOutcome.RemoteNewer -> "remote_newer"
            is SyncOutcome.Failed -> "failed:${outcome.kind.name}"
        }
        val answered = outcome == SyncOutcome.Synced || outcome == SyncOutcome.Restored ||
            outcome == SyncOutcome.UpToDate || outcome == SyncOutcome.RemoteNewer
        preferences.edit {
            putLong("last_sync_at", at)
            putString("last_outcome", name)
            if (answered) putLong("last_success_at", at)
        }
    }

    fun setKeySyncEnabled(enabled: Boolean) {
        preferences.edit { putBoolean("key_sync", enabled) }
        keySync.value = enabled
    }

    fun setAutoSyncEnabled(enabled: Boolean) {
        preferences.edit { putBoolean("auto_sync", enabled) }
        autoSync.value = enabled
    }

    fun save(config: SyncConfiguration) {
        val previous = state.value
        // A different endpoint invalidates the trusted host key: it belongs to the old address.
        val hostKey = if (previous != null && sameEndpoint(previous, config)) {
            config.hostKey ?: previous.hostKey
        } else {
            config.hostKey
        }
        val effective = config.copy(hostKey = hostKey)
        preferences.edit {
            putString("method", effective.method.name)
            putString("address", effective.address)
            putString("username", effective.username)
            putString("directory", effective.directory)
            putInt("port", effective.port)
            putString("authentication", effective.authentication.method.name)
            putString("keyId", effective.authentication.keyId)
            effective.hostKey?.let {
                putString("hostKeyAlgorithm", it.algorithm)
                putString("hostKeyFingerprint", it.fingerprint)
            } ?: run {
                remove("hostKeyAlgorithm")
                remove("hostKeyFingerprint")
            }
        }
        state.value = effective
    }

    private fun sameEndpoint(a: SyncConfiguration, b: SyncConfiguration): Boolean =
        a.method == b.method && a.address == b.address && a.port == b.port && a.username == b.username

    private fun readConfiguration(): SyncConfiguration? {
        val method = SyncMethod.entries.firstOrNull { it.name == preferences.getString("method", null) }
            ?: return null
        val address = preferences.getString("address", null) ?: return null
        return SyncConfiguration(
            method = method,
            address = address,
            username = preferences.getString("username", "").orEmpty(),
            directory = preferences.getString("directory", "").orEmpty(),
            port = preferences.getInt("port", 22),
            authentication = readSshAuthentication(
                preferences.getString("authentication", null),
                preferences.getString("keyId", null),
            ),
            hostKey = preferences.getString("hostKeyFingerprint", null)
                ?.takeIf { it.isNotBlank() }
                ?.let {
                    HostKey(
                        preferences.getString("hostKeyAlgorithm", "").orEmpty(),
                        it,
                    )
                },
        )
    }
}
