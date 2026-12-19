package dev.zerotermux.plugins.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp
import dev.zerotermux.R
import dev.zerotermux.common.ActionTextButton
import dev.zerotermux.common.keepTogether
import dev.zerotermux.common.pluralStringResource
import dev.zerotermux.common.stringResource
import dev.zerotermux.environment.label
import dev.zerotermux.environment.ui.displayName
import dev.zerotermux.environment.ui.profileName
import dev.zerotermux.plugins.PluginEnvironmentPlan

/**
 * Asks before a plugin's script changes an environment: one line per setting with its value
 * now and after, in the same dialog style as the terminal settings change.
 */
@Composable
internal fun PluginEnvironmentDialog(
    pluginName: String,
    plan: PluginEnvironmentPlan,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    val environment = plan.environment
    val defaultName = stringResource(environment.distribution.label)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.plugin_environment_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    stringResource(
                        R.string.plugin_environment_body, keepTogether(pluginName), keepTogether(environment.displayName()),
                    ),
                )
                plan.name?.let { name ->
                    Text(
                        stringResource(
                            R.string.plugin_environment_name,
                            keepTogether(name.before ?: defaultName), keepTogether(name.after ?: defaultName),
                        ),
                    )
                }
                plan.profile?.let { profile ->
                    val before = keepTogether(profileName(profile.before))
                    val after = keepTogether(profileName(profile.after))
                    Text(
                        stringResource(
                            if (plan.createsProfile) R.string.plugin_environment_profile_new
                            else R.string.plugin_environment_profile,
                            before, after,
                        ),
                    )
                    if (plan.createsProfile) {
                        Text(
                            pluralStringResource(
                                R.plurals.plugin_environment_profile_settings,
                                plan.newProfileSettings, plan.newProfileSettings,
                            ),
                        )
                    }
                }
                plan.loginShell?.let { shell ->
                    Text(
                        if (shell.before == null) {
                            stringResource(R.string.plugin_environment_shell_set, keepTogether(shell.after))
                        } else {
                            stringResource(
                                R.string.plugin_environment_shell,
                                keepTogether(shell.before), keepTogether(shell.after),
                            )
                        },
                    )
                }
            }
        },
        dismissButton = { ActionTextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
        confirmButton = { ActionTextButton(onClick = onConfirm) { Text(stringResource(R.string.plugin_apply_confirm)) } },
    )
}
