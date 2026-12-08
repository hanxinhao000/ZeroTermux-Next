package dev.zerotermux.sync

import dev.zerotermux.ssh.SshAuthFlow
import dev.zerotermux.ssh.SshHost
import dev.zerotermux.ssh.SshKey

/** Why a sync run ended badly; each kind maps to one user-facing sentence on the settings page. */
internal enum class SyncFailure {
    /** The destination could not be reached or the connection dropped. */
    Network,

    /** Sign-in, token or password was refused. */
    Auth,

    /** The sync passphrase was wrong, or the encrypted keys file was tampered with. */
    Passphrase,

    /** The remote file's format or schema version is not one this build understands. */
    Format,

    /** The destination answered with an error. */
    Remote,

    /** The user asked to restore but the destination holds no sync data. */
    Missing,

    /** A local step failed — reading stores, applying the payload or saving state. */
    Local,

    /** A saved secret (Workers token, WebDAV password) can no longer be opened and must be entered again. */
    SecretUnreadable,

    /** The Workers endpoint reported it has no KV storage bound. */
    WorkerNoStorage,

    /** The Workers endpoint reported it has no token configured. */
    WorkerNoToken,

    /** The Workers endpoint rejected the bearer token. */
    WorkerBadToken,

    /** The run would have asked for something — a host key, password, passphrase or token — so it stopped instead of opening a dialog. */
    NeedsInput,
}

internal sealed interface SyncOutcome {
    data object Synced : SyncOutcome
    data object Restored : SyncOutcome
    data object UpToDate : SyncOutcome
    data object Canceled : SyncOutcome
    /** An automatic check found newer content on the remote and left it for the person to decide. */
    data object RemoteNewer : SyncOutcome
    data class Failed(val kind: SyncFailure) : SyncOutcome
}

/** The last sync run's state as the settings page shows it. */
internal data class SyncStatus(
    val running: Boolean = false,
    val outcome: SyncOutcome? = null,
    val at: Long? = null,
)

internal enum class SyncDirection { Upload, Restore }

/** One category of app data a sync carries; the confirm dialog lists what would be overwritten. */
internal enum class SyncSection { Hosts, Profiles, Plugins, Settings, Keys }

/**
 * What a sync would do, shown for confirmation before anything is overwritten. [sections] are
 * the categories that differ between this device and the destination; [localNewer] warns on
 * restore that this device holds changes the remote does not.
 */
internal data class SyncPlan(
    val direction: SyncDirection,
    val sections: List<SyncSection>,
    val keysCount: Int,
    /** Whether the destination already holds a keys file, for the restore dialog's keys line. */
    val remoteHasKeys: Boolean,
    val localModifiedAt: Long,
    val remoteModifiedAt: Long?,
    val localNewer: Boolean,
)

/** Why the sync passphrase is being asked for. */
internal enum class SyncPassphrasePurpose { EncryptKeys, DecryptKeys }

internal data class SyncPassphraseRequest(val purpose: SyncPassphrasePurpose)

/**
 * An SFTP sign-in the sync run paused for, shaped like the SSH connect dialog's request so the
 * same dialog renders it. [flow] answers through the dialog; the run continues when it succeeds.
 */
internal data class SyncAuthRequest(
    val host: SshHost,
    val key: SshKey?,
    val flow: SshAuthFlow,
)
