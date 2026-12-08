package io.zerotermux.next.ai.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import io.zerotermux.next.R
import io.zerotermux.next.ai.AiApproval
import io.zerotermux.next.ai.AiCheck
import io.zerotermux.next.ai.AiConnection
import io.zerotermux.next.ai.AiFormat
import io.zerotermux.next.ai.AiSettings
import io.zerotermux.next.ai.isValidAiAddress
import io.zerotermux.next.common.ActionIconButton
import io.zerotermux.next.common.ActionTextButton
import io.zerotermux.next.common.AppIcon
import io.zerotermux.next.common.CenteredList
import io.zerotermux.next.common.ChoiceRow
import io.zerotermux.next.common.HomeGroupHeading
import io.zerotermux.next.common.SHORT_UI_TRANSITION_MS
import io.zerotermux.next.common.SegmentOption
import io.zerotermux.next.common.SegmentedChoice
import io.zerotermux.next.common.StatusGreen
import io.zerotermux.next.common.stringResource
import kotlinx.coroutines.launch

/**
 * The assistant's switch, its connection and what it may send. A saved connection is shown as a
 * summary that can be tested, edited or removed; the form appears only to set one up or change it.
 */
@Composable
internal fun AiSettingsPage(
    settings: AiSettings,
    onEnabled: (Boolean) -> Unit,
    onSendContext: (Boolean) -> Unit,
    onApproval: (AiApproval) -> Unit,
    onSave: (AiConnection, String?) -> Unit,
    onRemove: () -> Unit,
    check: suspend (AiConnection, String?) -> AiCheck,
    loadModels: suspend (AiFormat, String, String?) -> List<String>,
    modifier: Modifier = Modifier,
) {
    var editing by rememberSaveable { mutableStateOf(false) }
    val showForm = editing || settings.connection == null
    val reveal = fadeIn(tween(SHORT_UI_TRANSITION_MS)) + expandVertically(tween(SHORT_UI_TRANSITION_MS))
    val hide = fadeOut(tween(SHORT_UI_TRANSITION_MS)) + shrinkVertically(tween(SHORT_UI_TRANSITION_MS))

    CenteredList(modifier) {
        item(key = "switch") {
            Card {
                ToggleRow(R.string.ai_enable, R.string.ai_enable_body, settings.enabled, onEnabled)
            }
        }
        item(key = "connection") {
            AnimatedVisibility(visible = settings.enabled, enter = reveal, exit = hide) {
                Column {
                    HomeGroupHeading(stringResource(R.string.ai_connection))
                    Card {
                        AnimatedContent(
                            targetState = showForm,
                            transitionSpec = { fadeIn(tween(SHORT_UI_TRANSITION_MS)) togetherWith fadeOut(tween(SHORT_UI_TRANSITION_MS)) },
                            label = "connection",
                        ) { form ->
                            val saved = settings.connection
                            if (form || saved == null) {
                                ConnectionForm(
                                    saved = saved,
                                    check = check,
                                    loadModels = loadModels,
                                    onCancel = if (saved != null) ({ editing = false }) else null,
                                    onSave = { connection, apiKey ->
                                        onSave(connection, apiKey)
                                        editing = false
                                    },
                                )
                            } else {
                                ConnectionSummary(
                                    connection = saved,
                                    check = check,
                                    onEdit = { editing = true },
                                    onRemove = onRemove,
                                )
                            }
                        }
                    }
                }
            }
        }
        item(key = "terminal") {
            AnimatedVisibility(visible = settings.enabled, enter = reveal, exit = hide) {
                Column {
                    HomeGroupHeading(stringResource(R.string.ai_approval))
                    Card {
                        Column(Modifier.selectableGroup().padding(vertical = 4.dp)) {
                            AiApproval.entries.forEach { choice ->
                                ChoiceRow(stringResource(choice.label), selected = settings.approval == choice, onClick = { onApproval(choice) })
                            }
                        }
                    }
                    HomeGroupHeading(stringResource(R.string.ai_in_terminal))
                    Card {
                        ToggleRow(R.string.ai_send_context, R.string.ai_send_context_body, settings.sendContext, onSendContext)
                    }
                }
            }
        }
    }
}

@Composable
private fun Card(content: @Composable () -> Unit) {
    Surface(
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier.fillMaxWidth(),
    ) { content() }
}

@Composable
private fun ToggleRow(title: Int, body: Int, checked: Boolean, onChange: (Boolean) -> Unit) {
    ListItem(
        modifier = Modifier.toggleable(value = checked, role = Role.Switch, onValueChange = onChange),
        headlineContent = { Text(stringResource(title)) },
        supportingContent = { Text(stringResource(body)) },
        trailingContent = { Switch(checked = checked, onCheckedChange = null) },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
    )
}

/** The saved connection at a glance, with its test result once it has been tried. */
@Composable
private fun ConnectionSummary(
    connection: AiConnection,
    check: suspend (AiConnection, String?) -> AiCheck,
    onEdit: () -> Unit,
    onRemove: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var result by remember(connection) { mutableStateOf<CheckState>(CheckState.None) }
    var confirmRemove by rememberSaveable { mutableStateOf(false) }
    Column(Modifier.padding(top = 8.dp, bottom = 4.dp)) {
        InfoRow(stringResource(R.string.ai_format), stringResource(connection.format.label))
        InfoRow(stringResource(R.string.ai_address), connection.address)
        InfoRow(stringResource(R.string.ai_model), connection.model)
        InfoRow(
            stringResource(R.string.ai_api_key),
            stringResource(if (connection.apiKeySet) R.string.ai_key_saved else R.string.ai_key_not_set),
        )
        CheckResult(result, Modifier.padding(horizontal = 16.dp, vertical = 4.dp))
        HorizontalDivider(Modifier.padding(top = 8.dp), color = MaterialTheme.colorScheme.outlineVariant)
        Row(
            // Text buttons have 12 dp inside, so 4 dp here lines their labels up with the 16 dp rows above.
            Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ActionTextButton(onClick = { confirmRemove = true }, contentColor = MaterialTheme.colorScheme.error) {
                Text(stringResource(R.string.ai_remove_connection))
            }
            Box(Modifier.weight(1f))
            ActionTextButton(onClick = onEdit) { Text(stringResource(R.string.ai_edit_connection)) }
            ActionTextButton(
                enabled = result != CheckState.Checking,
                onClick = {
                    result = CheckState.Checking
                    scope.launch { result = CheckState.Done(check(connection, null)) }
                },
            ) { Text(stringResource(R.string.ai_test)) }
        }
    }
    if (confirmRemove) {
        AlertDialog(
            onDismissRequest = { confirmRemove = false },
            title = { Text(stringResource(R.string.ai_remove_title)) },
            text = { Text(stringResource(R.string.ai_remove_body)) },
            dismissButton = { ActionTextButton(onClick = { confirmRemove = false }) { Text(stringResource(R.string.cancel)) } },
            confirmButton = {
                ActionTextButton(
                    onClick = {
                        confirmRemove = false
                        onRemove()
                    },
                    contentColor = MaterialTheme.colorScheme.error,
                ) { Text(stringResource(R.string.ai_remove_connection)) }
            },
        )
    }
}

@Composable
private fun InfoRow(label: String, value: String) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 40.dp).padding(horizontal = 16.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(
            value,
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.bodyMedium.copy(textAlign = androidx.compose.ui.text.style.TextAlign.End),
        )
    }
}

private sealed interface CheckState {
    data object None : CheckState
    data object Checking : CheckState
    data class Done(val result: AiCheck) : CheckState
}

@Composable
private fun CheckResult(state: CheckState, modifier: Modifier = Modifier) {
    AnimatedContent(
        targetState = state,
        transitionSpec = { fadeIn(tween(SHORT_UI_TRANSITION_MS)) togetherWith fadeOut(tween(SHORT_UI_TRANSITION_MS)) },
        label = "check result",
        modifier = modifier,
    ) { shown ->
        Row(
            Modifier.heightIn(min = if (shown == CheckState.None) 0.dp else 32.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            when (shown) {
                CheckState.None -> Unit
                CheckState.Checking -> {
                    CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                    Text(stringResource(R.string.ai_testing), style = MaterialTheme.typography.bodyMedium)
                }
                is CheckState.Done -> when (val result = shown.result) {
                    is AiCheck.Reachable -> {
                        Box(Modifier.size(8.dp).background(StatusGreen, CircleShape))
                        Text(stringResource(R.string.ai_check_ok, result.latencyMs), style = MaterialTheme.typography.bodyMedium)
                    }
                    is AiCheck.Failed -> Text(
                        stringResource(result.failure.label),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        }
    }
}

/** Setting up or changing the connection. Saving keeps the key already stored when the key field is left empty. */
@Composable
private fun ConnectionForm(
    saved: AiConnection?,
    check: suspend (AiConnection, String?) -> AiCheck,
    loadModels: suspend (AiFormat, String, String?) -> List<String>,
    onCancel: (() -> Unit)?,
    onSave: (AiConnection, String?) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var format by rememberSaveable { mutableStateOf(saved?.format ?: AiFormat.OpenAi) }
    val prior = saved?.takeIf { it.format == format }
    var address by rememberSaveable(format) { mutableStateOf(prior?.address ?: format.defaultAddress) }
    var model by rememberSaveable(format) { mutableStateOf(prior?.model.orEmpty()) }
    // The key must not end up in saved instance state, so it uses remember rather than rememberSaveable.
    var apiKey by remember(format) { mutableStateOf("") }
    var showKey by rememberSaveable { mutableStateOf(false) }
    var models by remember(format, address) { mutableStateOf<List<String>?>(null) }
    var loadingModels by remember(format) { mutableStateOf(false) }
    var showModels by remember { mutableStateOf(false) }
    var result by remember(format, address, model, apiKey) { mutableStateOf<CheckState>(CheckState.None) }
    val addressValid = isValidAiAddress(address)
    val connection = if (addressValid && model.isNotEmpty() && (apiKey.isNotEmpty() || prior?.apiKeySet == true)) {
        AiConnection(format, address, model, apiKeySet = true)
    } else {
        null
    }

    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(stringResource(R.string.ai_format), style = MaterialTheme.typography.labelLarge)
            SegmentedChoice(
                options = AiFormat.entries.map { SegmentOption(stringResource(it.label)) },
                selected = format.ordinal,
                onSelect = { format = AiFormat.entries[it] },
                containerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
            )
            AnimatedContent(
                targetState = format,
                transitionSpec = { fadeIn(tween(SHORT_UI_TRANSITION_MS)) togetherWith fadeOut(tween(SHORT_UI_TRANSITION_MS)) },
                label = "format description",
            ) { shown ->
                Text(
                    stringResource(shown.description),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        OutlinedTextField(
            value = address,
            onValueChange = { address = it.trim() },
            modifier = Modifier.fillMaxWidth(),
            label = { Text(stringResource(R.string.ai_address)) },
            isError = address.isNotEmpty() && !addressValid,
            supportingText = if (address.isNotEmpty() && !addressValid) {
                { Text(stringResource(R.string.ai_address_invalid)) }
            } else {
                null
            },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
        )
        Box {
            OutlinedTextField(
                value = model,
                onValueChange = { model = it.trim() },
                modifier = Modifier.fillMaxWidth(),
                label = { Text(stringResource(R.string.ai_model)) },
                placeholder = { Text(format.modelExample) },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii, autoCorrectEnabled = false),
                trailingIcon = {
                    if (loadingModels) {
                        CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                    } else {
                        ActionIconButton(
                            enabled = addressValid,
                            onClick = {
                                if (models != null) {
                                    showModels = true
                                } else {
                                    loadingModels = true
                                    val requested = format
                                    val requestedAddress = address
                                    val typedKey = apiKey.takeIf { it.isNotEmpty() }
                                    scope.launch {
                                        val found = loadModels(requested, requestedAddress, typedKey)
                                        // The format or address may have changed while the request was out; its list no longer applies.
                                        if (format == requested && address == requestedAddress) {
                                            models = found
                                            showModels = true
                                        }
                                        loadingModels = false
                                    }
                                }
                            },
                        ) { AppIcon(R.drawable.ic_expand_more, description = stringResource(R.string.ai_choose_model)) }
                    }
                },
            )
            DropdownMenu(expanded = showModels, onDismissRequest = { showModels = false }) {
                models.orEmpty().forEach { name ->
                    DropdownMenuItem(
                        text = { Text(name) },
                        trailingIcon = if (name == model) { { AppIcon(R.drawable.ic_check) } } else null,
                        onClick = {
                            model = name
                            showModels = false
                        },
                    )
                }
            }
        }
        OutlinedTextField(
            value = apiKey,
            onValueChange = { apiKey = it.trim() },
            modifier = Modifier.fillMaxWidth(),
            label = { Text(stringResource(R.string.ai_api_key)) },
            placeholder = if (prior?.apiKeySet == true) { { Text("••••••••••••") } } else null,
            singleLine = true,
            visualTransformation = if (showKey) VisualTransformation.None else PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
            trailingIcon = {
                ActionIconButton(onClick = { showKey = !showKey }) {
                    AppIcon(
                        if (showKey) R.drawable.ic_visibility_off else R.drawable.ic_visibility,
                        description = stringResource(if (showKey) R.string.ai_hide_key else R.string.ai_show_key),
                    )
                }
            },
        )
        CheckResult(result)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
            if (onCancel != null) {
                ActionTextButton(onClick = onCancel) { Text(stringResource(R.string.cancel)) }
            }
            ActionTextButton(
                enabled = connection != null && result != CheckState.Checking,
                onClick = {
                    val target = connection ?: return@ActionTextButton
                    result = CheckState.Checking
                    scope.launch { result = CheckState.Done(check(target, apiKey.takeIf { it.isNotEmpty() })) }
                },
            ) { Text(stringResource(R.string.ai_test)) }
            Button(
                enabled = connection != null && connection != saved,
                onClick = {
                    if (connection != null) onSave(connection, apiKey.takeIf { it.isNotEmpty() })
                },
                elevation = null,
                modifier = Modifier.padding(start = 8.dp),
            ) { Text(stringResource(R.string.ai_save)) }
        }
    }
}
