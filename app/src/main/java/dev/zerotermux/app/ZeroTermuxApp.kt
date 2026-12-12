package dev.zerotermux.app

import dev.zerotermux.environment.RuntimeKind
import dev.zerotermux.environment.ExportJob
import dev.zerotermux.common.pageForward
import dev.zerotermux.common.pageBackward
import dev.zerotermux.common.fadeThrough
import android.util.Log
import android.net.Uri
import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.activity.compose.PredictiveBackHandler
import androidx.activity.BackEventCompat
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.SeekableTransitionState
import androidx.compose.animation.core.rememberTransition
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.Box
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
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import androidx.compose.material3.LocalContentColor
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import androidx.compose.runtime.withFrameNanos
import dev.zerotermux.plugins.ui.PluginMarketCard
import dev.zerotermux.ai.AgentContext
import dev.zerotermux.ai.AgentTurn
import dev.zerotermux.catalog.CatalogState
import dev.zerotermux.catalog.PluginItem
import dev.zerotermux.common.pluralStringResource
import dev.zerotermux.environment.profileUsage
import dev.zerotermux.environment.ui.BatchDeleteDialog
import dev.zerotermux.environment.ui.BatchExportResultDialog
import dev.zerotermux.environment.ui.DeleteEnvironmentDialog
import dev.zerotermux.environment.ui.DistributionIcon
import dev.zerotermux.environment.ui.StopEnvironmentDialog
import dev.zerotermux.environment.ui.displayName
import dev.zerotermux.settings.Destination
import dev.zerotermux.environment.data.RuntimeProfileStore
import dev.zerotermux.ssh.data.SshKeyStore
import dev.zerotermux.ssh.ui.SshAuthenticationDialog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import dev.zerotermux.R
import dev.zerotermux.terminal.TerminalPageTheme
import dev.zerotermux.terminal.BuiltInSchemes
import dev.zerotermux.common.ActionIconButton
import dev.zerotermux.common.ActionTextButton
import dev.zerotermux.common.AddButton
import dev.zerotermux.common.AppIcon
import dev.zerotermux.common.AppTopBar
import dev.zerotermux.common.PAGE_TRANSITION_MS
import dev.zerotermux.common.SHORT_UI_TRANSITION_MS
import dev.zerotermux.common.plainText
import dev.zerotermux.common.stringResource
import dev.zerotermux.environment.EnvironmentSnapshot
import dev.zerotermux.environment.EnvironmentStatus
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.RootfsInstall
import dev.zerotermux.environment.TerminalSession
import dev.zerotermux.environment.profileFor
import dev.zerotermux.environment.ui.CreateEnvironmentScreen
import dev.zerotermux.environment.ui.EnvironmentBatchBar
import dev.zerotermux.environment.ui.PluginRuntimeOption
import dev.zerotermux.environment.ui.EnvironmentDetails
import dev.zerotermux.environment.ui.EnvironmentHome
import dev.zerotermux.environment.ui.EditEnvironmentDialog
import dev.zerotermux.environment.ui.RuntimeDialog
import dev.zerotermux.plugins.PluginCallResult
import dev.zerotermux.plugins.PluginCatalogState
import dev.zerotermux.plugins.PluginDownloadState
import dev.zerotermux.plugins.PluginImportResult
import dev.zerotermux.plugins.PluginInspection
import dev.zerotermux.plugins.PluginKind
import dev.zerotermux.plugins.PluginRejectReason
import dev.zerotermux.plugins.PluginRunMode
import dev.zerotermux.plugins.TerminalPluginAction
import dev.zerotermux.plugins.pluginsInstalledFor
import dev.zerotermux.plugins.runtimeContributions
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
import dev.zerotermux.report.exportReportDraft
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
import dev.zerotermux.terminal.LoginShellOptions
import dev.zerotermux.terminal.TerminalScreen
import dev.zerotermux.terminal.TerminalTab
import dev.zerotermux.terminal.ExtraKeyRows
import dev.zerotermux.terminal.data.TermuxConfigResult
import dev.zerotermux.terminal.data.TERMUX_PROPERTIES
import dev.zerotermux.terminal.data.TERMUX_COLORS
import dev.zerotermux.terminal.TermuxConfigReport
import dev.zerotermux.plugins.failureId
import dev.zerotermux.report.environmentRecordsReportDraft
import dev.zerotermux.report.loginShellReportDraft
import dev.zerotermux.report.aiReportDraft
import dev.zerotermux.environment.EnvironmentRecordsFailure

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
    val chrootCanLeave by model.chrootCanLeave.collectAsStateWithLifecycle()
    val catalogState by model.catalogRepository.state.collectAsStateWithLifecycle()
    val rootfsInstallStates by model.rootfsInstalls.states.collectAsStateWithLifecycle()
    val runtimeChecks by model.runtimeChecks.collectAsStateWithLifecycle()
    // The package list both the first-run card and the creation page read; examples only while mock data is on.
    val catalogItems = environmentCatalog(catalogState, snapshot.showExamples)
    val recommendedPackage = firstRunRecommendation(catalogItems)
    // The download-interrupt fault switch only exists while mock data is on.
    val downloadInterrupted by model.downloadInterrupted.collectAsStateWithLifecycle()
    var showAdd by rememberSaveable { mutableStateOf(false) }
    // The plugin market's two top-bar buttons each open their card; pressing the same one again closes it.
    var marketCard by rememberSaveable { mutableStateOf<PluginMarketCard?>(null) }
    val installedPlugins by model.plugins.installed.collectAsStateWithLifecycle()
    val realPlugins by model.plugins.plugins.collectAsStateWithLifecycle()
    val pluginDownloadStates by model.pluginDownloads.states.collectAsStateWithLifecycle()
    val colorSchemes by model.plugins.colorSchemes.collectAsStateWithLifecycle()
    val keyLayouts by model.plugins.keyLayouts.collectAsStateWithLifecycle()
    val colorSelection by model.plugins.colorSelection.collectAsStateWithLifecycle()
    val keySelection by model.plugins.keySelection.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val licenseCatalog = remember { LicenseAssets.load(context.assets) }
    val keyActions = model.keyActions
    val permissionStates = rememberPermissionStates()
    val requestPermission = rememberPermissionRequester()
    val dismissedReminders by model.permissionReminders.dismissed.collectAsStateWithLifecycle()
    val missingPermissions = AppPermission.entries.filter { it.checkable && permissionStates[it] == false }
    val remindPermissions = missingPermissions.filter { it.remind && it.name !in dismissedReminders }
    var stopTarget by rememberSaveable { mutableStateOf<Long?>(null) }
    var editTarget by rememberSaveable { mutableStateOf<Long?>(null) }
    var runtimeTarget by rememberSaveable { mutableStateOf<Long?>(null) }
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
    // Environments and SSH hosts share one selection: delete covers both, export only environments.
    var selectedHostIds by rememberSaveable { mutableStateOf(emptyList<String>()) }
    var showBatchDelete by rememberSaveable { mutableStateOf(false) }
    var exportRequestedIds by rememberSaveable { mutableStateOf(emptyList<Long>()) }
    val batchExport by model.batchExport.collectAsStateWithLifecycle()
    val batchExportRunning = batchExport?.let { it.exported == null } == true
    val reportSession by model.reportSession.collectAsStateWithLifecycle()
    val reportConfigured = model.problemReports.configured
    var crashReportJson by remember { mutableStateOf<String?>(null) }
    /** Environments whose delete is running; rows show progress until the backend answers. */
    var deletingIds by remember { mutableStateOf(setOf<Long>()) }
    val exportJobs by model.exportJobs.collectAsStateWithLifecycle()

    val environment = snapshot.environments.find { it.id == nav.environmentId }
    val stopEnvironment = snapshot.environments.find { it.id == stopTarget }
    val editEnvironment = snapshot.environments.find { it.id == editTarget }
    val runtimeEnvironment = snapshot.environments.find { it.id == runtimeTarget }
    val deleteEnvironment = snapshot.environments.find { it.id == deleteTarget }
    val sshSession = ssh.sessions.find { it.id == nav.sshSessionId }
    val sshHost = ssh.hosts.find { it.id == sshSession?.hostId }
    val authHost = ssh.hosts.find { it.id == authHostId }
    val selected = snapshot.environments.filter { it.id in selectedIds }
    val selectedHosts = ssh.hosts.filter { it.id in selectedHostIds }
    val selectedCount = selected.size + selectedHosts.size
    val selectionVisible = selecting && nav.page == null && nav.destination == Destination.Environments
    val canBatchDelete = selectedCount > 0 && deletingIds.isEmpty()
    // SSH hosts have nothing to pack, so any host in the selection turns export off.
    val canBatchExport = selected.isNotEmpty() && selectedHosts.isEmpty()
    val scope = rememberCoroutineScope()
    // The market lists catalog plugins first, then installed plugins the catalog does not
    // list, then the mock examples while the master switch is on.
    val catalogPluginItems = (catalogState as? CatalogState.Ready)
        ?.catalog?.items?.filterIsInstance<PluginItem>().orEmpty()
    val pluginEntries = pluginMarketEntries(
        catalogPluginItems,
        realPlugins,
        if (snapshot.showExamples) model.pluginCatalog.map { it.toEntry() } else emptyList(),
    )
    // Enabled plugins offer their runtimes in the creation flow; every installed plugin's
    // runtime names resolve wherever a plugin environment is shown, so a disabled plugin's
    // environments still read by name.
    val pluginRuntimeOptions = realPlugins.runtimeContributions(enabledOnly = true).map {
        PluginRuntimeOption(ref = it.ref, name = it.name.resolve(), pluginName = it.pluginName.resolve())
    }
    val pluginRuntimeNames = realPlugins.runtimeContributions(enabledOnly = false)
        .associate { it.ref to it.name.resolve() }
    val pluginTaskStates by model.pluginTasks.collectAsStateWithLifecycle()
    val pluginCatalogState = when (val state = catalogState) {
        CatalogState.Loading -> PluginCatalogState.Loading
        is CatalogState.Ready -> PluginCatalogState.Ready(state.cachedAt)
        CatalogState.Unreachable -> PluginCatalogState.Unreachable
        CatalogState.Unconfigured -> PluginCatalogState.Unconfigured
    }
    val customColors by model.plugins.customColors.collectAsStateWithLifecycle()
    val terminalColors = BuiltInSchemes.resolve(colorSelection, colorSchemes, customColors)
    val terminalFontSize by model.plugins.fontSize.collectAsStateWithLifecycle()
    val terminalA11yControls by model.plugins.accessibilityControls.collectAsStateWithLifecycle()
    val recordsExample by ReportExamples.recordsUnreadable.collectAsStateWithLifecycle()
    val barDark by model.plugins.barDark.collectAsStateWithLifecycle()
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
                // The staged copy is single-use; the sweep in copyPluginPackage covers crashes.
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

    // Names are read here, in composition, so the folder-picker callback below uses the current language.
    val exportNames = snapshot.environments.associate { it.id to it.displayName().plainText() }
    val exportFolder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        val requested = snapshot.environments.filter { it.id in exportRequestedIds }
        exportRequestedIds = emptyList()
        if (uri != null && requested.isNotEmpty()) {
            model.exportEnvironments(uri, requested, exportNames)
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
        selectedHostIds = emptyList()
        selecting = false
    }

    fun toggleSelection(id: Long) {
        selecting = true
        selectedIds = if (id in selectedIds) selectedIds - id else selectedIds + id
    }

    fun toggleHostSelection(id: String) {
        selecting = true
        selectedHostIds = if (id in selectedHostIds) selectedHostIds - id else selectedHostIds + id
    }

    fun showTerminal(environment: Long, session: Long) = nav.showTerminal(environment, session)

    var openWhenRunning by rememberSaveable { mutableStateOf<Long?>(null) }

    fun openTerminal(id: Long) {
        model.backend.openSession(id)?.let { showTerminal(id, it) }
    }

    // A new Termux environment installs from the bundled bootstrap before it can open a terminal:
    // its details page shows the install, and the terminal opens once it is ready.
    fun addTermux() {
        val id = model.backend.addTermuxEnvironment()
        nav.environmentId = id
        nav.page = Page.Details
        openWhenRunning = id
    }

    fun resume(session: TerminalSession) {
        model.backend.touchSession(session.id)
        showTerminal(session.environmentId, session.id)
    }

    // Starting a freshly installed environment ends in its terminal: the details page shows the
    // start, and the terminal opens once it runs. A failed start leaves the details showing why.
    LaunchedEffect(openWhenRunning, snapshot.environments) {
        val id = openWhenRunning ?: return@LaunchedEffect
        when (snapshot.environments.find { it.id == id }?.status) {
            EnvironmentStatus.Running, EnvironmentStatus.Ready -> {
                openWhenRunning = null
                openTerminal(id)
            }
            // Stopped is the moment before the start registers; keep waiting through it.
            EnvironmentStatus.Starting, EnvironmentStatus.Stopped -> Unit
            EnvironmentStatus.Failed, null -> openWhenRunning = null
        }
    }

    fun primaryAction(item: LinuxEnvironment) {
        // An environment whose file install never finished is (re)installed, not started:
        // start() refuses it, so the card's action goes to the install path instead.
        val install = item.install
        if (install != null && install !is RootfsInstall.Installed) {
            model.backend.install(item.id)
            return
        }
        when (item.status) {
            EnvironmentStatus.Stopped, EnvironmentStatus.Failed -> model.start(item.id)
            EnvironmentStatus.Ready, EnvironmentStatus.Running -> openTerminal(item.id)
            EnvironmentStatus.Starting -> Unit
        }
    }

    fun openSshSession(id: String) = nav.openSshSession(id)

    /** Closes a local session from a list: its AI, runtime and transport, then the process. */
    fun closeLocalSession(session: TerminalSession) {
        model.workspace.close(session.id.toString())
        model.backend.closeSession(session.id)
    }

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

    // One builder for the shown page and the one back would reveal, so the predictive back
    // preview seeks toward exactly the key the navigation then lands on.
    fun keyFor(page: Page?) = ScreenKey(
        page = page,
        environmentId = nav.environmentId.takeIf { page == Page.Terminal || page == Page.Details },
        itemId = nav.pluginId.takeIf { page == Page.PluginDetail }
            ?: nav.sshKeyId.takeIf { page == Page.SshKeyDetail }
            ?: nav.licenseId.takeIf { page == Page.LicenseDetail },
        sshHostId = sshHost?.id.takeIf { page == Page.SshTerminal },
        depth = nav.depthOf(page),
    )
    val screenKey = keyFor(nav.page)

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
    // The 2-second activity sampler rewrites the snapshot constantly; publishing keys on the
    // content the shortcuts actually show so an unchanged set is never rewritten to disk.
    val shortcutContent = appShortcutContent(snapshot, ssh.hosts)
    LaunchedEffect(shortcutContent, configuration) {
        publishAppShortcuts(context, shortcutContent)
    }

    LaunchedEffect(nav.page, sshSession) {
        if (nav.page == Page.SshTerminal && sshSession == null) closePage()
    }

    // Pages follow the back gesture: while the finger moves, the page transition is seeked toward
    // the page back will land on, so that page shows through as it does in the system's own apps.
    // Releasing finishes the same transition; cancelling plays it back to where it started.
    val pageTransition = remember { SeekableTransitionState(screenKey) }
    // A back swipe runs its own layered transition; the flag holds until that transition has
    // settled, whether the swipe went through or was cancelled.
    var swipingBack by remember { mutableStateOf(false) }
    var swipeFromRight by remember { mutableStateOf(false) }
    LaunchedEffect(screenKey) {
        // A back swipe finishes the stretch of the gesture still left, at the swipe's own pace;
        // other navigation plays the pages' transitions as declared.
        if (swipingBack) {
            pageTransition.animateTo(
                screenKey,
                tween(((1f - pageTransition.fraction) * PREDICTIVE_BACK_MS).toInt(), easing = LinearEasing),
            )
        } else {
            // The length is spelled out: left to the transition's own, the animation after a back
            // gesture that previewed nothing ran in zero time and the page cut over in one frame.
            pageTransition.animateTo(screenKey, tween(PAGE_TRANSITION_MS, easing = LinearEasing))
        }
        swipingBack = false
    }
    val predictiveBack by model.predictiveBack.collectAsStateWithLifecycle()
    PredictiveBackHandler(enabled = nav.page != null || nav.destination != Destination.Environments || selectionVisible) { events ->
        // With the preview off (the default) the swipe only goes back on release, with the
        // ordinary page transition.
        val preview = if (predictiveBack && nav.page != null) {
            keyFor(nav.backPage(environmentExists = environment != null))
        } else {
            null
        }
        // A quick flick delivers a burst of progress events within a few milliseconds and then
        // releases; seeking straight to them, or releasing from a page that never moved, made the
        // page jump in a single frame. One follower moves the page a step toward the latest
        // progress on every frame, and on release it catches up before the release animation
        // takes over from that point.
        var shown = 0f
        var target = 0f
        try {
            coroutineScope {
                var follower: Job? = null
                events.collect { event ->
                    if (preview == null) return@collect
                    swipingBack = true
                    swipeFromRight = event.swipeEdge == BackEventCompat.EDGE_RIGHT
                    // The system's progress grows slowly at first; easing it out makes the first
                    // centimetre of the swipe already show the page underneath.
                    val eased = 1f - (1f - event.progress) * (1f - event.progress)
                    target = eased * PREDICTIVE_BACK_PEEK
                    if (follower == null) {
                        follower = launch {
                            while (true) {
                                withFrameNanos { }
                                shown += (target - shown) * PREDICTIVE_BACK_FOLLOW
                                pageTransition.seekTo(shown, preview)
                            }
                        }
                    }
                }
                while (follower != null && target - shown > PREDICTIVE_BACK_CAUGHT_UP) withFrameNanos { }
                follower?.cancelAndJoin()
            }
        } catch (e: CancellationException) {
            if (preview != null) {
                scope.launch {
                    // Seek back to the start by hand and then settle where the swipe began.
                    // animateTo(currentState) reverses by swapping the two pages and running
                    // the transition forward from zero, which for a frame drew the top page as
                    // the one beneath, under the full scrim.
                    val from = pageTransition.fraction
                    val duration = from * PREDICTIVE_BACK_MS * 1_000_000f
                    val start = withFrameNanos { it }
                    var elapsed = 0f
                    while (elapsed < duration) {
                        elapsed = (withFrameNanos { it } - start).toFloat()
                        pageTransition.seekTo(from * (1f - (elapsed / duration).coerceAtMost(1f)), preview)
                    }
                    pageTransition.snapTo(pageTransition.currentState)
                    swipingBack = false
                }
            }
            throw e
        }
        when {
            nav.page != null -> closePage()
            selectionVisible -> stopSelecting()
            else -> nav.destination = Destination.Environments
        }
    }

    val terminalEnvironment = environment
    val terminalSession = snapshot.terminals.find { it.id == nav.terminalSessionId }
    LaunchedEffect(nav.page, terminalSession) {
        // The collected snapshot can trail a session opened a moment ago; only a session the
        // backend no longer has closes the page.
        val gone = model.backend.snapshot.value.terminals.none { it.id == nav.terminalSessionId }
        if (nav.page == Page.Terminal && terminalSession == null && gone) closePage()
    }

    // Detail pages whose object left the lists — deleted environment, uninstalled plugin, removed
    // key — have nothing to show; they close the way the terminal pages do.
    LaunchedEffect(nav.page, environment) {
        if (nav.page == Page.Details && environment == null) closePage()
    }
    LaunchedEffect(nav.page, nav.pluginId, realPlugins, catalogPluginItems) {
        if (nav.page == Page.PluginDetail &&
            catalogPluginItems.none { it.id == nav.pluginId } &&
            model.pluginCatalog.none { it.id == nav.pluginId } && realPlugins.none { it.id == nav.pluginId }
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
    // Each page paints the theme background, so the page beneath shows only through the fade
    // of the one on top (pageShift). The container paints it too: while the two pages are offset
    // a strip at the side is covered only by the fading top page, and without it the window's own
    // light background showed through there as a white band.
    rememberTransition(pageTransition, label = "page").AnimatedContent(
        modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background),
        transitionSpec = {
            when {
                swipingBack -> predictiveBack()
                targetState.depth >= initialState.depth -> pageForward()
                else -> pageBackward()
            }
        },
    ) { key ->
        // A page's part in a swipe is fixed by the page transition as a whole: the page the swipe
        // started from is on top until the transition settles. Asking each page whether it was
        // entering or leaving failed on cancel, when the top page flips back to entering a frame
        // before the transition settles and was drawn as the page beneath, under the full scrim.
        val swipeRole = if (swipingBack && pageTransition.currentState != pageTransition.targetState) {
            key == pageTransition.currentState
        } else {
            null
        }
        Box(
            Modifier.fillMaxSize()
                .then(predictiveBackLayer(swipeRole, swipeFromRight, pageTransition.fraction))
                .background(MaterialTheme.colorScheme.background),
        ) {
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
                Page.TerminalSettings, Page.Community, Page.Appearance, Page.TerminalColors -> settingsTitle(key.page)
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
                // A restart can publish the session record before its new process is ready.
                LaunchedEffect(envSessions, terminalEnvironment.status) {
                    val profile = profiles.profileFor(terminalEnvironment)
                    envSessions.forEach { session ->
                        model.attachTerminal(session, terminalEnvironment, profile)
                    }
                }
                // Plugin contributions only reach sessions whose environment can really host scripts.
                val scriptCapable = remember(terminalEnvironment.id) {
                    model.pluginRuntime.supportsScripts(terminalEnvironment)
                }
                val pluginActions = if (scriptCapable) {
                    realPlugins.terminalActionsFor(
                        terminalEnvironment,
                        profiles.profileFor(terminalEnvironment),
                    )
                } else {
                    emptyList()
                }
                var openPluginPanel by remember { mutableStateOf<TerminalPluginAction?>(null) }
                var pluginActionResult by remember { mutableStateOf<PluginCallResult?>(null) }
                // One script action at a time: the menu marks the running entry and refuses the rest.
                var runningPluginAction by remember { mutableStateOf<String?>(null) }
                // The script action whose result the dialog shows, for its problem report.
                var lastScriptAction by remember { mutableStateOf<TerminalPluginAction?>(null) }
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
                            lastScriptAction = action
                            model.runPluginAction(
                                action.plugin, terminalEnvironment,
                                profiles.profileFor(terminalEnvironment), action.action,
                            )
                            // A session run answers at once; its progress lives in the terminal tab.
                            if (action.action.run == PluginRunMode.Session) runningPluginAction = null
                        }
                    }
                }
                TerminalPageTheme(barDark, appearance.color) {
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
                                distribution = terminalEnvironment.distribution,
                            )
                            val next = suspend { task: String, history: List<AgentTurn> ->
                                model.aiClient.next(task, history, context)
                            }
                            next
                        } else {
                            null
                        },
                        aiApproval = ai.approval,
                        onReportAi = if (reportConfigured) { failure -> openReport(aiReportDraft(failure.name.lowercase())) } else null,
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
                        fontSize = terminalFontSize,
                        accessibilityControls = terminalA11yControls,
                        onFontSize = model.plugins::setFontSize,
                        pluginActions = pluginActions,
                        onPluginAction = ::runPluginAction,
                        pluginActionRunning = { pluginActionKey(it) == runningPluginAction },
                        loadLoginShells = if (terminalEnvironment.runtime.choosesLoginShell) {
                            {
                                LoginShellOptions(
                                    model.backend.availableShells(terminalEnvironment.id).orEmpty(),
                                    model.backend.loginShell(terminalEnvironment.id),
                                )
                            }
                        } else {
                            null
                        },
                        onSetLoginShell = { shell -> model.backend.setLoginShell(terminalEnvironment.id, shell) },
                        onReportLoginShell = if (reportConfigured) {
                            { openReport(loginShellReportDraft(terminalEnvironment)) }
                        } else {
                            null
                        },
                        hasTermuxConfig = { model.hasTermuxConfig(terminalEnvironment) },
                        loadTermuxConfig = {
                            // The files sit in the environment, where its own processes can
                            // change their permissions or remove them between check and read.
                            val result = try {
                                model.loadTermuxConfig(terminalEnvironment)
                            } catch (e: IOException) {
                                Log.w("TermuxConfig", "reading the terminal config failed", e)
                                null
                            }
                            when (result) {
                                is TermuxConfigResult.Loaded -> TermuxConfigReport(
                                    keysFrom = TERMUX_PROPERTIES.takeIf { result.config.keyRows != null },
                                    colorsFrom = TERMUX_COLORS.takeIf { result.config.colors != null },
                                    skipped = result.config.unsupported.map { it.file to it.name },
                                    errors = result.config.errors.map { it.file to it.line },
                                )
                                TermuxConfigResult.NoConfig, null ->
                                    TermuxConfigReport(null, null, emptyList(), emptyList(), unreadable = true)
                            }
                        },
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
                }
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
                                model.submitPluginPanel(
                                    action.plugin, panel, terminalEnvironment,
                                    profiles.profileFor(terminalEnvironment), values,
                                )
                            },
                            onDismiss = { openPluginPanel = null },
                            onReport = if (reportConfigured) { failure ->
                                openPluginPanel = null
                                openReport(pluginFailureReport(failure, action.plugin, action.action.id, terminalEnvironment))
                            } else {
                                null
                            },
                        )
                    }
                }
                pluginActionResult?.let { result ->
                    // A script that timed out, crashed or answered nothing readable is not the
                    // person's doing; a plugin that answered "failed" with its own reason is.
                    val failed = result as? PluginCallResult.Failed
                    val reportAction = lastScriptAction.takeIf { failed != null && reportConfigured }
                    AlertDialog(
                        onDismissRequest = { pluginActionResult = null },
                        text = { Text(pluginResultText(result)) },
                        dismissButton = reportAction?.let { action ->
                            {
                                ActionTextButton(onClick = {
                                    pluginActionResult = null
                                    openReport(pluginFailureReport(failed?.kind.failureId, action.plugin, action.action.id, terminalEnvironment))
                                }) { Text(stringResource(R.string.problem_report_entry)) }
                            }
                        },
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
                        model.attachSshTerminal(session.id, sshHost)
                    }
                }
                TerminalPageTheme(barDark, appearance.color) {
                    TerminalScreen(
                        terminalColors = terminalColors,
                        fontSize = terminalFontSize,
                        accessibilityControls = terminalA11yControls,
                        onFontSize = model.plugins::setFontSize,
                        aiModel = ai.connection?.model?.takeIf { ai.ready },
                        aiSendsContext = ai.sendContext,
                        aiSystem = sshHost.system?.id,
                        aiEnabled = ai.ready,
                        aiNext = if (ai.ready) {
                            val context = AgentContext(
                                system = sshHost.system?.id,
                                directory = "~",
                                distribution = sshHost.system?.distribution,
                            )
                            val next = suspend { task: String, history: List<AgentTurn> ->
                                model.aiClient.next(task, history, context)
                            }
                            next
                        } else {
                            null
                        },
                        aiApproval = ai.approval,
                        onReportAi = if (reportConfigured) { failure -> openReport(aiReportDraft(failure.name.lowercase())) } else null,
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
                }
            } else if (key.page == Page.Creation) {
                CreateEnvironmentScreen(
                    chrootCanLeave = chrootCanLeave,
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
                    // Backup import writes real files; it is only offered while the real backend is active.
                    localImport = !snapshot.showExamples,
                    onRefreshCatalog = model.catalogRepository::refresh,
                    installStates = model.rootfsInstalls.states,
                    pluginRuntimes = pluginRuntimeOptions,
                    onSendReport = if (reportConfigured) { draft -> openReport(draft) } else null,
                    onAddTermux = ::addTermux,
                    probeBackup = model::probeBackup,
                    onImportTermux = model::importTermuxBackup,
                    onResumeInstall = model.backend::install,
                    onCancelInstall = { id -> scope.launch { model.backend.cancelInstall(id) } },
                    onStart = { id ->
                        nav.environmentId = id
                        nav.page = Page.Details
                        openWhenRunning = id
                        model.start(id)
                    },
                )
            } else Scaffold(
                topBar = {
                    AppTopBar(
                        title = if (selectionVisible) {
                            pluralStringResource(R.plurals.selection_count, selectedCount, selectedCount)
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
                                // Select all covers what the list shows, so a hidden section stays unselected.
                                val selectable = if (navigation.home.showLocal) {
                                    snapshot.environments.filter { it.canDelete && it.id !in deletingIds }
                                } else {
                                    emptyList()
                                }
                                val hosts = if (navigation.home.showSsh) ssh.hosts else emptyList()
                                val allSelected = selected.size == selectable.size && selectedHosts.size == hosts.size
                                ActionTextButton(onClick = {
                                    selectedIds = if (allSelected) emptyList() else selectable.map { it.id }
                                    selectedHostIds = if (allSelected) emptyList() else hosts.map { it.id }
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
                                if (nav.destination == Destination.Plugins) {
                                    MarketCardButton(PluginMarketCard.Install, marketCard, R.drawable.ic_add, R.string.plugin_add) {
                                        marketCard = it
                                    }
                                    MarketCardButton(PluginMarketCard.Upload, marketCard, R.drawable.ic_cloud_upload, R.string.plugin_upload) {
                                        marketCard = it
                                    }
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
                            // Example environments have no files to pack; export is a real-backend feature.
                            canExport = !snapshot.showExamples && canBatchExport &&
                                !batchExportRunning && exportRequestedIds.isEmpty(),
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
                    Page.RuntimeProfiles, Page.TerminalSettings, Page.Community, Page.Appearance, Page.TerminalColors -> SettingsRoute(
                        page = key.page,
                        keyId = key.itemId,
                        nav = nav,
                        onSendReport = if (reportConfigured) ::openReport else null,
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
                            chrootCanLeave = chrootCanLeave,
                            sessions = snapshot.terminalsOf(environment.id),
                            plugins = pluginsInstalledFor(pluginEntries, installedPlugins, environment),
                            infoRows = rememberPluginInfoRows(environment, realPlugins, model.pluginRuntime, profiles),
                            onPrimary = { primaryAction(environment) },
                            onNewSession = { model.backend.newSession(environment.id)?.let { showTerminal(environment.id, it) } },
                            onOpenSession = ::resume,
                            onCloseSession = ::closeLocalSession,
                            sessionAiActive = model.workspace::agentActive,
                            onOpenPlugin = {
                                nav.pluginId = it
                                nav.pluginFromDetails = true
                                nav.page = Page.PluginDetail
                            },
                            onStop = { stopTarget = environment.id },
                            onEdit = { editTarget = environment.id },
                            onChangeRuntime = { runtimeTarget = environment.id },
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
                            exportJobs = model.exportJobs,
                            onCancelExport = model::cancelExport,
                            onExport = { uri, name ->
                                model.exportEnvironment(environment.id, uri, name)
                            },
                            manifestExport = model.manifestExport.result,
                            onExportResultHandled = model.manifestExport::consume,
                            onSendReport = if (reportConfigured) {
                                { openReport(environmentReportDraft(environment)) }
                            } else {
                                null
                            },
                            onSendExportReport = if (reportConfigured) {
                                { failed -> openReport(exportReportDraft(environment, failed)) }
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
                            onCommunity = {
                                nav.communityFromReport = true
                                nav.page = Page.Community
                            },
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
                            onInstall = { envs -> model.installPlugin(entry, envs) },
                            onCancelDownload = { model.pluginDownloads.cancel(entry.id) },
                            onEnabled = { model.plugins.setEnabled(entry.id, it) },
                            onUninstall = { model.plugins.uninstall(entry.id) },
                            onScope = { model.plugins.setScope(entry.id, it) },
                            onRollback = { model.rollbackPlugin(entry.id) },
                            tasks = pluginTaskStates[entry.id].orEmpty(),
                            onTaskStop = { taskId, stopped ->
                                model.setPluginTaskStopped(entry.id, taskId, stopped)
                            },
                            modifier = modifier,
                        )
                    }
                    null -> AnimatedContent(
                        targetState = nav.destination,
                        transitionSpec = { fadeThrough() },
                        label = "destination",
                    ) { shown -> Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) { when (shown) {
                        Destination.Environments -> EnvironmentHome(
                            snapshot = if (snapshot.showExamples && recordsExample) {
                                snapshot.copy(recordsFailure = EnvironmentRecordsFailure.Unreadable)
                            } else {
                                snapshot
                            },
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
                            onAddTermux = ::addTermux,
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
                            selectedHostIds = if (selectionVisible) selectedHostIds.toSet() else null,
                            onSelectHost = ::toggleHostSelection,
                            onReportRecords = if (reportConfigured) {
                                { openReport(environmentRecordsReportDraft()) }
                            } else {
                                null
                            },
                            onSendReport = if (reportConfigured) { env ->
                                openReport(environmentReportDraft(env))
                            } else {
                                null
                            },
                            deletingIds = deletingIds,
                            exportingIds = snapshot.environments
                                .filter { it.runtime == RuntimeKind.Chroot && exportJobs[it.id] is ExportJob.Running }
                                .mapTo(HashSet()) { it.id },
                            pluginRuntimeNames = pluginRuntimeNames,
                            modifier = modifier,
                        )
                        Destination.Sessions -> SessionList(
                            snapshot = snapshot,
                            ssh = ssh,
                            onOpen = ::resume,
                            onOpenSsh = ::openSshSession,
                            onClose = ::closeLocalSession,
                            onCloseSsh = ::closeSshSession,
                            aiActive = model.workspace::agentActive,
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
                            card = marketCard,
                            modifier = modifier,
                        )
                    } } }
                }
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
            onDelete = editingHost?.let { host ->
                {
                    model.deleteSshHost(host.id)
                    editSshId = null
                }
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
            sessionCount = snapshot.terminalsOf(stopEnvironment.id).size,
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
            onDismiss = { editTarget = null },
            onSave = { name ->
                model.backend.rename(editEnvironment.id, name)
                editTarget = null
            },
        )
    }
    if (runtimeEnvironment != null) {
        RuntimeDialog(
            environment = runtimeEnvironment,
            chrootCanLeave = chrootCanLeave,
            checks = runtimeChecks,
            onRequestRoot = model::requestRoot,
            onDismiss = { runtimeTarget = null },
            onSave = { runtime ->
                // The backend stops a running environment before switching runtimes — the
                // dialog's button already said it would. A refused switch keeps it open.
                if (model.backend.setRuntime(runtimeEnvironment.id, runtime)) runtimeTarget = null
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
            hostNames = selectedHosts.map { it.name },
            affectedSessions = snapshot.sessions.count { it in selectedIds },
            enabled = canBatchDelete,
            onDismiss = { showBatchDelete = false },
            onConfirm = {
                showBatchDelete = false
                selectedHosts.forEach { model.deleteSshHost(it.id) }
                selectedHostIds = emptyList()
                val ids = selected.map { it.id }.toSet()
                if (ids.isEmpty()) {
                    stopSelecting()
                } else {
                    deletingIds = deletingIds + ids
                    scope.launch {
                        val deleted = model.backend.deleteAll(ids)
                        deletingIds = deletingIds - ids
                        if (deleted) stopSelecting()
                    }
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

/** A top-bar button that shows its market card, or hides it when that card is already showing. */
@Composable
private fun MarketCardButton(
    card: PluginMarketCard,
    shown: PluginMarketCard?,
    icon: Int,
    label: Int,
    onShow: (PluginMarketCard?) -> Unit,
) {
    val selected = shown == card
    ActionIconButton(
        onClick = { onShow(if (selected) null else card) },
        modifier = Modifier.semantics { this.selected = selected },
        contentColor = if (selected) MaterialTheme.colorScheme.primary else LocalContentColor.current,
    ) {
        AppIcon(icon, description = stringResource(label))
    }
}
