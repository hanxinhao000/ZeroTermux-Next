package dev.zerotermux.app

import android.util.Log
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.RuntimeProfile
import dev.zerotermux.plugins.InstalledPlugin
import dev.zerotermux.plugins.LocalizedText
import dev.zerotermux.plugins.PageContribution
import dev.zerotermux.plugins.PanelContribution
import dev.zerotermux.plugins.PanelItem
import dev.zerotermux.plugins.PluginCallResult
import dev.zerotermux.plugins.PluginKind
import dev.zerotermux.plugins.PluginPage
import dev.zerotermux.plugins.PluginPageConnection
import dev.zerotermux.plugins.PluginPageOpen
import dev.zerotermux.plugins.PluginPanelResult
import dev.zerotermux.plugins.PluginResponse
import dev.zerotermux.plugins.PluginRunMode
import dev.zerotermux.plugins.PluginRunProgress
import dev.zerotermux.plugins.PluginRunResult
import dev.zerotermux.plugins.PluginRunStart
import dev.zerotermux.plugins.PluginScriptEvent
import dev.zerotermux.plugins.data.PluginScriptProtocol
import dev.zerotermux.plugins.toPluginResponse
import dev.zerotermux.plugins.PluginUiTarget
import dev.zerotermux.plugins.PluginUiUpdate
import dev.zerotermux.plugins.components
import dev.zerotermux.plugins.data.PluginHosts
import dev.zerotermux.plugins.data.PluginPageFiles
import dev.zerotermux.plugins.data.PluginRuntime
import dev.zerotermux.plugins.data.PluginRuntimeCall
import dev.zerotermux.plugins.failureId
import dev.zerotermux.plugins.panelFieldDefault
import dev.zerotermux.plugins.panelFieldValue
import dev.zerotermux.plugins.panelItems
import dev.zerotermux.plugins.panelResponseOptions
import dev.zerotermux.plugins.pluginPageEvent
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.launch

/**
 * Shared execution layer for opening and submitting plugin pages and panels.
 * Used by both the phone UI ([PrototypeViewModel]) and the MCP backend ([AppMcpPluginOps]).
 */
internal class PluginUiRunner(
    private val pluginsRoot: File,
    private val pluginRuntime: PluginRuntime,
    private val pluginRuns: PluginRuns,
    private val scope: CoroutineScope,
) {
    /** A panel submit goes through the same run dispatch; a session submit has no reply channel. */
    suspend fun submitPluginPanel(
        plugin: InstalledPlugin,
        panel: PanelContribution,
        environment: LinuxEnvironment,
        profile: RuntimeProfile?,
        values: Map<String, Any?>,
        onEvent: (PluginScriptEvent) -> Unit = {},
    ): PluginCallResult = dispatchPluginRun(
        plugin, environment, profile, PluginKind.PanelSubmit, panel.script, values, panel.run, panel.title, panel.id, onEvent,
    )

    /**
     * Opens [page]: reads its installed file, then starts its `ui.load` call (a program-supplied
     * page asks the plugin's program instead). The call stays
     * resident so the script can keep pushing `{"ui": ...}` updates; the returned connection
     * ends it. A refusal or failure ends it here.
     */
    suspend fun openPluginPage(
        plugin: InstalledPlugin,
        page: PageContribution,
        environment: LinuxEnvironment,
        profile: RuntimeProfile?,
        onEvent: (PluginScriptEvent) -> Unit = {},
    ): PluginPageOpen {
        val parsed = PluginPageFiles.read(pluginsRoot, plugin, page)
            ?: return PluginPageOpen.Failed(message = null, failure = "page_file")
        if (page.program) {
            val programs = PluginHosts.programs ?: return PluginPageOpen.Unsupported
            return programs.pages.open(plugin, environment, page, parsed)
        }
        val timeout = PluginScriptProtocol.defaultTimeoutMs(PluginKind.UiLoad)
            ?: error("ui.load has no timeout")
        return when (
            val started = pluginRuntime.callPersistent(
                plugin, environment, PluginKind.UiLoad, page.script, timeout, profile = profile, onEvent = onEvent,
            )
        ) {
            PluginRuntimeCall.Unsupported -> PluginPageOpen.Unsupported
            is PluginRuntimeCall.Failed -> PluginPageOpen.Failed(started.message, started.kind.failureId, started.kind)
            is PluginRuntimeCall.Ready -> {
                val response = started.response
                val connection = object : PluginPageConnection {
                    override val updates = started.call.uiEvents
                    override fun close() {
                        scope.launch {
                            started.call.close()?.let { Log.w(PLUGIN_PAGE_TAG, "plugin=${plugin.id} page=${page.id} cleanup: $it") }
                        }
                    }
                }
                if (!response.ok) {
                    connection.close()
                    PluginPageOpen.Failed(response.error, failure = null)
                } else {
                    PluginPageOpen.Ready(
                        page = parsed,
                        values = response.values.orEmpty(),
                        options = panelResponseOptions(response.options),
                        items = panelItems(response.items),
                        message = response.message,
                        connection = connection,
                    )
                }
            }
        }
    }

    /** Opens a page or a panel as component-model pages. */
    suspend fun openPluginTarget(
        plugin: InstalledPlugin,
        target: PluginUiTarget,
        environment: LinuxEnvironment,
        profile: RuntimeProfile?,
        onEvent: (PluginScriptEvent) -> Unit = {},
    ): PluginPageOpen = when (target) {
        is PluginUiTarget.Page -> openPluginPage(plugin, target.contribution, environment, profile, onEvent)
        is PluginUiTarget.Panel -> when (
            val loaded = pluginRuntime.loadPanel(plugin, target.contribution, environment, profile, onEvent)
        ) {
            PluginPanelResult.Unsupported -> PluginPageOpen.Unsupported
            is PluginPanelResult.Failed -> PluginPageOpen.Failed(loaded.message, loaded.failure, loaded.kind)
            is PluginPanelResult.Ready -> {
                val panel = loaded.panel
                PluginPageOpen.Ready(
                    page = PluginPage(panel.schema.components()),
                    // A choice field without a value starts unselected; see panelFieldDefault.
                    values = panel.schema.fields.associate { field ->
                        field.key to (panelFieldValue(field, panel.values) ?: panelFieldDefault(field))
                    },
                    // The load already folded dynamic options into the schema.
                    options = emptyMap(),
                    items = panel.items,
                    message = null,
                    connection = PanelConnection,
                )
            }
        }
    }

    /**
     * A submit from the shared plugin sheet: a page sends its `ui.event`; a panel sends its
     * form values, or `item` for a tapped list row, as `panel.submit` always has.
     */
    suspend fun sendPluginTarget(
        plugin: InstalledPlugin,
        target: PluginUiTarget,
        environment: LinuxEnvironment,
        profile: RuntimeProfile?,
        component: String,
        values: Map<String, Any?>,
        row: PanelItem?,
        onEvent: (PluginScriptEvent) -> Unit = {},
    ): PluginCallResult = when (target) {
        is PluginUiTarget.Page -> sendPluginPageEvent(
            plugin, target.contribution, environment, profile, pluginPageEvent(component, values, row?.id), onEvent,
        )
        is PluginUiTarget.Panel -> submitPluginPanel(
            plugin, target.contribution, environment, profile, row?.let { mapOf("item" to it.id) } ?: values, onEvent,
        )
    }

    /** A page submit ([pluginPageEvent] as [event]) through the same run dispatch as panels. */
    suspend fun sendPluginPageEvent(
        plugin: InstalledPlugin,
        page: PageContribution,
        environment: LinuxEnvironment,
        profile: RuntimeProfile?,
        event: Map<String, Any?>,
        onEvent: (PluginScriptEvent) -> Unit = {},
    ): PluginCallResult {
        if (page.program) {
            val programs = PluginHosts.programs ?: return PluginCallResult.Unsupported
            return programs.pages.send(plugin, environment, page, event)
        }
        return dispatchPluginRun(
            plugin, environment, profile, PluginKind.UiEvent, page.script, event, page.run, page.title, page.id, onEvent,
        )
    }

    private suspend fun dispatchPluginRun(
        plugin: InstalledPlugin,
        environment: LinuxEnvironment,
        profile: RuntimeProfile?,
        kind: PluginKind,
        script: String,
        values: Map<String, Any?>,
        run: PluginRunMode,
        title: LocalizedText,
        contributionId: String,
        onEvent: (PluginScriptEvent) -> Unit,
    ): PluginCallResult = when (
        val started = pluginRuns.start(
            plugin, environment, profile, kind, script, values,
            mode = run, title = title, contributionId = contributionId,
        )
    ) {
        // A session run has no reply channel; the terminal session is the report.
        is PluginRunStart.Started -> if (run == PluginRunMode.Session) {
            PluginCallResult.Responded(PluginResponse(ok = true))
        } else {
            coroutineScope {
                val watcher = launch {
                    pluginRuns.runs.mapNotNull { it[started.runId] }
                        .map { it.status to it.progress }
                        .distinctUntilChanged()
                        .collect { (status, progress) ->
                            status?.let { onEvent(PluginScriptEvent.Status(it)) }
                            when (progress) {
                                is PluginRunProgress.Fraction -> onEvent(PluginScriptEvent.Progress(progress.value))
                                PluginRunProgress.Indeterminate -> onEvent(PluginScriptEvent.Progress(null))
                                PluginRunProgress.Unknown -> Unit
                            }
                        }
                }
                val result = pluginRuns.awaitResult(started.runId)?.toPluginCallResult()
                    ?: PluginCallResult.Failed(kind = null, message = null)
                watcher.cancel()
                result
            }
        }
        is PluginRunStart.Failed -> PluginCallResult.Failed(started.kind, started.message)
        PluginRunStart.Unsupported -> PluginCallResult.Unsupported
    }
}

/** The registry's terminal state as the call result the existing dialogs understand. */
internal fun PluginRunResult?.toPluginCallResult(): PluginCallResult? = when (this) {
    is PluginRunResult.Succeeded -> PluginCallResult.Responded(toPluginResponse(), notifyRefused)
    is PluginRunResult.Failed -> PluginCallResult.Failed(kind, message, open, notifyRefused)
    PluginRunResult.Cancelled, PluginRunResult.Interrupted, null ->
        PluginCallResult.Failed(kind = null, message = null)
    is PluginRunResult.SessionEnded -> PluginCallResult.Responded(PluginResponse(ok = true))
}

private const val PLUGIN_PAGE_TAG = "PluginPage"

/** A panel has no resident process: its load call answers and exits. */
private object PanelConnection : PluginPageConnection {
    override val updates: Flow<PluginUiUpdate> = emptyFlow()
    override fun close() = Unit
}
