package dev.zerotermux.app

import android.net.Uri
import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.zerotermux.ai.AgentContext
import dev.zerotermux.ai.AgentTurn
import dev.zerotermux.catalog.CatalogState
import dev.zerotermux.catalog.PluginItem
import dev.zerotermux.common.pluralStringResource
import dev.zerotermux.environment.profileUsage
import dev.zerotermux.environment.data.readPreviewManifest
import dev.zerotermux.environment.ui.BatchDeleteDialog
import dev.zerotermux.environment.ui.BatchExportResultDialog
import dev.zerotermux.environment.ui.DeleteEnvironmentDialog
import dev.zerotermux.environment.ui.DistributionIcon
import dev.zerotermux.environment.ui.StopEnvironmentDialog
import dev.zerotermux.environment.ui.displayName
import dev.zerotermux.settings.Destination
import dev.zerotermux.ssh.KeyImportResult
import dev.zerotermux.ssh.SshKeyActions
import dev.zerotermux.ssh.data.MockSshAuthenticator
import dev.zerotermux.environment.data.MockRuntimeProbe
import dev.zerotermux.environment.data.RuntimeProfileStore
import dev.zerotermux.environment.data.SwitchingEnvironmentBackend
import dev.zerotermux.ssh.data.SshKeyStore
import dev.zerotermux.ssh.data.keyFileName
import dev.zerotermux.ssh.ui.SshAuthenticationDialog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import dev.zerotermux.R
import dev.zerotermux.common.ActionIconButton
import dev.zerotermux.common.ActionTextButton
import dev.zerotermux.common.AddButton
import dev.zerotermux.common.AppIcon
import dev.zerotermux.common.AppTopBar
import dev.zerotermux.common.SHORT_UI_TRANSITION_MS
import dev.zerotermux.common.plainText
import dev.zerotermux.common.stringResource
import dev.zerotermux.environment.Distribution
import dev.zerotermux.environment.EnvironmentSnapshot
import dev.zerotermux.environment.EnvironmentStatus
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.PluginRuntimeRef
import dev.zerotermux.environment.TerminalSession
import dev.zerotermux.environment.PreviewManifest
import dev.zerotermux.environment.data.environmentFilesPresent
import dev.zerotermux.environment.previewFilename
import dev.zerotermux.environment.profileFor
import dev.zerotermux.environment.ui.CreateEnvironmentScreen
import dev.zerotermux.environment.ui.EnvironmentBatchBar
import dev.zerotermux.environment.ui.PluginRuntimeOption
import dev.zerotermux.environment.ui.EnvironmentDetails
import dev.zerotermux.environment.ui.EnvironmentHome
import dev.zerotermux.environment.ui.EditEnvironmentDialog
import dev.zerotermux.plugins.PluginCallResult
import dev.zerotermux.plugins.PluginCatalogState
import dev.zerotermux.plugins.PluginDownloadState
import dev.zerotermux.plugins.PluginImportResult
import dev.zerotermux.plugins.PluginInspection
import dev.zerotermux.plugins.PluginKind
import dev.zerotermux.plugins.PluginRejectReason
import dev.zerotermux.plugins.TerminalPluginAction
import dev.zerotermux.plugins.data.PluginCatalog
import dev.zerotermux.plugins.data.PluginTasks
import dev.zerotermux.plugins.terminalActionsFor
import dev.zerotermux.plugins.ui.PluginDetail
import dev.zerotermux.plugins.ui.PluginImportConfirm
import dev.zerotermux.plugins.ui.PluginImportErrorDialog
import dev.zerotermux.plugins.ui.PluginMarket
import dev.zerotermux.plugins.ui.PluginPanelSheet
import dev.zerotermux.plugins.ui.pluginResultText
import dev.zerotermux.plugins.ui.resolve
import dev.zerotermux.plugins.ui.toEntry
import dev.zerotermux.repair.RepairPage
import dev.zerotermux.report.ProblemReportDraft
import dev.zerotermux.report.environmentReportDraft
import dev.zerotermux.report.sshReportDraft
import dev.zerotermux.report.ui.ProblemReportScreen
import dev.zerotermux.settings.AppPermission
import dev.zerotermux.settings.AppearanceSettings
import dev.zerotermux.settings.NavigationSettings
import dev.zerotermux.settings.data.LicenseAssets
import dev.zerotermux.settings.ui.rememberPermissionRequester
import dev.zerotermux.settings.ui.rememberPermissionStates
import dev.zerotermux.ssh.SshConnection
import dev.zerotermux.ssh.ui.SshConnectionBar
import dev.zerotermux.ssh.SshPreviewState
import dev.zerotermux.ssh.ui.SshHostDialog
import dev.zerotermux.ssh.ui.SshHostIcon
import dev.zerotermux.ssh.ui.SshKeyAddButton
import dev.zerotermux.sync.SyncConfiguration
import dev.zerotermux.terminal.TerminalScreen
import dev.zerotermux.terminal.TerminalTab
import dev.zerotermux.terminal.ExtraKeyRows
import dev.zerotermux.terminal.data.MockShellTransport
import dev.zerotermux.terminal.data.RealSessions

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ZeroTermuxApp(
    snapshot: EnvironmentSnapshot,
    ssh: SshPreviewState,
    appearance: AppearanceSettings,
    navigation: NavigationSettings,
    sync: SyncConfiguration?,
    dark: Boolean,
    isDebugBuild: Boolean,
    model: PrototypeViewModel,
) {
    // Returning from the background restores the exact page through saved state; a fresh launch
    // opens the start page, where the home offers a one-line way back to the last session.
    val nav = rememberAppNavigation(navigation.startPage)
    // Automatic sync gets one check per return to the foreground; the engine applies its own gates.
    LifecycleResumeEffect(Unit) {
        model.syncService.onForegrounded()
        onPauseOrDispose { }
    }
    val sshKeys by model.sshKeys.keys.collectAsStateWithLifecycle()
    val ai by model.ai.settings.collectAsStateWithLifecycle()
    val profiles by model.profiles.profiles.collectAsStateWithLifecycle()
    val catalogState by model.catalogRepository.state.collectAsStateWithLifecycle()
    val rootfsInstallStates by model.rootfsInstalls.states.collectAsStateWithLifecycle()
    val runtimeChecks by model.runtimeChecks.collectAsStateWithLifecycle()
    // The package list both the first-run card and the creation page read; examples only while mock data is on.
    val catalogItems = environmentCatalog(catalogState, snapshot.showExamples)
    val recommendedPackage = firstRunRecommendation(catalogItems)
    // The download-interrupt fault switch only exists while mock data is on.
    val downloadInterrupted by MockRuntimeProbe.downloadInterrupted.collectAsStateWithLifecycle()
    var showAdd by rememberSaveable { mutableStateOf(false) }
    val installedPlugins by model.plugins.installed.collectAsStateWithLifecycle()
    val realPlugins by model.plugins.plugins.collectAsStateWithLifecycle()
    val pluginDownloadStates by model.pluginDownloads.states.collectAsStateWithLifecycle()
    val colorSchemes by model.plugins.colorSchemes.collectAsStateWithLifecycle()
    val keyLayouts by model.plugins.keyLayouts.collectAsStateWithLifecycle()
    val colorSelection by model.plugins.colorSelection.collectAsStateWithLifecycle()
    val keySelection by model.plugins.keySelection.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val licenseCatalog = remember { LicenseAssets.load(context.assets) }
    val keyActions = remember(model) {
        SshKeyActions(
            generate = model.sshKeys::generateKey,
            import = { uri, passphrase -> importSshKey(context, model.sshKeys, uri, passphrase) },
            registerSecurityKey = model.sshKeys::registerSecurityKey,
            authenticator = MockSshAuthenticator,
        )
    }
    val permissionStates = rememberPermissionStates()
    val requestPermission = rememberPermissionRequester()
    val dismissedReminders by model.permissionReminders.dismissed.collectAsStateWithLifecycle()
    val missingPermissions = AppPermission.entries.filter { it.checkable && permissionStates[it] == false }
    val remindPermissions = missingPermissions.filter { it.remind && it.name !in dismissedReminders }
    var stopTarget by rememberSaveable { mutableStateOf<Long?>(null) }
    var editTarget by rememberSaveable { mutableStateOf<Long?>(null) }
    var deleteTarget by rememberSaveable { mutableStateOf<Long?>(null) }
    var showAddSsh by rememberSaveable { mutableStateOf(false) }
    var editSshId by rememberSaveable { mutableStateOf<String?>(null) }
    var authHostId by rememberSaveable { mutableStateOf<String?>(null) }
    /** Set when the open dialog is re-authenticating a live session rather than starting one. */
    var reauthSessionId by rememberSaveable { mutableStateOf<String?>(null) }
    /** The last re-auth request already turned into a flow; survives rotation like the flow does. */
    var handledReauthSeq by rememberSaveable { mutableStateOf(-1L) }
    /** The host whose silent connect is in flight; its row shows it and swallows repeat taps. */
    val sshConnectingId by model.sshConnectingId.collectAsStateWithLifecycle()
    val authFlow by model.ssh.authFlow.collectAsStateWithLifecycle()
    val reauthRequest by model.ssh.reauthRequest.collectAsStateWithLifecycle()
    var selecting by rememberSaveable { mutableStateOf(false) }
    var selectedIds by rememberSaveable { mutableStateOf(emptyList<Long>()) }
    var showBatchDelete by rememberSaveable { mutableStateOf(false) }
    var exportRequestedIds by rememberSaveable { mutableStateOf(emptyList<Long>()) }
    val batchExport by model.batchExport.collectAsStateWithLifecycle()
    val batchExportRunning = batchExport?.let { it.exported == null } == true
    val reportSession by model.reportSession.collectAsStateWithLifecycle()
    val reportConfigured = model.problemReports.configured
    var crashReportJson by remember { mutableStateOf<String?>(null) }
    /** Environments whose delete is running; rows show progress until the backend answers. */
    var deletingIds by remember { mutableStateOf(setOf<Long>()) }

    val environment = snapshot.environments.find { it.id == nav.environmentId }
    val stopEnvironment = snapshot.environments.find { it.id == stopTarget }
    val editEnvironment = snapshot.environments.find { it.id == editTarget }
    val deleteEnvironment = snapshot.environments.find { it.id == deleteTarget }
    val sshSession = ssh.sessions.find { it.id == nav.sshSessionId }
    val sshHost = ssh.hosts.find { it.id == sshSession?.hostId }
    val authHost = ssh.hosts.find { it.id == authHostId }
    val selected = snapshot.environments.filter { it.id in selectedIds }
    val selectionVisible = selecting && nav.page == null && nav.destination == Destination.Environments
    val canBatchDelete = selected.isNotEmpty() && deletingIds.isEmpty()
    val canBatchExport = selected.isNotEmpty()
    val scope = rememberCoroutineScope()
    // The market lists catalog plugins first, then installed plugins the catalog does not
    // list, then the mock examples while the master switch is on.
    val catalogPluginItems = (catalogState as? CatalogState.Ready)
        ?.catalog?.items?.filterIsInstance<PluginItem>().orEmpty()
    val pluginEntries = pluginMarketEntries(
        catalogPluginItems,
        realPlugins,
        if (snapshot.showExamples) PluginCatalog.map { it.toEntry() } else emptyList(),
    )
    // Enabled plugins offer their runtimes in the creation flow; every installed plugin's
    // runtime names resolve wherever a plugin environment is shown, so a disabled plugin's
    // environments still read by name.
    val pluginRuntimeOptions = realPlugins.filter { it.enabled }.flatMap { plugin ->
        plugin.manifest.contributions.runtimes.map { runtime ->
            PluginRuntimeOption(
                ref = PluginRuntimeRef(plugin.id, runtime.id),
                name = runtime.name.resolve(),
                pluginName = plugin.manifest.name.resolve(),
            )
        }
    }
    val pluginRuntimeNames = realPlugins.flatMap { plugin ->
        plugin.manifest.contributions.runtimes.map {
            PluginRuntimeRef(plugin.id, it.id) to it.name.resolve()
        }
    }.toMap()
    val pluginTaskStates by model.pluginTasks.collectAsStateWithLifecycle()
    val pluginCatalogState = when (val state = catalogState) {
        CatalogState.Loading -> PluginCatalogState.Loading
        is CatalogState.Ready -> PluginCatalogState.Ready(state.cachedAt)
        CatalogState.Unreachable -> PluginCatalogState.Unreachable
        CatalogState.Unconfigured -> PluginCatalogState.Unconfigured
    }
    val terminalColors = colorSchemes.firstOrNull { it.key == colorSelection }?.colors
    val extraKeyRows = keyLayouts.firstOrNull { it.key == keySelection }?.rows ?: ExtraKeyRows
    var pluginImportError by remember { mutableStateOf<PluginImportResult?>(null) }
    val sshConnect by model.sshConnectResult.collectAsStateWithLifecycle()
    // The picked or downloaded package waits for the confirm page; the path is saveable so a
    // restored confirm page re-reads the same file. pendingPluginScope is the environment set
    // the user picked for a catalog install, applied once the package lands.
    var pendingPluginImport by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingPluginScope by rememberSaveable { mutableStateOf<List<Long>?>(null) }
    var pluginInspection by remember { mutableStateOf<PluginInspection?>(null) }
    var pluginImportBusy by remember { mutableStateOf(false) }
    LaunchedEffect(pendingPluginImport) {
        pluginInspection = null
        pluginImportBusy = false
        val path = pendingPluginImport
        pluginInspection = if (path == null) {
            null
        } else {
            runCatching { model.plugins.inspectPackage(File(path)) }
                .getOrNull() ?: PluginInspection.Rejected(PluginRejectReason.IoError)
        }
    }
    // A verified catalog package hands off to the same confirm page a picked file uses.
    val readyPluginDownload = pluginDownloadStates.entries
        .firstOrNull { it.value is PluginDownloadState.Ready }
    LaunchedEffect(readyPluginDownload?.key) {
        val ready = readyPluginDownload ?: return@LaunchedEffect
        val state = ready.value as PluginDownloadState.Ready
        model.pluginDownloads.consume(ready.key)
        pendingPluginScope = state.installScope?.toList()
        pendingPluginImport = state.file.absolutePath
        nav.page = Page.PluginImport
    }
    fun clearPendingPluginImport() {
        pendingPluginImport?.let { path -> runCatching { File(path).delete() } }
        pendingPluginImport = null
        pendingPluginScope = null
        pluginInspection = null
        pluginImportBusy = false
    }
    fun closePage() {
        // Leaving the import confirm any way but a finished install drops the pending package.
        if (nav.page == Page.PluginImport) clearPendingPluginImport()
        nav.back(environmentExists = environment != null)
    }
    fun importPlugin(uri: Uri) {
        scope.launch {
            val file = withContext(Dispatchers.IO) { copyPluginPackage(context, uri) }
            if (file == null) {
                pluginImportError = PluginImportResult.Rejected(PluginRejectReason.IoError)
            } else {
                pendingPluginImport = file.absolutePath
                nav.page = Page.PluginImport
            }
        }
    }
    fun confirmPluginImport() {
        val path = pendingPluginImport ?: return
        pluginImportBusy = true
        scope.launch {
            val file = File(path)
            val result = try {
                model.plugins.importPackage(file)
            } finally {
                // The cache copy is single-use; the sweep in copyPluginPackage covers crashes.
                file.delete()
            }
            pluginImportBusy = false
            val installScope = pendingPluginScope
            pendingPluginScope = null
            pendingPluginImport = null
            pluginInspection = null
            when (result) {
                is PluginImportResult.Installed -> {
                    installScope?.let { model.plugins.setScope(result.pluginId, it.toSet()) }
                    nav.pluginId = result.pluginId
                    nav.pluginFromDetails = false
                    nav.page = Page.PluginDetail
                }
                else -> {
                    closePage()
                    pluginImportError = result
                }
            }
        }
    }

    // Sessions whose environment files are really on the device run as pty processes; the
    // host starts the foreground service on the first one and it stops itself at the last.
    // Sessions no longer open end their processes here.
    LaunchedEffect(snapshot.terminals, snapshot.environments) {
        val realIds = snapshot.terminals.mapNotNull { session ->
            snapshot.environments.find { it.id == session.environmentId }
                ?.takeIf { environmentFilesPresent(context.filesDir, it) }
                ?.let { session.id }
        }.toSet()
        // Sessions the inactive backend still holds are not abandoned: switching mock data
        // must not reap their processes.
        val dormantIds = (model.backend as? SwitchingEnvironmentBackend)?.dormantSessionIds().orEmpty()
        RealSessions.retain(context, realIds + dormantIds)
    }
    // Names are read here, in composition, so the folder-picker callback below uses the current language.
    val exportNames = snapshot.environments.associate { it.id to it.displayName().plainText() }
    val exportFolder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        val requested = snapshot.environments.filter { it.id in exportRequestedIds }
        exportRequestedIds = emptyList()
        if (uri != null && requested.isNotEmpty()) {
            val manifests = requested.map { environment ->
                val name = exportNames.getValue(environment.id)
                PreviewManifest(environment.distribution, name, previewFilename(name))
            }
            model.exportManifests(uri, manifests)
        }
    }
    val parentTitle = when (nav.destination) {
        Destination.Environments -> R.string.app_name
        Destination.Sessions -> R.string.sessions
        Destination.Plugins -> R.string.plugin_market
    }

    /** A failure surface's report draft becomes the preview page; back returns to this page. */
    fun openReport(draft: ProblemReportDraft) {
        model.openReport(draft)
        nav.reportOrigin = nav.page
        nav.page = Page.ProblemReport
    }

    /** The crash report saved for this launch, after the person chose to review it. */
    fun openCrashReport(json: String) {
        model.openCrashReport(json)
        nav.reportOrigin = nav.page
        nav.page = Page.ProblemReport
    }

    fun stopSelecting() {
        selectedIds = emptyList()
        selecting = false
    }

    fun toggleSelection(id: Long) {
        selecting = true
        selectedIds = if (id in selectedIds) selectedIds - id else selectedIds + id
    }

    fun showTerminal(environment: Long, session: Long) = nav.showTerminal(environment, session)

    fun openTerminal(id: Long) {
        model.backend.openSession(id)?.let { showTerminal(id, it) }
    }

    fun resume(session: TerminalSession) {
        model.backend.touchSession(session.id)
        showTerminal(session.environmentId, session.id)
    }

    fun primaryAction(item: LinuxEnvironment) {
        when (item.status) {
            EnvironmentStatus.Stopped, EnvironmentStatus.Failed -> model.start(item.id)
            EnvironmentStatus.Ready, EnvironmentStatus.Running -> openTerminal(item.id)
            EnvironmentStatus.Starting -> Unit
        }
    }

    fun openSshSession(id: String) = nav.openSshSession(id)

    /** Closes an SSH session; closing the one on screen moves to the host's next session or leaves. */
    fun closeSshSession(key: String) {
        val hostId = ssh.sessions.find { it.id == key }?.hostId
        val remaining = ssh.sessions.filter { it.hostId == hostId && it.id != key }
        model.workspace.close(key)
        model.ssh.close(key)
        if (key == nav.sshSessionId) {
            val next = remaining.firstOrNull()
            if (next == null) closePage() else nav.sshSessionId = next.id
        }
    }

    fun clearAuthentication() {
        authHostId = null
        reauthSessionId = null
        model.ssh.clearAuth()
    }

    /** The sign-in dialog for [hostId]; shared by first connect, retry and re-auth. */
    fun signInToSshHost(hostId: String) {
        val host = ssh.hosts.find { it.id == hostId } ?: return
        // A host whose key was deleted asks for a sign-in method again before connecting.
        if (!host.authentication.isReady) {
            editSshId = hostId
            return
        }
        authHostId = hostId
        model.ssh.beginAuth(host, sshKeys.find { it.id == host.authentication.keyId })
    }

    fun connectToSshHost(hostId: String) {
        // The connect runs on the view model's scope so rotation cannot cancel it; the result
        // arrives through sshConnectResult.
        model.connectSsh(hostId)
    }

    // A reconnect that hit a sign-in wall asks for the dialog; the flow it starts swaps the
    // new connection into the waiting session, so the screen and history survive.
    LaunchedEffect(reauthRequest) {
        val request = reauthRequest ?: return@LaunchedEffect
        if (request.seq == handledReauthSeq) return@LaunchedEffect
        handledReauthSeq = request.seq
        val host = ssh.hosts.find { it.id == request.hostId } ?: return@LaunchedEffect
        reauthSessionId = request.sessionId
        authHostId = request.hostId
        // Only one sign-in can run at a time; a stale attempt for something else is abandoned.
        model.ssh.beginReauth(host, sshKeys.find { it.id == host.authentication.keyId }, request.sessionId)
    }

    val screenKey = ScreenKey(
        page = nav.page,
        environmentId = nav.environmentId.takeIf { nav.page == Page.Terminal || nav.page == Page.Details },
        itemId = nav.pluginId.takeIf { nav.page == Page.PluginDetail }
            ?: nav.sshKeyId.takeIf { nav.page == Page.SshKeyDetail }
            ?: nav.licenseId.takeIf { nav.page == Page.LicenseDetail },
        sshHostId = sshHost?.id.takeIf { nav.page == Page.SshTerminal },
        depth = nav.depth,
    )

    var repairedIds by rememberSaveable { mutableStateOf(emptyList<Long>()) }
    var pluginsDisabled by rememberSaveable { mutableStateOf(false) }
    val shortcutRequest by model.shortcutRequest.collectAsStateWithLifecycle()
    LaunchedEffect(shortcutRequest) {
        val request = shortcutRequest ?: return@LaunchedEffect
        model.shortcutRequest.value = null
        // Each shortcut starts from the top level, the way the launcher icon itself would, with
        // every page argument and dialog the previous state left behind cleared.
        nav.resetToTop()
        stopSelecting()
        stopTarget = null
        editTarget = null
        deleteTarget = null
        showAdd = false
        showAddSsh = false
        editSshId = null
        authHostId = null
        reauthSessionId = null
        showBatchDelete = false
        exportRequestedIds = emptyList()
        when (request.action) {
            ShortcutAction.Continue -> {
                nav.destination = Destination.Environments
                // The shortcut names its environment; on a cold start there is no session to
                // resume, so a new one opens in that environment instead.
                val environmentId = request.environmentId ?: snapshot.latest?.environmentId
                val session = snapshot.terminals
                    .filter { it.environmentId == environmentId }
                    .maxByOrNull { it.lastActiveAt }
                when {
                    session != null -> resume(session)
                    environmentId != null ->
                        model.backend.newSession(environmentId)?.let { showTerminal(environmentId, it) }
                }
            }
            ShortcutAction.NewSession -> {
                nav.destination = Destination.Environments
                val environmentId = request.environmentId ?: snapshot.latest?.environmentId
                if (environmentId != null) {
                    model.backend.newSession(environmentId)?.let { showTerminal(environmentId, it) }
                }
            }
            ShortcutAction.Ssh -> {
                nav.destination = Destination.Environments
                val host = request.hostId?.let { id -> ssh.hosts.find { it.id == id } }
                    ?: ssh.hosts.filter { it.lastConnectedAt != null }.maxByOrNull { it.lastConnectedAt!! }
                    ?: ssh.hosts.firstOrNull()
                if (host != null) connectToSshHost(host.id) else showAddSsh = true
            }
            ShortcutAction.Plugins -> nav.destination = Destination.Plugins
            ShortcutAction.Repair -> {
                repairedIds = emptyList()
                pluginsDisabled = false
                // A cold repair launch already built the store dormant; on a warm start
                // this unloads every plugin for the session without touching saved choices.
                // The store is process-wide, so the backend and task scheduler go dormant too.
                model.plugins.enterRepair()
                nav.page = Page.Repair
            }
        }
    }

    LaunchedEffect(sshConnect) {
        when (val result = sshConnect) {
            is SshConnectResult.Opened -> {
                model.sshConnectResult.value = null
                openSshSession(result.sessionId)
            }
            is SshConnectResult.SignIn -> {
                model.sshConnectResult.value = null
                signInToSshHost(result.hostId)
            }
            is SshConnectResult.EditHost -> {
                model.sshConnectResult.value = null
                editSshId = result.hostId
            }
            null -> Unit
        }
    }

    val configuration = LocalConfiguration.current
    LaunchedEffect(snapshot.latest?.environmentId, snapshot.environments, ssh.hosts, configuration) {
        publishAppShortcuts(context, snapshot, ssh.hosts)
    }

    LaunchedEffect(nav.page, sshSession) {
        if (nav.page == Page.SshTerminal && sshSession == null) closePage()
    }

    BackHandler(enabled = nav.page != null || nav.destination != Destination.Environments || selectionVisible) {
        when {
            nav.page != null -> closePage()
            selectionVisible -> stopSelecting()
            else -> nav.destination = Destination.Environments
        }
    }

    val terminalEnvironment = environment
    val terminalSession = snapshot.terminals.find { it.id == nav.terminalSessionId }
    LaunchedEffect(nav.page, terminalSession) {
        if (nav.page == Page.Terminal && terminalSession == null) closePage()
    }

    // Detail pages whose object left the lists — deleted environment, uninstalled plugin, removed
    // key — have nothing to show; they close the way the terminal pages do.
    LaunchedEffect(nav.page, environment) {
        if (nav.page == Page.Details && environment == null) closePage()
    }
    LaunchedEffect(nav.page, nav.pluginId, realPlugins, catalogPluginItems) {
        if (nav.page == Page.PluginDetail &&
            catalogPluginItems.none { it.id == nav.pluginId } &&
            PluginCatalog.none { it.id == nav.pluginId } && realPlugins.none { it.id == nav.pluginId }
        ) {
            closePage()
        }
    }
    LaunchedEffect(nav.page, nav.sshKeyId, sshKeys) {
        if (nav.page == Page.SshKeyDetail && nav.sshKeyId != null && sshKeys.none { it.id == nav.sshKeyId }) {
            closePage()
        }
    }
    LaunchedEffect(nav.page, nav.licenseId) {
        val component = nav.licenseId?.let { licenseCatalog?.component(it) }
        if (nav.page == Page.LicenseDetail && component == null) closePage()
    }

    // Sessions can leave the lists without the terminal's close action: stopping or deleting an
    // environment, switching example data, an SSH session going away. Whatever they kept goes too.
    // Sessions the inactive backend still holds stay: their processes outlive the switch.
    val dormantTerminalIds = (model.backend as? SwitchingEnvironmentBackend)
        ?.dormantTerminals?.collectAsStateWithLifecycle()?.value
        .orEmpty().mapTo(mutableSetOf()) { it.id.toString() }
    val terminalSessionKeys = snapshot.terminals.mapTo(mutableSetOf<String>()) { it.id.toString() } +
        dormantTerminalIds
    val sshSessionKeys = ssh.sessions.mapTo(mutableSetOf()) { it.id }
    LaunchedEffect(terminalSessionKeys, sshSessionKeys) {
        model.workspace.retain(terminalSessionKeys + sshSessionKeys)
    }

    // A crash saved its report for this launch: ask before anything is sent (doc/runtime.md).
    LaunchedEffect(Unit) {
        if (reportConfigured) crashReportJson = model.pendingCrashReport()
    }
    // Leaving the report page ends its session; the leaving page keeps drawing through latestNonNull.
    LaunchedEffect(nav.page) {
        if (nav.page != Page.ProblemReport) model.closeReport()
    }

    // Switching the assistant off or removing its connection ends every running or waiting task at once, without a "stopped" mark.
    LaunchedEffect(ai.ready) {
        if (!ai.ready) model.workspace.stopAll()
    }
    // The pages cross-fade, so for a moment both are partly transparent. Painting the theme's
    // background underneath keeps the window's own (light) background from showing through.
    AnimatedContent(
        targetState = screenKey,
        modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background),
        transitionSpec = {
            if (targetState.depth >= initialState.depth) pageForward() else pageBackward()
        },
        label = "page",
    ) { key ->
        // The leaving page keeps drawing what it showed, even after its state was cleared.
        val environment = latestNonNull(snapshot.environments.find { it.id == key.environmentId })
        val terminalSession = latestNonNull(
            snapshot.terminals.find { it.id == nav.terminalSessionId && it.environmentId == key.environmentId },
        )
        val sshHost = latestNonNull(ssh.hosts.find { it.id == key.sshHostId })
        val sshSession = latestNonNull(ssh.sessions.find { it.id == nav.sshSessionId && it.hostId == key.sshHostId })
        val title = when (key.page) {
            Page.Settings, Page.Debug, Page.HomeDisplay, Page.StartPage, Page.Language, Page.Permissions,
            Page.Sync, Page.SshKeys, Page.SshKeyDetail, Page.About, Page.Licenses, Page.LicenseDetail, Page.Ai, Page.RuntimeProfiles,
            Page.TerminalSettings -> settingsTitle(key.page)
            Page.Repair -> stringResource(R.string.repair_mode)
            Page.Creation -> stringResource(R.string.create_environment_title)
            Page.Details -> stringResource(R.string.environment_details)
            Page.PluginDetail -> stringResource(R.string.plugin_details)
            Page.PluginImport -> stringResource(R.string.plugin_import_title)
            Page.ProblemReport -> stringResource(R.string.problem_report)
            Page.Terminal -> environment?.displayName()
                ?: stringResource(parentTitle)
            Page.SshTerminal -> sshHost?.name ?: stringResource(R.string.ssh_terminal)
            null -> stringResource(parentTitle)
        }

        if (key.page == Page.Terminal && environment != null && terminalSession != null) {
            val terminalEnvironment = environment
            val envSessions = snapshot.terminalsOf(terminalEnvironment.id)
            // Each session attaches once: a real pty when the environment's files are on the
            // device, the mock shell otherwise; a repeated sync keeps the live one.
            LaunchedEffect(envSessions) {
                val (user, host) = when (terminalEnvironment.distribution) {
                    Distribution.Termux -> "u0_a312" to "localhost"
                    Distribution.Debian -> "dev" to "debian"
                    Distribution.Ubuntu -> "dev" to "ubuntu"
                    Distribution.Alpine -> "root" to "alpine"
                    Distribution.Other -> "dev" to (terminalEnvironment.rootfs?.distribution ?: "linux")
                }
                envSessions.forEach { session ->
                    val transport = RealSessions.transport(
                        context, session, terminalEnvironment, profiles.profileFor(terminalEnvironment),
                    ) ?: if (snapshot.showExamples) {
                        MockShellTransport(user, host, session.directory, session.lastCommand)
                    } else {
                        // No real process and no example data: the tab shows the session ended.
                        RealSessions.endedTransport()
                    }
                    model.workspace.attach(session.id.toString(), transport)
                }
            }
            // Plugin contributions only reach sessions whose environment can really host scripts.
            val scriptCapable = remember(terminalEnvironment.id) {
                model.pluginRuntime.supportsScripts(terminalEnvironment)
            }
            val pluginActions = if (scriptCapable) {
                realPlugins.terminalActionsFor(terminalEnvironment)
            } else {
                emptyList()
            }
            var openPluginPanel by remember { mutableStateOf<TerminalPluginAction?>(null) }
            var pluginActionResult by remember { mutableStateOf<PluginCallResult?>(null) }
            // One script action at a time: the menu marks the running entry and refuses the rest.
            var runningPluginAction by remember { mutableStateOf<String?>(null) }
            fun pluginActionKey(action: TerminalPluginAction) = "${action.plugin.id}/${action.action.id}"
            val pluginAction by model.pluginActionResult.collectAsStateWithLifecycle()
            LaunchedEffect(pluginAction) {
                val result = pluginAction ?: return@LaunchedEffect
                model.pluginActionResult.value = null
                runningPluginAction = null
                // Every outcome gets the dialog: text or error when the script gave one,
                // the "done" line when it answered silently.
                pluginActionResult = result
            }
            fun runPluginAction(action: TerminalPluginAction) {
                val panel = action.panel
                val script = action.action.script
                when {
                    panel != null -> openPluginPanel = action
                    script != null -> {
                        if (runningPluginAction != null) return
                        runningPluginAction = pluginActionKey(action)
                        model.runPluginAction(
                            action.plugin, terminalEnvironment, profiles.profileFor(terminalEnvironment), script,
                        )
                    }
                }
            }
            TerminalScreen(
                aiModel = ai.connection?.model?.takeIf { ai.ready },
                aiSendsContext = ai.sendContext,
                aiSystem = terminalEnvironment.rootfs?.distribution
                    ?: terminalEnvironment.distribution.name.lowercase(),
                aiEnabled = ai.ready,
                aiNext = if (ai.ready) {
                    val context = AgentContext(
                        system = terminalEnvironment.rootfs?.distribution
                            ?: terminalEnvironment.distribution.name.lowercase(),
                        directory = terminalSession.directory,
                    )
                    val next = suspend { task: String, history: List<AgentTurn> ->
                        model.aiClient.next(task, history, context, terminalEnvironment.distribution)
                    }
                    next
                } else {
                    null
                },
                aiApproval = ai.approval,
                workspace = model.workspace,
                aiWaiting = model.workspace.asking,
                title = terminalEnvironment.displayName(),
                leading = { DistributionIcon(terminalEnvironment.distribution) },
                tabs = envSessions.sortedBy { it.number }.map {
                    TerminalTab(
                        it.id.toString(), it.number, it.directory, it.lastCommand, it.lastActiveAt,
                        it.runningProgram, model.workspace.isEnded(it.id.toString()),
                    )
                },
                currentKey = terminalSession.id.toString(),
                extraKeyRows = extraKeyRows,
                terminalColors = terminalColors,
                pluginActions = pluginActions,
                onPluginAction = ::runPluginAction,
                pluginActionRunning = { pluginActionKey(it) == runningPluginAction },
                onBack = ::closePage,
                onSelect = { key ->
                    model.backend.touchSession(key.toLong())
                    nav.terminalSessionId = key.toLong()
                },
                onNew = { model.backend.newSession(terminalEnvironment.id)?.let { nav.terminalSessionId = it } },
                onClose = { key ->
                    model.workspace.close(key)
                    val remaining = snapshot.terminalsOf(terminalEnvironment.id).filterNot { it.id == key.toLong() }
                    model.backend.closeSession(key.toLong())
                    if (key.toLong() == nav.terminalSessionId) {
                        val next = remaining.firstOrNull()
                        if (next == null) closePage() else nav.terminalSessionId = next.id
                    }
                },
            )
            openPluginPanel?.let { action ->
                action.panel?.let { panel ->
                    PluginPanelSheet(
                        title = panel.title,
                        load = {
                            model.pluginRuntime.loadPanel(
                                action.plugin, panel, terminalEnvironment,
                                profiles.profileFor(terminalEnvironment),
                            )
                        },
                        submit = { values ->
                            model.pluginRuntime.submitPanel(
                                action.plugin, panel, terminalEnvironment,
                                profiles.profileFor(terminalEnvironment), values,
                            )
                        },
                        onDismiss = { openPluginPanel = null },
                    )
                }
            }
            pluginActionResult?.let { result ->
                AlertDialog(
                    onDismissRequest = { pluginActionResult = null },
                    text = { Text(pluginResultText(result)) },
                    confirmButton = {
                        ActionTextButton(onClick = { pluginActionResult = null }) {
                            Text(stringResource(R.string.close))
                        }
                    },
                )
            }
        } else if (key.page == Page.SshTerminal && sshSession != null && sshHost != null) {
            val hostSessions = ssh.sessions.filter { it.hostId == sshHost.id }
            // A real session's transport is the session host's wrapper, which survives
            // reconnects; example sessions keep the mock shell.
            LaunchedEffect(hostSessions) {
                hostSessions.forEach { session ->
                    val transport = model.ssh.transport(session.id)
                        ?: MockShellTransport(sshHost.username, sshHost.address.substringBefore('.'), "~", null)
                    model.workspace.attach(session.id, transport)
                }
            }
            TerminalScreen(
                aiModel = ai.connection?.model?.takeIf { ai.ready },
                aiSendsContext = ai.sendContext,
                aiSystem = sshHost.system?.id,
                aiEnabled = ai.ready,
                aiNext = if (ai.ready) {
                    val context = AgentContext(system = sshHost.system?.id, directory = "~")
                    val next = suspend { task: String, history: List<AgentTurn> ->
                        model.aiClient.next(task, history, context, null)
                    }
                    next
                } else {
                    null
                },
                aiApproval = ai.approval,
                workspace = model.workspace,
                aiWaiting = model.workspace.asking,
                title = sshHost.name,
                leading = { SshHostIcon(sshHost) },
                tabs = hostSessions.map {
                    TerminalTab(it.id, it.number, "~", null, it.openedAt, ended = model.workspace.isEnded(it.id))
                },
                connected = sshSession.connection == SshConnection.Connected,
                statusBar = {
                    SshConnectionBar(
                        connection = sshSession.connection,
                        onStop = { model.ssh.stopReconnecting(sshSession.id) },
                        onReconnect = { model.ssh.reconnect(sshSession.id) },
                        onClose = { closeSshSession(sshSession.id) },
                        onSendReport = if (reportConfigured) {
                            { openReport(sshReportDraft(null, sshHost.system)) }
                        } else {
                            null
                        },
                    )
                },
                currentKey = sshSession.id,
                onBack = ::closePage,
                onSelect = { nav.sshSessionId = it },
                onNew = { model.openSsh(sshHost.id, fallbackToSignIn = true) },
                onClose = ::closeSshSession,
            )
        } else if (key.page == Page.Creation) {
            CreateEnvironmentScreen(
                initialDistribution = nav.createFor,
                existingNames = snapshot.environments.map { it.displayName() },
                onExit = ::closePage,
                onCreate = model.backend::createEnvironment,
                checks = runtimeChecks,
                onRequestRoot = model::requestRoot,
                downloadInterrupted = downloadInterrupted,
                // A new environment is always user-created; example profiles stay out of its picker.
                profiles = profiles.filterNot { it.id.startsWith(RuntimeProfileStore.EXAMPLE_PREFIX) },
                profileUsage = profileUsage(snapshot.environments),
                profileActions = model.profileActions,
                catalog = catalogItems,
                catalogState = catalogState,
                catalogConfigured = model.catalogRepository.configured,
                localImport = snapshot.showExamples,
                onRefreshCatalog = model.catalogRepository::refresh,
                installStates = model.rootfsInstalls.states,
                pluginRuntimes = pluginRuntimeOptions,
                onSendReport = if (reportConfigured) { draft -> openReport(draft) } else null,
                onEnableTermux = { openTerminal(model.backend.enableTermux()) },
                readManifest = { uri -> withContext(Dispatchers.IO) { readPreviewManifest(context, uri) } },
                onResumeInstall = model::start,
                onCancelInstall = { id -> scope.launch { model.backend.cancelInstall(id) } },
                onStart = { id ->
                    nav.environmentId = id
                    nav.page = Page.Details
                    model.start(id)
                },
            )
        } else Scaffold(
            topBar = {
                AppTopBar(
                    title = if (selectionVisible) {
                        pluralStringResource(R.plurals.selection_count, selected.size, selected.size)
                    } else title,
                    brandMark = !selectionVisible && key.page == null && nav.destination == Destination.Environments,
                    navigationIcon = {
                        if (selectionVisible) {
                            ActionIconButton(onClick = ::stopSelecting) {
                                AppIcon(R.drawable.ic_back, description = stringResource(R.string.exit_selection))
                            }
                        } else if (key.page != null) {
                            ActionIconButton(onClick = ::closePage) {
                                AppIcon(R.drawable.ic_back, description = stringResource(R.string.back))
                            }
                        }
                    },
                    actions = {
                        if (selectionVisible) {
                            val selectable = snapshot.environments.filter { it.canDelete && it.id !in deletingIds }
                            val allSelected = selected.size == selectable.size
                            ActionTextButton(onClick = {
                                selectedIds = if (allSelected) emptyList() else selectable.map { it.id }
                            }) {
                                Text(stringResource(if (allSelected) R.string.clear_selection else R.string.select_all))
                            }
                        } else if (key.page == Page.SshKeys) {
                            SshKeyAddButton(keyActions, showExamples = snapshot.showExamples, onCreated = {})
                        } else if (key.page == null) {
                            if (nav.destination == Destination.Environments &&
                                (snapshot.environments.isNotEmpty() || ssh.hosts.isNotEmpty())
                            ) {
                                AddButton { showAdd = true }
                            }
                            ActionIconButton(onClick = { nav.page = Page.Settings }) {
                                AppIcon(R.drawable.ic_settings, description = stringResource(R.string.settings))
                            }
                        }
                    },
                )
            },
            bottomBar = {
                AnimatedContent(
                    targetState = selectionVisible,
                    transitionSpec = { fadeIn(tween(SHORT_UI_TRANSITION_MS)) togetherWith fadeOut(tween(SHORT_UI_TRANSITION_MS)) },
                    label = "bottom bar",
                ) { batch -> if (batch) {
                    EnvironmentBatchBar(
                        showExport = snapshot.showExamples,
                        canExport = canBatchExport && !batchExportRunning && exportRequestedIds.isEmpty(),
                        canDelete = canBatchDelete && !batchExportRunning,
                        onExport = {
                            if (exportRequestedIds.isEmpty()) {
                                exportRequestedIds = selected.map { it.id }
                                exportFolder.launch(null)
                            }
                        },
                        onDelete = { showBatchDelete = true },
                    )
                } else if (key.page == null) {
                    EnvironmentNavigation(selected = nav.destination, onSelect = { nav.destination = it })
                } }
            },
        ) { padding ->
            val modifier = Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding)
            when (key.page) {
                Page.Creation -> Unit
                Page.Settings, Page.Debug, Page.HomeDisplay, Page.StartPage, Page.Language, Page.Permissions,
                Page.Sync, Page.SshKeys, Page.SshKeyDetail, Page.About, Page.Licenses, Page.LicenseDetail, Page.Ai,
                Page.RuntimeProfiles, Page.TerminalSettings -> SettingsRoute(
                    page = key.page,
                    keyId = key.itemId,
                    nav = nav,
                    model = model,
                    appearance = appearance,
                    dark = dark,
                    navigation = navigation,
                    sync = sync,
                    isDebugBuild = isDebugBuild,
                    showExamples = snapshot.showExamples,
                    profiles = profiles,
                    profileUsage = profileUsage(snapshot.environments),
                    sshKeys = sshKeys,
                    ai = ai,
                    licenses = licenseCatalog,
                    sshHosts = ssh.hosts,
                    keyActions = keyActions,
                    permissionStates = permissionStates,
                    onGrantPermission = requestPermission,
                    onClose = ::closePage,
                    modifier = modifier,
                )
                Page.Repair -> RepairPage(
                    environments = snapshot.environments,
                    repaired = repairedIds.toSet(),
                    pluginsDisabled = pluginsDisabled,
                    onRepair = {
                        model.backend.repair(it)
                        repairedIds = repairedIds + it
                    },
                    onDisablePlugins = {
                        model.plugins.disableAll()
                        pluginsDisabled = true
                    },
                    onExit = {
                        model.plugins.exitRepair()
                        closePage()
                    },
                    modifier = modifier,
                )
                Page.Details -> if (environment != null) {
                    EnvironmentDetails(
                        environment = environment,
                        sessions = snapshot.terminalsOf(environment.id),
                        plugins = pluginEntries.mapNotNull { entry ->
                            installedPlugins[entry.id]?.takeIf { install ->
                                entry.appliesTo(environment) &&
                                    (install.environments == null || environment.id in install.environments)
                            }?.let { entry to it }
                        },
                        infoRows = rememberPluginInfoRows(environment, realPlugins, model.pluginRuntime, profiles),
                        onPrimary = { primaryAction(environment) },
                        onNewSession = { model.backend.newSession(environment.id)?.let { showTerminal(environment.id, it) } },
                        onOpenSession = ::resume,
                        onOpenPlugin = {
                            nav.pluginId = it
                            nav.pluginFromDetails = true
                            nav.page = Page.PluginDetail
                        },
                        onStop = { stopTarget = environment.id },
                        onEdit = { editTarget = environment.id },
                        onDelete = { deleteTarget = environment.id },
                        deleting = environment.id in deletingIds,
                        // Example profiles pair only with the example environments that use them.
                        profiles = profiles.filterNot {
                            environment.isUserCreated && it.id.startsWith(RuntimeProfileStore.EXAMPLE_PREFIX)
                        },
                        profileUsage = profileUsage(snapshot.environments),
                        profileActions = model.profileActions,
                        onProfile = { model.backend.setProfile(environment.id, it) },
                        showExamples = snapshot.showExamples,
                        onExport = { uri, name ->
                            model.exportManifest(environment.id, uri, environment.distribution, name)
                        },
                        manifestExport = model.manifestExport.result,
                        onExportResultHandled = model.manifestExport::consume,
                        onSendReport = if (reportConfigured) {
                            { openReport(environmentReportDraft(environment)) }
                        } else {
                            null
                        },
                        pluginRuntimeName = environment.pluginRuntime?.let { pluginRuntimeNames[it] },
                        modifier = modifier,
                    )
                }
                Page.Terminal, Page.SshTerminal -> Unit
                Page.PluginImport -> pendingPluginImport?.let {
                    PluginImportConfirm(
                        inspection = pluginInspection,
                        busy = pluginImportBusy,
                        onConfirm = ::confirmPluginImport,
                        onCancel = ::closePage,
                        modifier = modifier,
                    )
                } ?: LaunchedEffect(Unit) { closePage() }
                Page.ProblemReport -> latestNonNull(reportSession)?.let { session ->
                    ProblemReportScreen(
                        report = session.report,
                        state = session.state,
                        onSend = model::sendReport,
                        onClose = ::closePage,
                        modifier = modifier,
                    )
                }
                Page.PluginDetail -> pluginEntries.find { it.id == key.itemId }?.let { entry ->
                    PluginDetail(
                        entry = entry,
                        install = installedPlugins[entry.id],
                        download = pluginDownloadStates[entry.id]
                            ?.takeIf { it !is PluginDownloadState.Ready },
                        environments = snapshot.environments,
                        onInstall = { envs ->
                            if (catalogPluginItems.any { it.id == entry.id }) {
                                // The target dialog submits every picked environment; picking
                                // all of them means no scope restriction at all.
                                val applicable = snapshot.environments
                                    .filter { entry.appliesTo(it) }
                                    .mapTo(HashSet()) { it.id }
                                model.installCatalogPlugin(entry.id, envs?.takeIf { it != applicable })
                            } else {
                                PluginCatalog.find { it.id == entry.id }
                                    ?.let { model.plugins.install(it, envs) }
                            }
                        },
                        onCancelDownload = { model.pluginDownloads.cancel(entry.id) },
                        onEnabled = { model.plugins.setEnabled(entry.id, it) },
                        onUninstall = { model.plugins.uninstall(entry.id) },
                        onScope = { model.plugins.setScope(entry.id, it) },
                        onRollback = { model.rollbackPlugin(entry.id) },
                        tasks = pluginTaskStates[entry.id].orEmpty(),
                        onTaskStop = { taskId, stopped ->
                            PluginTasks.setTaskStopped(context, entry.id, taskId, stopped)
                        },
                        modifier = modifier,
                    )
                }
                null -> AnimatedContent(
                    targetState = nav.destination,
                    transitionSpec = { fadeThrough() },
                    label = "destination",
                ) { shown -> when (shown) {
                    Destination.Environments -> EnvironmentHome(
                        snapshot = snapshot,
                        sshHosts = ssh.hosts,
                        sshConnectingId = sshConnectingId,
                        display = navigation.home,
                        showAdd = showAdd,
                        onShowAdd = { showAdd = it },
                        onCreate = { nav.page = Page.Creation },
                        recommended = recommendedPackage,
                        onInstallRecommended = { pkg ->
                            nav.createFor = pkg.distribution
                            nav.page = Page.Creation
                        },
                        catalogConfigured = model.catalogRepository.configured,
                        onEnableTermux = { openTerminal(model.backend.enableTermux()) },
                        onResume = ::resume,
                        missingPermissions = remindPermissions,
                        onDismissPermissions = {
                            model.permissionReminders.dismiss(remindPermissions)
                        },
                        onOpenPermissions = {
                            nav.permissionsFromSettings = false
                            nav.page = Page.Permissions
                        },
                        onDetails = {
                            nav.environmentId = it
                            nav.page = Page.Details
                        },
                        onPrimary = ::primaryAction,
                        onAddSsh = { showAddSsh = true },
                        onOpenSsh = ::connectToSshHost,
                        onEditSsh = { editSshId = it },
                        selectedIds = if (selectionVisible) selectedIds.toSet() else null,
                        onSelect = ::toggleSelection,
                        onSendReport = if (reportConfigured) { env ->
                            openReport(environmentReportDraft(env))
                        } else {
                            null
                        },
                        deletingIds = deletingIds,
                        pluginRuntimeNames = pluginRuntimeNames,
                        modifier = modifier,
                    )
                    Destination.Sessions -> SessionList(
                        snapshot = snapshot,
                        ssh = ssh,
                        onOpen = ::resume,
                        onOpenSsh = ::openSshSession,
                        onEnvironmentTab = { nav.destination = Destination.Environments },
                        modifier = modifier,
                    )
                    Destination.Plugins -> PluginMarket(
                        catalog = pluginEntries,
                        catalogState = pluginCatalogState,
                        installed = installedPlugins,
                        environments = snapshot.environments,
                        onOpen = {
                            nav.pluginId = it
                            nav.pluginFromDetails = false
                            nav.page = Page.PluginDetail
                        },
                        onImportFile = { importPlugin(it) },
                        onRefreshCatalog = model.catalogRepository::refresh,
                        modifier = modifier,
                    )
                } }
            }
        }
    }

    pluginImportError?.let { PluginImportErrorDialog(it, onDismiss = { pluginImportError = null }) }

    crashReportJson?.let { json ->
        AlertDialog(
            onDismissRequest = { crashReportJson = null },
            title = { Text(stringResource(R.string.problem_report_crash_title)) },
            text = { Text(stringResource(R.string.problem_report_crash_body)) },
            confirmButton = {
                ActionTextButton(onClick = {
                    crashReportJson = null
                    openCrashReport(json)
                }) { Text(stringResource(R.string.problem_report_crash_send)) }
            },
            dismissButton = {
                ActionTextButton(onClick = {
                    crashReportJson = null
                    model.discardPendingCrashReport()
                }) { Text(stringResource(R.string.problem_report_crash_decline)) }
            },
        )
    }

    if (showAddSsh || editSshId != null) {
        val editingHost = ssh.hosts.find { it.id == editSshId }
        // Example keys pair only with example hosts; a real host's picker never lists them.
        val pickerKeys = if (editingHost?.id?.startsWith(SshKeyStore.EXAMPLE_PREFIX) == true) {
            sshKeys
        } else {
            sshKeys.filterNot { it.id.startsWith(SshKeyStore.EXAMPLE_PREFIX) }
        }
        SshHostDialog(
            host = editingHost,
            hosts = ssh.hosts,
            keys = pickerKeys,
            keyActions = keyActions,
            // Only the mock's example hosts can run security-key sign-in; new and real hosts cannot.
            securityKeyAuth = editSshId?.let { model.ssh.isExampleHost(it) } == true,
            onDismiss = {
                showAddSsh = false
                editSshId = null
            },
            onSave = { draft ->
                model.ssh.save(editSshId, draft)
                showAddSsh = false
                editSshId = null
            },
        )
    }
    val flow = authFlow
    if (authHost != null && flow != null) {
        SshAuthenticationDialog(
            host = authHost,
            key = sshKeys.find { it.id == authHost.authentication.keyId },
            flow = flow,
            onComplete = {
                val hostId = authHost.id
                val reauth = reauthSessionId
                clearAuthentication()
                // A re-auth swapped its connection into the session inside the backend already;
                // a first sign-in still has to open the session the connection waits for.
                if (reauth == null) model.openSsh(hostId, fallbackToSignIn = false)
            },
            onChangeMethod = {
                clearAuthentication()
                editSshId = authHost.id
            },
            onClose = ::clearAuthentication,
            onSendReport = if (reportConfigured) { kind ->
                clearAuthentication()
                openReport(sshReportDraft(kind, authHost.system))
            } else {
                null
            },
        )
    }
    if (stopEnvironment != null) {
        StopEnvironmentDialog(
            environment = stopEnvironment,
            hasSessions = stopEnvironment.id in snapshot.sessions,
            onDismiss = { stopTarget = null },
            onConfirm = {
                model.backend.stop(stopEnvironment.id)
                stopTarget = null
            },
        )
    }
    if (editEnvironment != null) {
        EditEnvironmentDialog(
            environment = editEnvironment,
            checks = runtimeChecks,
            onRequestRoot = model::requestRoot,
            onDismiss = { editTarget = null },
            onSave = { name, runtime ->
                name?.let { model.backend.rename(editEnvironment.id, it) }
                // The backend stops a running environment before switching runtimes — the
                // dialog's button already said it would. A refused switch keeps it open.
                if (runtime == null || model.backend.setRuntime(editEnvironment.id, runtime)) {
                    editTarget = null
                }
            },
        )
    }
    if (deleteEnvironment != null) {
        DeleteEnvironmentDialog(
            environment = deleteEnvironment,
            hasSessions = deleteEnvironment.id in snapshot.sessions,
            onDismiss = { deleteTarget = null },
            onConfirm = {
                val id = deleteEnvironment.id
                deletingIds = deletingIds + id
                deleteTarget = null
                scope.launch {
                    val deleted = model.backend.delete(id)
                    deletingIds = deletingIds - id
                    // A failed delete leaves the environment listed; its row just stops spinning.
                    if (deleted) closePage()
                }
            },
        )
    }
    if (showBatchDelete) {
        BatchDeleteDialog(
            selected = selected,
            affectedSessions = snapshot.sessions.count { it in selectedIds },
            enabled = canBatchDelete,
            onDismiss = { showBatchDelete = false },
            onConfirm = {
                val ids = selected.map { it.id }.toSet()
                deletingIds = deletingIds + ids
                showBatchDelete = false
                scope.launch {
                    val deleted = model.backend.deleteAll(ids)
                    deletingIds = deletingIds - ids
                    if (deleted) stopSelecting()
                }
            },
        )
    }
    batchExport?.let { result ->
        result.exported?.let { exported ->
            BatchExportResultDialog(
                exported = exported,
                requested = result.requested,
                onDismiss = { model.batchExport.value = null },
            )
        }
    }
}

/** Reads the picked key file and hands its bytes to the key store under the file's name. */
private suspend fun importSshKey(
    context: android.content.Context,
    store: SshKeyStore,
    uri: android.net.Uri,
    passphrase: String?,
): KeyImportResult {
    val bytes = withContext(Dispatchers.IO) {
        context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
    } ?: return KeyImportResult.Unreadable
    return store.importKey(keyFileName(context, uri).ifBlank { "imported-key" }, bytes, passphrase)
}
