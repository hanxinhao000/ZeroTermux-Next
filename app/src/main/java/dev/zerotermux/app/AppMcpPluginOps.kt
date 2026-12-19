package dev.zerotermux.app

import android.content.Context
import dev.zerotermux.R
import dev.zerotermux.catalog.CatalogState
import dev.zerotermux.catalog.PluginItem
import dev.zerotermux.catalog.data.CatalogRepositories
import dev.zerotermux.download.DownloadSite
import dev.zerotermux.download.data.NetworkMonitor
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.RuntimeProfile
import dev.zerotermux.environment.data.EnvironmentListing
import dev.zerotermux.environment.data.RuntimeProfiles
import dev.zerotermux.environment.data.uiLocaleTag
import dev.zerotermux.environment.profileFor
import dev.zerotermux.mcp.McpFailReason
import dev.zerotermux.mcp.McpOpResult
import dev.zerotermux.mcp.McpPlugin
import dev.zerotermux.mcp.McpPluginCatalogEntry
import dev.zerotermux.mcp.McpPluginCatalogState
import dev.zerotermux.mcp.McpPluginColorScheme
import dev.zerotermux.mcp.McpPluginContributions
import dev.zerotermux.mcp.McpPluginInstallResult
import dev.zerotermux.mcp.McpPluginKeyLayout
import dev.zerotermux.mcp.McpPluginRunOutcome
import dev.zerotermux.mcp.McpPluginTerminalAction
import dev.zerotermux.mcp.McpPluginTerminalColors
import dev.zerotermux.mcp.McpPluginUiOpenResult
import dev.zerotermux.mcp.McpPluginUiSubmitResult
import dev.zerotermux.mcp.McpPluginUiSummary
import dev.zerotermux.mcp.McpProgress
import dev.zerotermux.mcp.McpProgressSink
import dev.zerotermux.mcp.McpToolError
import dev.zerotermux.mcp.data.McpPluginOps
import dev.zerotermux.plugins.ContributionKind
import dev.zerotermux.plugins.InstalledPlugin
import dev.zerotermux.plugins.LocalizedText
import dev.zerotermux.plugins.PanelItem
import dev.zerotermux.plugins.PanelOption
import dev.zerotermux.plugins.PluginActionRow
import dev.zerotermux.plugins.PluginButton
import dev.zerotermux.plugins.PluginButtons
import dev.zerotermux.plugins.PluginCallResult
import dev.zerotermux.plugins.PluginCapability
import dev.zerotermux.plugins.PluginColorSchemeEntry
import dev.zerotermux.plugins.PluginComponent
import dev.zerotermux.plugins.PluginDependencyFailure
import dev.zerotermux.plugins.PluginDependencyProgress
import dev.zerotermux.plugins.PluginDownloadFailure
import dev.zerotermux.plugins.PluginDownloadState
import dev.zerotermux.plugins.PluginEmpty
import dev.zerotermux.plugins.PluginHeading
import dev.zerotermux.plugins.PluginImportResult
import dev.zerotermux.plugins.PluginInfo
import dev.zerotermux.plugins.PluginKeyLayoutEntry
import dev.zerotermux.plugins.PluginKind
import dev.zerotermux.plugins.PluginList
import dev.zerotermux.plugins.PluginManifest
import dev.zerotermux.plugins.PluginMultiSelect
import dev.zerotermux.plugins.PluginNumberField
import dev.zerotermux.plugins.PluginPageAction
import dev.zerotermux.plugins.PluginPageOpen
import dev.zerotermux.plugins.PluginProgress
import dev.zerotermux.plugins.PluginRadio
import dev.zerotermux.plugins.PluginRejectReason
import dev.zerotermux.plugins.PluginResponse
import dev.zerotermux.plugins.PluginRunMode
import dev.zerotermux.plugins.PluginRunResult
import dev.zerotermux.plugins.PluginRunStart
import dev.zerotermux.plugins.PluginScriptEvent
import dev.zerotermux.plugins.PluginSlider
import dev.zerotermux.plugins.PluginTerminalApply
import dev.zerotermux.plugins.PluginTerminalColors
import dev.zerotermux.plugins.PluginTextField
import dev.zerotermux.plugins.PluginToggle
import dev.zerotermux.plugins.PluginUiTarget
import dev.zerotermux.plugins.ScriptFailureKind
import dev.zerotermux.plugins.data.PluginDirs
import dev.zerotermux.plugins.data.PluginHosts
import dev.zerotermux.plugins.data.PluginPackageDownloads
import dev.zerotermux.plugins.data.PluginRuntime
import dev.zerotermux.plugins.declaredChanges
import dev.zerotermux.plugins.uiTarget
import dev.zerotermux.terminal.data.RealSessions
import java.io.File
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * The app's [McpPluginOps]: installed-plugin listing and the catalog/install/run
 * operations over the same stores the interface uses — [PluginHosts.store] is the
 * process-wide [dev.zerotermux.plugins.data.PluginStore] the view model shares, so an
 * MCP install, enable or uninstall is exactly what the plugin pages see and vice versa.
 *
 * The constructor takes lookups as lambdas so unit tests can point them at plain lists;
 * [create] wires the process-wide instances. Text fields resolve through the UI locale
 * per call, like the interface does.
 */
internal class AppMcpPluginOps(
    private val plugins: () -> List<InstalledPlugin>,
    private val locale: () -> String,
    private val catalogState: () -> CatalogState = { CatalogState.Unconfigured },
    private val setPluginEnabled: (String, Boolean) -> Unit = { _, _ -> },
    private val uninstallPlugin: suspend (String) -> Unit = {},
    private val installCatalogItem: suspend (PluginItem, McpProgressSink?) -> McpOpResult<McpPluginInstallResult> = { _, _ ->
        McpOpResult.Failed(McpToolError.Failed(McpFailReason.Unsupported))
    },
    private val environments: () -> List<LinuxEnvironment> = { emptyList() },
    private val profiles: () -> List<RuntimeProfile> = { emptyList() },
    private val runContribution: suspend (
        InstalledPlugin,
        LinuxEnvironment,
        RuntimeProfile?,
        ContributionTarget,
        Map<String, Any?>,
        McpProgressSink?,
    ) -> McpOpResult<McpPluginRunOutcome> = { _, _, _, _, _, _ ->
        McpOpResult.Failed(McpToolError.Failed(McpFailReason.Unsupported))
    },
    private val colorSchemes: () -> List<PluginColorSchemeEntry> = { emptyList() },
    private val keyLayouts: () -> List<PluginKeyLayoutEntry> = { emptyList() },
    private val openTarget: suspend (
        InstalledPlugin,
        PluginUiTarget,
        LinuxEnvironment,
        RuntimeProfile?,
    ) -> PluginPageOpen = { _, _, _, _ -> PluginPageOpen.Unsupported },
    private val submitTarget: suspend (
        InstalledPlugin,
        PluginUiTarget,
        LinuxEnvironment,
        RuntimeProfile?,
        String,
        Map<String, Any?>,
        PanelItem?,
        (PluginScriptEvent) -> Unit,
    ) -> PluginCallResult = { _, _, _, _, _, _, _, _ -> PluginCallResult.Unsupported },
) : McpPluginOps {

    /** A runnable contribution resolved from an installed plugin's manifest. */
    internal data class ContributionTarget(
        val id: String,
        val kind: PluginKind,
        val script: String,
        val title: LocalizedText,
        val mode: PluginRunMode,
    )

    override suspend fun list(): McpOpResult<List<McpPlugin>> =
        withContext(Dispatchers.IO) {
            val tag = locale()
            McpOpResult.Ok(plugins().map { it.toMcpPlugin(tag) })
        }

    override suspend fun catalog(): McpOpResult<McpPluginCatalogState> =
        withContext(Dispatchers.IO) {
            val state = when (val current = catalogState()) {
                CatalogState.Loading -> McpPluginCatalogState.Loading
                is CatalogState.Ready -> {
                    val tag = locale()
                    val entries = current.catalog.items
                        .filterIsInstance<PluginItem>()
                        .map { item ->
                            McpPluginCatalogEntry(
                                id = item.id,
                                name = item.manifest.name.resolve(tag),
                                version = item.version,
                                summary = item.manifest.summary.resolve(tag).takeIf { it.isNotEmpty() },
                                sizeBytes = item.size,
                            )
                        }
                    McpPluginCatalogState.Ready(entries)
                }
                CatalogState.Unreachable, CatalogState.Unconfigured -> McpPluginCatalogState.Unavailable
            }
            McpOpResult.Ok(state)
        }

    override suspend fun install(pluginId: String, progress: McpProgressSink?): McpOpResult<McpPluginInstallResult> {
        val ready = when (val current = catalogState()) {
            is CatalogState.Ready -> current
            CatalogState.Loading -> return McpOpResult.Failed(
                McpToolError.Failed(McpFailReason.Unavailable, "the plugin catalog is still loading"),
            )
            CatalogState.Unreachable, CatalogState.Unconfigured -> return McpOpResult.Failed(
                McpToolError.Failed(McpFailReason.Unavailable, "the plugin catalog is unavailable"),
            )
        }
        val item = ready.catalog.items
            .filterIsInstance<PluginItem>()
            .firstOrNull { it.id == pluginId }
            ?: return McpOpResult.Failed(McpToolError.NotFound("catalog plugin $pluginId"))
        return installCatalogItem(item, progress)
    }

    override suspend fun setEnabled(pluginId: String, enabled: Boolean): McpOpResult<Unit> =
        withContext(Dispatchers.IO) {
            if (plugins().none { it.id == pluginId }) {
                return@withContext McpOpResult.Failed(McpToolError.NotFound("plugin $pluginId"))
            }
            setPluginEnabled(pluginId, enabled)
            McpOpResult.Ok(Unit)
        }

    override suspend fun uninstall(pluginId: String): McpOpResult<Unit> =
        withContext(Dispatchers.IO) {
            if (plugins().none { it.id == pluginId }) {
                return@withContext McpOpResult.Failed(McpToolError.NotFound("plugin $pluginId"))
            }
            uninstallPlugin(pluginId)
            if (plugins().any { it.id == pluginId }) {
                return@withContext McpOpResult.Failed(
                    McpToolError.Failed(McpFailReason.Io, "the plugin directory could not be removed"),
                )
            }
            McpOpResult.Ok(Unit)
        }

    override suspend fun run(
        pluginId: String,
        contributionId: String,
        environmentId: Long,
        values: JSONObject?,
        progress: McpProgressSink?,
    ): McpOpResult<McpPluginRunOutcome> {
        val (plugin, environment) = when (val resolved = resolveActivePluginAndEnv(pluginId, environmentId)) {
            is McpOpResult.Ok -> resolved.value
            is McpOpResult.Failed -> return resolved
        }
        val target = plugin.findContribution(contributionId)
            ?: return McpOpResult.Failed(
                McpToolError.NotFound("contribution $contributionId in plugin $pluginId"),
            )
        val profile = profiles().profileFor(environment)
        return runContribution(plugin, environment, profile, target, jsonObjectToMap(values), progress)
    }

    override suspend fun contributions(): McpOpResult<McpPluginContributions> =
        withContext(Dispatchers.IO) {
            val tag = locale()
            val active = plugins().filter { it.enabled && !it.tampered && !it.outdatedSchema }
            val pages = active.flatMap { plugin ->
                plugin.manifest.contributions.pages.map { page ->
                    McpPluginUiSummary(
                        pluginId = plugin.id,
                        id = page.id,
                        title = page.title.resolve(tag),
                        info = page.info?.resolve(tag)?.takeIf { it.isNotEmpty() },
                    )
                }
            }
            val panels = active.flatMap { plugin ->
                plugin.manifest.contributions.panels.map { panel ->
                    McpPluginUiSummary(
                        pluginId = plugin.id,
                        id = panel.id,
                        title = panel.title.resolve(tag),
                        info = panel.info?.resolve(tag)?.takeIf { it.isNotEmpty() },
                    )
                }
            }
            val layouts = keyLayouts().map { layout ->
                McpPluginKeyLayout(
                    pluginId = layout.pluginId,
                    key = layout.key,
                    name = layout.name.resolve(tag),
                    rows = layout.rows,
                )
            }
            val schemes = colorSchemes().map { scheme ->
                McpPluginColorScheme(
                    pluginId = scheme.pluginId,
                    key = scheme.key,
                    name = scheme.name.resolve(tag),
                    colors = scheme.colors.toMcpColors(),
                )
            }
            val actions = active.flatMap { plugin ->
                val pluginName = plugin.manifest.name.resolve(tag)
                plugin.manifest.contributions.terminalActions.map { action ->
                    McpPluginTerminalAction(
                        pluginId = plugin.id,
                        pluginName = pluginName,
                        id = action.id,
                        title = action.title.resolve(tag),
                    )
                }
            }
            McpOpResult.Ok(
                McpPluginContributions(
                    pages = pages,
                    panels = panels,
                    keyLayouts = layouts,
                    colorSchemes = schemes,
                    terminalActions = actions,
                ),
            )
        }

    override suspend fun uiOpen(
        pluginId: String,
        targetId: String,
        environmentId: Long,
    ): McpOpResult<McpPluginUiOpenResult> {
        val (plugin, environment) = when (val resolved = resolveActivePluginAndEnv(pluginId, environmentId)) {
            is McpOpResult.Ok -> resolved.value
            is McpOpResult.Failed -> return resolved
        }
        val target = plugin.manifest.uiTarget(targetId)
            ?: return McpOpResult.Failed(McpToolError.NotFound("target $targetId in plugin $pluginId"))
        val profile = profiles().profileFor(environment)
        val tag = locale()
        val (title, info) = target.titleAndInfo(tag)
        return when (val opened = openTarget(plugin, target, environment, profile)) {
            PluginPageOpen.Unsupported -> McpOpResult.Ok(
                McpPluginUiOpenResult(
                    title = title,
                    info = info,
                    components = JSONArray(),
                    values = JSONObject(),
                    items = JSONArray(),
                    options = JSONObject(),
                    status = "unsupported",
                    progress = null,
                    message = null,
                ),
            )
            is PluginPageOpen.Failed -> McpOpResult.Failed(opened.toToolError())
            is PluginPageOpen.Ready -> try {
                McpOpResult.Ok(
                    McpPluginUiOpenResult(
                        title = title,
                        info = info,
                        components = JSONArray().also { array ->
                            opened.page.components.forEach { array.put(it.toJson(tag)) }
                        },
                        values = mapToJsonObject(opened.values),
                        items = JSONArray().also { array ->
                            opened.items.forEach { array.put(it.toJson()) }
                        },
                        options = optionsMapToJson(opened.options, tag),
                        status = "ready",
                        progress = null,
                        message = opened.message,
                    ),
                )
            } finally {
                // Close the persistent ui.load connection immediately because MCP tools/call is stateless.
                opened.connection.close()
            }
        }
    }

    override suspend fun uiSubmit(
        pluginId: String,
        targetId: String,
        environmentId: Long,
        component: String,
        values: JSONObject?,
        rowId: String?,
        progress: McpProgressSink?,
    ): McpOpResult<McpPluginUiSubmitResult> {
        val (plugin, environment) = when (val resolved = resolveActivePluginAndEnv(pluginId, environmentId)) {
            is McpOpResult.Ok -> resolved.value
            is McpOpResult.Failed -> return resolved
        }
        val target = plugin.manifest.uiTarget(targetId)
            ?: return McpOpResult.Failed(McpToolError.NotFound("target $targetId in plugin $pluginId"))
        val profile = profiles().profileFor(environment)
        val row = rowId?.let { PanelItem(id = it, title = it, subtitle = null, selected = false) }
        val result = coroutineScope {
            val channel = if (progress != null) Channel<McpProgress>(Channel.CONFLATED) else null
            val forwarder = channel?.let { ch ->
                launch {
                    for (event in ch) {
                        progress?.report(event)
                    }
                }
            }
            val onEvent: (PluginScriptEvent) -> Unit = { event ->
                when (event) {
                    is PluginScriptEvent.Progress -> channel?.trySend(McpProgress(fraction = event.value, message = null))
                    is PluginScriptEvent.Status -> channel?.trySend(McpProgress(fraction = null, message = event.text))
                    is PluginScriptEvent.Open -> Unit
                }
            }
            try {
                submitTarget(plugin, target, environment, profile, component, jsonObjectToMap(values), row, onEvent)
            } finally {
                channel?.close()
                forwarder?.join()
            }
        }
        return when (result) {
            PluginCallResult.Unsupported -> McpOpResult.Failed(
                McpToolError.Failed(McpFailReason.Unsupported, "this environment cannot run plugin scripts"),
            )
            is PluginCallResult.Failed -> McpOpResult.Failed(result.toToolError())
            is PluginCallResult.Responded -> {
                val response = result.response
                McpOpResult.Ok(
                    McpPluginUiSubmitResult(
                        ok = response.ok,
                        message = response.message ?: response.error,
                        updates = response.toUpdatesJson(),
                    ),
                )
            }
        }
    }

    private fun resolveActivePluginAndEnv(
        pluginId: String,
        environmentId: Long,
    ): McpOpResult<Pair<InstalledPlugin, LinuxEnvironment>> {
        val plugin = plugins().firstOrNull { it.id == pluginId }
            ?: return McpOpResult.Failed(McpToolError.NotFound("plugin $pluginId"))
        if (!plugin.enabled) {
            return McpOpResult.Failed(
                McpToolError.Failed(McpFailReason.Unavailable, "plugin $pluginId is disabled"),
            )
        }
        if (plugin.tampered) {
            return McpOpResult.Failed(
                McpToolError.Failed(McpFailReason.Unavailable, "plugin $pluginId failed integrity check"),
            )
        }
        if (plugin.outdatedSchema) {
            return McpOpResult.Failed(
                McpToolError.Failed(McpFailReason.Unsupported, "plugin $pluginId uses an outdated manifest schema"),
            )
        }
        val environment = environments().firstOrNull { it.id == environmentId }
            ?: return McpOpResult.Failed(McpToolError.NotFound("environment $environmentId"))
        if (plugin.environments != null && environmentId !in plugin.environments) {
            return McpOpResult.Failed(
                McpToolError.Failed(
                    McpFailReason.Unavailable,
                    "plugin $pluginId is not enabled for environment $environmentId",
                ),
            )
        }
        return McpOpResult.Ok(plugin to environment)
    }

    private fun InstalledPlugin.findContribution(contributionId: String): ContributionTarget? {
        manifest.contributions.terminalActions.firstOrNull { it.id == contributionId }?.let { action ->
            action.script?.let { script ->
                return ContributionTarget(
                    id = action.id,
                    kind = PluginKind.Action,
                    script = script,
                    title = action.title,
                    mode = action.run,
                )
            }
            action.panel?.let { panelId ->
                return findPanelContribution(panelId)
            }
        }
        manifest.contributions.environmentActions.firstOrNull { it.id == contributionId }?.let { action ->
            action.script?.let { script ->
                return ContributionTarget(
                    id = action.id,
                    kind = PluginKind.Action,
                    script = script,
                    title = action.title,
                    mode = action.run ?: PluginRunMode.Background,
                )
            }
            action.panel?.let { panelId ->
                return findPanelContribution(panelId)
            }
        }
        return findPanelContribution(contributionId)
    }

    private fun InstalledPlugin.findPanelContribution(panelId: String): ContributionTarget? =
        manifest.contributions.panels.firstOrNull { it.id == panelId }?.let { panel ->
            ContributionTarget(
                id = panel.id,
                kind = PluginKind.PanelSubmit,
                script = panel.script,
                title = panel.title,
                mode = panel.run,
            )
        }

    private fun InstalledPlugin.toMcpPlugin(localeTag: String): McpPlugin = McpPlugin(
        id = id,
        name = manifest.name.resolve(localeTag),
        version = manifest.version,
        summary = manifest.summary.resolve(localeTag).takeIf { it.isNotEmpty() },
        enabled = enabled,
        capabilities = manifest.capabilityWords(),
        environments = environments?.sorted().orEmpty(),
        tampered = tampered,
        outdatedSchema = outdatedSchema,
        developer = manifest.developer.takeIf { it.isNotEmpty() },
    )

    /**
     * The capability words [plugins/list] reports: the contribution kinds the manifest
     * declares (kebab-case, e.g. "terminal-actions"), the `capabilities` entries, the
     * `modify-environment` flag and the host-call capabilities — everything the manifest
     * says the plugin can do, in a stable order.
     */
    private fun PluginManifest.capabilityWords(): List<String> {
        val changes = declaredChanges(this)
        return buildList {
            changes.ui.forEach { add(it.wireWord) }
            capabilities.forEach { add(it.wireWord) }
            if (modifyEnvironment) add("modify-environment")
            changes.hostCapabilities.forEach { add(it.wireName) }
        }
    }

    private val ContributionKind.wireWord: String
        get() = when (this) {
            ContributionKind.ColorScheme -> "color-schemes"
            ContributionKind.ExtraKeys -> "extra-keys"
            ContributionKind.ExtraKeyAddition -> "extra-key-additions"
            ContributionKind.TerminalAction -> "terminal-actions"
            ContributionKind.EnvironmentAction -> "environment-actions"
            ContributionKind.Panel -> "panels"
            ContributionKind.Page -> "pages"
            ContributionKind.InfoRow -> "info-rows"
            ContributionKind.Runtime -> "runtimes"
            ContributionKind.BackgroundTask -> "background-tasks"
            ContributionKind.Service -> "services"
            ContributionKind.McpTool -> "mcp-tools"
            ContributionKind.Shortcut -> "shortcuts"
            ContributionKind.OnBoot -> "on-boot"
            ContributionKind.Hook -> "hooks"
            ContributionKind.TerminalStatus -> "terminal-status"
            ContributionKind.Secret -> "secrets"
        }

    private val PluginCapability.wireWord: String
        get() = when (this) {
            PluginCapability.Network -> "network"
            PluginCapability.ModifyFiles -> "modify-files"
            PluginCapability.Background -> "background"
        }

    companion object {
        /** The ops instance [AppMcpBackend] serves; the store is read fresh per call. */
        fun create(context: Context): AppMcpPluginOps {
            val app = context.applicationContext
            val store = PluginHosts.store(app)
            val catalog = CatalogRepositories.repository(app)
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val downloads = PluginPackageDownloads(
                downloadDir = File(app.filesDir, "plugin-downloads"),
                scope = scope,
                sites = DownloadSite.all(app),
                networkState = NetworkMonitor(app).state,
            )
            val dependencyInstaller = PluginDependencyInstaller(
                store = store,
                downloads = downloads,
                catalogItems = {
                    (catalog.state.value as? CatalogState.Ready)
                        ?.catalog?.items?.filterIsInstance<PluginItem>().orEmpty()
                },
            )
            val backend = EnvironmentListing.backend(app)
            val sessions = RealSessions.host(app)
            val runtime = PluginRuntime(app)
            val runs = PluginRuns(
                context = app,
                scope = scope,
                runtime = runtime,
                backend = backend,
                sessions = sessions,
                ensureTransport = { session, environment, profile ->
                    sessions.transport(session, environment, profile)
                },
            )
            val uiRunner = PluginUiRunner(
                pluginsRoot = File(app.filesDir, PluginDirs.ROOT),
                pluginRuntime = runtime,
                pluginRuns = runs,
                scope = scope,
            )
            val profilesStore = RuntimeProfiles.store(app)
            return AppMcpPluginOps(
                plugins = { store.plugins.value },
                locale = { uiLocaleTag(app) },
                catalogState = { catalog.state.value },
                setPluginEnabled = store::setEnabled,
                uninstallPlugin = { id -> store.uninstall(id).join() },
                installCatalogItem = { item, progress ->
                    downloadAndInstall(
                        context = app,
                        item = item,
                        downloads = downloads,
                        dependencyInstaller = dependencyInstaller,
                        localeTag = { uiLocaleTag(app) },
                        plugins = { store.plugins.value },
                        progress = progress,
                    )
                },
                environments = { backend.snapshot.value.environments },
                profiles = { profilesStore.profiles.value },
                runContribution = { plugin, environment, profile, target, values, progress ->
                    executeContribution(app, runs, plugin, environment, profile, target, values, uiLocaleTag(app), progress)
                },
                colorSchemes = { store.colorSchemes.value },
                keyLayouts = { store.keyLayouts.value },
                openTarget = { plugin, target, environment, profile ->
                    uiRunner.openPluginTarget(plugin, target, environment, profile)
                },
                submitTarget = { plugin, target, environment, profile, component, values, row, onEvent ->
                    uiRunner.sendPluginTarget(plugin, target, environment, profile, component, values, row, onEvent)
                },
            )
        }

        private suspend fun downloadAndInstall(
            context: Context,
            item: PluginItem,
            downloads: PluginPackageDownloads,
            dependencyInstaller: PluginDependencyInstaller,
            localeTag: () -> String,
            plugins: () -> List<InstalledPlugin>,
            progress: McpProgressSink?,
        ): McpOpResult<McpPluginInstallResult> = coroutineScope {
            val progressChannel = if (progress != null) Channel<McpProgress>(Channel.CONFLATED) else null
            val forwarder = progressChannel?.let { channel ->
                launch {
                    for (event in channel) {
                        progress?.report(event)
                    }
                }
            }
            val downloadState = try {
                downloads.download(item.toPackageRequest(installScope = null)) { done, total ->
                    val fraction = if (total > 0L) (done.toDouble() / total.toDouble()).coerceIn(0.0, 1.0) else null
                    progressChannel?.trySend(
                        McpProgress(
                            fraction = fraction,
                            message = context.getString(
                                R.string.mcp_progress_downloading_plugin,
                                item.manifest.name.resolve(localeTag()),
                            ),
                        ),
                    )
                }
            } finally {
                progressChannel?.close()
                forwarder?.join()
            }
            when (downloadState) {
                is PluginDownloadState.Downloading -> McpOpResult.Failed(
                    McpToolError.Failed(McpFailReason.Unknown, "download did not reach a terminal state"),
                )
                is PluginDownloadState.Failed -> McpOpResult.Failed(downloadState.kind.toToolError())
                is PluginDownloadState.Ready -> {
                    val result = try {
                        dependencyInstaller.install(downloadState.file)
                    } finally {
                        downloadState.file.delete()
                    }
                    when (result) {
                        null -> {
                            val depError = dependencyInstaller.progress.value as? PluginDependencyProgress.Failed
                            val reason = when (val failure = depError?.failure) {
                                is PluginDependencyFailure.Download -> failure.kind.toFailReason()
                                is PluginDependencyFailure.Install -> when (val installResult = failure.result) {
                                    is PluginImportResult.Rejected -> installResult.reason.toFailReason()
                                    is PluginImportResult.NeedsNewerApp -> McpFailReason.Unsupported
                                    is PluginImportResult.DependenciesUnmet -> McpFailReason.Unavailable
                                    is PluginImportResult.Installed -> McpFailReason.Unknown
                                }
                                null -> McpFailReason.Unavailable
                            }
                            val detail = depError?.let { "dependency ${it.pluginId} failed" }
                                ?: "plugin dependency install failed"
                            McpOpResult.Failed(McpToolError.Failed(reason, detail))
                        }
                        is PluginImportResult.Installed -> {
                            val tag = localeTag()
                            val installed = plugins().firstOrNull { it.id == result.pluginId }
                            val name = (installed?.manifest ?: item.manifest).name.resolve(tag)
                            McpOpResult.Ok(
                                McpPluginInstallResult(
                                    pluginId = result.pluginId,
                                    name = name,
                                    message = "Installed $name",
                                ),
                            )
                        }
                        is PluginImportResult.NeedsNewerApp -> McpOpResult.Failed(
                            McpToolError.Failed(
                                McpFailReason.Unsupported,
                                "requires app version ${result.minAppVersion} or newer",
                            ),
                        )
                        is PluginImportResult.DependenciesUnmet -> McpOpResult.Failed(
                            McpToolError.Failed(McpFailReason.Unavailable, "plugin dependencies could not be satisfied"),
                        )
                        is PluginImportResult.Rejected -> McpOpResult.Failed(
                            McpToolError.Failed(result.reason.toFailReason(), "plugin package rejected: ${result.reason.name}"),
                        )
                    }
                }
            }
        }

        private suspend fun executeContribution(
            context: Context,
            runs: PluginRuns,
            plugin: InstalledPlugin,
            environment: LinuxEnvironment,
            profile: RuntimeProfile?,
            target: ContributionTarget,
            values: Map<String, Any?>,
            localeTag: String,
            progress: McpProgressSink?,
        ): McpOpResult<McpPluginRunOutcome> {
            val started = runs.start(
                plugin = plugin,
                environment = environment,
                profile = profile,
                kind = target.kind,
                script = target.script,
                values = values,
                mode = target.mode,
                title = target.title,
                contributionId = target.id,
            )
            return when (started) {
                PluginRunStart.Unsupported -> McpOpResult.Failed(
                    McpToolError.Failed(McpFailReason.Unsupported, "this environment cannot run plugin scripts"),
                )
                is PluginRunStart.Failed -> McpOpResult.Failed(
                    McpToolError.Failed(McpFailReason.Unavailable, started.message ?: "plugin run failed to start"),
                )
                is PluginRunStart.Started -> {
                    progress?.report(
                        McpProgress(
                            fraction = null,
                            message = context.getString(
                                R.string.mcp_progress_running_plugin_action,
                                target.title.resolve(localeTag),
                            ),
                        ),
                    )
                    val result = runs.awaitResult(started.runId)
                        ?: return McpOpResult.Failed(
                            McpToolError.Failed(McpFailReason.Unknown, "plugin run ended without a result"),
                        )
                    val sessionKey = runs.runs.value[started.runId]?.sessionId?.toString()
                    McpOpResult.Ok(result.toMcpOutcome(sessionKey))
                }
            }
        }
    }
}

private fun PluginDownloadFailure.toFailReason(): McpFailReason = when (this) {
    PluginDownloadFailure.Unreachable, PluginDownloadFailure.NoProgress -> McpFailReason.Unavailable
    PluginDownloadFailure.Verify, PluginDownloadFailure.Space, PluginDownloadFailure.Failed -> McpFailReason.Io
}

private fun PluginDownloadFailure.toToolError(): McpToolError =
    McpToolError.Failed(toFailReason(), "plugin download failed: ${name.lowercase()}")

private fun PluginRejectReason.toFailReason(): McpFailReason = when (this) {
    PluginRejectReason.IoError -> McpFailReason.Io
    else -> McpFailReason.InvalidArgument
}

private fun PluginRunResult.toMcpOutcome(sessionKey: String?): McpPluginRunOutcome = when (this) {
    is PluginRunResult.Succeeded -> McpPluginRunOutcome(
        status = "succeeded",
        message = message,
        sessionKey = sessionKey,
        exitCode = null,
    )
    is PluginRunResult.Failed -> McpPluginRunOutcome(
        status = "failed",
        message = message,
        sessionKey = sessionKey,
        exitCode = null,
    )
    PluginRunResult.Cancelled -> McpPluginRunOutcome(
        status = "cancelled",
        message = null,
        sessionKey = sessionKey,
        exitCode = null,
    )
    PluginRunResult.Interrupted -> McpPluginRunOutcome(
        status = "interrupted",
        message = null,
        sessionKey = sessionKey,
        exitCode = null,
    )
    is PluginRunResult.SessionEnded -> McpPluginRunOutcome(
        status = "session_ended",
        message = null,
        sessionKey = sessionKey,
        exitCode = exitCode,
    )
}

internal fun jsonObjectToMap(obj: JSONObject?): Map<String, Any?> {
    if (obj == null) return emptyMap()
    val result = LinkedHashMap<String, Any?>(obj.length())
    val keys = obj.keys()
    while (keys.hasNext()) {
        val key = keys.next()
        result[key] = jsonValueToKotlin(obj.get(key))
    }
    return result
}

private fun jsonValueToKotlin(value: Any?): Any? = when (value) {
    null, JSONObject.NULL -> null
    is JSONObject -> jsonObjectToMap(value)
    is JSONArray -> List(value.length()) { index -> jsonValueToKotlin(value.get(index)) }
    else -> value
}

private fun mapToJsonObject(map: Map<String, Any?>): JSONObject = JSONObject().apply {
    map.forEach { (key, value) -> put(key, kotlinValueToJson(value)) }
}

private fun kotlinValueToJson(value: Any?): Any = when (value) {
    null -> JSONObject.NULL
    is Map<*, *> -> JSONObject().apply {
        value.forEach { (k, v) -> if (k != null) put(k.toString(), kotlinValueToJson(v)) }
    }
    is Iterable<*> -> JSONArray().apply { value.forEach { put(kotlinValueToJson(it)) } }
    else -> value
}

private fun Int.toHexRgb(): String = String.format(Locale.ROOT, "#%06x", this and 0xFFFFFF)

private fun PluginTerminalColors.toMcpColors(): McpPluginTerminalColors = McpPluginTerminalColors(
    foreground = foreground.toHexRgb(),
    background = background.toHexRgb(),
    cursor = cursor?.toHexRgb(),
    ansi = ansi.map { it.toHexRgb() },
)

private fun PluginUiTarget.titleAndInfo(localeTag: String): Pair<String, String?> = when (this) {
    is PluginUiTarget.Page -> contribution.title.resolve(localeTag) to
        contribution.info?.resolve(localeTag)?.takeIf { it.isNotEmpty() }
    is PluginUiTarget.Panel -> contribution.title.resolve(localeTag) to
        contribution.info?.resolve(localeTag)?.takeIf { it.isNotEmpty() }
}

private fun PluginPageOpen.Failed.toToolError(): McpToolError {
    val reason = when {
        failure == "page_file" -> McpFailReason.Io
        kind == ScriptFailureKind.Timeout -> McpFailReason.Timeout
        kind != null -> McpFailReason.Unavailable
        else -> McpFailReason.Unavailable
    }
    return McpToolError.Failed(reason, message ?: "plugin page failed to load")
}

private fun PluginCallResult.Failed.toToolError(): McpToolError {
    val reason = when (kind) {
        ScriptFailureKind.Timeout -> McpFailReason.Timeout
        null -> McpFailReason.Unavailable
        else -> McpFailReason.Unavailable
    }
    return McpToolError.Failed(reason, message ?: "plugin UI submit failed")
}

private fun PanelItem.toJson(): JSONObject = JSONObject()
    .put("id", id)
    .put("title", title)
    .put("subtitle", subtitle)
    .put("selected", selected)

private fun PanelOption.toJson(localeTag: String): JSONObject = JSONObject()
    .put("value", value)
    .put("label", label.resolve(localeTag))

private fun optionsMapToJson(options: Map<String, List<PanelOption>>, localeTag: String): JSONObject =
    JSONObject().apply {
        options.forEach { (key, list) ->
            put(key, JSONArray().also { array -> list.forEach { array.put(it.toJson(localeTag)) } })
        }
    }

private fun PluginPageAction.toJson(localeTag: String): JSONObject = when (this) {
    PluginPageAction.Submit -> JSONObject().put("type", "submit")
    is PluginPageAction.OpenPage -> JSONObject().put("type", "page").put("page", page)
    PluginPageAction.Back -> JSONObject().put("type", "back")
    is PluginPageAction.Confirm -> JSONObject()
        .put("type", "confirm")
        .put("text", text.resolve(localeTag))
        .put("action", action.toJson(localeTag))
}

private fun PluginButton.toJson(localeTag: String): JSONObject = JSONObject()
    .put("label", label?.resolve(localeTag))
    .put("icon", icon?.wireName)
    .put("action", action.toJson(localeTag))

private fun PluginComponent.toJson(localeTag: String): JSONObject = when (this) {
    is PluginHeading -> JSONObject()
        .put("type", "heading")
        .put("id", id)
        .put("text", text.resolve(localeTag))
    is PluginInfo -> JSONObject()
        .put("type", "info")
        .put("id", id)
        .put("label", label.resolve(localeTag))
        .put("value", value?.resolve(localeTag))
    is PluginActionRow -> JSONObject()
        .put("type", "action")
        .put("id", id)
        .put("title", title.resolve(localeTag))
        .put("icon", icon?.wireName)
        .put("action", action.toJson(localeTag))
        .put("value", value?.resolve(localeTag))
    is PluginTextField -> JSONObject()
        .put("type", "text")
        .put("id", id)
        .put("label", label.resolve(localeTag))
        .put("multiline", multiline)
        .put("password", password)
        .put("placeholder", placeholder?.resolve(localeTag))
        .put("value", value)
    is PluginNumberField -> JSONObject()
        .put("type", "number")
        .put("id", id)
        .put("label", label.resolve(localeTag))
        .put("min", min)
        .put("max", max)
        .put("step", step)
        .put("value", value)
    is PluginToggle -> JSONObject()
        .put("type", "toggle")
        .put("id", id)
        .put("label", label.resolve(localeTag))
        .put("value", value)
    is PluginRadio -> JSONObject()
        .put("type", "radio")
        .put("id", id)
        .put("label", label.resolve(localeTag))
        .put("options", JSONArray().also { a -> options.forEach { a.put(it.toJson(localeTag)) } })
        .put("value", value)
    is PluginMultiSelect -> JSONObject()
        .put("type", "multiselect")
        .put("id", id)
        .put("label", label.resolve(localeTag))
        .put("options", JSONArray().also { a -> options.forEach { a.put(it.toJson(localeTag)) } })
        .put("value", JSONArray(value))
    is PluginSlider -> JSONObject()
        .put("type", "slider")
        .put("id", id)
        .put("label", label.resolve(localeTag))
        .put("min", min)
        .put("max", max)
        .put("step", step)
        .put("value", value)
    is PluginList -> JSONObject()
        .put("type", "list")
        .put("id", id)
        .put("title", title?.resolve(localeTag))
        .put("action", action?.toJson(localeTag))
    is PluginButtons -> JSONObject()
        .put("type", "buttons")
        .put("id", id)
        .put("buttons", JSONArray().also { a -> buttons.forEach { a.put(it.toJson(localeTag)) } })
    is PluginProgress -> JSONObject()
        .put("type", "progress")
        .put("id", id)
        .put("label", label?.resolve(localeTag))
        .put("value", value)
    is PluginEmpty -> JSONObject()
        .put("type", "empty")
        .put("id", id)
        .put("text", text.resolve(localeTag))
}

private fun PluginResponse.toUpdatesJson(): JSONObject = JSONObject().apply {
    values?.let { put("values", mapToJsonObject(it)) }
    options?.let { put("options", mapToJsonObject(it)) }
    items?.let { put("items", kotlinValueToJson(it)) }
    page?.let { put("page", it) }
    close?.let { put("close", it) }
    apply?.takeUnless { it.isEmpty }?.let { put("apply", it.toJson()) }
}

private fun PluginTerminalApply.toJson(): JSONObject = JSONObject().apply {
    colorScheme?.let { scheme ->
        put(
            "colorScheme",
            JSONObject()
                .put("foreground", scheme.foreground.toHexRgb())
                .put("background", scheme.background.toHexRgb())
                .put("cursor", scheme.cursor?.toHexRgb())
                .put("ansi", JSONArray(scheme.ansi.map { it.toHexRgb() })),
        )
    }
    extraKeys?.let { rows ->
        put("extraKeys", JSONArray().also { outer -> rows.forEach { outer.put(JSONArray(it)) } })
    }
    fontSize?.let { put("fontSize", it) }
}
