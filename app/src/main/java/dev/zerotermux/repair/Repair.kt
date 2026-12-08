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
import dev.zerotermux.R
import dev.zerotermux.common.CenteredList
import dev.zerotermux.common.ActionTextButton
import dev.zerotermux.common.HomeGroupHeading
import dev.zerotermux.common.SHORT_UI_TRANSITION_MS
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
    onRepair: (Long) -> Unit,
    onDisablePlugins: () -> Unit,
    onExit: () -> Unit,
    modifier: Modifier = Modifier,
) {
    CenteredList(modifier) {
        item {
            Text(
                stringResource(R.string.repair_notice),
                modifier = Modifier.padding(horizontal = 16.dp),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (environments.isNotEmpty()) item(key = "environments") {
            Column {
                HomeGroupHeading(stringResource(R.string.repair_environments))
                RepairCard {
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
        }
        item(key = "plugins") {
            Column {
                HomeGroupHeading(stringResource(R.string.repair_plugins))
                RepairCard {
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
        }
        item(key = "exit") {
            Row(Modifier.fillMaxWidth().padding(top = 16.dp, end = 16.dp), horizontalArrangement = Arrangement.End) {
                Button(onClick = onExit, elevation = null) { Text(stringResource(R.string.repair_exit)) }
            }
        }
    }
}

@Composable
private fun RepairCard(content: @Composable () -> Unit) {
    Surface(shape = RoundedCornerShape(20.dp), color = MaterialTheme.colorScheme.surfaceContainerLow) {
        Column { content() }
    }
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
            AnimatedContent(
                targetState = title,
                transitionSpec = { fadeIn(tween(SHORT_UI_TRANSITION_MS)) togetherWith fadeOut(tween(SHORT_UI_TRANSITION_MS)) },
                label = "repair title",
            ) { Text(it, style = MaterialTheme.typography.bodyLarge) }
            if (detail != null) AnimatedContent(
                targetState = detail to detailColor,
                transitionSpec = { fadeIn(tween(SHORT_UI_TRANSITION_MS)) togetherWith fadeOut(tween(SHORT_UI_TRANSITION_MS)) },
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
