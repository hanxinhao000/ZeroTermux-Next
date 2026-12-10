package dev.zerotermux.sync

import dev.zerotermux.R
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

    /** A conditional write was rejected: the remote changed between the read and the write, twice in a row. */
    RemoteChanged,

    /** The destination cannot prove a write is safe — e.g. a WebDAV server that reports no ETag. */
    Unsupported,
}

internal sealed interface SyncOutcome {
    data object Synced : SyncOutcome
    data object Restored : SyncOutcome
    data object UpToDate : SyncOutcome
    data object Canceled : SyncOutcome
    /** An automatic check found newer content on the remote and left it for the person to decide. */
    data object RemoteNewer : SyncOutcome

    /** An automatic check found items both sides changed differently; a manual run resolves them. */
    data object Conflicts : SyncOutcome

    data class Failed(val kind: SyncFailure) : SyncOutcome
}

/** The last sync run's state as the settings page shows it. */
internal data class SyncStatus(
    val running: Boolean = false,
    val outcome: SyncOutcome? = null,
    val at: Long? = null,
    /** The configuration was restored, but the remote private keys could not be opened. */
    val keysSkippedForPassphrase: Boolean = false,
)

/** One category of app data a sync carries; the confirm dialog lists what would be overwritten. */
internal enum class SyncSection { Hosts, Profiles, Plugins, Settings, Keys }

/** Which side of a [SyncConflict] the person kept. */
internal enum class SyncConflictChoice { Local, Remote }

/**
 * One item both sides changed differently since the last exchange. [key] is the engine's
 * resolution token; [kindLabel] names the item's kind (a section label or a settings entry)
 * and [name] its display text when the kind alone does not identify it. The deleted flags
 * mark a conflict where one side removed the item and the other changed it.
 */
internal data class SyncConflict(
    val key: String,
    val section: SyncSection,
    val kindLabel: Int,
    val name: String?,
    val localDeleted: Boolean,
    val remoteDeleted: Boolean,
)

/**
 * A run paused on conflicts: the items needing a per-side choice plus the categories that
 * differ between the two sides, so the dialog can show the whole picture before writing.
 */
internal data class SyncConflictRequest(
    val conflicts: List<SyncConflict>,
    val sections: List<SyncSection>,
)

/**
 * What a sync would do, shown for confirmation before anything is overwritten.
 * [incoming] are the categories this device takes from the merge, [outgoing] the ones the
 * remote takes; both are empty on an up-to-date run. Keys travel separately: [keysIncoming]
 * is how many keys this device's set will hold after the run (null leaves it untouched),
 * [keysOutgoing] the same for the remote file. [restore] marks the wholesale remote-over-local
 * run, where [incoming] alone describes the overwrite.
 */
internal data class SyncPlan(
    val incoming: List<SyncSection>,
    val outgoing: List<SyncSection>,
    val keysIncoming: Int?,
    val keysOutgoing: Int?,
    /** Whether the remote already holds a keys file, for the clear-vs-set wording. */
    val remoteHasKeys: Boolean,
    val restore: Boolean,
)

/** Which side of a sync a pre-overwrite backup belongs to. */
internal enum class SyncSnapshotOrigin { Local, Remote }

/**
 * One entry of the pre-overwrite backup list the settings page shows: when it was taken, which
 * side's content it preserves and which categories that overwrite touched.
 */
internal data class SyncSnapshot(
    val id: String,
    val at: Long,
    val origin: SyncSnapshotOrigin,
    val sections: List<SyncSection>,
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
