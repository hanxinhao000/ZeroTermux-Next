package dev.zerotermux.plugins.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import dev.zerotermux.R
import dev.zerotermux.common.ActionTextButton
import dev.zerotermux.common.actionRow
import dev.zerotermux.common.stringResource
import dev.zerotermux.plugins.LocalizedText
import dev.zerotermux.plugins.PanelField
import dev.zerotermux.plugins.PanelFieldType
import dev.zerotermux.plugins.PanelKind
import dev.zerotermux.plugins.PluginCallResult
import dev.zerotermux.plugins.PluginPanelData
import dev.zerotermux.plugins.PluginPanelResult
import dev.zerotermux.plugins.panelFieldDefault
import dev.zerotermux.plugins.panelFieldValue
import kotlinx.coroutines.launch
import dev.zerotermux.plugins.failureId
import androidx.compose.foundation.layout.PaddingValues

/**
 * A plugin panel as a bottom sheet (doc/plugins.md, Panels): [load] fetches the schema's data
 * once, [submit] sends the form values or the tapped list item's id. Both are bound to the
 * script call by the app layer, so this file never touches the data layer.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PluginPanelSheet(
    title: LocalizedText,
    load: suspend () -> PluginPanelResult,
    submit: suspend (Map<String, Any?>) -> PluginCallResult,
    onDismiss: () -> Unit,
    /** Opens a problem report for a failure on the runtime's side, by its failure id; null hides the entry. */
    onReport: ((String) -> Unit)? = null,
) {
    val state = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = state) {
        PluginPanelContent(title.resolve(), load, submit, onDismiss, onReport)
    }
}

@Composable
private fun PluginPanelContent(
    title: String,
    load: suspend () -> PluginPanelResult,
    submit: suspend (Map<String, Any?>) -> PluginCallResult,
    onDismiss: () -> Unit,
    onReport: ((String) -> Unit)?,
) {
    val result by produceState<PluginPanelResult?>(initialValue = null, title) { value = load() }
    val scope = rememberCoroutineScope()
    var submitting by remember { mutableStateOf(false) }
    // The last submit's outcome; the text and its color are resolved where it is drawn.
    var submitResult by remember { mutableStateOf<PluginCallResult?>(null) }

    fun send(values: Map<String, Any?>) {
        if (submitting) return
        submitting = true
        submitResult = null
        scope.launch {
            submitResult = submit(values)
            submitting = false
        }
    }

    Column(
        Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
            .padding(start = 16.dp, end = 16.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(title, style = MaterialTheme.typography.titleMedium)
        when (val loaded = result) {
            null -> PanelLoading()
            PluginPanelResult.Unsupported -> PanelMessage(stringResource(R.string.plugin_script_unsupported))
            is PluginPanelResult.Failed -> {
                PanelMessage(loaded.message ?: stringResource(R.string.plugin_script_failed))
                val failure = loaded.failure
                if (failure != null && onReport != null) {
                    ActionTextButton(onClick = { onReport(failure) }, contentPadding = PaddingValues(vertical = 12.dp)) {
                        Text(stringResource(R.string.problem_report_entry))
                    }
                }
            }
            is PluginPanelResult.Ready -> {
                val panel = loaded.panel
                when (panel.schema.kind) {
                    PanelKind.Form -> PanelForm(panel, submitting, ::send)
                    PanelKind.List -> PanelList(panel, submitting, ::send)
                }
                submitResult?.let { call ->
                    val failed = call is PluginCallResult.Failed || call == PluginCallResult.Unsupported ||
                        (call is PluginCallResult.Responded && !call.response.ok)
                    Text(
                        pluginResultText(call),
                        color = if (failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (submitResult != null && !submitting) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        ActionTextButton(onClick = onDismiss) { Text(stringResource(R.string.close)) }
                        // Only a run that broke down is reported; a plugin's own "failed" answer is not.
                        val broken = submitResult as? PluginCallResult.Failed
                        if (broken != null && onReport != null) {
                            ActionTextButton(onClick = { onReport(broken.kind.failureId) }) {
                                Text(stringResource(R.string.problem_report_entry))
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PanelLoading() {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 24.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CircularProgressIndicator(Modifier.size(20.dp).padding(end = 12.dp), strokeWidth = 2.dp)
        Text(stringResource(R.string.plugin_panel_loading), color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun PanelMessage(text: String) {
    Text(text, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(vertical = 12.dp))
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PanelForm(panel: PluginPanelData, submitting: Boolean, onSubmit: (Map<String, Any?>) -> Unit) {
    var values by remember(panel) {
        mutableStateOf(
            panel.schema.fields.associate { field ->
                field.key to (panelFieldValue(field, panel.values) ?: panelFieldDefault(field))
            },
        )
    }
    panel.schema.fields.forEach { field ->
        when (field.type) {
            PanelFieldType.Text -> OutlinedTextField(
                value = values[field.key] as? String ?: "",
                onValueChange = { values = values + (field.key to it) },
                label = { Text(field.label.resolve()) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            PanelFieldType.Toggle -> ListItem(
                headlineContent = { Text(field.label.resolve()) },
                trailingContent = {
                    Switch(
                        checked = values[field.key] as? Boolean ?: false,
                        onCheckedChange = { values = values + (field.key to it) },
                    )
                },
                colors = ListItemDefaults.colors(containerColor = Color.Transparent),
            )
            PanelFieldType.Choice -> Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(field.label.resolve(), style = MaterialTheme.typography.labelLarge)
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    field.options.forEach { option ->
                        FilterChip(
                            selected = values[field.key] == option.value,
                            onClick = { values = values + (field.key to option.value) },
                            label = { Text(option.label.resolve()) },
                        )
                    }
                }
            }
        }
    }
    Button(
        onClick = { onSubmit(values) },
        enabled = !submitting,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(panel.schema.submitLabel?.resolve() ?: stringResource(R.string.plugin_panel_submit))
    }
}

@Composable
private fun PanelList(panel: PluginPanelData, submitting: Boolean, onSubmit: (Map<String, Any?>) -> Unit) {
    if (panel.items.isEmpty()) {
        PanelMessage(stringResource(R.string.plugin_panel_empty))
        return
    }
    // Bounded so the sheet's own scroll still works; long lists page inside it lazily.
    LazyColumn(Modifier.fillMaxWidth().heightIn(max = 420.dp)) {
        items(panel.items.size) { index ->
            val item = panel.items[index]
            ListItem(
                headlineContent = { Text(item.title) },
                supportingContent = item.subtitle?.let { { Text(it) } },
                modifier = Modifier.fillMaxWidth().actionRow(
                    onClickLabel = item.title,
                    onClick = { if (!submitting) onSubmit(mapOf("item" to item.id)) },
                ),
            )
        }
    }
}
