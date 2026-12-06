package io.zerotermux.next.ai.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import io.zerotermux.next.R
import io.zerotermux.next.ai.AiConnection
import io.zerotermux.next.ai.AiFormat
import io.zerotermux.next.ai.AiSettings
import io.zerotermux.next.common.CenteredList
import io.zerotermux.next.common.SHORT_UI_TRANSITION_MS
import io.zerotermux.next.common.SectionHeading
import io.zerotermux.next.common.SegmentOption
import io.zerotermux.next.common.SegmentedChoice
import io.zerotermux.next.common.stringResource
import java.net.URI

/**
 * Turns the assistant on and says where it sends requests. The connection fields appear only while
 * it is on; the API key is masked and, once saved, shows as dots until it is replaced.
 */
@Composable
internal fun AiSettingsPage(
    settings: AiSettings,
    onEnabled: (Boolean) -> Unit,
    onSave: (AiConnection) -> Unit,
    modifier: Modifier = Modifier,
) {
    val saved = settings.connection
    var format by rememberSaveable { mutableStateOf(saved?.format ?: AiFormat.OpenAi) }
    val prior = saved?.takeIf { it.format == format }
    var address by rememberSaveable(format) { mutableStateOf(prior?.address ?: format.defaultAddress) }
    var model by rememberSaveable(format) { mutableStateOf(prior?.model.orEmpty()) }
    var apiKey by rememberSaveable(format) { mutableStateOf("") }
    val connection = buildConnection(format, address, model, apiKey.isNotBlank() || prior?.apiKeySet == true)

    CenteredList(modifier) {
        item {
            ListItem(
                modifier = Modifier.toggleable(value = settings.enabled, role = Role.Switch, onValueChange = onEnabled),
                headlineContent = { Text(stringResource(R.string.ai_enable)) },
                supportingContent = { Text(stringResource(R.string.ai_enable_body)) },
                trailingContent = { Switch(checked = settings.enabled, onCheckedChange = null) },
            )
        }
        item {
            AnimatedVisibility(
                visible = settings.enabled,
                enter = fadeIn(tween(SHORT_UI_TRANSITION_MS)) + expandVertically(tween(SHORT_UI_TRANSITION_MS)),
                exit = fadeOut(tween(SHORT_UI_TRANSITION_MS)) + shrinkVertically(tween(SHORT_UI_TRANSITION_MS)),
            ) {
                Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    SectionHeading(
                        stringResource(R.string.ai_connection),
                        modifier = Modifier.padding(top = 12.dp),
                        style = MaterialTheme.typography.titleMedium,
                    )
                    Text(stringResource(R.string.ai_format), style = MaterialTheme.typography.labelLarge)
                    SegmentedChoice(
                        options = AiFormat.entries.map { SegmentOption(stringResource(it.label)) },
                        selected = format.ordinal,
                        onSelect = { format = AiFormat.entries[it] },
                        containerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                    )
                    val input = Modifier.fillMaxWidth()
                    OutlinedTextField(
                        value = address,
                        onValueChange = { address = it.trim() },
                        modifier = input,
                        label = { Text(stringResource(R.string.ai_address)) },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
                    )
                    OutlinedTextField(
                        value = model,
                        onValueChange = { model = it.trim() },
                        modifier = input,
                        label = { Text(stringResource(R.string.ai_model)) },
                        placeholder = { Text(format.modelExample) },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii, autoCorrectEnabled = false),
                    )
                    OutlinedTextField(
                        value = apiKey,
                        onValueChange = { apiKey = it.trim() },
                        modifier = input,
                        label = { Text(stringResource(R.string.ai_api_key)) },
                        placeholder = if (prior?.apiKeySet == true) { { Text("••••••••••••") } } else null,
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
                    )
                    Row(Modifier.fillMaxWidth().padding(top = 4.dp), horizontalArrangement = Arrangement.End) {
                        Button(
                            enabled = connection != null && connection != saved,
                            onClick = { if (connection != null) onSave(connection) },
                            elevation = null,
                        ) {
                            Text(
                                stringResource(
                                    if (connection != null && connection == saved) R.string.ai_saved else R.string.ai_save,
                                ),
                            )
                        }
                    }
                }
            }
        }
    }
}

/** A connection needs an http(s) address with a host, a model name and an API key. */
private fun buildConnection(format: AiFormat, address: String, model: String, apiKeySet: Boolean): AiConnection? {
    val uri = runCatching { URI(address) }.getOrNull() ?: return null
    val scheme = uri.scheme?.lowercase()
    if (scheme != "https" && scheme != "http" || uri.host.isNullOrEmpty() || model.isEmpty() || !apiKeySet) return null
    return AiConnection(format, address, model, apiKeySet = true)
}
