package dev.zerotermux.files.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.zerotermux.R
import dev.zerotermux.common.ActionTextButton
import dev.zerotermux.common.AppDialog
import dev.zerotermux.common.FieldSupportingText
import dev.zerotermux.common.facts
import dev.zerotermux.common.keepTogether
import dev.zerotermux.common.pluralStringResource
import dev.zerotermux.common.stringResource
import dev.zerotermux.common.fieldError
import dev.zerotermux.files.FileFailure
import dev.zerotermux.files.FileJob
import dev.zerotermux.files.FileJobKind

/**
 * A file's size as people read it in a file manager: bytes below 1 KB, one decimal below 10 of
 * a unit so small differences show, whole numbers above. Environment sizes keep their coarser
 * formatBytes; a single file of a few hundred bytes must not read "0 KB".
 */
internal fun fileSize(bytes: Long): String {
    val value = bytes.coerceAtLeast(0)
    val units = listOf("KB", "MB", "GB", "TB")
    if (value < 1024) return "$value B"
    var size = value / 1024.0
    var unit = 0
    while (size >= 1024 && unit < units.lastIndex) {
        size /= 1024
        unit++
    }
    val number = if (size < 10) "%.1f".format(java.util.Locale.US, size) else "%.0f".format(java.util.Locale.US, size)
    return "$number ${units[unit]}"
}

/** The message for each failure kind; every kind has its own, never the raw error. */
internal fun failureText(failure: FileFailure): Int = when (failure) {
    FileFailure.NotFound -> R.string.files_failure_not_found
    FileFailure.AlreadyExists -> R.string.files_failure_exists
    FileFailure.PermissionDenied -> R.string.files_failure_permission
    FileFailure.MountPoint -> R.string.files_failure_mount_point
    FileFailure.NoSpace -> R.string.files_failure_no_space
    FileFailure.InvalidName -> R.string.files_name_invalid
    FileFailure.IntoItself -> R.string.files_failure_into_itself
    FileFailure.Connection -> R.string.files_failure_connection
    FileFailure.Unavailable -> R.string.files_failure_unavailable
    FileFailure.Busy -> R.string.files_failure_busy
    FileFailure.Failed -> R.string.files_failure_failed
}

/** A name a file may carry; mirrors the data layer's rule so the button is only on when it holds. */
private fun nameAllowed(name: String): Boolean =
    name.isNotEmpty() && name != "." && name != ".." && '/' !in name && '\u0000' !in name

/**
 * The centred dialog for a new folder's name or a new name for an entry. The field starts with
 * [initial] selected up to its extension, as file managers do, so typing replaces the name and
 * keeps the type.
 */
@Composable
internal fun FileNameDialog(
    title: String,
    label: String,
    confirm: String,
    initial: String,
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit,
    /** A folder has no extension to keep, so its whole name is selected. */
    selectStem: Boolean = true,
) {
    val stem = initial.lastIndexOf('.').takeIf { it > 0 && selectStem } ?: initial.length
    var value by remember { mutableStateOf(TextFieldValue(initial, TextRange(0, stem))) }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    val name = value.text
    val valid = nameAllowed(name) && name != initial
    val showInvalid = name.isNotEmpty() && !nameAllowed(name)
    AppDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column {
                OutlinedTextField(
                    value = value,
                    onValueChange = { value = it },
                    label = { Text(label) },
                    singleLine = true,
                    isError = showInvalid,
                    supportingText = if (showInvalid) {
                        { FieldSupportingText(stringResource(R.string.files_name_invalid)) }
                    } else {
                        null
                    },
                    keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { if (valid) onConfirm(name) }),
                    modifier = Modifier.fieldError(
                        stringResource(R.string.files_name_invalid).takeIf { showInvalid },
                    ).fillMaxWidth().focusRequester(focus),
                )
            }
        },
        dismissButton = { ActionTextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
        confirmButton = {
            ActionTextButton(enabled = valid, onClick = { onConfirm(name) }) { Text(confirm) }
        },
    )
}

/** Deleting is the one file action that cannot be undone, so it alone asks first. */
@Composable
internal fun FileDeleteDialog(
    names: List<String>,
    throughRoot: Boolean,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                if (names.size == 1) {
                    stringResource(R.string.files_delete_one_title, keepTogether(names.single()))
                } else {
                    pluralStringResource(R.plurals.files_delete_title, names.size, names.size)
                },
            )
        },
        text = { Text(stringResource(if (throughRoot) R.string.files_delete_body_root else R.string.files_delete_body)) },
        dismissButton = { ActionTextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
        confirmButton = {
            ActionTextButton(onClick = onConfirm, contentColor = MaterialTheme.colorScheme.error) {
                Text(stringResource(R.string.delete))
            }
        },
    )
}

/**
 * A running transfer with its progress and Cancel; the choice for a name that already exists;
 * or the failure a finished operation ended with. A clean success shows nothing: the panes
 * refresh and the result is in them. [sentTo] names the destination of a finished share.
 */
@Composable
internal fun FileJobDialog(
    job: FileJob,
    onCancel: () -> Unit,
    onReplace: () -> Unit,
    onSkip: () -> Unit,
    onDismiss: () -> Unit,
    sentTo: String? = null,
) {
    when (job) {
        is FileJob.Running -> {
            val progress = job.progress
            AlertDialog(
                onDismissRequest = {},
                title = { Text(stringResource(runningTitle(job.kind))) },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        val total = progress.totalItems
                        val totalBytes = progress.totalBytes
                        if (total == null || totalBytes == null) {
                            LinearProgressIndicator(Modifier.fillMaxWidth())
                            Text(stringResource(R.string.files_job_counting))
                        } else {
                            val fraction = if (totalBytes > 0) {
                                progress.doneBytes.toFloat() / totalBytes
                            } else if (total > 0) {
                                progress.doneItems.toFloat() / total
                            } else {
                                0f
                            }
                            LinearProgressIndicator(progress = { fraction.coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
                            Text(
                                facts(
                                    stringResource(R.string.files_job_items, progress.doneItems, total),
                                    if (totalBytes > 0) {
                                        stringResource(R.string.files_job_bytes, fileSize(progress.doneBytes), fileSize(totalBytes))
                                    } else {
                                        null
                                    },
                                ),
                            )
                        }
                        progress.currentName?.let {
                            Text(
                                it,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.MiddleEllipsis,
                            )
                        }
                    }
                },
                confirmButton = { ActionTextButton(onClick = onCancel) { Text(stringResource(R.string.cancel)) } },
            )
        }
        is FileJob.Conflict -> AlertDialog(
            // Dismissing keeps what is at the destination: the safe way out.
            onDismissRequest = onSkip,
            title = { Text(stringResource(R.string.files_conflict_title, keepTogether(job.name))) },
            text = { Text(stringResource(if (job.directory) R.string.files_conflict_folder else R.string.files_conflict_file)) },
            dismissButton = { ActionTextButton(onClick = onSkip) { Text(stringResource(R.string.files_skip)) } },
            confirmButton = { ActionTextButton(onClick = onReplace) { Text(stringResource(R.string.files_replace)) } },
        )
        is FileJob.Finished -> {
            val result = job.result
            val failure = result.failure
            if (failure == null && job.kind == FileJobKind.Send && sentTo != null) {
                AlertDialog(
                    onDismissRequest = onDismiss,
                    title = { Text(stringResource(R.string.share_sent_title)) },
                    text = {
                        Text(pluralStringResource(R.plurals.share_sent_body, result.completed, result.completed, keepTogether(sentTo)))
                    },
                    confirmButton = { ActionTextButton(onClick = onDismiss) { Text(stringResource(R.string.close)) } },
                )
            } else if (failure != null) {
                AlertDialog(
                    onDismissRequest = onDismiss,
                    title = { Text(stringResource(failedTitle(job.kind))) },
                    text = {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            val reason = stringResource(failureText(failure))
                            Text(
                                result.failedName?.let { stringResource(R.string.files_failed_item, keepTogether(it), reason) } ?: reason,
                            )
                            if (result.completed > 0) {
                                Text(pluralStringResource(R.plurals.files_done_before_failure, result.completed, result.completed))
                            }
                        }
                    },
                    confirmButton = { ActionTextButton(onClick = onDismiss) { Text(stringResource(R.string.close)) } },
                )
            }
        }
    }
}

private fun runningTitle(kind: FileJobKind): Int = when (kind) {
    FileJobKind.Copy -> R.string.files_job_copying
    FileJobKind.Move -> R.string.files_job_moving
    FileJobKind.Delete -> R.string.files_job_deleting
    FileJobKind.Send -> R.string.files_job_sending
    // Folder creation and rename finish at once; they never show a progress dialog.
    FileJobKind.MakeDirectory -> R.string.files_new_folder
    FileJobKind.Rename -> R.string.files_rename
}

private fun failedTitle(kind: FileJobKind): Int = when (kind) {
    FileJobKind.Copy -> R.string.files_failed_copy
    FileJobKind.Move -> R.string.files_failed_move
    FileJobKind.Delete -> R.string.files_failed_delete
    FileJobKind.MakeDirectory -> R.string.files_failed_new_folder
    FileJobKind.Rename -> R.string.files_failed_rename
    FileJobKind.Send -> R.string.files_failed_send
}
