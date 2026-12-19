package dev.zerotermux.repair

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import dev.zerotermux.R
import dev.zerotermux.common.AppActionRow
import dev.zerotermux.common.AppInfoRow
import dev.zerotermux.common.RepairSession
import dev.zerotermux.common.Reveal
import dev.zerotermux.common.facts
import dev.zerotermux.common.relativeTime
import dev.zerotermux.common.rememberNow
import dev.zerotermux.plugins.LocalizedText
import dev.zerotermux.plugins.RepairPlugin
import dev.zerotermux.plugins.runs.PluginRunOutcome
import dev.zerotermux.plugins.ui.resolve
import dev.zerotermux.common.CenteredList
import dev.zerotermux.common.ActionTextButton
import dev.zerotermux.common.RowGroup
import dev.zerotermux.common.SHORT_UI_TRANSITION_MS
import dev.zerotermux.common.StateSwap
import dev.zerotermux.common.stringResource
import dev.zerotermux.environment.EnvironmentStatus
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.ui.DistributionIcon
import dev.zerotermux.environment.ui.displayName

/**
 * Opened from the launcher's "Repair mode" shortcut. The app starts without plugins and without
 * environment startup scripts, and offers the repairs that bring a broken setup back. Leaving
 * repair mode restores plugins exactly as they were; disabling them all is a separate,
 * permanent action.
 */
@Composable
internal fun RepairPage(
    environments: List<LinuxEnvironment>,
    repaired: Set<Long>,
    pluginsDisabled: Boolean,
    session: RepairSession?,
    /** The plugin an automatic session named, kept after it is uninstalled so the reason still reads. */
    reasonPlugin: LocalizedText?,
    suspects: List<RepairPlugin>,
    onRepair: (Long) -> Unit,
    onDisablePlugins: () -> Unit,
    onDisableSuspect: (String) -> Unit,
    onRollbackSuspect: (String) -> Unit,
    onUninstallSuspect: (String) -> Unit,
    onResetTerminal: () -> Unit,
    onOpenRuns: () -> Unit,
    onReport: (() -> Unit)?,
    onExit: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var terminalReset by rememberSaveable { mutableStateOf(false) }
    var confirmReset by rememberSaveable { mutableStateOf(false) }
    var uninstalling by rememberSaveable { mutableStateOf<String?>(null) }
    CenteredList(modifier) {
        item {
            Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (session is RepairSession.Automatic) {
                    val ids = session.repair.pluginIds
                    Text(
                        when {
                            ids.isEmpty() -> stringResource(R.string.repair_auto_reason_startup)
                            ids.size == 1 && reasonPlugin != null ->
                                stringResource(R.string.repair_auto_reason_plugin, reasonPlugin.resolve())
                            else -> stringResource(R.string.repair_auto_reason_plugins)
                        },
                        style = MaterialTheme.typography.bodyLarge,
                    )
                }
                Text(
                    stringResource(R.string.repair_notice),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        if (suspects.isNotEmpty()) item(key = "suspects") {
            RowGroup(stringResource(R.string.repair_auto_suspects), Modifier.animateItem()) {
                suspects.forEach { plugin ->
                    SuspectRow(
                        plugin = plugin,
                        onDisable = { onDisableSuspect(plugin.id) },
                        onRollback = { onRollbackSuspect(plugin.id) },
                        onUninstall = { uninstalling = plugin.id },
                    )
                }
            }
        }
        if (environments.isNotEmpty()) item(key = "environments") {
            RowGroup(stringResource(R.string.repair_environments)) {
                environments.forEach { environment ->
                    val failed = environment.status == EnvironmentStatus.Failed
                    RepairRow(
                        leading = { DistributionIcon(environment.distribution) },
                        title = environment.displayName(),
                        detail = stringResource(
                            when {
                                failed -> R.string.repair_env_failed
                                environment.id in repaired -> R.string.repair_env_repaired
                                else -> R.string.repair_env_ok
                            },
                        ),
                        detailColor = if (failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                        action = if (failed) R.string.repair_action else null,
                        onAction = { onRepair(environment.id) },
                    )
                }
            }
        }
        item(key = "plugins") {
            RowGroup(stringResource(R.string.repair_plugins)) {
                // Session state first: repair mode unloads plugins without touching
                // their saved choices, so they come back on exit.
                RepairRow(
                    leading = null,
                    title = stringResource(R.string.repair_plugins_session),
                    detail = stringResource(R.string.repair_plugins_session_detail),
                    detailColor = MaterialTheme.colorScheme.onSurfaceVariant,
                    action = null,
                    onAction = {},
                )
                // The permanent half: an explicit choice that survives the next launch.
                RepairRow(
                    leading = null,
                    title = stringResource(R.string.repair_plugins_all),
                    detail = stringResource(
                        if (pluginsDisabled) {
                            R.string.repair_plugins_disabled
                        } else {
                            R.string.repair_plugins_disable_detail
                        },
                    ),
                    detailColor = if (pluginsDisabled) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    action = if (pluginsDisabled) null else R.string.repair_action_disable,
                    onAction = onDisablePlugins,
                )
            }
        }
        item(key = "terminal") {
            RowGroup(stringResource(R.string.repair_terminal)) {
                RepairRow(
                    leading = null,
                    title = stringResource(R.string.repair_terminal_settings),
                    detail = stringResource(
                        if (terminalReset) R.string.repair_terminal_done else R.string.repair_terminal_detail,
                    ),
                    detailColor = MaterialTheme.colorScheme.onSurfaceVariant,
                    action = if (terminalReset) null else R.string.repair_terminal_action,
                    onAction = { confirmReset = true },
                )
            }
        }
        item(key = "records") {
            RowGroup(stringResource(R.string.repair_records)) {
                AppActionRow(label = stringResource(R.string.repair_run_records), onClick = onOpenRuns)
                if (onReport != null) {
                    AppActionRow(label = stringResource(R.string.repair_report), onClick = onReport)
                }
            }
        }
        item(key = "exit") {
            Row(Modifier.fillMaxWidth().padding(top = 16.dp, end = 16.dp), horizontalArrangement = Arrangement.End) {
                Button(onClick = onExit, elevation = null) { Text(stringResource(R.string.repair_exit)) }
            }
        }
    }
    if (confirmReset) {
        AlertDialog(
            onDismissRequest = { confirmReset = false },
            title = { Text(stringResource(R.string.repair_terminal_confirm)) },
            text = { Text(stringResource(R.string.repair_terminal_confirm_body)) },
            dismissButton = {
                ActionTextButton(onClick = { confirmReset = false }) { Text(stringResource(R.string.cancel)) }
            },
            confirmButton = {
                ActionTextButton(
                    onClick = {
                        confirmReset = false
                        terminalReset = true
                        onResetTerminal()
                    },
                ) { Text(stringResource(R.string.repair_terminal_action)) }
            },
        )
    }
    // The name is read from the suspect still listed; the dialog closes if it is gone.
    val target = suspects.firstOrNull { it.id == uninstalling }
    if (uninstalling != null && target == null) uninstalling = null
    if (target != null) {
        val name = target.name.resolve()
        AlertDialog(
            onDismissRequest = { uninstalling = null },
            title = { Text(stringResource(R.string.uninstall_confirm, name)) },
            text = { Text(stringResource(R.string.uninstall_body)) },
            dismissButton = {
                ActionTextButton(onClick = { uninstalling = null }) { Text(stringResource(R.string.cancel)) }
            },
            confirmButton = {
                ActionTextButton(
                    onClick = {
                        uninstalling = null
                        onUninstallSuspect(target.id)
                    },
                    contentColor = MaterialTheme.colorScheme.error,
                ) { Text(stringResource(R.string.uninstall)) }
            },
        )
    }
}

/** One plugin an automatic session names: what it is, and the three ways to stop it from running. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SuspectRow(
    plugin: RepairPlugin,
    onDisable: () -> Unit,
    onRollback: () -> Unit,
    onUninstall: () -> Unit,
) {
    Column(Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, top = 12.dp, bottom = 4.dp)) {
        Text(plugin.name.resolve(), style = MaterialTheme.typography.bodyLarge)
        StateSwap(targetState = plugin.enabled to plugin.version, label = "suspect detail") { (enabled, version) ->
            Text(
                facts(
                    stringResource(R.string.plugin_version, version),
                    if (enabled) null else stringResource(R.string.plugin_disabled),
                ),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        // Text buttons carry 12 dp of padding of their own; pulling the row back lines their words up with the name above.
        FlowRow(Modifier.offset(x = (-12).dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            Reveal(plugin.enabled, label = "suspect disable") {
                ActionTextButton(onClick = onDisable) { Text(stringResource(R.string.plugin_disable)) }
            }
            // A previous version exists only after an update; without one there is nothing to go back to.
            plugin.previousVersion?.let { previous ->
                ActionTextButton(onClick = onRollback) {
                    Text(stringResource(R.string.repair_suspect_rollback, previous))
                }
            }
            ActionTextButton(onClick = onUninstall, contentColor = MaterialTheme.colorScheme.error) {
                Text(stringResource(R.string.uninstall))
            }
        }
    }
}

/** The plugin script calls of the last while, newest first, read from the run records. */
@Composable
internal fun RepairRunsPage(runs: List<RepairRun>?, modifier: Modifier = Modifier) {
    val now = rememberNow()
    StateSwap(targetState = runs?.isEmpty(), modifier = modifier.fillMaxWidth(), label = "repair runs") { empty ->
        when (empty) {
            null -> Box(Modifier.fillMaxWidth().padding(top = 48.dp), contentAlignment = Alignment.TopCenter) {
                CircularProgressIndicator()
            }
            true -> Box(Modifier.fillMaxWidth().padding(top = 48.dp), contentAlignment = Alignment.TopCenter) {
                Text(
                    stringResource(R.string.repair_runs_empty),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            false -> CenteredList(Modifier) {
                item {
                    RowGroup(null) {
                        runs.orEmpty().forEach { run ->
                            val record = run.record
                            AppInfoRow(
                                label = run.plugin.resolve(),
                                value = stringResource(outcomeLabel(record.outcome)),
                                supporting = facts(relativeTime(record.startedAt, now), record.error?.lineSequence()?.firstOrNull()),
                            )
                        }
                    }
                }
            }
        }
    }
}

private fun outcomeLabel(outcome: PluginRunOutcome): Int = when (outcome) {
    PluginRunOutcome.Succeeded -> R.string.repair_run_succeeded
    PluginRunOutcome.Failed -> R.string.repair_run_failed
    PluginRunOutcome.Cancelled -> R.string.repair_run_cancelled
    PluginRunOutcome.Interrupted -> R.string.repair_run_interrupted
}

@Composable
private fun RepairRow(
    leading: (@Composable () -> Unit)?,
    title: String,
    detail: String?,
    detailColor: Color,
    action: Int?,
    onAction: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 72.dp).padding(start = 16.dp, end = 4.dp, top = 12.dp, bottom = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        leading?.invoke()
        Column(Modifier.weight(1f)) {
            StateSwap(
                targetState = title,
                label = "repair title",
            ) { Text(it, style = MaterialTheme.typography.bodyLarge) }
            if (detail != null) StateSwap(
                targetState = detail to detailColor,
                label = "repair detail",
            ) { (text, color) ->
                Text(text, style = MaterialTheme.typography.bodyMedium, color = color)
            }
        }
        AnimatedContent(
            targetState = action,
            transitionSpec = { fadeIn(tween(SHORT_UI_TRANSITION_MS)) togetherWith fadeOut(tween(SHORT_UI_TRANSITION_MS)) },
            contentAlignment = Alignment.CenterEnd,
            label = "repair action",
        ) { shown ->
            if (shown != null) ActionTextButton(onClick = onAction) { Text(stringResource(shown)) }
        }
    }
}
