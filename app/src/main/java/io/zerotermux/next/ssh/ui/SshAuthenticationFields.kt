package io.zerotermux.next.ssh.ui

import androidx.compose.material3.HorizontalDivider
import androidx.compose.foundation.background
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.VisualTransformation
import io.zerotermux.next.ssh.HostKey
import io.zerotermux.next.ssh.HostQuestions
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import io.zerotermux.next.common.keepTogether
import io.zerotermux.next.ssh.SshAuthenticator
import io.zerotermux.next.ssh.SshKey
import io.zerotermux.next.ssh.SshKeyActions
import io.zerotermux.next.ssh.initialStep
import io.zerotermux.next.R
import io.zerotermux.next.common.ActionTextButton
import io.zerotermux.next.common.AppIcon
import io.zerotermux.next.common.SHORT_UI_TRANSITION_MS
import io.zerotermux.next.common.SegmentOption
import io.zerotermux.next.common.SegmentedChoice
import io.zerotermux.next.common.facts
import io.zerotermux.next.common.stringResource
import io.zerotermux.next.ssh.AuthStep
import io.zerotermux.next.ssh.KeyRequest
import io.zerotermux.next.ssh.SshAuthMethod
import io.zerotermux.next.ssh.SshAuthentication
import io.zerotermux.next.ssh.SshHost
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

@Composable
internal fun SshAuthenticationFields(
    selection: SshAuthentication,
    keys: List<SshKey>,
    keyActions: SshKeyActions,
    onSelection: (SshAuthentication) -> Unit,
) {
    var showKeys by rememberSaveable { mutableStateOf(false) }
    var request by rememberSaveable { mutableStateOf<KeyRequest?>(null) }

    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(stringResource(R.string.ssh_authentication), style = MaterialTheme.typography.labelLarge)
        SegmentedChoice(
            options = SshAuthMethod.entries.map {
                SegmentOption(
                    stringResource(it.shortLabel),
                    compactLabel = when (it) {
                        SshAuthMethod.SecurityKey -> "FIDO2"
                        SshAuthMethod.Key -> stringResource(R.string.ssh_auth_key_compact)
                        SshAuthMethod.Password -> null
                    },
                )
            },
            selected = selection.method.ordinal,
            onSelect = { index ->
                val method = SshAuthMethod.entries[index]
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
            val creations = if (securityKey) listOf(KeyRequest.SecurityKey) else listOf(KeyRequest.Generate, KeyRequest.Import)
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
 * Connecting to a host, one step at a time: reaching it and checking its host key, signing in
 * with the chosen method (a passphrase for a protected key; for a security key, connecting it,
 * its PIN and a touch), then answering any questions the host asks. Waiting steps move on by
 * themselves and time out if a security key never responds.
 */
@Composable
internal fun SshAuthenticationDialog(
    host: SshHost,
    /** The key the host signs in with, if any. */
    key: SshKey?,
    step: AuthStep,
    authenticator: SshAuthenticator,
    onStep: (AuthStep) -> Unit,
    /** The person accepted the host key presented on this connection. */
    onTrustHostKey: (HostKey) -> Unit,
    onComplete: () -> Unit,
    onChangeMethod: () -> Unit,
    onClose: () -> Unit,
) {
    val finished = step == AuthStep.Canceled || step == AuthStep.TimedOut
    // The host key and questions come from the host; kept across rotation so a decision is never
    // shown against a key that was not the one presented.
    var presentedAlgorithm by rememberSaveable(host.id) { mutableStateOf("") }
    var presentedFingerprint by rememberSaveable(host.id) { mutableStateOf("") }
    val presented = HostKey(presentedAlgorithm, presentedFingerprint).takeIf { presentedFingerprint.isNotEmpty() }
    var questions by remember(host.id) { mutableStateOf<HostQuestions?>(null) }
    val title = when (step) {
        AuthStep.Connecting -> stringResource(R.string.ssh_connecting)
        AuthStep.HostKeyNew -> stringResource(R.string.ssh_host_key_new)
        AuthStep.HostKeyChanged -> stringResource(R.string.ssh_host_key_changed)
        AuthStep.Passphrase -> stringResource(R.string.ssh_passphrase_prompt)
        AuthStep.ConnectKey -> stringResource(R.string.ssh_fido_connect)
        AuthStep.Pin -> stringResource(R.string.ssh_fido_pin)
        AuthStep.Touch -> stringResource(R.string.ssh_fido_touch)
        AuthStep.SigningIn -> stringResource(R.string.ssh_signing_in)
        AuthStep.Questions -> questions?.name?.takeIf { it.isNotBlank() } ?: stringResource(R.string.ssh_questions_title)
        AuthStep.Canceled -> stringResource(R.string.ssh_auth_canceled)
        AuthStep.TimedOut -> stringResource(R.string.ssh_auth_timed_out)
    }
    val keyName = key?.name.orEmpty()
    val body = when (step) {
        AuthStep.HostKeyNew -> stringResource(R.string.ssh_host_key_new_body)
        AuthStep.HostKeyChanged -> stringResource(R.string.ssh_host_key_changed_body)
        AuthStep.Passphrase -> stringResource(R.string.ssh_passphrase_body, keepTogether(keyName))
        AuthStep.ConnectKey -> stringResource(R.string.ssh_fido_connect_body, keepTogether(keyName))
        AuthStep.Pin -> stringResource(R.string.ssh_fido_pin_body)
        AuthStep.Touch -> stringResource(R.string.ssh_fido_touch_body)
        AuthStep.Canceled, AuthStep.TimedOut -> stringResource(R.string.ssh_auth_ended_body)
        // The host's own instruction, shown as it sent it.
        AuthStep.Questions -> questions?.instruction?.takeIf { it.isNotBlank() }
        AuthStep.Connecting, AuthStep.SigningIn -> null
    }
    var secret by remember(step) { mutableStateOf("") }
    val answers = remember(step, questions) { mutableStateListOf(*Array(questions?.prompts?.size ?: 0) { "" }) }
    var checking by remember(step) { mutableStateOf(false) }
    var wrongSecret by remember(step) { mutableStateOf(false) }
    // A waiting step can run for half a minute; always call the latest values.
    val currentHost by rememberUpdatedState(host)
    val currentKey by rememberUpdatedState(key)
    val currentStep by rememberUpdatedState(step)
    val currentOnStep by rememberUpdatedState(onStep)
    val currentOnComplete by rememberUpdatedState(onComplete)
    val currentAuthenticator by rememberUpdatedState(authenticator)
    val scope = rememberCoroutineScope()

    /** After the host key is settled: the sign-in method's first step, or straight to signing in. */
    fun signIn() {
        currentOnStep(currentHost.authentication.initialStep(currentKey) ?: AuthStep.SigningIn)
    }

    LaunchedEffect(host.id, step) {
        when (step) {
            AuthStep.Connecting -> {
                val offered = currentAuthenticator.hostKey(currentHost)
                presentedAlgorithm = offered.algorithm
                presentedFingerprint = offered.fingerprint
                when (currentHost.hostKey) {
                    null -> currentOnStep(AuthStep.HostKeyNew)
                    offered -> signIn()
                    else -> currentOnStep(AuthStep.HostKeyChanged)
                }
            }
            AuthStep.ConnectKey -> if (withTimeoutOrNull(SECURITY_KEY_TIMEOUT_MS) { currentAuthenticator.keyConnected() } == null) {
                currentOnStep(AuthStep.TimedOut)
            } else {
                currentOnStep(if (currentKey?.pin == true) AuthStep.Pin else AuthStep.Touch)
            }
            AuthStep.Touch -> if (withTimeoutOrNull(SECURITY_KEY_TIMEOUT_MS) { currentAuthenticator.keyTouched() } == null) {
                currentOnStep(AuthStep.TimedOut)
            } else {
                currentOnStep(AuthStep.SigningIn)
            }
            AuthStep.SigningIn -> {
                val asked = currentAuthenticator.questions(currentHost)
                if (asked == null) {
                    currentOnComplete()
                } else {
                    questions = asked
                    currentOnStep(AuthStep.Questions)
                }
            }
            // Questions are not saved across rotation; ask the host again.
            AuthStep.Questions -> if (questions == null) currentOnStep(AuthStep.SigningIn)
            else -> Unit
        }
    }

    /** Checks what was typed; a wrong entry is reported under the fields and cleared for a retry. */
    fun submitSecret(step: AuthStep, onValid: () -> Unit) {
        val entered = secret
        val typedAnswers = answers.toList()
        val checkedKey = key
        if (checking || (step != AuthStep.Questions && checkedKey == null)) return
        checking = true
        scope.launch {
            val accepted = when (step) {
                AuthStep.Passphrase -> currentAuthenticator.checkPassphrase(checkedKey!!, entered)
                AuthStep.Pin -> currentAuthenticator.checkPin(checkedKey!!, entered)
                AuthStep.Questions -> currentAuthenticator.checkAnswers(currentHost, typedAnswers)
                else -> false
            }
            if (currentStep != step) return@launch
            checking = false
            if (accepted) {
                onValid()
            } else {
                secret = ""
                answers.indices.forEach { answers[it] = "" }
                wrongSecret = true
            }
        }
    }

    // The button and the keyboard's Done key submit the same way.
    val canSubmit = !checking && when (step) {
        AuthStep.Passphrase -> secret.isNotEmpty()
        AuthStep.Pin -> secret.length >= 4
        AuthStep.Questions -> answers.isNotEmpty() && answers.all { it.isNotEmpty() }
        else -> false
    }

    fun submit() {
        when (step) {
            AuthStep.Passphrase -> submitSecret(step) { currentOnStep(AuthStep.SigningIn) }
            AuthStep.Pin -> submitSecret(step) { currentOnStep(AuthStep.Touch) }
            AuthStep.Questions -> submitSecret(step) { currentOnComplete() }
            else -> Unit
        }
    }

    fun trustAndContinue() {
        presented?.let(onTrustHostKey)
        signIn()
    }

    // Declining a changed host key ends the attempt without connecting.
    fun dismiss() {
        if (finished || step == AuthStep.HostKeyChanged) onClose() else onStep(AuthStep.Canceled)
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
                    AuthStep.Passphrase, AuthStep.Pin -> SecretField(
                        value = secret,
                        onValueChange = {
                            secret = it
                            // The message was about the previous entry, not the one being typed.
                            wrongSecret = false
                        },
                        label = stringResource(if (step == AuthStep.Pin) R.string.ssh_pin_label else R.string.ssh_passphrase_label),
                        error = if (wrongSecret) {
                            stringResource(if (step == AuthStep.Pin) R.string.ssh_pin_wrong else R.string.ssh_passphrase_wrong)
                        } else null,
                        numeric = step == AuthStep.Pin,
                        last = true,
                        onDone = { if (canSubmit) submit() },
                    )
                    AuthStep.Questions -> questions?.prompts?.forEachIndexed { index, prompt ->
                        SecretField(
                            value = answers.getOrElse(index) { "" },
                            onValueChange = {
                                answers[index] = it
                                wrongSecret = false
                            },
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
                }
            }
        },
        dismissButton = {
            when (step) {
                // Connecting anyway is possible but never the default; it sits on the left in the error color.
                AuthStep.HostKeyChanged -> ActionTextButton(onClick = ::trustAndContinue, contentColor = colors.error) {
                    Text(stringResource(R.string.ssh_host_key_replace))
                }
                else -> ActionTextButton(onClick = ::dismiss) {
                    Text(stringResource(if (finished) R.string.close else R.string.cancel))
                }
            }
        },
        confirmButton = {
            when (step) {
                AuthStep.HostKeyNew -> ActionTextButton(onClick = ::trustAndContinue) {
                    Text(stringResource(R.string.ssh_host_key_trust))
                }
                AuthStep.HostKeyChanged -> ActionTextButton(onClick = onClose) {
                    Text(stringResource(R.string.ssh_host_key_dont_connect))
                }
                AuthStep.Passphrase -> ActionTextButton(enabled = canSubmit, onClick = ::submit) {
                    SecretSubmitLabel(checking, R.string.ssh_unlock)
                }
                AuthStep.Pin, AuthStep.Questions -> ActionTextButton(enabled = canSubmit, onClick = ::submit) {
                    SecretSubmitLabel(checking, R.string.ssh_continue)
                }
                AuthStep.Canceled, AuthStep.TimedOut -> ActionTextButton(
                    onClick = { onStep(AuthStep.Connecting) },
                ) { Text(stringResource(R.string.retry)) }
                AuthStep.Connecting, AuthStep.ConnectKey, AuthStep.Touch, AuthStep.SigningIn -> Unit
            }
        },
    )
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

/** The confirm button's content: a spinner while the typed secret is being checked. */
@Composable
private fun SecretSubmitLabel(checking: Boolean, label: Int) {
    AnimatedContent(
        targetState = checking,
        transitionSpec = { fadeIn(tween(SHORT_UI_TRANSITION_MS)) togetherWith fadeOut(tween(SHORT_UI_TRANSITION_MS)) },
        label = "submit",
    ) { busy ->
        if (busy) {
            CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
        } else {
            Text(stringResource(label))
        }
    }
}

/** How long a waiting step gives the person to connect or touch the key. */
internal const val SECURITY_KEY_TIMEOUT_MS = 30_000L

