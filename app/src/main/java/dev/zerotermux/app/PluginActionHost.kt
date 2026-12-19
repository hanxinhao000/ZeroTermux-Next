package dev.zerotermux.app

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.zerotermux.R
import dev.zerotermux.common.ActionTextButton
import dev.zerotermux.common.keepTogether
import dev.zerotermux.common.stringResource
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.RuntimeProfile
import dev.zerotermux.environment.profileFor
import dev.zerotermux.plugins.EnvironmentPluginAction
import dev.zerotermux.plugins.ExtraKeySpec
import dev.zerotermux.plugins.InstalledPlugin
import dev.zerotermux.plugins.LocalizedText
import dev.zerotermux.plugins.PluginCallResult
import dev.zerotermux.plugins.PluginExtraKey
import dev.zerotermux.plugins.PluginRunMode
import dev.zerotermux.plugins.PluginUiTarget
import dev.zerotermux.plugins.PushedItem
import dev.zerotermux.plugins.TerminalPluginAction
import dev.zerotermux.plugins.ScriptFailureKind
import dev.zerotermux.plugins.TerminalPluginStatus
import dev.zerotermux.plugins.failureId
import dev.zerotermux.plugins.uiTarget
import dev.zerotermux.plugins.ui.PluginPageSheet
import dev.zerotermux.plugins.ui.pluginResultText
import dev.zerotermux.plugins.ui.resolve

/**
 * One menu entry a plugin contributes, started in one environment: it opens [target] in the
 * plugin sheet, or runs [script]. The terminal's More menu and the environment details page
 * build these from their own contribution kinds.
 */
internal data class PluginActionRequest(
    val plugin: InstalledPlugin,
    val environment: LinuxEnvironment,
    val actionId: String,
    val title: LocalizedText,
    val script: String?,
    val run: PluginRunMode?,
    val target: PluginUiTarget?,
    /** Set for an entry a program pushed: a tap that opens no page goes back to that program. */
    val pushed: PushedItem? = null,
) {
    val key: String get() = "${plugin.id}/$actionId"
}

internal fun TerminalPluginAction.request(environment: LinuxEnvironment) = PluginActionRequest(
    plugin, environment, action.id, action.title, action.script, action.run, target, pushed,
)

/** A script or page key as the same request a menu entry makes; text keys have none. */
internal fun PluginExtraKey.request(environment: LinuxEnvironment): PluginActionRequest? {
    val id = "$additionId#$index"
    return when (val key = spec) {
        is ExtraKeySpec.Text -> null
        is ExtraKeySpec.Script ->
            PluginActionRequest(plugin, environment, id, key.label ?: plugin.manifest.name, key.script, key.run, null)
        is ExtraKeySpec.Page ->
            PluginActionRequest(plugin, environment, id, key.label ?: plugin.manifest.name, null, null, target)
    }
}

/**
 * What a tap on a status row starts: the plugin's terminal action of that id, else the page or
 * panel of that id. Null when the status names nothing runnable, so the row stays plain text.
 */
internal fun TerminalPluginStatus.request(
    plugins: List<InstalledPlugin>,
    actions: List<TerminalPluginAction>,
    environment: LinuxEnvironment,
): PluginActionRequest? {
    val id = action ?: return null
    actions.firstOrNull { it.plugin.id == pluginId && it.action.id == id }?.let { return it.request(environment) }
    val plugin = plugins.firstOrNull { it.id == pluginId } ?: return null
    val target = plugin.manifest.uiTarget(id) ?: return null
    return PluginActionRequest(plugin, environment, id, plugin.manifest.name, null, null, target)
}

internal fun EnvironmentPluginAction.request(environment: LinuxEnvironment) = PluginActionRequest(
    plugin, environment, action.id, action.title, action.script, action.run, target, pushed,
)

/**
 * What the app shows for plugin actions: the sheet of the open page or panel, the confirmation
 * of a settings change a response asks for, and the result of a script run. One instance lives
 * at the top of the app so every page that offers plugin actions shares it.
 */
@Stable
internal class PluginActionHostState {
    internal var open by mutableStateOf<PluginActionRequest?>(null)
    internal var result by mutableStateOf<PluginCallResult?>(null)
    internal val pending = PluginPendingChanges()
    /** A response whose settings changes wait for the person; its message shows once they are settled. */
    internal var held by mutableStateOf<PluginCallResult.Responded?>(null)
    /** One script action at a time: menus mark the running entry and refuse the rest. */
    var running by mutableStateOf<String?>(null)
        internal set
    /** The action whose outcome is on screen, for the plugin name and the problem report. */
    internal var last by mutableStateOf<PluginActionRequest?>(null)
    /**
     * Bumped whenever a plugin may have changed an environment: its sheet closed or its script
     * finished. Info rows read it as a key, so they show the state the action left behind.
     */
    var revision by mutableIntStateOf(0)
        private set

    internal fun changed() {
        revision++
    }
}

@Composable
internal fun rememberPluginActionHost(): PluginActionHostState = remember { PluginActionHostState() }

/**
 * Whether a run's result names the notification switch: only when that run's own `notify` was
 * refused, and the app's notifications are still off. Another plugin's denial, or one from an
 * earlier run, says nothing about this result.
 */
internal fun notifyOffShown(result: PluginCallResult, notificationsAllowed: Boolean): Boolean {
    if (notificationsAllowed) return false
    return when (result) {
        is PluginCallResult.Responded -> result.notifyRefused
        is PluginCallResult.Failed -> result.notifyRefused
        PluginCallResult.Unsupported -> false
    }
}

/** Opens [request]'s page or panel, or runs its script; a second script run waits for the first. */
internal fun PluginActionHostState.start(request: PluginActionRequest, model: PrototypeViewModel, profiles: List<RuntimeProfile>) {
    val script = request.script
    when {
        request.target != null -> open = request
        request.pushed != null -> {
            if (running != null) return
            running = request.key
            last = request
            model.activateSurface(request.plugin, request.environment.id, request.pushed, request.actionId, null)
        }
        script != null -> {
            if (running != null) return
            running = request.key
            last = request
            model.runPluginAction(
                request.plugin, request.environment, profiles.profileFor(request.environment),
                request.actionId, request.title, script, request.run,
            )
            // A session run answers at once; its progress lives in the terminal tab.
            if (request.run == PluginRunMode.Session) running = null
        }
    }
}

@Composable
internal fun PluginActionHost(
    state: PluginActionHostState,
    model: PrototypeViewModel,
    profiles: List<RuntimeProfile>,
    /** Opens a problem report for a runtime-side failure; null when the build has no report endpoint. */
    onReport: ((String, PluginActionRequest) -> Unit)?,
    /** Whether the app may post notifications; a plugin blocked while it is off is named in the result. */
    notificationsAllowed: Boolean,
    onAllowNotifications: () -> Unit,
) {
    val finished by model.pluginActionResult.collectAsStateWithLifecycle()
    LaunchedEffect(finished) {
        val result = finished ?: return@LaunchedEffect
        model.pluginActionResult.value = null
        state.running = null
        state.changed()
        // A response that asks to change terminal or environment settings is confirmed first;
        // every other outcome gets the dialog: text or error when the script gave one, the
        // "done" line when it answered silently.
        state.pending.confirmed = false
        val request = state.last
        val response = (result as? PluginCallResult.Responded)?.response
        val apply = response?.apply?.takeUnless { it.isEmpty }
        val environment = response?.environment
        if (apply != null) state.pending.apply = apply
        var invalid = false
        if (environment != null && request != null) {
            invalid = !state.pending.requestEnvironment(
                model, request.plugin, request.environment, environment,
            )
        }
        when {
            invalid -> {
                state.pending.apply = null
                state.result = PluginCallResult.Failed(ScriptFailureKind.InvalidJson, null)
            }
            state.pending.idle -> state.result = result
            else -> state.held = result as PluginCallResult.Responded
        }
    }
    // Once the person has settled every change, the script's own words still show if they
    // confirmed something; a refusal of all of them shows nothing.
    val settled = state.pending.idle
    LaunchedEffect(settled) {
        val held = state.held ?: return@LaunchedEffect
        if (!settled) return@LaunchedEffect
        state.held = null
        if (state.pending.confirmed && held.response.message != null) {
            state.result = held.copy(response = held.response.copy(apply = null, environment = null))
        }
        state.pending.confirmed = false
    }
    state.open?.let { request ->
        val start = request.target ?: return@let
        val profile = profiles.profileFor(request.environment)
        PluginPageSheet(
            pluginId = request.plugin.id,
            start = start,
            resolve = request.plugin.manifest::uiTarget,
            open = { target, onEvent -> model.openPluginTarget(request.plugin, target, request.environment, profile, onEvent) },
            send = { target, component, values, row, onEvent ->
                model.sendPluginTarget(request.plugin, target, request.environment, profile, component, values, row, onEvent)
            },
            onApply = { change ->
                state.last = request
                state.pending.apply = change
            },
            onEnvironment = { change ->
                state.last = request
                state.pending.requestEnvironment(
                    model, request.plugin, request.environment, change,
                )
            },
            onDismiss = {
                state.open = null
                state.changed()
            },
            onReport = onReport?.let { report ->
                { failure ->
                    state.open = null
                    report(failure, request)
                }
            },
        )
    }
    PluginPendingChangesDialogs(
        pending = state.pending,
        pluginName = state.last?.plugin?.manifest?.name?.resolve().orEmpty(),
        model = model,
    )
    state.result?.let { result ->
        // A script that timed out, crashed or answered nothing readable is not the person's
        // doing; a plugin that answered "failed" with its own reason is.
        val failed = result as? PluginCallResult.Failed
        val reportRequest = state.last.takeIf { failed != null && onReport != null }
        // A refused notification looks like a script error; say what is off and where to turn it on.
        val notifyOff = state.last?.plugin?.takeIf { notifyOffShown(result, notificationsAllowed) }
        AlertDialog(
            onDismissRequest = { state.result = null },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(pluginResultText(result))
                    notifyOff?.let {
                        Text(stringResource(R.string.plugin_notify_off_body, keepTogether(it.manifest.name.resolve())))
                    }
                }
            },
            dismissButton = if (reportRequest != null || notifyOff != null) {
                {
                    Row {
                        if (notifyOff != null) {
                            ActionTextButton(onClick = {
                                state.result = null
                                onAllowNotifications()
                            }) { Text(stringResource(R.string.go_to_settings)) }
                        }
                        if (reportRequest != null) {
                            ActionTextButton(onClick = {
                                state.result = null
                                onReport?.invoke(failed?.kind.failureId, reportRequest)
                            }) { Text(stringResource(R.string.problem_report_entry)) }
                        }
                    }
                }
            } else {
                null
            },
            confirmButton = {
                ActionTextButton(onClick = { state.result = null }) {
                    Text(stringResource(R.string.close))
                }
            },
        )
    }
}
