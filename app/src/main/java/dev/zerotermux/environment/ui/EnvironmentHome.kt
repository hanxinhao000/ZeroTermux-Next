package dev.zerotermux.environment.ui

import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import android.animation.ValueAnimator
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import dev.zerotermux.common.HomeGroupHeading
import dev.zerotermux.common.StatusGreen
import dev.zerotermux.common.pluralStringResource
import kotlinx.coroutines.launch
import dev.zerotermux.R
import dev.zerotermux.common.ActionTextButton
import dev.zerotermux.common.AppActionRow
import dev.zerotermux.common.AppIcon
import dev.zerotermux.common.SHORT_UI_TRANSITION_MS
import dev.zerotermux.common.SectionHeading
import dev.zerotermux.common.SelectionCircle
import dev.zerotermux.common.actionCheckbox
import dev.zerotermux.common.actionRow
import dev.zerotermux.common.durationText
import dev.zerotermux.common.facts
import dev.zerotermux.common.keepTogether
import dev.zerotermux.common.relativeTime
import dev.zerotermux.common.rememberNow
import dev.zerotermux.common.stringResource
import dev.zerotermux.environment.CatalogRootfs
import dev.zerotermux.environment.EnvironmentRecordsFailure
import dev.zerotermux.environment.EnvironmentSnapshot
import dev.zerotermux.environment.EnvironmentStatus
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.PluginRuntimeRef
import dev.zerotermux.environment.RootfsInstall
import dev.zerotermux.environment.RuntimeKind
import dev.zerotermux.environment.TerminalSession
import dev.zerotermux.environment.formatBytes
import dev.zerotermux.settings.AppPermission
import dev.zerotermux.settings.HomeDisplaySettings
import dev.zerotermux.settings.ui.PermissionReminder
import dev.zerotermux.ssh.SshHost
import dev.zerotermux.common.inactiveWhile
import dev.zerotermux.common.SelectionMark
import dev.zerotermux.common.hiddenWhile
import dev.zerotermux.ssh.ui.sshHostItems

@Composable
internal fun EnvironmentHome(
    snapshot: EnvironmentSnapshot,
    sshHosts: List<SshHost>,
    sshConnectingId: String?,
    display: HomeDisplaySettings,
    showAdd: Boolean,
    onShowAdd: (Boolean) -> Unit,
    onCreate: () -> Unit,
    /** The catalog's recommended package for the first-run card; null offers no install button. */
    recommended: CatalogRootfs?,
    onInstallRecommended: (CatalogRootfs) -> Unit,
    /** False when the build has no download sites: the first-run card offers no download entry. */
    catalogConfigured: Boolean,
    onAddTermux: () -> Unit,
    onResume: (TerminalSession) -> Unit,
    missingPermissions: List<AppPermission>,
    onDismissPermissions: () -> Unit,
    onOpenPermissions: () -> Unit,
    onDetails: (Long) -> Unit,
    onPrimary: (LinuxEnvironment) -> Unit,
    onAddSsh: () -> Unit,
    onOpenSsh: (String) -> Unit,
    onEditSsh: (String) -> Unit,
    selectedIds: Set<Long>?,
    onSelect: (Long) -> Unit,
    /** SSH hosts in the selection; null exactly when [selectedIds] is, since both share one selection. */
    selectedHostIds: Set<String>?,
    onSelectHost: (String) -> Unit,
    /** Null when the build has no report endpoint: failed rows then show no report entry. */
    onSendReport: ((LinuxEnvironment) -> Unit)? = null,
    /** Opens a problem report for unreadable environment records; null hides the entry. */
    onReportRecords: (() -> Unit)? = null,
    /** Environments whose delete is in flight; their rows show progress and take no actions. */
    deletingIds: Set<Long> = emptySet(),
    /**
     * Environments being exported that cannot start meanwhile (chroot: the export holds its
     * files); their row shows progress in place of the action until the export ends.
     */
    exportingIds: Set<Long> = emptySet(),
    /** Display names for plugin runtimes by [PluginRuntimeRef]; other runtimes use their label. */
    pluginRuntimeNames: Map<PluginRuntimeRef, String> = emptyMap(),
    modifier: Modifier = Modifier,
) {
    val environments = snapshot.environments
    val selecting = selectedIds != null
    val showLocal = display.showLocal && environments.isNotEmpty()
    val showSsh = display.showSsh && sshHosts.isNotEmpty()
    // Unreadable records are not a first run: the error card explains the empty list instead.
    val firstRun = !selecting && environments.isEmpty() && sshHosts.isEmpty() &&
        snapshot.recordsFailure == null
    val now = rememberNow()
    // Measured once for the page: a per-row BoxWithConstraints would subcompose every row while scrolling.
    val density = LocalDensity.current
    val listWidth = with(density) { LocalWindowInfo.current.containerSize.width.toDp() }.coerceAtMost(720.dp) - 32.dp
    val stackedRows = listWidth < 320.dp || density.fontScale >= 1.5f
    val latest = snapshot.latest
    val latestEnvironment = latest?.let { session -> environments.find { it.id == session.environmentId } }

    Box(modifier.fillMaxWidth(), contentAlignment = Alignment.TopCenter) {
        LazyColumn(
            modifier = Modifier.widthIn(max = 720.dp).fillMaxWidth(),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 24.dp),
        ) {
            // Items that take no part in a selection stay where they are, dimmed, so the row
            // under the finger does not move when a long press starts one.
            if (missingPermissions.isNotEmpty()) {
                item(key = "permissions") {
                    Box(Modifier.animateItem().inactiveWhile(selecting)) {
                        PermissionReminder(missingPermissions, onDismiss = onDismissPermissions, onOpen = onOpenPermissions)
                    }
                }
            }
            if (latest != null && latestEnvironment != null) {
                item(key = "continue") {
                    Box(Modifier.animateItem().inactiveWhile(selecting)) {
                        ContinueRow(latestEnvironment, relativeTime(latest.lastActiveAt, now)) { onResume(latest) }
                    }
                }
            }
            snapshot.recordsFailure?.let { failure ->
                item(key = "records-failure") {
                    Box(Modifier.animateItem()) { RecordsFailureNotice(failure, onReportRecords) }
                }
            }
            if (firstRun) {
                item(key = "first-run") {
                    Box(Modifier.animateItem()) { FirstRunCard(
                        recommended = recommended,
                        onInstallRecommended = onInstallRecommended,
                        onOtherDistribution = onCreate,
                        onAddTermux = onAddTermux,
                        onAddSsh = onAddSsh,
                        catalogConfigured = catalogConfigured,
                    ) }
                }
            }
            if (showSsh && display.sshFirst) sshHostItems(sshHosts, now, sshConnectingId, onOpenSsh, onEditSsh, selectedHostIds, onSelectHost)
            if (showLocal) {
                localEnvironmentItems(
                    snapshot, now, stackedRows, onDetails, onPrimary, selectedIds, onSelect, onSendReport,
                    deletingIds, exportingIds, pluginRuntimeNames,
                )
            }
            if (showSsh && !display.sshFirst) sshHostItems(sshHosts, now, sshConnectingId, onOpenSsh, onEditSsh, selectedHostIds, onSelectHost)
            // Hidden or empty lists used to leave a blank page; say why and offer an entry.
            if (!selecting && !firstRun && !showLocal && !showSsh) {
                item(key = "empty") {
                    Box(Modifier.animateItem().fillMaxWidth().padding(top = 48.dp)) {
                        EmptyPanel(
                            icon = R.drawable.ic_layers,
                            title = stringResource(R.string.home_empty_title),
                            message = stringResource(R.string.home_empty_body),
                            action = {
                                Button(onClick = { onShowAdd(true) }, elevation = null) {
                                    Text(stringResource(R.string.add))
                                }
                            },
                        )
                    }
                }
            }
        }
    }

    if (showAdd) {
        AlertDialog(
            onDismissRequest = { onShowAdd(false) },
            title = { Text(stringResource(R.string.add)) },
            text = {
                Column(Modifier.heightIn(max = 320.dp).verticalScroll(rememberScrollState())) {
                    AppActionRow(
                        label = stringResource(R.string.add_environment),
                        icon = R.drawable.ic_layers,
                        containerColor = Color.Transparent,
                        onClick = {
                            onShowAdd(false)
                            onCreate()
                        },
                    )
                    AppActionRow(
                        label = stringResource(R.string.add_ssh_host),
                        icon = R.drawable.ic_terminal,
                        containerColor = Color.Transparent,
                        onClick = {
                            onShowAdd(false)
                            onAddSsh()
                        },
                    )
                }
            },
            confirmButton = {
                ActionTextButton(onClick = { onShowAdd(false) }) { Text(stringResource(R.string.cancel)) }
            },
        )
    }
}

/** One line back to the most recent session; no preview, the environment row below carries the details. */
@Composable
private fun ContinueRow(environment: LinuxEnvironment, time: String, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Surface(
        modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
        shape = RoundedCornerShape(20.dp),
        color = colors.primary.copy(alpha = 0.10f).compositeOver(colors.background),
    ) {
        Row(
            // Same icon size and insets as the environment rows below, so icons and text line up.
            Modifier.actionRow(onClick = onClick).heightIn(min = 64.dp).padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            DistributionIcon(environment.distribution)
            Text(
                stringResource(R.string.continue_using, keepTogether(environment.displayName())),
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.titleSmall,
                color = colors.primary,
            )
            Text(time, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
            AppIcon(R.drawable.ic_chevron, modifier = Modifier.size(16.dp))
        }
    }
}

/** The saved environment records failed to decode; the list below may be incomplete. */
@Composable
private fun RecordsFailureNotice(failure: EnvironmentRecordsFailure, onReport: (() -> Unit)?) {
    val colors = MaterialTheme.colorScheme
    Surface(
        modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
        shape = RoundedCornerShape(20.dp),
        color = colors.errorContainer,
    ) {
        Column(Modifier.padding(start = 16.dp, end = 16.dp, top = 14.dp, bottom = 14.dp)) {
            Text(
                when (failure) {
                    EnvironmentRecordsFailure.Unreadable -> stringResource(R.string.environments_unreadable_title)
                },
                style = MaterialTheme.typography.titleSmall,
                color = colors.onErrorContainer,
            )
            Text(
                when (failure) {
                    EnvironmentRecordsFailure.Unreadable -> stringResource(R.string.environments_unreadable_body)
                },
                modifier = Modifier.padding(top = 4.dp),
                style = MaterialTheme.typography.bodySmall,
                color = colors.onErrorContainer,
            )
            // Records the app wrote itself and cannot read back are never the person's doing.
            onReport?.let { report ->
                // No side padding: the label lines up with the message above it.
                ActionTextButton(
                    onClick = report,
                    modifier = Modifier.padding(top = 4.dp),
                    contentPadding = PaddingValues(vertical = 12.dp),
                    contentColor = colors.onErrorContainer,
                ) { Text(stringResource(R.string.problem_report_entry)) }
            }
        }
    }
}

/** First launch: the catalog's recommended package when there is one, other ways listed below. */
@Composable
private fun FirstRunCard(
    recommended: CatalogRootfs?,
    onInstallRecommended: (CatalogRootfs) -> Unit,
    onOtherDistribution: () -> Unit,
    onAddTermux: () -> Unit,
    onAddSsh: () -> Unit,
    catalogConfigured: Boolean,
) {
    Column(Modifier.padding(top = 8.dp)) {
        if (recommended != null) {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(24.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
            ) {
                Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    DistributionIcon(recommended.distribution)
                    SectionHeading(stringResource(R.string.first_run_title), style = MaterialTheme.typography.titleLarge)
                    Text(
                        stringResource(
                            R.string.first_run_body,
                            recommended.name,
                            formatBytes(recommended.sizeBytes),
                        ),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
                        Button(onClick = { onInstallRecommended(recommended) }, elevation = null) {
                            AppIcon(R.drawable.ic_cloud_download, modifier = Modifier.padding(end = 8.dp).size(18.dp))
                            Text(stringResource(R.string.install_distro, recommended.name))
                        }
                    }
                }
            }
        }
        // Without a recommended card these rows are the only ways in, so they read as the start,
        // not as alternatives to something that is not there.
        HomeGroupHeading(stringResource(if (recommended != null) R.string.other_ways else R.string.first_run_title))
        if (catalogConfigured) {
            AppActionRow(
                stringResource(if (recommended != null) R.string.other_distributions else R.string.from_cloud),
                onOtherDistribution,
                icon = R.drawable.ic_layers,
            )
        }
        AppActionRow(stringResource(R.string.add_termux), onAddTermux, icon = R.drawable.ic_terminal)
        AppActionRow(stringResource(R.string.add_ssh_host), onAddSsh, icon = R.drawable.ic_add)
    }
}

private fun LazyListScope.localEnvironmentItems(
    snapshot: EnvironmentSnapshot,
    now: Long,
    stacked: Boolean,
    onDetails: (Long) -> Unit,
    onPrimary: (LinuxEnvironment) -> Unit,
    selectedIds: Set<Long>?,
    onSelect: (Long) -> Unit,
    onSendReport: ((LinuxEnvironment) -> Unit)?,
    deletingIds: Set<Long>,
    exportingIds: Set<Long>,
    pluginRuntimeNames: Map<PluginRuntimeRef, String> = emptyMap(),
) {
    val environments = snapshot.environments
    item(key = "local-environments-title") {
        Box(Modifier.animateItem()) { HomeGroupHeading(stringResource(R.string.my_environments)) }
    }
    itemsIndexed(environments, key = { _, environment -> environment.id }) { index, environment ->
        EnvironmentRow(
            modifier = Modifier.animateItem(),
            environment = environment,
            sessionCount = snapshot.terminalsOf(environment.id).size,
            now = now,
            stacked = stacked,
            onDetails = { onDetails(environment.id) },
            onPrimary = { onPrimary(environment) },
            selected = selectedIds?.contains(environment.id),
            onSelect = { onSelect(environment.id) },
            onSendReport = onSendReport?.let { send -> { send(environment) } },
            deleting = environment.id in deletingIds,
            exporting = environment.id in exportingIds,
            first = index == 0,
            last = index == environments.lastIndex,
            pluginRuntimeNames = pluginRuntimeNames,
        )
    }
}

/** One line that says what state the environment is in and what is going on inside it. */
@Composable
internal fun activitySummary(environment: LinuxEnvironment, sessionCount: Int, now: Long): String? = when {
    environment.status == EnvironmentStatus.Running || environment.status == EnvironmentStatus.Ready -> {
        val parts = buildList {
            if (sessionCount > 0) add(pluralStringResource(R.plurals.session_count, sessionCount, sessionCount))
            environment.startedAt?.let { add(stringResource(R.string.running_for, durationText(now - it))) }
        }
        facts(*parts.toTypedArray()).ifEmpty {
            environment.lastUsedAt?.let { stringResource(R.string.last_used, relativeTime(it, now)) }
        }
    }
    environment.status == EnvironmentStatus.Stopped ->
        environment.lastUsedAt?.let { stringResource(R.string.last_used, relativeTime(it, now)) }
            ?: stringResource(R.string.not_used_yet)
    else -> null
}

@Composable
private fun EnvironmentRow(
    modifier: Modifier,
    environment: LinuxEnvironment,
    sessionCount: Int,
    now: Long,
    stacked: Boolean,
    onDetails: () -> Unit,
    onPrimary: () -> Unit,
    selected: Boolean?,
    onSelect: () -> Unit,
    onSendReport: (() -> Unit)?,
    deleting: Boolean,
    exporting: Boolean,
    first: Boolean,
    last: Boolean,
    pluginRuntimeNames: Map<PluginRuntimeRef, String> = emptyMap(),
) {
    val shape = RoundedCornerShape(
        topStart = if (first) 20.dp else 0.dp,
        topEnd = if (first) 20.dp else 0.dp,
        bottomStart = if (last) 20.dp else 0.dp,
        bottomEnd = if (last) 20.dp else 0.dp,
    )
    // An environment being deleted takes no clicks at all, so it never joins a selection.
    val selectable = environment.canDelete && !deleting
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = shape,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Box {
            val name = environment.displayName()
            Column(
                Modifier.animateContentSize(tween(SHORT_UI_TRANSITION_MS), Alignment.TopStart),
            ) {
                val rowAction = when {
                    deleting -> Modifier
                    selected == null -> Modifier.actionRow(
                        onClickLabel = stringResource(R.string.environment_details),
                        onLongClickLabel = stringResource(R.string.select_item_for, name)
                            .takeIf { selectable },
                        onLongClick = onSelect.takeIf { selectable },
                        onClick = onDetails,
                    )
                    selectable -> Modifier.actionCheckbox(checked = selected, onToggle = onSelect)
                    else -> Modifier
                }
                Row(
                    modifier = Modifier.fillMaxWidth().then(rowAction).padding(start = 16.dp, end = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    DistributionIcon(environment.distribution)
                    ListItem(
                        headlineContent = { Text(name) },
                        supportingContent = {
                            Column(
                                Modifier.padding(top = 4.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                EnvironmentMetadata(
                                    environment,
                                    compact = true,
                                    runtimeName = environment.pluginRuntime?.let { pluginRuntimeNames[it] },
                                )
                                if (deleting) {
                                    EnvironmentDeleting()
                                } else {
                                    EnvironmentState(environment.status, activitySummary(environment, sessionCount, now), environment.install)
                                }
                            }
                        },
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                        modifier = Modifier.weight(1f),
                    )
                    // In selection the row action turns invisible but keeps its width and the
                    // circle fades in over it, so text beside it does not rewrap and the row keeps
                    // its height: a row that changed height would move the one under the finger.
                    Box(contentAlignment = Alignment.CenterEnd) {
                        if (!stacked) {
                            Box(Modifier.hiddenWhile(selected != null)) {
                                AnimatedContent(
                                    // The install's kind, not its byte counts, decides the button.
                                    targetState = Triple(deleting || exporting, environment.status, environment.install?.let { it::class }),
                                    transitionSpec = { fadeIn(tween(SHORT_UI_TRANSITION_MS)) togetherWith fadeOut(tween(SHORT_UI_TRANSITION_MS)) },
                                    contentAlignment = Alignment.CenterEnd,
                                    label = "row action",
                                ) { (busy, status, _) ->
                                    if (busy) {
                                        CircularProgressIndicator(
                                            Modifier.size(20.dp),
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            strokeWidth = 2.dp,
                                        )
                                    } else {
                                        EnvironmentAction(status, onPrimary, sessionCount > 0, compactFor = name, install = environment.install)
                                    }
                                }
                            }
                        }
                        SelectionMark(visible = selected != null && selectable, checked = selected == true)
                    }
                }
                if (stacked && !deleting && !exporting && environment.status != EnvironmentStatus.Starting) {
                    Box(
                        Modifier.fillMaxWidth().padding(end = 12.dp, bottom = 8.dp).hiddenWhile(selected != null),
                        Alignment.CenterEnd,
                    ) {
                        EnvironmentAction(environment.status, onPrimary, sessionCount > 0, compactFor = name, install = environment.install)
                    }
                }
                if (!deleting && environment.status == EnvironmentStatus.Failed) {
                    Column(
                        Modifier.padding(start = 72.dp, end = 16.dp, bottom = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(
                            environment.failureMessage(),
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall,
                        )
                        onSendReport?.let { report ->
                            // No side padding: the label lines up with the failure message above it.
                            ActionTextButton(onClick = report, contentPadding = PaddingValues(vertical = 8.dp)) {
                                Text(
                                    stringResource(R.string.problem_report_entry),
                                    style = MaterialTheme.typography.bodySmall,
                                )
                            }
                        }
                    }
                }
                if (!last) {
                    HorizontalDivider(
                        modifier = Modifier.padding(start = 72.dp, end = 16.dp),
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.12f),
                    )
                }
            }
        }
    }
}

/** The row's state line while its delete runs: a spinner and a word, like Starting's. */
@Composable
private fun EnvironmentDeleting() {
    Row(
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CircularProgressIndicator(
            Modifier.size(12.dp).clearAndSetSemantics {},
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            strokeWidth = 2.dp,
        )
        Text(
            stringResource(R.string.deleting_environment),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.labelMedium,
        )
    }
}

@Composable
internal fun EnvironmentState(status: EnvironmentStatus, detail: String? = null, install: RootfsInstall? = null) {
    val colorScheme = MaterialTheme.colorScheme
    // Only states that need attention get a dot and a word: green running, amber starting or
    // installing, red failed. An idle environment says nothing about itself; its button does.
    // An install that is running or failed speaks for the environment: it was never started.
    val installing = install is RootfsInstall.Installing
    val installFailed = install is RootfsInstall.Failed
    val label = when {
        installing -> R.string.installing
        installFailed -> R.string.install_failed_title
        else -> status.label
    }
    val failed = installFailed || (!installing && status == EnvironmentStatus.Failed)
    val busy = installing || (!installFailed && status == EnvironmentStatus.Starting)
    val dot = when {
        failed -> colorScheme.error
        busy -> StatusAmber
        status == EnvironmentStatus.Running -> StatusGreen
        else -> Color.Transparent
    }
    val color by animateColorAsState(
        if (failed) colorScheme.error else colorScheme.onSurfaceVariant,
        tween(SHORT_UI_TRANSITION_MS),
        label = "status text",
    )
    val dotColor by animateColorAsState(dot, tween(SHORT_UI_TRANSITION_MS), label = "status dot")
    // A live region re-announced every detail tick ("up N minutes"); only a status change is
    // worth interrupting the screen reader for, so the first composition stays silent too.
    val statusAnnouncement = label?.let { stringResource(it) }
    val view = LocalView.current
    var announced by remember { mutableStateOf(false) }
    LaunchedEffect(label) {
        if (announced && statusAnnouncement != null) {
            view.announceForAccessibility(statusAnnouncement)
        }
        announced = true
    }
    Row(
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.Top,
    ) {
        if (label == null) {
            if (detail != null) Text(facts(detail), color = color, style = MaterialTheme.typography.labelMedium)
            return@Row
        }
        if (busy && ValueAnimator.areAnimatorsEnabled()) {
            CircularProgressIndicator(
                Modifier.padding(top = 2.dp).size(12.dp).clearAndSetSemantics {},
                color = dot,
                strokeWidth = 2.dp,
            )
        } else {
            Box(Modifier.padding(top = 4.dp).size(8.dp).background(dotColor, CircleShape))
        }
        Text(
            facts(stringResource(label), detail),
            color = color,
            style = MaterialTheme.typography.labelMedium,
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun EnvironmentAction(
    status: EnvironmentStatus,
    onClick: () -> Unit,
    hasSession: Boolean,
    compactFor: String? = null,
    install: RootfsInstall? = null,
) {
    // An environment whose files are not all there yet can only continue its install; the
    // button says so instead of offering a start that would install anyway.
    val label = when {
        install is RootfsInstall.Installing -> return
        install is RootfsInstall.Failed -> R.string.retry
        install is RootfsInstall.Interrupted || install == RootfsInstall.Idle -> R.string.continue_install
        else -> when (status) {
            // Without a session to return to, every environment offers the same word, whatever
            // its runtime: a stopped rootfs and a ready Termux both start into a terminal.
            EnvironmentStatus.Running, EnvironmentStatus.Ready ->
                if (hasSession) R.string.resume_session else R.string.start
            EnvironmentStatus.Stopped -> R.string.start
            EnvironmentStatus.Failed -> R.string.retry
            EnvironmentStatus.Starting -> return
        }
    }
    val installAction = install != null && install != RootfsInstall.Installed
    val action = stringResource(label)
    if (compactFor != null) {
        val description = when (label) {
            R.string.start -> R.string.start_environment
            R.string.resume_session -> R.string.resume_session_for
            R.string.retry -> if (installAction) R.string.retry_install_for else R.string.retry_start_for
            else -> R.string.continue_install_for
        }
        val accessibleAction = stringResource(description, compactFor)
        val colors = MaterialTheme.colorScheme
        ActionTextButton(
            onClick = onClick,
            modifier = Modifier.heightIn(min = 48.dp).semantics { contentDescription = accessibleAction },
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
            contentColor = if (label == R.string.retry) colors.error else colors.primary,
        ) {
            ActionIcon(label)
            Text(action, Modifier.clearAndSetSemantics {})
        }
        return
    }
    val colors = MaterialTheme.colorScheme
    ActionTextButton(
        onClick = onClick,
        modifier = Modifier.heightIn(min = 48.dp),
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
        containerColor = colors.secondaryContainer,
        contentColor = colors.onSecondaryContainer,
    ) {
        ActionIcon(label)
        Text(action)
    }
}

/** The icon in front of a primary action: start, return to a session, or continue an install. Retrying has none. */
@Composable
private fun ActionIcon(label: Int) {
    val icon = when (label) {
        R.string.start -> R.drawable.ic_play
        R.string.resume_session -> R.drawable.ic_terminal
        R.string.continue_install -> R.drawable.ic_cloud_download
        else -> return
    }
    AppIcon(icon, modifier = Modifier.padding(end = 8.dp).size(18.dp))
}

@Composable
internal fun EmptyContent(
    icon: Int,
    title: String,
    message: String,
    modifier: Modifier = Modifier,
    action: (@Composable () -> Unit)? = null,
) {
    LazyColumn(
        modifier = modifier.fillMaxWidth(),
        contentPadding = PaddingValues(start = 32.dp, end = 32.dp, top = 88.dp, bottom = 24.dp),
    ) {
        item { EmptyPanel(icon, title, message, action = action) }
    }
}

@Composable
private fun EmptyPanel(
    icon: Int,
    title: String,
    message: String,
    modifier: Modifier = Modifier,
    action: (@Composable () -> Unit)? = null,
) {
    Column(
        modifier = modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Surface(shape = CircleShape, color = MaterialTheme.colorScheme.secondaryContainer) {
            Box(Modifier.size(64.dp), contentAlignment = Alignment.Center) {
                AppIcon(icon, modifier = Modifier.size(28.dp))
            }
        }
        SectionHeading(title, style = MaterialTheme.typography.headlineSmall.copy(textAlign = TextAlign.Center))
        Text(
            message,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier.widthIn(max = 360.dp),
        )
        if (action != null) Box(Modifier.padding(top = 8.dp)) { action() }
    }
}

internal val RuntimeKind.label: Int
    get() = when (this) {
        RuntimeKind.Avf -> R.string.runtime_avf
        RuntimeKind.PRoot -> R.string.runtime_proot
        RuntimeKind.ChrootNg -> R.string.runtime_chroot_ng
        RuntimeKind.Chroot -> R.string.runtime_chroot
        RuntimeKind.Termux -> R.string.runtime_termux
        RuntimeKind.Plugin -> R.string.runtime_plugin
    }

/**
 * The name a runtime option carries where one is picked: the full name without the privilege in
 * parentheses, since each option already states on its own line whether it needs root.
 */
internal val RuntimeKind.choiceLabel: Int
    get() = when (this) {
        RuntimeKind.PRoot -> R.string.runtime_proot_choice
        RuntimeKind.ChrootNg -> R.string.runtime_chroot_ng_choice
        RuntimeKind.Chroot -> R.string.runtime_chroot_choice
        // These names carry no privilege in parentheses to begin with.
        RuntimeKind.Avf, RuntimeKind.Termux, RuntimeKind.Plugin -> label
    }

internal val RuntimeKind.shortLabel: Int
    get() = when (this) {
        RuntimeKind.Avf -> R.string.runtime_avf_short
        RuntimeKind.PRoot -> R.string.runtime_proot_short
        RuntimeKind.ChrootNg -> R.string.runtime_chroot_ng_short
        RuntimeKind.Chroot -> R.string.runtime_chroot_short
        RuntimeKind.Termux -> R.string.runtime_termux
        RuntimeKind.Plugin -> R.string.runtime_plugin_short
    }

private val EnvironmentStatus.label: Int?
    get() = when (this) {
        EnvironmentStatus.Running -> R.string.running
        EnvironmentStatus.Starting -> R.string.starting
        EnvironmentStatus.Failed -> R.string.start_failed
        EnvironmentStatus.Stopped, EnvironmentStatus.Ready -> null
    }

internal val StatusAmber = Color(0xFFE0A100)
