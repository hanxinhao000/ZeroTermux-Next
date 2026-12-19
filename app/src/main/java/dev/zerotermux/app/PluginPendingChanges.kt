package dev.zerotermux.app

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import android.util.Log
import kotlinx.coroutines.launch
import dev.zerotermux.R
import dev.zerotermux.common.ActionTextButton
import dev.zerotermux.common.stringResource
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.plugins.InstalledPlugin
import dev.zerotermux.plugins.PluginEnvironmentChange
import dev.zerotermux.plugins.PluginEnvironmentPlan
import dev.zerotermux.plugins.PluginEnvironmentPlanResult
import dev.zerotermux.plugins.PluginTerminalApply
import dev.zerotermux.plugins.ui.PluginApplyDialog
import dev.zerotermux.plugins.ui.PluginEnvironmentDialog

/**
 * The changes a plugin's responses asked for that wait for the person: terminal settings and
 * environment settings. Every place that receives a response (menu actions, pages, panels,
 * keys) hands its changes to one of these and shows [PluginPendingChangesDialogs], so each
 * change is confirmed the same way before anything is written.
 */
@Stable
internal class PluginPendingChanges {
    internal var apply by mutableStateOf<PluginTerminalApply?>(null)
    internal var environment by mutableStateOf<PluginEnvironmentPlan?>(null)
    internal var writeFailed by mutableStateOf(false)
    internal var writing by mutableStateOf(false)

    /** Whether the person confirmed any change since the last time nothing was waiting. */
    internal var confirmed = false

    /** Nothing is waiting for the person. */
    val idle: Boolean get() = apply == null && environment == null && !writeFailed && !writing

    /**
     * Checks [change] and, when it holds something new, queues it for confirmation. False when
     * the response is invalid as a whole (the plugin may not change the environment, or it asked
     * for something that does not exist); the reason goes to the log.
     */
    internal suspend fun requestEnvironment(
        model: PrototypeViewModel,
        plugin: InstalledPlugin,
        environment: LinuxEnvironment,
        change: PluginEnvironmentChange,
    ): Boolean = when (val planned = model.planPluginEnvironment(plugin, environment, change)) {
        is PluginEnvironmentPlanResult.Invalid -> {
            Log.w(TAG, "plugin=${plugin.id} environment change refused: ${planned.reason}")
            false
        }
        is PluginEnvironmentPlanResult.Ready -> {
            if (!planned.plan.isEmpty) this.environment = planned.plan
            true
        }
    }

    private companion object {
        const val TAG = "PluginChanges"
    }
}

@Composable
internal fun PluginPendingChangesDialogs(
    pending: PluginPendingChanges,
    pluginName: String,
    model: PrototypeViewModel,
) {
    val scope = rememberCoroutineScope()
    // The terminal settings first, then the environment: one dialog at a time.
    pending.apply?.let { change ->
        PluginApplyDialog(
            pluginName = pluginName,
            change = change,
            onConfirm = {
                pending.apply = null
                pending.confirmed = true
                model.applyTerminalChange(change)
            },
            onDismiss = { pending.apply = null },
        )
    }
    val plan = pending.environment
    if (pending.apply == null && plan != null) {
        PluginEnvironmentDialog(
            pluginName = pluginName,
            plan = plan,
            onConfirm = {
                pending.environment = null
                pending.confirmed = true
                pending.writing = true
                scope.launch {
                    val written = model.applyPluginEnvironment(plan)
                    pending.writing = false
                    if (!written) pending.writeFailed = true
                }
            },
            onDismiss = { pending.environment = null },
        )
    }
    if (pending.writeFailed) {
        AlertDialog(
            onDismissRequest = { pending.writeFailed = false },
            text = { Text(stringResource(R.string.plugin_environment_failed)) },
            confirmButton = {
                ActionTextButton(onClick = { pending.writeFailed = false }) { Text(stringResource(R.string.close)) }
            },
        )
    }
}
