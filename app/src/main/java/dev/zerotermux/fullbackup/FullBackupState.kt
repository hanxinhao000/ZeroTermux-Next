package dev.zerotermux.fullbackup

/** What a package holds, or what the app holds now; the import confirmation shows both side by side. */
internal data class FullBackupContents(
    val environments: Int,
    val plugins: Int,
    val sshHosts: Int,
    val sshKeys: Int,
    /** Bytes of file content, before compression and encryption. */
    val bytes: Long,
)

/** The header and manifest of a package that opened with the typed passphrase. */
internal data class FullBackupPackageInfo(
    /** ISO-8601 UTC time the package was written. */
    val createdAt: String,
    val appVersion: String,
    val contents: FullBackupContents,
)

/** Why an export or an import ended without changing the data. Each kind has its own message. */
internal sealed interface FullBackupError {
    /** The picked file is not a full data package (a Termux or ZeroTermux backup, or any other file). */
    data object NotFullPackage : FullBackupError

    /** The package was written by a newer app; [requiredAppVersion] names the version it needs. */
    data class NewerPackage(val requiredAppVersion: String?) : FullBackupError

    /** The first block did not open: a wrong passphrase, or a damaged package, which look the same. */
    data object WrongPassphrase : FullBackupError

    /** The file ends early. */
    data object Truncated : FullBackupError

    /** Structure, blocks or the trailer are malformed. */
    data object Damaged : FullBackupError

    /** The content does not match the checksum recorded in the package. */
    data object ChecksumMismatch : FullBackupError

    /** The package holds a path that would leave the restore directory. */
    data object UnsafeEntry : FullBackupError

    /** [needed] bytes are required where only [available] are free. */
    data class NotEnoughSpace(val needed: Long, val available: Long) : FullBackupError

    /** Some data can only be read or written with root, and root is not available. */
    data object NeedsRoot : FullBackupError

    /** [count] environments or sessions are still running; export and import need them stopped. */
    data class EnvironmentsRunning(val count: Int) : FullBackupError

    /** The source or the destination could not be read or written. */
    data object Storage : FullBackupError
}

internal enum class FullBackupImportStage { Unpacking, Verifying, Switching }

/** The state the data page shows for the full package, from the idle page through each step. */
internal sealed interface FullBackupState {
    data object Idle : FullBackupState

    /** Writing the package. [progress] is 0..1, or null while the total is unknown. */
    data class Exporting(val progress: Float?, val cancelling: Boolean) : FullBackupState

    /** The package is written; [bytes] is its size on disk. */
    data class Exported(val bytes: Long, val contents: FullBackupContents) : FullBackupState

    data class ExportFailed(val error: FullBackupError) : FullBackupState

    /** A package is picked and needs its passphrase. [wrong] is set after a rejected attempt. */
    data class ImportPassphrase(val wrong: Boolean) : FullBackupState

    /** Opening the package with the typed passphrase to read what it holds. */
    data object ImportReading : FullBackupState

    /** The package opened; the person decides whether it replaces [current]. */
    data class ImportConfirm(val info: FullBackupPackageInfo, val current: FullBackupContents) : FullBackupState

    /** Restoring. Cancel is possible until [FullBackupImportStage.Switching]. */
    data class Importing(
        val stage: FullBackupImportStage,
        val progress: Float?,
        val cancelling: Boolean,
    ) : FullBackupState

    /** The data is replaced and the app restarts to load it. */
    data object ImportDone : FullBackupState

    data class ImportFailed(val error: FullBackupError) : FullBackupState
}

/** What the page can ask for; the app layer answers each by driving the controller. */
internal class FullBackupActions(
    /** Starts an export with the typed passphrase; the app asks for the destination file next. */
    val onExport: (passphrase: String) -> Unit,
    /** Opens the file picker for a package to import. */
    val onPickPackage: () -> Unit,
    val onImportPassphrase: (passphrase: String) -> Unit,
    val onConfirmImport: () -> Unit,
    /** Cancels a running export or import, or closes a passphrase or confirmation dialog. */
    val onCancel: () -> Unit,
    /** Closes a finished or failed result and returns to [FullBackupState.Idle]. */
    val onDismiss: () -> Unit,
)
