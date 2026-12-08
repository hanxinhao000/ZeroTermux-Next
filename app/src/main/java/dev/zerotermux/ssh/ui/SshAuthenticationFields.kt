package dev.zerotermux.ssh.ui

import androidx.compose.material3.HorizontalDivider
import androidx.compose.foundation.background
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.VisualTransformation
import dev.zerotermux.ssh.HostKey
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import dev.zerotermux.common.keepTogether
import dev.zerotermux.ssh.SshAuthFlow
import dev.zerotermux.ssh.SshConnectException
import dev.zerotermux.ssh.SshKey
import dev.zerotermux.ssh.SshKeyActions
import dev.zerotermux.R
import dev.zerotermux.common.ActionTextButton
import dev.zerotermux.common.AppIcon
import dev.zerotermux.common.SegmentOption
import dev.zerotermux.common.SegmentedChoice
import dev.zerotermux.common.facts
import dev.zerotermux.common.stringResource
import dev.zerotermux.ssh.AuthStep
import dev.zerotermux.ssh.KeyRequest
import dev.zerotermux.ssh.SshAuthMethod
import dev.zerotermux.ssh.SshAuthentication
import dev.zerotermux.ssh.SshHost
import dev.zerotermux.ssh.offeredAuthMethods

@Composable
internal fun SshAuthenticationFields(
    selection: SshAuthentication,
    keys: List<SshKey>,
    keyActions: SshKeyActions,
    /** Whether security-key sign-in can run here; only the mock's hosts support it. */
    securityKeyAuth: Boolean,
    onSelection: (SshAuthentication) -> Unit,
) {
    var showKeys by rememberSaveable { mutableStateOf(false) }
    var request by rememberSaveable { mutableStateOf<KeyRequest?>(null) }
    val methods = offeredAuthMethods(securityKeyAuth, selection.method)

    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(stringResource(R.string.ssh_authentication), style = MaterialTheme.typography.labelLarge)
        SegmentedChoice(
            options = methods.map {
                SegmentOption(
                    stringResource(it.shortLabel),
                    compactLabel = when (it) {
                        SshAuthMethod.SecurityKey -> "FIDO2"
                        SshAuthMethod.Key -> stringResource(R.string.ssh_auth_key_compact)
                        SshAuthMethod.Password -> null
                    },
                )
            },
            selected = methods.indexOf(selection.method),
            onSelect = { index ->
                val method = methods[index]
                if (method != selection.method) onSelection(SshAuthentication(method))
            },
            containerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
        )
        if (selection.method == SshAuthMethod.Password) {
            Text(
                stringResource(R.string.ssh_password_preview),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            val securityKey = selection.method == SshAuthMethod.SecurityKey
            val choices = keys.filter { it.type.securityKey == securityKey }
            val creations = when {
                securityKey -> if (securityKeyAuth) listOf(KeyRequest.SecurityKey) else emptyList()
                else -> listOf(KeyRequest.Generate, KeyRequest.Import)
            }
            val chosen = keys.find { it.id == selection.keyId }
            Box {
                // Text starts at the same left edge as the fields above it.
                ActionTextButton(
                    onClick = { showKeys = true },
                    contentPadding = PaddingValues(start = 0.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
                ) {
                    Text(chosen?.name ?: stringResource(R.string.ssh_choose_key))
                    AppIcon(R.drawable.ic_expand_more, modifier = Modifier.padding(start = 4.dp))
                }
                DropdownMenu(expanded = showKeys, onDismissRequest = { showKeys = false }) {
                    choices.forEach { key ->
                        DropdownMenuItem(
                            text = {
                                Column {
                                    Text(key.name)
                                    Text(
                                        key.summary(),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            },
                            leadingIcon = { SshKeyIcon(key, size = 32.dp) },
                            onClick = {
                                showKeys = false
                                onSelection(selection.copy(keyId = key.id))
                            },
                        )
                    }
                    if (choices.isNotEmpty()) HorizontalDivider()
                    creations.forEach { creation ->
                        DropdownMenuItem(
                            text = { Text(stringResource(creation.label)) },
                            leadingIcon = { AppIcon(creation.icon) },
                            onClick = {
                                showKeys = false
                                request = creation
                            },
                        )
                    }
                }
            }
        }
    }

    SshKeyCreation(request, keyActions) { key ->
        request = null
        if (key != null) onSelection(selection.copy(keyId = key.id))
    }
}

/**
 * Connecting to a host, one step at a time, driven by [flow]'s state instead of the dialog's
 * own timers: the backend reports each step — the host key to check, the password, passphrase,
 * PIN or questions to answer, or why the attempt failed — and the dialog's fields answer back
 * through the flow. Waiting steps move on by themselves; a security key that never responds
 * ends the attempt as [AuthStep.TimedOut].
 */
@Composable
internal fun SshAuthenticationDialog(
    host: SshHost,
    /** The key the host signs in with, if any. */
    key: SshKey?,
    flow: SshAuthFlow,
    onComplete: () -> Unit,
    onChangeMethod: () -> Unit,
    onClose: () -> Unit,
    /** Shown on the failure step only; null when the build has no report endpoint. */
    onSendReport: ((SshConnectException.Kind?) -> Unit)? = null,
) {
    val auth by flow.state.collectAsStateWithLifecycle()
    val step = auth.step
    val presented = auth.presented
    val questions = auth.questions
    val wrongSecret = auth.wrongSecret
    val finished = authStepFinished(step)
    val title = when (step) {
        AuthStep.Connecting -> stringResource(R.string.ssh_connecting)
        AuthStep.HostKeyNew -> stringResource(R.string.ssh_host_key_new)
        AuthStep.HostKeyChanged -> stringResource(R.string.ssh_host_key_changed)
        AuthStep.Password -> stringResource(R.string.ssh_auth_password)
        AuthStep.Passphrase -> stringResource(R.string.ssh_passphrase_prompt)
        AuthStep.ConnectKey -> stringResource(R.string.ssh_fido_connect)
        AuthStep.Pin -> stringResource(R.string.ssh_fido_pin)
        AuthStep.Touch -> stringResource(R.string.ssh_fido_touch)
        AuthStep.SigningIn -> stringResource(R.string.ssh_signing_in)
        AuthStep.Questions -> questions?.name?.takeIf { it.isNotBlank() } ?: stringResource(R.string.ssh_questions_title)
        AuthStep.Canceled -> stringResource(R.string.ssh_auth_canceled)
        AuthStep.TimedOut -> stringResource(R.string.ssh_auth_timed_out)
        AuthStep.Failed -> stringResource(R.string.ssh_auth_failed)
    }
    // A passphrase prompt may belong to a fallback key, not the host's configured one.
    val keyName = auth.keyName ?: key?.name.orEmpty()
    val body = when (step) {
        AuthStep.HostKeyNew -> stringResource(R.string.ssh_host_key_new_body)
        AuthStep.HostKeyChanged -> stringResource(R.string.ssh_host_key_changed_body)
        AuthStep.Password -> stringResource(R.string.ssh_password_body, keepTogether(host.username))
        AuthStep.Passphrase -> stringResource(R.string.ssh_passphrase_body, keepTogether(keyName))
        AuthStep.ConnectKey -> stringResource(R.string.ssh_fido_connect_body, keepTogether(keyName))
        AuthStep.Pin -> stringResource(R.string.ssh_fido_pin_body)
        AuthStep.Touch -> stringResource(R.string.ssh_fido_touch_body)
        AuthStep.Canceled, AuthStep.TimedOut -> stringResource(R.string.ssh_auth_ended_body)
        AuthStep.Failed -> stringResource(auth.failure?.body ?: R.string.ssh_auth_failed_connect)
        // The host's own instruction, shown as it sent it.
        AuthStep.Questions -> questions?.instruction?.takeIf { it.isNotBlank() }
        AuthStep.Connecting, AuthStep.SigningIn -> null
    }
    // Every emission is a new round: typed secrets and answers never carry into the next step.
    var secret by remember(auth.round) { mutableStateOf("") }
    val answers = remember(auth.round, questions) { mutableStateListOf(*Array(questions?.prompts?.size ?: 0) { "" }) }
    val currentOnComplete by rememberUpdatedState(onComplete)
    LaunchedEffect(auth.succeeded) {
        if (auth.succeeded) currentOnComplete()
    }

    // The button and the keyboard's Done key answer the same way.
    val canSubmit = when (step) {
        AuthStep.Password, AuthStep.Passphrase -> secret.isNotEmpty()
        AuthStep.Pin -> secret.length >= 4
        AuthStep.Questions -> answers.isNotEmpty() && answers.all { it.isNotEmpty() }
        else -> false
    }

    fun submit() {
        when (step) {
            AuthStep.Password, AuthStep.Passphrase, AuthStep.Pin -> flow.submitSecret(secret)
            AuthStep.Questions -> flow.submitAnswers(answers.toList())
            else -> Unit
        }
    }

    // Walking away abandons the attempt: onClose drops the flow, so a cancel the person chose
    // closes the dialog instead of landing on the ended page, which is only for endings the
    // flow reports on its own, like a security key that never answered. A passphrase prompt is
    // different: declining it skips that one key and the attempt moves to the next.
    fun dismiss() {
        if (step == AuthStep.Passphrase) flow.skipSecret() else onClose()
    }

    val colors = MaterialTheme.colorScheme
    AlertDialog(
        onDismissRequest = ::dismiss,
        title = { Text(title, color = if (step == AuthStep.HostKeyChanged) colors.error else Color.Unspecified) },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(host.endpoint(), color = colors.onSurfaceVariant)
                body?.let { Text(it) }
                when (step) {
                    AuthStep.HostKeyNew -> presented?.let { HostKeyBox(it) }
                    AuthStep.HostKeyChanged -> {
                        host.hostKey?.let { HostKeyBox(it, label = stringResource(R.string.ssh_host_key_previous)) }
                        presented?.let { HostKeyBox(it, label = stringResource(R.string.ssh_host_key_current)) }
                    }
                    AuthStep.Password, AuthStep.Passphrase, AuthStep.Pin -> SecretField(
                        value = secret,
                        onValueChange = {
                            secret = it
                            // The message was about the previous entry, not the one being typed.
                        },
                        label = stringResource(
                            when (step) {
                                AuthStep.Pin -> R.string.ssh_pin_label
                                AuthStep.Password -> R.string.ssh_auth_password
                                else -> R.string.ssh_passphrase_label
                            },
                        ),
                        error = if (wrongSecret) {
                            stringResource(
                                when (step) {
                                    AuthStep.Pin -> R.string.ssh_pin_wrong
                                    AuthStep.Password -> R.string.ssh_password_wrong
                                    else -> R.string.ssh_passphrase_wrong
                                },
                            )
                        } else null,
                        numeric = step == AuthStep.Pin,
                        last = true,
                        onDone = { if (canSubmit) submit() },
                    )
                    AuthStep.Questions -> questions?.prompts?.forEachIndexed { index, prompt ->
                        SecretField(
                            value = answers.getOrElse(index) { "" },
                            onValueChange = { answers[index] = it },
                            // Prompts usually end with ": ", which reads oddly as a field label.
                            label = prompt.text.trim().removeSuffix(":"),
                            error = if (wrongSecret && index == answers.lastIndex) stringResource(R.string.ssh_answers_wrong) else null,
                            hidden = !prompt.echo,
                            last = index == answers.lastIndex,
                            onDone = { if (canSubmit) submit() },
                        )
                    }
                    else -> Unit
                }
                if (step == AuthStep.Connecting || step == AuthStep.ConnectKey || step == AuthStep.Touch || step == AuthStep.SigningIn) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                }
                if (finished) {
                    ActionTextButton(onClick = onChangeMethod) { Text(stringResource(R.string.ssh_change_method)) }
                    if (step == AuthStep.Failed) {
                        onSendReport?.let { report ->
                            ActionTextButton(onClick = { report(auth.failure) }) {
                                Text(stringResource(R.string.problem_report_entry))
                            }
                        }
                    }
                }
            }
        },
        dismissButton = {
            when (step) {
                // Connecting anyway is possible but never the default; it sits on the left in the error color.
                AuthStep.HostKeyChanged -> ActionTextButton(onClick = { flow.trustHostKey() }, contentColor = colors.error) {
                    Text(stringResource(R.string.ssh_host_key_replace))
                }
                else -> ActionTextButton(onClick = ::dismiss) {
                    Text(stringResource(if (finished) R.string.close else R.string.cancel))
                }
            }
        },
        confirmButton = {
            when (step) {
                AuthStep.HostKeyNew -> ActionTextButton(onClick = { flow.trustHostKey() }) {
                    Text(stringResource(R.string.ssh_host_key_trust))
                }
                AuthStep.HostKeyChanged -> ActionTextButton(onClick = onClose) {
                    Text(stringResource(R.string.ssh_host_key_dont_connect))
                }
                AuthStep.Password, AuthStep.Passphrase -> ActionTextButton(enabled = canSubmit, onClick = ::submit) {
                    Text(stringResource(if (step == AuthStep.Password) R.string.ssh_continue else R.string.ssh_unlock))
                }
                AuthStep.Pin, AuthStep.Questions -> ActionTextButton(enabled = canSubmit, onClick = ::submit) {
                    Text(stringResource(R.string.ssh_continue))
                }
                AuthStep.Canceled, AuthStep.TimedOut, AuthStep.Failed -> ActionTextButton(
                    onClick = { flow.retry() },
                ) { Text(stringResource(R.string.retry)) }
                AuthStep.Connecting, AuthStep.ConnectKey, AuthStep.Touch, AuthStep.SigningIn -> Unit
            }
        },
    )
}

/** The steps an attempt can end on by itself; the dialog shows them with Close or Retry. */
internal fun authStepFinished(step: AuthStep): Boolean =
    step == AuthStep.Canceled || step == AuthStep.TimedOut || step == AuthStep.Failed

/** The sentence a failed attempt ends with, per [SshConnectException.Kind]. */
private val SshConnectException.Kind.body: Int
    get() = when (this) {
        SshConnectException.Kind.Connect -> R.string.ssh_auth_failed_connect
        SshConnectException.Kind.HostKeyRefused -> R.string.ssh_auth_failed_hostkey
        SshConnectException.Kind.AuthFailed -> R.string.ssh_auth_failed_auth
        SshConnectException.Kind.Session -> R.string.ssh_auth_failed_session
    }

/** A host key as people compare it, in a monospace box so each character can be checked. */
@Composable
private fun HostKeyBox(key: HostKey, label: String? = null) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        label?.let { Text(it, style = MaterialTheme.typography.labelLarge) }
        Text(
            key.algorithm + "\n" + key.fingerprint,
            modifier = Modifier.fillMaxWidth()
                .background(MaterialTheme.colorScheme.surfaceContainerHighest, RoundedCornerShape(8.dp))
                .padding(horizontal = 12.dp, vertical = 10.dp),
            style = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
        )
    }
}

/** A field for something typed while connecting: a passphrase, a PIN or an answer to the host. */
@Composable
private fun SecretField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    error: String?,
    last: Boolean,
    onDone: () -> Unit,
    numeric: Boolean = false,
    hidden: Boolean = true,
) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        modifier = Modifier.fillMaxWidth(),
        label = { Text(label) },
        isError = error != null,
        supportingText = error?.let { { Text(it) } },
        keyboardOptions = KeyboardOptions(
            keyboardType = when {
                numeric -> KeyboardType.NumberPassword
                hidden -> KeyboardType.Password
                else -> KeyboardType.Text
            },
            imeAction = if (last) ImeAction.Done else ImeAction.Next,
        ),
        keyboardActions = KeyboardActions(onDone = { onDone() }),
        visualTransformation = if (hidden) PasswordVisualTransformation() else VisualTransformation.None,
        singleLine = true,
    )
}

