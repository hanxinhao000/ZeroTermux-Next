package dev.zerotermux.environment.ui

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.Crossfade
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
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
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
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.zerotermux.R
import dev.zerotermux.common.ActionIconButton
import dev.zerotermux.common.ActionTextButton
import dev.zerotermux.common.AppActionRow
import dev.zerotermux.common.AppIcon
import dev.zerotermux.common.INLINE_ICON_SIZE
import dev.zerotermux.common.INLINE_PROGRESS_SIZE
import dev.zerotermux.common.TRAILING_ICON_SIZE
import dev.zerotermux.common.CenteredList
import dev.zerotermux.common.HomeGroupHeading
import dev.zerotermux.common.LabeledValue
import dev.zerotermux.common.Reveal
import dev.zerotermux.common.RowGroup
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.tween
import androidx.compose.runtime.key
import dev.zerotermux.common.SHORT_UI_TRANSITION_MS
import dev.zerotermux.common.StateSwap
import dev.zerotermux.common.SectionHeading
import dev.zerotermux.common.actionRow
import dev.zerotermux.common.durationText
import dev.zerotermux.common.facts
import dev.zerotermux.common.relativeTime
import dev.zerotermux.common.rememberNow
import dev.zerotermux.common.stringResource
import dev.zerotermux.environment.BACKUP_MIME
import dev.zerotermux.environment.EnvironmentStatus
import dev.zerotermux.environment.ExportJob
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.ManifestExport
import dev.zerotermux.environment.RuntimeKind
import dev.zerotermux.environment.RuntimeProfile
import dev.zerotermux.environment.RuntimeProfileActions
import dev.zerotermux.environment.TerminalSession
import dev.zerotermux.environment.backupFilename
import dev.zerotermux.environment.formatBytes
import dev.zerotermux.environment.switchableRuntimes
import dev.zerotermux.plugins.EnvironmentPluginAction
import dev.zerotermux.plugins.LocalizedText
import dev.zerotermux.plugins.PluginCallResult
import dev.zerotermux.plugins.PluginEntry
import dev.zerotermux.plugins.PluginInfoRow
import dev.zerotermux.plugins.PluginInstall
import dev.zerotermux.plugins.region.CallMark
import dev.zerotermux.plugins.ui.PluginMarkRow
import dev.zerotermux.plugins.ui.PluginIcon
import dev.zerotermux.plugins.ui.PluginSourceLine
import dev.zerotermux.plugins.ui.pluginCallError
import dev.zerotermux.plugins.ui.pluginResponseText
import dev.zerotermux.plugins.ui.resolve
import dev.zerotermux.terminal.SessionRow
import dev.zerotermux.terminal.rememberSessionCloser
import kotlinx.coroutines.flow.StateFlow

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
    /** Plugin actions that run in this environment: rows that open a page or panel, or run a script. */
    pluginActions: List<EnvironmentPluginAction> = emptyList(),
    onPluginAction: (EnvironmentPluginAction) -> Unit = {},
    /** Whether this action's script is running; its row then shows progress and ignores taps. */
    pluginActionRunning: (EnvironmentPluginAction) -> Boolean = { false },
    onPrimary: () -> Unit,
    onNewSession: () -> Unit,
    onOpenSession: (TerminalSession) -> Unit,
    onCloseSession: (TerminalSession) -> Unit,
    /** Whether the AI is operating the session with this terminal key; closing it then asks first. */
    sessionAiActive: (String) -> Boolean,
    onOpenPlugin: (String) -> Unit,
    /**
     * Requests stopping [environment]; [then] runs only when the stop is actually
     * confirmed — a dismissed confirmation leaves nothing armed behind it.
     */
    onStop: (then: () -> Unit) -> Unit,
    onEdit: () -> Unit,
    onChangeRuntime: () -> Unit,
    onDelete: () -> Unit,
    /** True while this environment's delete is in flight; the row reports it and ignores taps. */
    deleting: Boolean,
    profiles: List<RuntimeProfile>,
    profileUsage: Map<String, Int>,
    /** Null while the saved profiles cannot be read: the picker then only chooses. */
    profileActions: RuntimeProfileActions?,
    onProfile: (String) -> Unit,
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
    onEditProfile: ((id: String, runtime: RuntimeKind?) -> Unit)? = null,
    /** What plugins changed in this environment's latest start, stop or creation, labeled where the result shows. */
    pluginMarks: List<CallMark> = emptyList(),
    pluginNames: Map<String, LocalizedText> = emptyMap(),
    onOpenPluginMark: (CallMark) -> Unit = {},
    /** Opens the Files page on this environment's tree; null when its files are not on this device. */
    onOpenFiles: (() -> Unit)? = null,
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
            exportPicker.launch(backupFilename(name, environment.runtime))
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
            exportPicker.launch(backupFilename(name, environment.runtime))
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
                Reveal(visible = environment.status == EnvironmentStatus.Failed) {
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
                StateSwap(
                    targetState = environment.status,
                    label = "detail actions",
                ) { status ->
                    if (status != EnvironmentStatus.Starting) {
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            // Continue and stop sit side by side: they act on the environment.
                            // A new session belongs to the sessions it joins, so it lives there.
                            // An environment cannot start while it is being exported: the
                            // export holds its files, so the action waits for the export to end.
                            AnimatedVisibility(
                                visible = !(jobRunning || exporting),
                                enter = fadeIn(tween(SHORT_UI_TRANSITION_MS)),
                                exit = fadeOut(tween(SHORT_UI_TRANSITION_MS)),
                            ) {
                                EnvironmentAction(status, onPrimary, sessions.isNotEmpty(), install = environment.install)
                            }
                            if (status == EnvironmentStatus.Running) {
                                ActionTextButton(onClick = { onStop {} }, modifier = Modifier.heightIn(min = 48.dp)) {
                                    AppIcon(R.drawable.ic_stop, modifier = Modifier.padding(end = 8.dp).size(INLINE_ICON_SIZE))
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
                visible = activitySectionVisible(environment),
                enter = fadeIn(tween(SHORT_UI_TRANSITION_MS * 2)) + expandVertically(tween(SHORT_UI_TRANSITION_MS * 2)),
                exit = fadeOut(tween(SHORT_UI_TRANSITION_MS)) + shrinkVertically(tween(SHORT_UI_TRANSITION_MS)),
            ) {
                Column {
                    HomeGroupHeading(stringResource(R.string.details_activity))
                    ActivityPanel(environment, now)
                }
            }
        }
        if (running && sessions.isNotEmpty()) {
            item(key = "sessions") {
                val requestClose = rememberSessionCloser(sessionAiActive)
                RowGroup(
                    title = stringResource(R.string.details_sessions),
                    modifier = Modifier.animateItem().animateContentSize(tween(SHORT_UI_TRANSITION_MS)),
                ) {
                    sessions.sortedBy { it.number }.forEach { session ->
                        key(session.id) {
                            SessionRow(
                                title = facts(stringResource(R.string.session_number, session.number), relativeTime(session.lastActiveAt, now)),
                                onClose = {
                                    requestClose(session.number, session.id.toString(), session.runningProgram) {
                                        onCloseSession(session)
                                    }
                                },
                                modifier = Modifier.actionRow { onOpenSession(session) },
                                directory = session.directory,
                                lastCommand = session.lastCommand,
                            )
                        }
                    }
                    AppActionRow(
                        stringResource(R.string.new_session),
                        onNewSession,
                        icon = R.drawable.ic_add,
                    )
                }
            }
        }
        if (onOpenFiles != null) {
            // Its own card: browsing the environment's files is neither a session nor management.
            item(key = "files") {
                RowGroup(title = null, modifier = Modifier.animateItem()) {
                    AppActionRow(
                        stringResource(R.string.files),
                        onClick = onOpenFiles,
                        icon = R.drawable.ic_folder,
                        trailing = { AppIcon(R.drawable.ic_chevron, modifier = Modifier.size(TRAILING_ICON_SIZE)) },
                    )
                }
            }
        }
        if (pluginMarks.isNotEmpty()) {
            item(key = "plugin-marks") {
                RowGroup(
                    title = stringResource(R.string.details_plugin_changes),
                    modifier = Modifier.animateItem().animateContentSize(tween(SHORT_UI_TRANSITION_MS)),
                ) {
                    pluginMarks.forEach { mark ->
                        key(mark.region, mark.invocation) {
                            PluginMarkRow(mark, pluginNames, onOpen = { onOpenPluginMark(mark) })
                        }
                    }
                }
            }
        }
        if (plugins.isNotEmpty()) {
            item(key = "plugins") {
                RowGroup(
                    title = stringResource(R.string.details_plugins),
                    modifier = Modifier.animateItem().animateContentSize(tween(SHORT_UI_TRANSITION_MS)),
                ) {
                    plugins.forEach { (entry, install) ->
                        key(entry.id) {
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
        if (infoRows.isNotEmpty() || pluginActions.isNotEmpty()) {
            // A plugin's single reading and its single entry that opens a page or panel are one
            // thing, the mirror and where to change it, so they share a row: the entry's title,
            // the reading as its value. With more of either the pairing would be a guess.
            val paired = infoRows.groupBy { it.pluginId }.mapNotNull { (id, rows) ->
                val actions = pluginActions.filter { it.plugin.id == id }
                val action = actions.singleOrNull()?.takeIf { it.target != null }
                if (rows.size == 1 && action != null) rows.single() to action else null
            }
            val pairedRows = paired.map { it.first }.toSet()
            val pairedActions = paired.map { it.second }.toSet()
            item(key = "plugin-info") {
                RowGroup(title = null, modifier = Modifier.animateItem()) {
                    infoRows.filterNot { it in pairedRows }.forEach { row ->
                        ListItem(
                            headlineContent = { Text(row.label.resolve()) },
                            supportingContent = { PluginRowSupport(row.result, row.pluginName) },
                            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                        )
                    }
                    paired.forEach { (row, action) ->
                        PluginActionListItem(
                            action = action,
                            running = pluginActionRunning(action),
                            onClick = { onPluginAction(action) },
                            supporting = { PluginRowSupport(row.result, row.pluginName) },
                        )
                    }
                    // The plugin's other actions sit with its readings.
                    pluginActions.filterNot { it in pairedActions }.forEach { action ->
                        PluginActionListItem(
                            action = action,
                            running = pluginActionRunning(action),
                            onClick = { onPluginAction(action) },
                            supporting = { PluginSourceLine(action.plugin.manifest.name) },
                        )
                    }
                }
            }
        }
        item(key = "manage") {
            RowGroup(
                title = stringResource(R.string.details_manage),
                modifier = Modifier.animateItem(),
            ) {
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
                        onEditProfile = onEditProfile,
                    )
                }
                // Export packs the real files on disk; a runtime without a backup path has none.
                if (environment.runtime.exportable) {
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
                    // Armed only when the stop confirmation lands: dismissing it
                    // must not leave a picker waiting for the next unrelated stop.
                    onStop { exportAfterStop = true }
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
 * Uptime, memory and CPU with a short trend line. The backend fills `environment.activity`
 * from /proc; [activitySectionVisible] keeps the whole section away when there is nothing
 * honest to show, so this panel never renders a card of dashes.
 */
@Composable
private fun ActivityPanel(environment: LinuxEnvironment, now: Long) {
    val colors = MaterialTheme.colorScheme
    val accent = environment.distribution.accent()
    val readings = remember(environment.id, environment.activity) {
        activityReadings(environment)
    }
    val samples = readings.trend
    val uptime = environment.startedAt?.let { durationText(now - it) }
    Surface(shape = RoundedCornerShape(20.dp), color = colors.surfaceContainerLow, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(24.dp)) {
                LabeledValue(stringResource(R.string.metric_uptime), uptime ?: "—", valueStyle = MaterialTheme.typography.titleMedium)
                LabeledValue(stringResource(R.string.metric_memory), readings.memory, valueStyle = MaterialTheme.typography.titleMedium)
                LabeledValue(stringResource(R.string.metric_cpu), readings.cpu, valueStyle = MaterialTheme.typography.titleMedium)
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
 * really sampled. A running environment without them shows no card — an idle section is not a state.
 */
internal fun activitySectionVisible(environment: LinuxEnvironment): Boolean =
    environment.status == EnvironmentStatus.Running && environment.activity != null

/** What the activity card can honestly show for [environment]. */
internal data class ActivityReadings(val memory: String, val cpu: String, val trend: List<Float>)

/**
 * Real readings whenever the backend sampled them; missing readings stay "—" and no trend is
 * drawn — a real sample is never padded with invented points.
 */
internal fun activityReadings(environment: LinuxEnvironment): ActivityReadings {
    val activity = environment.activity
    val trend = activity?.cpuTrend?.takeIf { it.size >= 2 } ?: emptyList()
    return ActivityReadings(
        memory = activity?.let {
            "${formatBytes(it.memoryBytes)} / ${formatBytes(it.memoryTotalBytes)}"
        } ?: "—",
        cpu = activity?.let { "${it.cpuPercent.toInt()}%" }
            ?: trend.lastOrNull()?.let { "${(it * 100).toInt()}%" }
            ?: "—",
        trend = trend,
    )
}

/**
 * Under a plugin row's title: the script's reading when it answered with text (in the error
 * color when it failed), then the source line the app always adds.
 */
@Composable
private fun PluginRowSupport(result: PluginCallResult?, pluginName: LocalizedText) {
    val reading = when {
        result == null -> stringResource(R.string.plugin_panel_loading)
        result is PluginCallResult.Responded && result.response.ok -> pluginResponseText(result.response)
        result is PluginCallResult.Responded -> result.response.error ?: stringResource(R.string.plugin_script_failed)
        result is PluginCallResult.Failed -> pluginCallError(result)
        else -> stringResource(R.string.plugin_script_unsupported)
    }
    val failed = result is PluginCallResult.Failed || (result is PluginCallResult.Responded && !result.response.ok)
    Column {
        // An empty reading would open a gap in the card, so only text gets a line.
        if (reading.isNotEmpty()) Text(
            reading,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            color = if (failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
        )
        PluginSourceLine(pluginName)
    }
}

/** A plugin entry on the details page: its title, [supporting] below, progress while its script runs. */
@Composable
private fun PluginActionListItem(
    action: EnvironmentPluginAction,
    running: Boolean,
    onClick: () -> Unit,
    supporting: @Composable () -> Unit,
) {
    ListItem(
        modifier = Modifier.actionRow { if (!running) onClick() },
        headlineContent = { Text(action.action.title.resolve()) },
        supportingContent = supporting,
        trailingContent = {
            Crossfade(running, animationSpec = tween(SHORT_UI_TRANSITION_MS), label = "plugin action") { busy ->
                if (busy) {
                    CircularProgressIndicator(Modifier.size(INLINE_PROGRESS_SIZE), strokeWidth = 2.dp)
                } else {
                    Icon(painterResource(R.drawable.ic_chevron), contentDescription = null, modifier = Modifier.size(TRAILING_ICON_SIZE))
                }
            }
        },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
    )
}
