package dev.zerotermux.environment.ui

import android.net.Uri
import androidx.compose.ui.text.style.TextOverflow
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.zerotermux.environment.switchableRuntimes
import dev.zerotermux.common.HomeGroupHeading
import dev.zerotermux.environment.ManifestExport
import dev.zerotermux.environment.BACKUP_MIME
import dev.zerotermux.environment.RuntimeKind
import dev.zerotermux.environment.backupFilename
import dev.zerotermux.environment.ExportJob
import kotlin.math.sin
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.StateFlow
import dev.zerotermux.R
import dev.zerotermux.common.CenteredList
import dev.zerotermux.common.ActionIconButton
import dev.zerotermux.common.ActionTextButton
import dev.zerotermux.common.AppActionRow
import dev.zerotermux.common.AppIcon
import dev.zerotermux.common.SHORT_UI_TRANSITION_MS
import dev.zerotermux.common.SectionHeading
import dev.zerotermux.common.actionRow
import dev.zerotermux.common.durationText
import dev.zerotermux.common.facts
import dev.zerotermux.common.relativeTime
import dev.zerotermux.common.rememberNow
import dev.zerotermux.common.stringResource
import dev.zerotermux.environment.EnvironmentStatus
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.RuntimeProfile
import dev.zerotermux.environment.RuntimeProfileActions
import dev.zerotermux.environment.TerminalSession
import dev.zerotermux.environment.formatBytes
import dev.zerotermux.plugins.PluginCallResult
import dev.zerotermux.plugins.PluginEntry
import dev.zerotermux.plugins.PluginInfoRow
import dev.zerotermux.plugins.PluginInstall
import dev.zerotermux.plugins.ui.PluginIcon
import dev.zerotermux.plugins.ui.pluginCallError
import dev.zerotermux.plugins.ui.pluginResponseText
import dev.zerotermux.plugins.ui.resolve
import dev.zerotermux.terminal.TerminalTextStyle
import dev.zerotermux.terminal.CloseSessionButton
import dev.zerotermux.terminal.rememberSessionCloser

/**
 * One page that answers "what is this environment doing": identity and the main action first, live
 * activity while it runs, then its sessions and plugins, and management last. Every row shares the
 * 16 dp inset of the list items, so icons and text line up down the page.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun EnvironmentDetails(
    environment: LinuxEnvironment,
    /** Whether a chroot environment may move back to PRoot or chroot-ng (debug tools). */
    chrootCanLeave: Boolean,
    sessions: List<TerminalSession>,
    plugins: List<Pair<PluginEntry, PluginInstall>>,
    infoRows: List<PluginInfoRow> = emptyList(),
    onPrimary: () -> Unit,
    onNewSession: () -> Unit,
    onOpenSession: (TerminalSession) -> Unit,
    onCloseSession: (TerminalSession) -> Unit,
    /** Whether the AI is operating the session with this terminal key; closing it then asks first. */
    sessionAiActive: (String) -> Boolean,
    onOpenPlugin: (String) -> Unit,
    onStop: () -> Unit,
    onEdit: () -> Unit,
    onChangeRuntime: () -> Unit,
    onDelete: () -> Unit,
    /** True while this environment's delete is in flight; the row reports it and ignores taps. */
    deleting: Boolean,
    profiles: List<RuntimeProfile>,
    profileUsage: Map<String, Int>,
    profileActions: RuntimeProfileActions,
    onProfile: (String) -> Unit,
    /** Example data is on: the sample activity readings exist only then. */
    showExamples: Boolean,
    /** Real export progress per environment id; the row shows it and offers cancel. */
    exportJobs: StateFlow<Map<Long, ExportJob>>,
    /** Stops [environmentId]'s running export. */
    onCancelExport: (Long) -> Unit,
    /** Starts writing this environment's backup package to the chosen file; the result arrives via [manifestExport]. */
    onExport: (Uri, String) -> Unit,
    /** The pending export result; the page consumes it through [onExportResultHandled] once shown. */
    manifestExport: StateFlow<ManifestExport?>,
    /** Frees [manifestExport]'s result after it was shown, so re-entering the page never replays it. */
    onExportResultHandled: () -> Unit,
    /** Null when the build has no report endpoint: the failure then shows no report entry. */
    onSendReport: (() -> Unit)? = null,
    /** Opens a problem report for a failed export when the build has a report endpoint. */
    onSendExportReport: ((ExportJob.Failed) -> Unit)? = null,
    /** The plugin runtime's resolved name; null for environments on built-in runtimes. */
    pluginRuntimeName: String? = null,
    modifier: Modifier = Modifier,
) {
    val name = environment.displayName()
    val now = rememberNow()
    // Not saveable: a process death mid-export would restore "running" with no result coming,
    // and a saved outcome would replay its dialog on every re-entry.
    var exporting by remember(environment.id) { mutableStateOf(false) }
    var exportOutcome by remember(environment.id) { mutableStateOf<ManifestExport.Outcome?>(null) }
    var lastFailedExport by remember(environment.id) { mutableStateOf<ExportJob.Failed?>(null) }
    // Exporting a running environment would pack a live filesystem; the dialog asks to stop it
    // first and the picker opens once the environment reports stopped.
    var confirmStopExport by remember(environment.id) { mutableStateOf(false) }
    var exportAfterStop by remember(environment.id) { mutableStateOf(false) }
    val exportResult by manifestExport.collectAsStateWithLifecycle()
    val exportJob by exportJobs.collectAsStateWithLifecycle()
    val job = exportJob[environment.id]
    val jobRunning = job is ExportJob.Running
    LaunchedEffect(exportResult, environment.id) {
        val result = exportResult
        if (result != null && result.environmentId == environment.id) {
            exporting = false
            when (result.outcome) {
                ManifestExport.Outcome.Exported -> {
                    exportOutcome = ManifestExport.Outcome.Exported
                    lastFailedExport = null
                }
                ManifestExport.Outcome.PackFailed, ManifestExport.Outcome.WriteFailed,
                ManifestExport.Outcome.InvalidTarget, ManifestExport.Outcome.Unsupported -> {
                    exportOutcome = result.outcome
                    lastFailedExport = job as? ExportJob.Failed
                }
                ManifestExport.Outcome.Cancelled -> {
                    exportOutcome = null
                    lastFailedExport = null
                }
            }
            onExportResultHandled()
        }
    }
    val exportPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument(BACKUP_MIME),
    ) { uri ->
        if (uri != null && !exporting && !jobRunning) {
            exporting = true
            onExport(uri, name)
        }
    }
    LaunchedEffect(environment.status, exportAfterStop) {
        if (exportAfterStop && environment.status != EnvironmentStatus.Running &&
            environment.status != EnvironmentStatus.Starting
        ) {
            exportAfterStop = false
            exportPicker.launch(backupFilename(name))
        }
    }
    val running = environment.status == EnvironmentStatus.Running || environment.status == EnvironmentStatus.Ready
    val exportBusy = environment.status == EnvironmentStatus.Running ||
        environment.status == EnvironmentStatus.Starting
    fun requestExport() {
        if (exporting || jobRunning) return
        if (exportBusy) {
            confirmStopExport = true
        } else {
            exportPicker.launch(backupFilename(name))
        }
    }

    CenteredList(modifier) {
        item(key = "identity") {
            Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.CenterVertically) {
                    DistributionIcon(environment.distribution, size = 56.dp)
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            SectionHeading(
                                name,
                                modifier = Modifier.weight(1f, fill = false),
                                style = MaterialTheme.typography.headlineSmall,
                            )
                            if (environment.canRename) {
                                ActionIconButton(onClick = onEdit) {
                                    AppIcon(R.drawable.ic_edit, description = stringResource(R.string.edit_environment_for, name))
                                }
                            }
                        }
                        EnvironmentMetadata(environment, compact = false, runtimeName = pluginRuntimeName)
                        EnvironmentState(environment.status, activitySummary(environment, sessions.size, now), environment.install)
                    }
                }
                if (environment.status == EnvironmentStatus.Failed) {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            environment.failureMessage(),
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        onSendReport?.let { report ->
                            // No side padding: the label lines up with the failure message above it.
                            ActionTextButton(onClick = report, contentPadding = PaddingValues(vertical = 8.dp)) {
                                Text(stringResource(R.string.problem_report_entry))
                            }
                        }
                    }
                }
                AnimatedContent(
                    targetState = environment.status,
                    transitionSpec = { fadeIn(tween(SHORT_UI_TRANSITION_MS)) togetherWith fadeOut(tween(SHORT_UI_TRANSITION_MS)) },
                    label = "detail actions",
                ) { status ->
                    if (status != EnvironmentStatus.Starting) {
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            // Continue and stop sit side by side: they act on the environment.
                            // A new session belongs to the sessions it joins, so it lives there.
                            // A chroot environment cannot start while it is being exported: the
                            // export holds its files, so the action waits for the export to end.
                            AnimatedVisibility(
                                visible = !(environment.runtime == RuntimeKind.Chroot && (jobRunning || exporting)),
                                enter = fadeIn(tween(SHORT_UI_TRANSITION_MS)),
                                exit = fadeOut(tween(SHORT_UI_TRANSITION_MS)),
                            ) {
                                EnvironmentAction(status, onPrimary, sessions.isNotEmpty(), install = environment.install)
                            }
                            if (status == EnvironmentStatus.Running) {
                                ActionTextButton(onClick = onStop, modifier = Modifier.heightIn(min = 48.dp)) {
                                    AppIcon(R.drawable.ic_stop, modifier = Modifier.padding(end = 8.dp).size(20.dp))
                                    Text(stringResource(R.string.stop))
                                }
                            }
                        }
                    }
                }
            }
        }
        item(key = "activity") {
            AnimatedVisibility(
                visible = activitySectionVisible(environment, showExamples),
                enter = fadeIn(tween(SHORT_UI_TRANSITION_MS * 2)) + expandVertically(tween(SHORT_UI_TRANSITION_MS * 2)),
                exit = fadeOut(tween(SHORT_UI_TRANSITION_MS)) + shrinkVertically(tween(SHORT_UI_TRANSITION_MS)),
            ) {
                Column {
                    HomeGroupHeading(stringResource(R.string.details_activity))
                    ActivityPanel(environment, now, showExamples)
                }
            }
        }
        if (running && sessions.isNotEmpty()) {
            item(key = "sessions-title") {
                Box(Modifier.animateItem()) { HomeGroupHeading(stringResource(R.string.details_sessions)) }
            }
            item(key = "sessions") {
                val requestClose = rememberSessionCloser(sessionAiActive)
                Surface(
                    modifier = Modifier.animateItem().fillMaxWidth(),
                    shape = RoundedCornerShape(20.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                ) {
                    Column {
                        sessions.sortedBy { it.number }.forEach { session ->
                            ListItem(
                                modifier = Modifier.actionRow { onOpenSession(session) },
                                headlineContent = {
                                    Text(facts(stringResource(R.string.session_number, session.number), relativeTime(session.lastActiveAt, now)))
                                },
                                supportingContent = {
                                    Column {
                                        Text(session.directory, style = TerminalTextStyle, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        session.lastCommand?.let { Text("$ $it", style = TerminalTextStyle, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                                    }
                                },
                                trailingContent = {
                                    CloseSessionButton {
                                        requestClose(session.number, session.id.toString(), session.runningProgram) {
                                            onCloseSession(session)
                                        }
                                    }
                                },
                                colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                            )
                        }
                        AppActionRow(
                            stringResource(R.string.new_session),
                            onNewSession,
                            icon = R.drawable.ic_add,
                            containerColor = Color.Transparent,
                        )
                    }
                }
            }
        }
        if (plugins.isNotEmpty()) {
            item(key = "plugins-title") { Box(Modifier.animateItem()) { HomeGroupHeading(stringResource(R.string.details_plugins)) } }
            item(key = "plugins") {
                Surface(
                    modifier = Modifier.animateItem().fillMaxWidth(),
                    shape = RoundedCornerShape(20.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                ) {
                    Column {
                        plugins.forEach { (entry, install) ->
                            ListItem(
                                modifier = Modifier.actionRow { onOpenPlugin(entry.id) },
                                leadingContent = { PluginIcon(entry, size = 40.dp) },
                                headlineContent = { Text(entry.name.resolve()) },
                                supportingContent = {
                                    Text(
                                        stringResource(if (install.enabled) R.string.plugin_installed else R.string.plugin_disabled),
                                    )
                                },
                                colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                            )
                        }
                    }
                }
            }
        }
        if (infoRows.isNotEmpty()) {
            item(key = "plugin-info") {
                Surface(
                    modifier = Modifier.animateItem().fillMaxWidth(),
                    shape = RoundedCornerShape(20.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                ) {
                    Column {
                        infoRows.forEach { row ->
                            val result = row.result
                            ListItem(
                                headlineContent = { Text(row.label.resolve()) },
                                supportingContent = {
                                    Text(
                                        when {
                                            result == null -> stringResource(R.string.plugin_panel_loading)
                                            result is PluginCallResult.Responded && result.response.ok ->
                                                pluginResponseText(result.response)
                                            result is PluginCallResult.Responded ->
                                                result.response.error ?: stringResource(R.string.plugin_script_failed)
                                            result is PluginCallResult.Failed -> pluginCallError(result)
                                            else -> stringResource(R.string.plugin_script_unsupported)
                                        },
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        color = if (result is PluginCallResult.Failed ||
                                            (result is PluginCallResult.Responded && !result.response.ok)
                                        ) {
                                            MaterialTheme.colorScheme.error
                                        } else {
                                            MaterialTheme.colorScheme.onSurfaceVariant
                                        },
                                    )
                                },
                                colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                            )
                        }
                    }
                }
            }
        }
        item(key = "manage") {
            Column(Modifier.animateItem()) {
                HomeGroupHeading(stringResource(R.string.details_manage))
                // First in the group so it is not missed: which runtime starts the environment.
                // It cannot change while a start is in progress, and only rootfs environments
                // have a choice; a chroot environment has none unless debug tools let it move back.
                if (environment.runtime.switchableRuntimes(chrootCanLeave).size > 1 &&
                    environment.status != EnvironmentStatus.Starting
                ) {
                    AppActionRow(
                        stringResource(R.string.runtime_method),
                        onClick = onChangeRuntime,
                        icon = R.drawable.ic_layers,
                        value = stringResource(environment.runtime.label),
                    )
                }
                // The runtime's settings belong to the environment being managed, so they live here.
                if (environment.runtime.rootfs) {
                    RuntimeProfileField(
                        runtime = environment.runtime,
                        selectedId = environment.profileId,
                        profiles = profiles,
                        usage = profileUsage,
                        actions = profileActions,
                        onSelect = onProfile,
                        icon = R.drawable.ic_settings,
                    )
                }
                // Export packs the real files on disk; example environments have none.
                if (!showExamples && environment.runtime.exportable) {
                    AppActionRow(
                        stringResource(
                            if (jobRunning || exporting) {
                                R.string.export_in_progress
                            } else {
                                R.string.export_environment
                            },
                        ),
                        onClick = ::requestExport,
                        icon = R.drawable.ic_export,
                        supporting = (job as? ExportJob.Running)
                            ?.let { stringResource(R.string.export_packed_bytes, formatBytes(it.packedBytes)) },
                    )
                    if (jobRunning) {
                        AppActionRow(
                            stringResource(R.string.export_cancel),
                            onClick = { onCancelExport(environment.id) },
                            icon = R.drawable.ic_close,
                        )
                    }
                }
                if (environment.canDelete) {
                    AppActionRow(
                        stringResource(if (deleting) R.string.deleting_environment else R.string.delete_environment),
                        onClick = { if (!deleting) onDelete() },
                        icon = R.drawable.ic_delete,
                        destructive = true,
                    )
                }
            }
        }
    }
    if (confirmStopExport) {
        AlertDialog(
            onDismissRequest = { confirmStopExport = false },
            title = { Text(stringResource(R.string.export_environment)) },
            text = { Text(stringResource(R.string.export_stop_running)) },
            confirmButton = {
                ActionTextButton(onClick = {
                    confirmStopExport = false
                    exportAfterStop = true
                    onStop()
                }) { Text(stringResource(R.string.stop_environment)) }
            },
            dismissButton = {
                ActionTextButton(onClick = { confirmStopExport = false }) {
                    Text(stringResource(R.string.close))
                }
            },
        )
    }
    exportOutcome?.let { outcome ->
        val packReport = if (outcome == ManifestExport.Outcome.PackFailed) {
            onSendExportReport?.let { send -> lastFailedExport?.let { failed -> { send(failed) } } }
        } else {
            null
        }
        AlertDialog(
            onDismissRequest = { exportOutcome = null },
            title = {
                Text(
                    stringResource(
                        if (outcome == ManifestExport.Outcome.Exported) {
                            R.string.export_config_saved
                        } else {
                            R.string.export_failed
                        },
                    ),
                )
            },
            text = {
                Text(
                    stringResource(
                        when (outcome) {
                            ManifestExport.Outcome.Exported -> R.string.export_config_only
                            ManifestExport.Outcome.PackFailed -> R.string.export_pack_failed_body
                            ManifestExport.Outcome.InvalidTarget -> R.string.export_inside_environment
                            ManifestExport.Outcome.Unsupported -> R.string.export_unsupported_body
                            ManifestExport.Outcome.WriteFailed, ManifestExport.Outcome.Cancelled ->
                                R.string.export_failed_body
                        },
                    ),
                )
            },
            confirmButton = {
                if (packReport != null) {
                    ActionTextButton(onClick = {
                        exportOutcome = null
                        packReport()
                    }) { Text(stringResource(R.string.problem_report_entry)) }
                } else {
                    ActionTextButton(onClick = { exportOutcome = null }) {
                        Text(stringResource(R.string.close))
                    }
                }
            },
            dismissButton = if (packReport != null) {
                {
                    ActionTextButton(onClick = { exportOutcome = null }) {
                        Text(stringResource(R.string.close))
                    }
                }
            } else {
                null
            },
        )
    }
}

/**
 * Uptime, memory and CPU with a short trend line. The real backend fills `environment.activity`
 * from /proc; while example data is on, environments without real readings keep the stable
 * sample series. [activitySectionVisible] keeps the whole section away when there is nothing
 * honest to show, so this panel never renders a card of dashes.
 */
@Composable
private fun ActivityPanel(environment: LinuxEnvironment, now: Long, showExamples: Boolean) {
    val colors = MaterialTheme.colorScheme
    val accent = environment.distribution.accent()
    val readings = remember(environment.id, environment.activity, showExamples) {
        activityReadings(environment, showExamples)
    }
    val samples = readings.trend
    val uptime = environment.startedAt?.let { durationText(now - it) }
    Surface(shape = RoundedCornerShape(20.dp), color = colors.surfaceContainerLow, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(24.dp)) {
                Metric(stringResource(R.string.metric_uptime), uptime ?: "—")
                Metric(stringResource(R.string.metric_memory), readings.memory)
                Metric(stringResource(R.string.metric_cpu), readings.cpu)
            }
            if (samples.size >= 2) {
                val chartLabel = stringResource(R.string.metric_cpu_trend)
                // CPU use usually sits within a few percent, so on a fixed 0–100% axis the line lay
                // flat along the bottom. The axis follows the samples' own range instead, never
                // narrower than TREND_MIN_SPAN so a fraction of a percent of jitter is not blown up
                // into a full-height swing.
                val low = samples.min()
                val high = samples.max()
                val span = maxOf(high - low, TREND_MIN_SPAN)
                val bottom = ((low + high) / 2f - span / 2f).coerceIn(0f, 1f - span)
                Canvas(Modifier.fillMaxWidth().height(48.dp).semantics { contentDescription = chartLabel }) {
                    val step = size.width / (samples.size - 1)
                    val inset = 2.dp.toPx()
                    val path = Path()
                    samples.forEachIndexed { index, value ->
                        val point = Offset(index * step, inset + (size.height - 2 * inset) * (1f - (value - bottom) / span))
                        if (index == 0) path.moveTo(point.x, point.y) else path.lineTo(point.x, point.y)
                    }
                    drawPath(path, accent, style = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round))
                    val fill = Path().apply {
                        addPath(path)
                        lineTo(size.width, size.height)
                        lineTo(0f, size.height)
                        close()
                    }
                    drawPath(fill, accent.copy(alpha = 0.10f))
                }
            }
        }
    }
}

/** The narrowest range the CPU trend's axis covers, as a fraction of full use: five percentage points. */
private const val TREND_MIN_SPAN = 0.05f

/**
 * The activity section exists only while it has something honest to show: readings the backend
 * really sampled, or the mock's stable series while example data is on. A running environment
 * with neither shows no card — an idle section is not a state.
 */
internal fun activitySectionVisible(environment: LinuxEnvironment, showExamples: Boolean): Boolean =
    environment.status == EnvironmentStatus.Running && (environment.activity != null || showExamples)

/** What the activity card can honestly show for [environment] under the current data mode. */
internal data class ActivityReadings(val memory: String, val cpu: String, val trend: List<Float>)

/**
 * Real readings whenever the backend sampled them; the mock's stable sample series and its
 * placeholder memory only while example data is on and nothing real was sampled. A real
 * sample — even a one-point trend — is never padded with invented points; with it off,
 * missing readings stay "—" and no trend is drawn.
 */
internal fun activityReadings(environment: LinuxEnvironment, showExamples: Boolean): ActivityReadings {
    val activity = environment.activity
    val mock = activity == null && showExamples
    val trend = activity?.cpuTrend?.takeIf { it.size >= 2 }
        ?: sampleSeries(environment.id).takeIf { mock }
        ?: emptyList()
    return ActivityReadings(
        memory = activity?.let {
            "${formatBytes(it.memoryBytes)} / ${formatBytes(it.memoryTotalBytes)}"
        } ?: MOCK_MEMORY.takeIf { mock } ?: "—",
        cpu = activity?.let { "${it.cpuPercent.toInt()}%" }
            ?: trend.lastOrNull()?.let { "${(it * 100).toInt()}%" }
            ?: "—",
        trend = trend,
    )
}

private const val MOCK_MEMORY = "1.21 / 3.80 GB"

@Composable
private fun Metric(label: String, value: String) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(
            text = value,
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface,
        )
    }
}

/** A gentle, repeatable CPU trace between 5 % and 35 % for the prototype. */
private fun sampleSeries(seed: Long): List<Float> = List(40) { index ->
    val x = index + seed * 7
    (0.18f + 0.08f * sin(x * 0.45f) + 0.05f * sin(x * 1.3f + 1f)).coerceIn(0.05f, 0.35f)
}
