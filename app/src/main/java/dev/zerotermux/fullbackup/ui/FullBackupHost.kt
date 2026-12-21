package dev.zerotermux.fullbackup.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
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
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import dev.zerotermux.R
import dev.zerotermux.common.ActionTextButton
import dev.zerotermux.common.AppDialog
import dev.zerotermux.common.FieldLabel
import dev.zerotermux.common.FieldSupportingText
import dev.zerotermux.common.fieldError
import dev.zerotermux.common.SHORT_UI_TRANSITION_MS
import dev.zerotermux.common.StateSwap
import dev.zerotermux.common.bringIntoViewOnFocus
import dev.zerotermux.common.facts
import dev.zerotermux.common.inactiveWhile
import dev.zerotermux.common.stringResource
import dev.zerotermux.fullbackup.FullBackupActions
import dev.zerotermux.fullbackup.FullBackupImportStage
import dev.zerotermux.fullbackup.FullBackupState
import java.time.ZoneId
import kotlin.reflect.KClass

/**
 * Joins the full data package to the page that shows it. [content] draws the page: it gets the
 * modifier to put on the page and the list items to add at its end. While a step runs the page
 * is dimmed and out of use and the system back is taken; the progress and result dialogs, which
 * cover the top bar's back button too, are drawn here.
 */
@Composable
internal fun FullBackupHost(
    state: FullBackupState,
    actions: FullBackupActions,
    modifier: Modifier = Modifier,
    content: @Composable (pageModifier: Modifier, extraItems: LazyListScope.() -> Unit) -> Unit,
) {
    // Whether the passphrase dialog for a new export is open; the export itself starts after it.
    var asking by rememberSaveable { mutableStateOf(false) }
    val busy = state.isBusy
    BackHandler(enabled = busy) {}
    content(modifier.inactiveWhile(busy)) {
        fullBackupItems(onExport = { asking = true }, onImport = actions.onPickPackage)
    }
    if (asking || state !is FullBackupState.Idle) {
        FullBackupDialog(
            // Null stands for the passphrase prompt, which comes before any state of its own.
            shown = if (asking) null else state,
            actions = actions,
            onExportAsked = { passphrase ->
                asking = false
                actions.onExport(passphrase)
            },
            onExportCanceled = { asking = false },
        )
    }
}

/**
 * The panels that replace the one whose button was pressed with an outcome or a decision. The
 * passphrase panels are left out because their field takes the focus, and the progress panels
 * announce themselves line by line.
 */
internal fun takesReaderFocus(panel: FullBackupState?): Boolean = when (panel) {
    is FullBackupState.Exported, is FullBackupState.ExportFailed,
    is FullBackupState.ImportConfirm, is FullBackupState.ImportFailed -> true
    null, is FullBackupState.Idle, is FullBackupState.Exporting, is FullBackupState.ImportPassphrase,
    is FullBackupState.ImportReading, is FullBackupState.Importing, is FullBackupState.ImportDone -> false
}

/** What a dialog panel is keyed by: the prompt, or the kind of state, so progress updates do not re-animate. */
private fun panelKey(shown: FullBackupState?): KClass<*>? = shown?.let { it::class }

private class Typed {
    var passphrase by mutableStateOf("")
    var confirm by mutableStateOf("")

    /** Set by typing after a submit; the refusal of the earlier text no longer applies once it is true. */
    var edited by mutableStateOf(false)
}

/** The refusal belongs to what was submitted, so it goes away as soon as the field is edited. */
internal fun wrongPassphraseShown(wrong: Boolean, edited: Boolean): Boolean = wrong && !edited

@Composable
private fun FullBackupDialog(
    shown: FullBackupState?,
    actions: FullBackupActions,
    onExportAsked: (String) -> Unit,
    onExportCanceled: () -> Unit,
) {
    // Passphrases stay out of saved instance state, and each panel starts with empty fields.
    val typed = remember(panelKey(shown)) { Typed() }
    val closable = shown == null || shown is FullBackupState.ImportPassphrase ||
        shown is FullBackupState.ImportConfirm || shown is FullBackupState.Exported ||
        shown is FullBackupState.ExportFailed || shown is FullBackupState.ImportFailed
    val onClose = when (shown) {
        null -> onExportCanceled
        is FullBackupState.ImportPassphrase, is FullBackupState.ImportConfirm -> actions.onCancel
        else -> actions.onDismiss
    }
    AppDialog(
        onDismissRequest = { if (closable) onClose() },
        dismissOnBackPress = closable,
        dismissOnClickOutside = false,
        title = {
            StateSwap(targetState = shown, contentKey = ::panelKey, label = "full backup title") { panel ->
                // The button that was pressed is gone with the old panel, so the reader's focus
                // would be lost; it goes to the new panel's title, which names what happened.
                val focus = remember { FocusRequester() }
                val takesFocus = takesReaderFocus(panel)
                if (takesFocus) LaunchedEffect(Unit) { focus.requestFocus() }
                Text(
                    titleText(panel),
                    modifier = if (takesFocus) Modifier.focusRequester(focus).focusable() else Modifier,
                )
            }
        },
        text = {
            StateSwap(targetState = shown, contentKey = ::panelKey, label = "full backup body") { panel ->
                Column(
                    modifier = if (takesReaderFocus(panel)) {
                        Modifier.semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite }
                    } else {
                        Modifier
                    },
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Body(panel, typed, actions, onSubmitExport = onExportAsked)
                }
            }
        },
        dismissButton = {
            StateSwap(targetState = shown, contentKey = ::panelKey, label = "full backup dismiss") { panel ->
                when (panel) {
                    null -> ActionTextButton(onClick = onExportCanceled) { Text(stringResource(R.string.cancel)) }
                    is FullBackupState.ImportPassphrase, is FullBackupState.ImportConfirm ->
                        ActionTextButton(onClick = actions.onCancel) { Text(stringResource(R.string.cancel)) }
                    else -> Unit
                }
            }
        },
        confirmButton = {
            StateSwap(targetState = shown, contentKey = ::panelKey, label = "full backup confirm") { panel ->
                ConfirmButton(panel, typed, actions, onSubmitExport = onExportAsked)
            }
        },
    )
}

@Composable
private fun titleText(panel: FullBackupState?): String {
    val res = when (panel) {
        null -> R.string.full_backup_passphrase_title
        // The dialog is removed as soon as the page is idle again, so no panel is drawn for it.
        is FullBackupState.Idle -> return ""
        is FullBackupState.Exporting -> R.string.full_backup_exporting
        is FullBackupState.Exported -> R.string.full_backup_exported
        is FullBackupState.ExportFailed -> R.string.full_backup_export_failed
        is FullBackupState.ImportPassphrase -> R.string.full_backup_import_passphrase_title
        is FullBackupState.ImportReading -> R.string.full_backup_reading
        is FullBackupState.ImportConfirm -> R.string.full_backup_confirm_title
        is FullBackupState.Importing -> R.string.full_backup_importing
        is FullBackupState.ImportDone -> R.string.full_backup_import_done
        is FullBackupState.ImportFailed -> R.string.full_backup_import_failed
    }
    return stringResource(res)
}

@Composable
private fun Body(
    panel: FullBackupState?,
    typed: Typed,
    actions: FullBackupActions,
    onSubmitExport: (String) -> Unit,
) {
    when (panel) {
        null -> {
            Text(stringResource(R.string.full_backup_passphrase_hint))
            val focus = remember { FocusRequester() }
            LaunchedEffect(Unit) { focus.requestFocus() }
            PassphraseField(
                value = typed.passphrase,
                label = R.string.full_backup_passphrase_label,
                modifier = Modifier.focusRequester(focus),
                imeAction = ImeAction.Next,
            ) { typed.passphrase = it }
            PassphraseField(
                value = typed.confirm,
                label = R.string.full_backup_passphrase_confirm_label,
                error = if (newPassphraseMismatch(typed.passphrase, typed.confirm)) {
                    stringResource(R.string.full_backup_passphrase_mismatch)
                } else {
                    null
                },
                imeAction = ImeAction.Done,
                onDone = {
                    if (newPassphraseReady(typed.passphrase, typed.confirm)) onSubmitExport(typed.passphrase)
                },
            ) { typed.confirm = it }
        }
        is FullBackupState.Idle -> Unit
        is FullBackupState.Exporting -> {
            Text(
                stringResource(R.string.full_backup_exporting_hint),
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )
            Progress(panel.progress)
        }
        is FullBackupState.Exported -> {
            Text(contentsText(panel.contents))
            Text(stringResource(R.string.full_backup_package_size, fullBackupSize(panel.bytes)))
            Text(
                stringResource(R.string.full_backup_keep_passphrase),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        is FullBackupState.ExportFailed -> Text(errorText(panel.error))
        is FullBackupState.ImportPassphrase -> {
            Text(stringResource(R.string.full_backup_import_passphrase_hint))
            val focus = remember { FocusRequester() }
            LaunchedEffect(Unit) { focus.requestFocus() }
            PassphraseField(
                value = typed.passphrase,
                label = R.string.full_backup_passphrase_label,
                modifier = Modifier.focusRequester(focus),
                error = if (wrongPassphraseShown(panel.wrong, typed.edited)) {
                    stringResource(R.string.full_backup_passphrase_wrong)
                } else {
                    null
                },
                imeAction = ImeAction.Done,
                onDone = { if (typed.passphrase.isNotEmpty()) submitImportPassphrase(typed, actions) },
            ) {
                typed.passphrase = it
                typed.edited = true
            }
        }
        is FullBackupState.ImportReading -> {
            Text(
                stringResource(R.string.full_backup_reading_hint),
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )
            Progress(null)
        }
        is FullBackupState.ImportConfirm -> {
            Text(stringResource(R.string.full_backup_confirm_body))
            FieldLabel(stringResource(R.string.full_backup_confirm_current))
            Text(contentsText(panel.current), color = MaterialTheme.colorScheme.onSurfaceVariant)
            FieldLabel(stringResource(R.string.full_backup_confirm_package))
            Text(contentsText(panel.info.contents), color = MaterialTheme.colorScheme.onSurfaceVariant)
            val locale = LocalConfiguration.current.locales[0]
            val created = packageCreatedText(panel.info.createdAt, ZoneId.systemDefault(), locale)
            Text(
                facts(
                    created?.let { stringResource(R.string.full_backup_created, it) },
                    stringResource(R.string.full_backup_app_version, panel.info.appVersion),
                ),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        is FullBackupState.Importing -> {
            Text(
                stringResource(
                    when (panel.stage) {
                        FullBackupImportStage.Unpacking -> R.string.full_backup_stage_unpacking
                        FullBackupImportStage.Verifying -> R.string.full_backup_stage_verifying
                        FullBackupImportStage.Switching -> R.string.full_backup_stage_switching
                    },
                ),
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )
            Progress(panel.progress)
        }
        is FullBackupState.ImportDone -> {
            Text(
                stringResource(R.string.full_backup_import_done_hint),
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )
            Progress(null)
        }
        is FullBackupState.ImportFailed -> {
            Text(errorText(panel.error))
            Text(stringResource(R.string.full_backup_unchanged), color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun ConfirmButton(
    panel: FullBackupState?,
    typed: Typed,
    actions: FullBackupActions,
    onSubmitExport: (String) -> Unit,
) {
    when (panel) {
        null -> ActionTextButton(
            enabled = newPassphraseReady(typed.passphrase, typed.confirm),
            onClick = { onSubmitExport(typed.passphrase) },
        ) { Text(stringResource(R.string.action_export)) }
        is FullBackupState.Idle -> Unit
        is FullBackupState.Exporting -> CancelRunning(panel.cancelling, actions.onCancel)
        is FullBackupState.Exported ->
            ActionTextButton(onClick = actions.onDismiss) { Text(stringResource(R.string.full_backup_done)) }
        is FullBackupState.ExportFailed, is FullBackupState.ImportFailed ->
            ActionTextButton(onClick = actions.onDismiss) { Text(stringResource(R.string.close)) }
        is FullBackupState.ImportPassphrase -> ActionTextButton(
            enabled = typed.passphrase.isNotEmpty(),
            onClick = { submitImportPassphrase(typed, actions) },
        ) { Text(stringResource(R.string.full_backup_open_package)) }
        is FullBackupState.ImportConfirm ->
            ActionTextButton(onClick = actions.onConfirmImport) { Text(stringResource(R.string.full_backup_replace)) }
        // Past this point the old data is already being swapped out, so there is nothing to cancel.
        is FullBackupState.Importing ->
            if (panel.stage != FullBackupImportStage.Switching) CancelRunning(panel.cancelling, actions.onCancel)
        is FullBackupState.ImportReading, is FullBackupState.ImportDone -> Unit
    }
}

private fun submitImportPassphrase(typed: Typed, actions: FullBackupActions) {
    typed.edited = false
    actions.onImportPassphrase(typed.passphrase)
}

@Composable
private fun CancelRunning(cancelling: Boolean, onCancel: () -> Unit) {
    ActionTextButton(enabled = !cancelling, onClick = onCancel) {
        StateSwap(targetState = cancelling, label = "full backup cancel") { now ->
            Text(stringResource(if (now) R.string.full_backup_cancelling else R.string.cancel))
        }
    }
}

/** A bar for the step; without a known total it runs indefinitely instead of showing a made-up value. */
@Composable
private fun Progress(progress: Float?) {
    if (progress == null) {
        LinearProgressIndicator(Modifier.fillMaxWidth())
    } else {
        val shown by animateFloatAsState(progress.coerceIn(0f, 1f), tween(SHORT_UI_TRANSITION_MS), label = "full backup progress")
        LinearProgressIndicator(progress = { shown }, modifier = Modifier.fillMaxWidth())
    }
}

@Composable
private fun PassphraseField(
    value: String,
    label: Int,
    modifier: Modifier = Modifier,
    error: String? = null,
    imeAction: ImeAction,
    onDone: () -> Unit = {},
    onChange: (String) -> Unit,
) {
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        modifier = modifier.fieldError(error).fillMaxWidth().bringIntoViewOnFocus(),
        label = { Text(stringResource(label)) },
        isError = error != null,
        supportingText = { FieldSupportingText(error) },
        singleLine = true,
        visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false, imeAction = imeAction),
        keyboardActions = KeyboardActions(onDone = { onDone() }),
    )
}
