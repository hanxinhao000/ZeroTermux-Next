package dev.zerotermux.fullbackup.ui

import androidx.compose.runtime.Composable
import dev.zerotermux.R
import dev.zerotermux.common.facts
import dev.zerotermux.common.keepTogether
import dev.zerotermux.common.plainText
import dev.zerotermux.common.pluralStringResource
import dev.zerotermux.common.stringResource
import dev.zerotermux.fullbackup.FullBackupContents
import dev.zerotermux.fullbackup.FullBackupError
import dev.zerotermux.fullbackup.FullBackupState
import java.time.DateTimeException
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale

/*
 * The pure parts of the full data package screens: what is checked before an export may start,
 * how sizes and times read, and which message each state and failure has. They carry no
 * Compose state so the rules can be tested without a device.
 */

/** Both fields hold the same non-empty passphrase, the only thing that lets an export start. */
internal fun newPassphraseReady(passphrase: String, confirm: String): Boolean =
    passphrase.isNotEmpty() && passphrase == confirm

/**
 * The second field has something that differs from the first. An untouched second field is not
 * yet a mismatch: the error would show before the person has typed anything there.
 */
internal fun newPassphraseMismatch(passphrase: String, confirm: String): Boolean =
    confirm.isNotEmpty() && passphrase != confirm

/**
 * A step that must not be interrupted is running: the rest of the page and the way back are out
 * of use until it ends. Reading the package counts, because leaving would drop what was opened.
 */
internal val FullBackupState.isBusy: Boolean
    get() = this is FullBackupState.Exporting ||
        this is FullBackupState.ImportReading ||
        this is FullBackupState.Importing ||
        this is FullBackupState.ImportDone

/**
 * A size as people read it: bytes below 1 KB, one decimal below 10 of a unit so small
 * differences show, whole numbers above.
 */
internal fun fullBackupSize(bytes: Long): String {
    val value = bytes.coerceAtLeast(0)
    if (value < 1024) return "$value B"
    val units = listOf("KB", "MB", "GB", "TB")
    var size = value / 1024.0
    var unit = 0
    while (size >= 1024 && unit < units.lastIndex) {
        size /= 1024
        unit++
    }
    val number = if (size < 10) "%.1f".format(Locale.US, size) else "%.0f".format(Locale.US, size)
    return "$number ${units[unit]}"
}

/**
 * The time a package was written, in the person's zone and language; null when the recorded
 * value is not an ISO-8601 instant, so the line is left out instead of showing raw text.
 */
internal fun packageCreatedText(createdAt: String, zone: ZoneId, locale: Locale): String? =
    try {
        DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT)
            .withLocale(locale)
            .withZone(zone)
            .format(Instant.parse(createdAt))
    } catch (e: DateTimeException) {
        null
    }

/**
 * The string or plural resource that explains a failure. Each kind has its own; the argument
 * kinds ([FullBackupError.NotEnoughSpace], [FullBackupError.EnvironmentsRunning] and a named
 * newer version) get their numbers filled in by [errorText].
 */
internal fun FullBackupError.messageRes(): Int = when (this) {
    FullBackupError.NotFullPackage -> R.string.full_backup_error_not_package
    is FullBackupError.NewerPackage ->
        if (requiredAppVersion == null) R.string.full_backup_error_newer else R.string.full_backup_error_newer_version
    FullBackupError.WrongPassphrase -> R.string.full_backup_error_passphrase
    FullBackupError.Truncated -> R.string.full_backup_error_truncated
    FullBackupError.Damaged -> R.string.full_backup_error_damaged
    FullBackupError.ChecksumMismatch -> R.string.full_backup_error_checksum
    FullBackupError.UnsafeEntry -> R.string.full_backup_error_unsafe
    is FullBackupError.NotEnoughSpace -> R.string.full_backup_error_space
    FullBackupError.NeedsRoot -> R.string.full_backup_error_root
    is FullBackupError.EnvironmentsRunning -> R.plurals.full_backup_error_running
    FullBackupError.Storage -> R.string.full_backup_error_storage
}

@Composable
internal fun errorText(error: FullBackupError): String {
    val res = error.messageRes()
    return when (error) {
        FullBackupError.NotFullPackage ->
            stringResource(res, keepTogether(stringResource(R.string.full_backup_export).plainText()))
        is FullBackupError.NewerPackage ->
            error.requiredAppVersion?.let { stringResource(res, it) } ?: stringResource(res)
        is FullBackupError.NotEnoughSpace ->
            stringResource(res, fullBackupSize(error.needed), fullBackupSize(error.available))
        is FullBackupError.EnvironmentsRunning -> pluralStringResource(res, error.count, error.count)
        else -> stringResource(res)
    }
}

/** What a package or the app holds, as one fact line: counts first, then the data size. */
@Composable
internal fun contentsText(contents: FullBackupContents): String = facts(
    pluralStringResource(R.plurals.full_backup_environments, contents.environments, contents.environments),
    pluralStringResource(R.plurals.full_backup_plugins, contents.plugins, contents.plugins),
    pluralStringResource(R.plurals.full_backup_ssh_hosts, contents.sshHosts, contents.sshHosts),
    pluralStringResource(R.plurals.full_backup_ssh_keys, contents.sshKeys, contents.sshKeys),
    stringResource(R.string.full_backup_data_size, fullBackupSize(contents.bytes)),
)
