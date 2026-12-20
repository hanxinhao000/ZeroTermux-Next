package dev.zerotermux.terminal

import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.zerotermux.R
import dev.zerotermux.common.ActionTextButton
import dev.zerotermux.common.AppActionRow
import dev.zerotermux.common.AppIcon
import dev.zerotermux.common.INLINE_ICON_SIZE
import dev.zerotermux.common.Reveal
import dev.zerotermux.common.SHORT_UI_TRANSITION_MS
import dev.zerotermux.common.SectionHeading
import dev.zerotermux.common.StateSwap
import dev.zerotermux.common.TRAILING_ICON_SIZE
import dev.zerotermux.common.actionRow
import dev.zerotermux.common.appBottomSheetInsets
import dev.zerotermux.common.facts
import dev.zerotermux.common.keepTogether
import dev.zerotermux.common.pluralStringResource
import dev.zerotermux.common.stringResource
import dev.zerotermux.plugins.LocalizedText
import dev.zerotermux.plugins.region.CallMarkKind
import dev.zerotermux.plugins.region.RegionContracts
import dev.zerotermux.plugins.region.RegionId
import dev.zerotermux.plugins.region.SessionPluginAction
import dev.zerotermux.plugins.region.SessionPluginEntry
import dev.zerotermux.plugins.region.SessionPluginMarks
import dev.zerotermux.plugins.regionLabelRes
import dev.zerotermux.plugins.ui.resolve

/**
 * The plugin mark on top of a terminal page (plan E7, protocol 3, 6.10): shown whenever a
 * plugin changes or reads the session, drawn by the app outside the layout so no layout can
 * remove it. It says how many plugins act, keeps a dot lit while one reads the terminal's
 * content, and opens the list of what each does. While the original output is on screen it
 * says so and offers the way back.
 */
@Composable
internal fun SessionPluginMarkBar(
    marks: SessionPluginMarks,
    names: Map<String, LocalizedText>,
    showingOriginal: Boolean,
    onOpen: () -> Unit,
    onShowChanged: () -> Unit,
    modifier: Modifier = Modifier,
) {
    // The bar fades out over its last content instead of collapsing to an empty strip.
    var last by remember { mutableStateOf(marks) }
    SideEffect { if (marks.visible) last = marks }
    Reveal(visible = marks.visible, modifier = modifier, label = "plugin mark") {
        Surface(color = MaterialTheme.colorScheme.secondaryContainer, contentColor = MaterialTheme.colorScheme.onSecondaryContainer) {
            val shown = if (marks.visible) marks else last
            StateSwap(
                targetState = showingOriginal,
                modifier = Modifier.fillMaxWidth().statusBarsPadding(),
                label = "plugin mark original",
            ) { original ->
                if (original) {
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(start = 16.dp, end = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            stringResource(R.string.terminal_original_shown),
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite },
                        )
                        ActionTextButton(onClick = onShowChanged) { Text(stringResource(R.string.terminal_original_back)) }
                    }
                } else {
                    MarkSummary(shown, names, onOpen)
                }
            }
        }
    }
}

@Composable
private fun MarkSummary(marks: SessionPluginMarks, names: Map<String, LocalizedText>, onOpen: () -> Unit) {
    val first = marks.entries.first().pluginId
    val summary = if (marks.entries.size == 1) {
        stringResource(R.string.terminal_plugins_one, keepTogether(names[first]?.resolve() ?: first))
    } else {
        stringResource(R.string.terminal_plugins_many, marks.entries.size)
    }
    Row(
        Modifier
            .fillMaxWidth()
            .actionRow(onClickLabel = stringResource(R.string.terminal_plugins_open), onClick = onOpen)
            .heightIn(min = 48.dp)
            .padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        AppIcon(R.drawable.ic_plugins, Modifier.size(INLINE_ICON_SIZE))
        Text(
            summary,
            style = MaterialTheme.typography.bodyMedium,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        ReadingDot(marks.reading)
        AppIcon(R.drawable.ic_chevron, Modifier.size(TRAILING_ICON_SIZE))
    }
}

/** The dot that stays lit while a plugin reads the terminal's content; it takes no space while none does. */
@Composable
private fun ReadingDot(reading: Boolean) {
    val description = stringResource(R.string.terminal_plugins_reading)
    Reveal(visible = reading, label = "reading dot") {
        Box(
            Modifier
                .size(10.dp)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.error)
                .semantics { contentDescription = description },
        )
    }
}

/** What each plugin does in the session, with the pause for this session only and the way to the original output. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SessionPluginSheet(
    marks: SessionPluginMarks,
    names: Map<String, LocalizedText>,
    canShowOriginal: Boolean,
    onShowOriginal: () -> Unit,
    onPause: (String) -> Unit,
    onResume: (String) -> Unit,
    onOpenCall: (RegionId, String) -> Unit,
    onDismiss: () -> Unit,
) {
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        contentWindowInsets = appBottomSheetInsets,
    ) {
        Column(
            Modifier.padding(start = 16.dp, end = 16.dp, bottom = 16.dp).animateContentSize(tween(SHORT_UI_TRANSITION_MS)),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            SectionHeading(
                stringResource(R.string.terminal_plugins_title),
                modifier = Modifier.padding(start = 16.dp),
                style = MaterialTheme.typography.titleMedium,
            )
            marks.entries.forEach { entry ->
                key(entry.pluginId) {
                    PluginEntryBlock(
                        entry = entry,
                        name = names[entry.pluginId]?.resolve() ?: entry.pluginId,
                        onPause = { onPause(entry.pluginId) },
                        onResume = { onResume(entry.pluginId) },
                        onOpenCall = onOpenCall,
                    )
                }
            }
            Reveal(visible = canShowOriginal, label = "show original") {
                AppActionRow(
                    label = stringResource(R.string.terminal_show_original),
                    supporting = stringResource(R.string.terminal_show_original_hint),
                    onClick = onShowOriginal,
                )
            }
        }
    }
}

@Composable
private fun PluginEntryBlock(
    entry: SessionPluginEntry,
    name: String,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onOpenCall: (RegionId, String) -> Unit,
) {
    Column(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth().padding(start = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(name, style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium))
                StateSwap(targetState = entry.paused, label = "plugin paused here") { paused ->
                    if (paused) {
                        Text(
                            stringResource(R.string.terminal_plugin_paused),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
            val description = stringResource(
                if (entry.paused) R.string.terminal_plugin_resume_in else R.string.terminal_plugin_pause_in,
                keepTogether(name),
            )
            ActionTextButton(
                onClick = if (entry.paused) onResume else onPause,
                modifier = Modifier.semantics { contentDescription = description },
            ) { Text(stringResource(if (entry.paused) R.string.plugin_resume else R.string.terminal_plugin_pause)) }
        }
        entry.actions.forEach { action ->
            val text = actionText(action)
            val call = (action as? SessionPluginAction.Opened)
            if (call == null) {
                Text(
                    text,
                    modifier = Modifier.padding(start = 16.dp, top = 2.dp, bottom = 2.dp),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                AppActionRow(
                    label = text,
                    supporting = facts(stringResource(R.string.plugin_mark_open)),
                    onClick = { onOpenCall(SESSION_OPEN, call.invocation) },
                    trailing = { AppIcon(R.drawable.ic_chevron, Modifier.size(TRAILING_ICON_SIZE)) },
                )
            }
        }
    }
}

@Composable
private fun actionText(action: SessionPluginAction): String = when (action) {
    is SessionPluginAction.Opened -> stringResource(
        if (action.kind == CallMarkKind.Provided) R.string.terminal_plugin_opened_provided else R.string.terminal_plugin_opened_adjusted,
    )
    is SessionPluginAction.Changes -> stringResource(R.string.terminal_plugin_changes, stringResource(regionLabelRes(action.region)))
    is SessionPluginAction.InputRewritten -> pluralStringResource(R.plurals.terminal_plugin_input_rewritten, action.count, action.count)
    is SessionPluginAction.InputCancelled -> pluralStringResource(R.plurals.terminal_plugin_input_cancelled, action.count, action.count)
    is SessionPluginAction.OutputRewritten -> pluralStringResource(R.plurals.terminal_plugin_output_rewritten, action.count, action.count)
    SessionPluginAction.Reads -> stringResource(R.string.terminal_plugin_reads)
}

private val SESSION_OPEN = RegionContracts.SessionOpen.id
