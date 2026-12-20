package dev.zerotermux.plugins.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.zerotermux.R
import dev.zerotermux.common.ActionTextButton
import dev.zerotermux.common.AppActionRow
import dev.zerotermux.common.AppIcon
import dev.zerotermux.common.AppInfoRow
import dev.zerotermux.common.Reveal
import dev.zerotermux.common.SHORT_UI_TRANSITION_MS
import dev.zerotermux.common.StateSwap
import dev.zerotermux.common.TRAILING_ICON_SIZE
import dev.zerotermux.common.facts
import dev.zerotermux.common.keepTogether
import dev.zerotermux.common.rememberNow
import dev.zerotermux.common.relativeTime
import dev.zerotermux.common.rowBleed
import dev.zerotermux.common.stringResource
import dev.zerotermux.plugins.LocalizedText
import dev.zerotermux.plugins.ProgramState
import dev.zerotermux.plugins.ProgramUnavailableReason
import dev.zerotermux.plugins.runs.HookChangeTarget
import dev.zerotermux.plugins.runs.HookFailureKind
import dev.zerotermux.plugins.runs.HookFieldChange
import dev.zerotermux.plugins.runs.HookFinalStatus
import dev.zerotermux.plugins.runs.HookSkipReason
import dev.zerotermux.plugins.runs.HookTraceLink
import dev.zerotermux.plugins.runs.HookTraceOutcome
import dev.zerotermux.plugins.runs.PluginHookTrace

/** The plugin's program in one environment, as the detail page shows it. */
internal data class PluginProgramRow(
    val environmentId: Long,
    val environment: String,
    val state: ProgramState,
)

/** How many traces the history lists before "Show more", and how many each tap adds. */
private const val TRACE_PAGE = 20

/**
 * "Program": whether the plugin's program runs in each environment, with a restart for one
 * that kept exiting and was paused.
 */
internal fun LazyListScope.programItems(
    rows: List<PluginProgramRow>,
    onRestart: (Long) -> Unit,
) {
    item(key = "program") {
        Box(Modifier.animateItem()) {
            DetailSection(stringResource(R.string.plugin_program)) {
                rows.forEach { row ->
                    val paused = row.state == ProgramState.Paused
                    Column(Modifier.rowBleed()) {
                        // Each kind of state swaps in place; a countdown or reason change inside one kind does not.
                        StateSwap(
                            targetState = row.state,
                            label = "program state",
                            contentKey = { it::class },
                        ) { shown ->
                            AppInfoRow(label = row.environment, supporting = programStateText(shown))
                        }
                        Reveal(visible = paused, label = "program restart") {
                            AppActionRow(
                                label = stringResource(R.string.plugin_program_restart),
                                onClick = { onRestart(row.environmentId) },
                                icon = R.drawable.ic_play,
                                onClickLabel = stringResource(R.string.plugin_program_restart_in, row.environment),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun programStateText(state: ProgramState): String = when (state) {
    ProgramState.Running -> stringResource(R.string.plugin_program_running)
    ProgramState.Starting -> stringResource(R.string.plugin_program_starting)
    ProgramState.Stopping -> stringResource(R.string.plugin_program_stopping)
    ProgramState.Stopped -> stringResource(R.string.plugin_program_stopped)
    is ProgramState.Backoff -> stringResource(R.string.plugin_program_backoff)
    ProgramState.Paused -> stringResource(R.string.plugin_program_paused)
    is ProgramState.Unavailable -> stringResource(
        when (state.reason) {
            ProgramUnavailableReason.Disabled -> R.string.plugin_program_unavailable_disabled
            ProgramUnavailableReason.NotApplicable -> R.string.plugin_program_unavailable_not_applicable
            ProgramUnavailableReason.EnvironmentUnsupported -> R.string.plugin_program_unavailable_unsupported
            ProgramUnavailableReason.Exporting -> R.string.plugin_program_unavailable_exporting
            ProgramUnavailableReason.MissingCommand -> R.string.plugin_program_unavailable_command
            ProgramUnavailableReason.RepairMode -> R.string.plugin_program_unavailable_repair
            ProgramUnavailableReason.Background -> R.string.plugin_program_unavailable_background
        },
    )
}

/**
 * "Call history": the calls this plugin took part in, newest first. A row opens to the chain
 * (which plugins, what each did, how long) and to the fields that were changed, before and after.
 */
internal fun LazyListScope.traceItems(
    traces: List<PluginHookTrace>,
    pluginNames: Map<String, LocalizedText>,
    environmentNames: Map<Long, String>,
) {
    item(key = "traces") {
        Box(Modifier.animateItem()) {
            DetailSection(stringResource(R.string.plugin_traces)) {
                Text(
                    stringResource(R.string.plugin_traces_note),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Reveal(visible = traces.isEmpty(), label = "traces empty") {
                    Text(
                        stringResource(R.string.plugin_traces_empty),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }
        }
    }
    item(key = "traces-list") {
        TraceList(traces, pluginNames, environmentNames)
    }
}

@Composable
private fun TraceList(
    traces: List<PluginHookTrace>,
    pluginNames: Map<String, LocalizedText>,
    environmentNames: Map<Long, String>,
) {
    var shown by rememberSaveable { mutableIntStateOf(TRACE_PAGE) }
    var open by rememberSaveable { mutableStateOf<String?>(null) }
    val now = rememberNow()
    Column(Modifier.padding(horizontal = 16.dp)) {
        traces.take(shown).forEach { trace ->
            val expanded = open == trace.invocation
            Column(Modifier.rowBleed()) {
                val turn by animateFloatAsState(
                    targetValue = if (expanded) 180f else 0f,
                    animationSpec = tween(SHORT_UI_TRANSITION_MS),
                    label = "trace chevron",
                )
                AppActionRow(
                    label = regionLabel(trace),
                    supporting = facts(
                        relativeTime(trace.startedAt, now),
                        environmentNames[trace.environmentId],
                        finalStatusText(trace),
                        stringResource(R.string.plugin_trace_ms, trace.durationMs),
                    ),
                    onClick = { open = if (expanded) null else trace.invocation },
                    onClickLabel = stringResource(if (expanded) R.string.plugin_trace_hide else R.string.plugin_trace_show),
                    trailing = {
                        AppIcon(R.drawable.ic_expand_more, modifier = Modifier.size(TRAILING_ICON_SIZE).rotate(turn))
                    },
                )
                Reveal(visible = expanded, label = "trace details") {
                    TraceDetails(trace, pluginNames)
                }
            }
        }
        Reveal(visible = traces.size > shown, label = "traces more") {
            ActionTextButton(onClick = { shown += TRACE_PAGE }) {
                Text(stringResource(R.string.plugin_traces_more))
            }
        }
    }
}

@Composable
internal fun TraceDetails(trace: PluginHookTrace, pluginNames: Map<String, LocalizedText>) {
    // resolve() reads the UI language, so the names are looked up here and the helpers get plain strings.
    val resolved = (trace.links.map { it.plugin } + listOfNotNull(trace.final.by, *trace.links.mapNotNull { it.by }.toTypedArray()))
        .distinct().associateWith { id -> pluginNames[id]?.resolve() ?: id }
    val name = { id: String -> resolved[id] ?: id }
    Column(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        trace.links.forEach { link -> LinkDetails(link, name) }
        finalDetail(trace, name)?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
    }
}

@Composable
private fun LinkDetails(link: HookTraceLink, name: (String) -> String) {
    val colors = MaterialTheme.colorScheme
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(name(link.plugin), style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium))
        Text(
            facts(
                outcomeText(link.outcome),
                link.skipReason?.let { skipReasonText(it, link.by?.let(name)) },
                link.ownMs?.let { stringResource(R.string.plugin_trace_ms, it) },
            ),
            style = MaterialTheme.typography.bodySmall,
            color = colors.onSurfaceVariant,
        )
        link.failure?.let { failure ->
            Text(
                facts(failureKindText(failure.kind), failure.detail.takeIf { it.isNotBlank() }),
                style = MaterialTheme.typography.bodySmall,
                color = colors.error,
            )
        }
        link.changes.forEach { change -> ChangeDetails(change) }
    }
}

@Composable
private fun ChangeDetails(change: HookFieldChange) {
    val colors = MaterialTheme.colorScheme
    Column(Modifier.padding(top = 4.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
            stringResource(
                if (change.target == HookChangeTarget.Args) R.string.plugin_trace_field_args else R.string.plugin_trace_field_result,
                keepTogether(change.field),
            ),
            style = MaterialTheme.typography.labelMedium,
            color = colors.onSurfaceVariant,
        )
        ValueLine(stringResource(R.string.plugin_trace_before), change.before.json, change.before.truncated)
        ValueLine(stringResource(R.string.plugin_trace_after), change.after.json, change.after.truncated)
    }
}

@Composable
private fun ValueLine(label: String, json: String, truncated: Boolean) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        // A fixed label column keeps the before and after values on one left edge.
        Text(label, modifier = Modifier.widthIn(min = 56.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(
            if (truncated) facts(json, stringResource(R.string.plugin_trace_cut)) else json,
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.bodySmall,
            fontFamily = FontFamily.Monospace,
        )
    }
}

@Composable
private fun regionLabel(trace: PluginHookTrace): String = when (trace.region.name) {
    "environment.create" -> stringResource(R.string.plugin_trace_region_environment_create)
    "environment.start" -> stringResource(R.string.plugin_trace_region_environment_start)
    "environment.stop" -> stringResource(R.string.plugin_trace_region_environment_stop)
    "session.open" -> stringResource(R.string.plugin_trace_region_session_open)
    "session.close" -> stringResource(R.string.plugin_trace_region_session_close)
    else -> trace.region.name
}

@Composable
private fun finalStatusText(trace: PluginHookTrace): String = stringResource(
    when (trace.final.status) {
        HookFinalStatus.Completed -> R.string.plugin_trace_final_completed
        HookFinalStatus.Cancelled -> R.string.plugin_trace_final_cancelled
        HookFinalStatus.Failed -> R.string.plugin_trace_final_failed
        HookFinalStatus.Replaced -> R.string.plugin_trace_final_replaced
        HookFinalStatus.Aborted -> R.string.plugin_trace_final_aborted
    },
)

/** The sentence under the chain for a call that did not simply complete. */
@Composable
private fun finalDetail(trace: PluginHookTrace, name: (String) -> String): String? {
    val final = trace.final
    val by = final.by?.let { keepTogether(name(it)) }
    return when (final.status) {
        HookFinalStatus.Cancelled -> when {
            by == null -> null
            final.reason.isNullOrBlank() -> stringResource(R.string.plugin_trace_blocked, by)
            else -> stringResource(R.string.plugin_trace_blocked_reason, by, final.reason)
        }
        HookFinalStatus.Replaced -> by?.let { stringResource(R.string.plugin_trace_provided, it) }
        HookFinalStatus.Failed -> final.failureKind?.let { failureKindText(it) }
        HookFinalStatus.Completed, HookFinalStatus.Aborted -> null
    }
}

@Composable
private fun outcomeText(outcome: HookTraceOutcome): String = stringResource(
    when (outcome) {
        HookTraceOutcome.Observe -> R.string.plugin_trace_outcome_observe
        HookTraceOutcome.ModifyArgs -> R.string.plugin_trace_outcome_modify_args
        HookTraceOutcome.ModifyResult -> R.string.plugin_trace_outcome_modify_result
        HookTraceOutcome.Replace -> R.string.plugin_trace_outcome_replace
        HookTraceOutcome.Cancel -> R.string.plugin_trace_outcome_cancel
        HookTraceOutcome.Failed -> R.string.plugin_trace_outcome_failed
        HookTraceOutcome.Timeout -> R.string.plugin_trace_outcome_timeout
        HookTraceOutcome.Skipped -> R.string.plugin_trace_outcome_skipped
    },
)

@Composable
private fun skipReasonText(reason: HookSkipReason, by: String?): String = when (reason) {
    HookSkipReason.NotReady -> stringResource(R.string.plugin_trace_skip_not_ready)
    HookSkipReason.Unavailable -> stringResource(R.string.plugin_trace_skip_unavailable)
    HookSkipReason.Paused -> stringResource(R.string.plugin_trace_skip_paused)
    HookSkipReason.Background -> stringResource(R.string.plugin_trace_skip_background)
    HookSkipReason.PersonPaused -> stringResource(R.string.plugin_trace_skip_person_paused)
    HookSkipReason.Suspended -> stringResource(R.string.plugin_trace_skip_suspended)
    HookSkipReason.ChainBudget -> stringResource(R.string.plugin_trace_skip_chain_budget)
    HookSkipReason.Superseded ->
        if (by == null) stringResource(R.string.plugin_trace_skip_superseded) else stringResource(R.string.plugin_trace_skip_superseded_by, keepTogether(by))
    HookSkipReason.Undecided -> stringResource(R.string.plugin_trace_skip_undecided)
    HookSkipReason.InsideReplacer -> stringResource(R.string.plugin_trace_skip_inside_replacer)
}

@Composable
private fun failureKindText(kind: HookFailureKind): String = stringResource(
    when (kind) {
        HookFailureKind.InvalidOutput -> R.string.plugin_trace_failure_invalid_output
        HookFailureKind.BeyondRegistration -> R.string.plugin_trace_failure_beyond
        HookFailureKind.Crash -> R.string.plugin_trace_failure_crash
        HookFailureKind.Error -> R.string.plugin_trace_failure_error
    },
)
