package dev.zerotermux.plugins.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.zerotermux.R
import dev.zerotermux.common.AppActionRow
import dev.zerotermux.common.AppIcon
import dev.zerotermux.common.Reveal
import dev.zerotermux.common.SectionHeading
import dev.zerotermux.common.TRAILING_ICON_SIZE
import dev.zerotermux.common.appBottomSheetInsets
import dev.zerotermux.common.keepTogether
import dev.zerotermux.common.stringResource
import dev.zerotermux.plugins.LocalizedText
import dev.zerotermux.plugins.region.CallMark
import dev.zerotermux.plugins.region.CallMarkKind
import dev.zerotermux.plugins.region.RegionId
import dev.zerotermux.plugins.regionLabelRes
import dev.zerotermux.plugins.runs.PluginHookTrace

/**
 * What a plugin did to a result, in words, for the place the result shows (plan E7): the plugin
 * adjusted it, provided it in the app's place, or stopped it. [reason] is the plugin's own
 * word for a stop, when it gave a usable one.
 */
@Composable
internal fun pluginMarkText(kind: CallMarkKind, pluginNames: List<String>, reason: String?): String {
    val first = keepTogether(pluginNames.first())
    return when (kind) {
        CallMarkKind.Adjusted ->
            if (pluginNames.size == 1) stringResource(R.string.plugin_mark_adjusted, first) else stringResource(R.string.plugin_mark_adjusted_many, pluginNames.size)
        CallMarkKind.Provided -> stringResource(R.string.plugin_trace_provided, first)
        CallMarkKind.Blocked ->
            if (reason.isNullOrBlank()) stringResource(R.string.plugin_trace_blocked, first) else stringResource(R.string.plugin_trace_blocked_reason, first, reason)
    }
}

/** A row that says which plugins changed the latest call of a region and opens what they changed. */
@Composable
internal fun PluginMarkRow(
    mark: CallMark,
    names: Map<String, LocalizedText>,
    onOpen: () -> Unit,
    modifier: Modifier = Modifier,
) {
    AppActionRow(
        label = pluginMarkText(mark.kind, mark.plugins.map { names[it]?.resolve() ?: it }, mark.reason),
        supporting = stringResource(regionLabelRes(mark.region)),
        onClick = onOpen,
        onClickLabel = stringResource(R.string.plugin_mark_open),
        modifier = modifier,
        trailing = { AppIcon(R.drawable.ic_chevron, Modifier.size(TRAILING_ICON_SIZE)) },
    )
}

/**
 * The record of one call: each plugin that took part, what it did, and the fields it changed
 * before and after. [load] reads the call from the trace store; null when the call aged out.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PluginCallSheet(
    region: RegionId,
    invocation: String,
    load: suspend (RegionId, String) -> PluginHookTrace?,
    names: Map<String, LocalizedText>,
    onDismiss: () -> Unit,
) {
    var trace by remember(invocation) { mutableStateOf<PluginHookTrace?>(null) }
    var loaded by remember(invocation) { mutableStateOf(false) }
    LaunchedEffect(region, invocation) {
        trace = load(region, invocation)
        loaded = true
    }
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        contentWindowInsets = appBottomSheetInsets,
    ) {
        Column(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 16.dp)) {
            SectionHeading(
                stringResource(regionLabelRes(region)),
                modifier = Modifier.padding(start = 16.dp),
                style = MaterialTheme.typography.titleMedium,
            )
            Reveal(visible = loaded && trace == null, label = "call gone") {
                Text(
                    stringResource(R.string.plugin_mark_gone),
                    modifier = Modifier.padding(start = 16.dp, top = 8.dp),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            trace?.let { TraceDetails(it, names) }
        }
    }
}
