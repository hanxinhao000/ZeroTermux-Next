package dev.zerotermux.app

import dev.zerotermux.environment.data.readTermuxProperties
import dev.zerotermux.runtime.TermuxProperties
import dev.zerotermux.plugins.layout.TerminalLayoutState
import android.content.res.Configuration
import android.os.Build
import android.util.Log
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import dev.zerotermux.plugins.runs.PluginHookTrace
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.zerotermux.R
import dev.zerotermux.access.BuiltInAccessTemplate
import dev.zerotermux.access.ServicePermission
import dev.zerotermux.access.ui.NewAccessTemplateDialog
import dev.zerotermux.access.ui.NewMcpServiceDialog
import dev.zerotermux.ai.AgentContext
import dev.zerotermux.ai.AgentTurn
import dev.zerotermux.catalog.CatalogState
import dev.zerotermux.catalog.PluginItem
import dev.zerotermux.common.pluralStringResource
import dev.zerotermux.environment.profileUsage
import dev.zerotermux.environment.ui.BatchDeleteDialog
import dev.zerotermux.environment.ui.BatchCloneDialog
import dev.zerotermux.environment.ui.BatchExportResultDialog
import dev.zerotermux.environment.ui.BatchStopDialog
import dev.zerotermux.environment.ui.DeleteEnvironmentDialog
import dev.zerotermux.environment.ui.DistributionIcon
import dev.zerotermux.environment.ui.StopEnvironmentDialog
import dev.zerotermux.environment.ui.displayName
import dev.zerotermux.settings.Destination
import dev.zerotermux.environment.data.RuntimeProfileStore
import dev.zerotermux.ssh.ui.SshAuthenticationDialog
import java.io.File
import java.io.IOException
import dev.zerotermux.terminal.CloseSessionsDialog
import dev.zerotermux.terminal.TerminalPageTheme
import dev.zerotermux.terminal.data.TermuxStyleReloads
import dev.zerotermux.terminal.TermuxViewRules
import dev.zerotermux.terminal.BuiltInSchemes
import dev.zerotermux.common.ActionIconButton
import dev.zerotermux.common.ActionTextButton
import dev.zerotermux.common.AddButton
import dev.zerotermux.common.AppIcon
import dev.zerotermux.common.AppTopBar
import dev.zerotermux.common.PAGE_TRANSITION_MS
import dev.zerotermux.common.SHORT_UI_TRANSITION_MS
import dev.zerotermux.common.fadeThrough
import dev.zerotermux.common.pageBackward
import dev.zerotermux.common.pageForward
import dev.zerotermux.common.plainText
import dev.zerotermux.common.stringResource
import dev.zerotermux.environment.CloneJob
import dev.zerotermux.environment.EnvironmentRecordsFailure
import dev.zerotermux.environment.EnvironmentSnapshot
import dev.zerotermux.environment.EnvironmentStatus
import dev.zerotermux.environment.ExportJob
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.RootfsInstall
import dev.zerotermux.environment.RuntimeKind
import dev.zerotermux.environment.TerminalSession
import dev.zerotermux.environment.profileFor
import dev.zerotermux.environment.ui.CreateEnvironmentScreen
import dev.zerotermux.environment.ui.EditEnvironmentDialog
import dev.zerotermux.environment.ui.EnvironmentBatchBar
import dev.zerotermux.environment.ui.EnvironmentDetails
import dev.zerotermux.environment.ui.EnvironmentHome
import dev.zerotermux.environment.ui.PluginRuntimeOption
import dev.zerotermux.environment.ui.RuntimeDialog
import dev.zerotermux.plugins.LocalizedText
import dev.zerotermux.plugins.PluginCallResult
import dev.zerotermux.plugins.PluginCatalogState
import dev.zerotermux.plugins.PluginDownloadState
import dev.zerotermux.plugins.PluginImportResult
import dev.zerotermux.plugins.PluginInspection
import dev.zerotermux.plugins.PluginKind
import dev.zerotermux.plugins.PluginRejectReason
import dev.zerotermux.plugins.PluginResponse
import dev.zerotermux.plugins.PluginRunMode
import dev.zerotermux.plugins.PluginUiTarget
import dev.zerotermux.plugins.TerminalPluginAction
import dev.zerotermux.plugins.environmentActionsFor
import dev.zerotermux.plugins.failureId
import dev.zerotermux.plugins.pluginsInstalledFor
import dev.zerotermux.plugins.runtimeContributions
import dev.zerotermux.plugins.extraKeysFor
import dev.zerotermux.plugins.terminalActionsFor
import dev.zerotermux.plugins.uiTarget
import dev.zerotermux.plugins.data.PluginEntryRequests
import dev.zerotermux.plugins.PluginSettingsRow
import dev.zerotermux.plugins.PushedItem
import dev.zerotermux.plugins.SettingsRowAction
import dev.zerotermux.plugins.settingsRowsFor
import dev.zerotermux.plugins.data.program.pushedSettingsOpens
import dev.zerotermux.plugins.data.program.pushedSettingsRows
import dev.zerotermux.plugins.data.program.environmentActionsOf
import dev.zerotermux.plugins.data.program.environmentRowsOf
import dev.zerotermux.plugins.data.program.extraKeysOf
import dev.zerotermux.plugins.data.program.menuActionsOf
import dev.zerotermux.plugins.region.RegionContracts
import dev.zerotermux.plugins.entry.PluginEntryInvalidReason
import dev.zerotermux.plugins.entry.PluginEntryTarget
import dev.zerotermux.plugins.data.PluginEntryPinResult
import dev.zerotermux.plugins.ui.PluginControls
import dev.zerotermux.plugins.ui.PluginDetail
import dev.zerotermux.plugins.ui.PluginProgramRow
import dev.zerotermux.plugins.ProgramState
import dev.zerotermux.plugins.ProgramKey
import dev.zerotermux.plugins.ui.PluginImportConfirm
import dev.zerotermux.plugins.ui.PluginImportErrorDialog
import dev.zerotermux.plugins.ui.PluginMarket
import dev.zerotermux.plugins.ui.PluginBehaviorOverviewPage
import dev.zerotermux.plugins.ui.PluginOrderPage
import dev.zerotermux.plugins.ui.pluginMarkText
import dev.zerotermux.plugins.ui.PluginCallSheet
import dev.zerotermux.plugins.region.SessionPluginMarks
import dev.zerotermux.plugins.region.CallMarkKind
import dev.zerotermux.plugins.region.RegionId
import dev.zerotermux.plugins.region.RegionCallOrigin
import dev.zerotermux.environment.data.EnvironmentCreateRequest
import dev.zerotermux.plugins.ui.PluginRegionDetail
import dev.zerotermux.plugins.ui.ReplacerEnable
import dev.zerotermux.plugins.ui.PluginMarketCard
import dev.zerotermux.plugins.host.data.PluginNotifyDenials
import dev.zerotermux.plugins.ui.PluginPageSheet
import dev.zerotermux.plugins.ui.pluginResultText
import dev.zerotermux.plugins.ui.resolve
import dev.zerotermux.plugins.ui.toEntry
import dev.zerotermux.repair.RepairPage
import dev.zerotermux.repair.RepairRun
import dev.zerotermux.repair.RepairRunOutcome
import dev.zerotermux.repair.RepairRunsPage
import dev.zerotermux.repair.RepairSuspect
import dev.zerotermux.plugins.runs.PluginRunOutcome
import dev.zerotermux.report.ProblemReportDraft
import dev.zerotermux.report.aiReportDraft
import dev.zerotermux.report.environmentRecordsReportDraft
import dev.zerotermux.report.environmentReportDraft
import dev.zerotermux.report.exportReportDraft
import dev.zerotermux.report.sshHostsReportDraft
import dev.zerotermux.report.sshReportDraft
import dev.zerotermux.report.ui.ProblemReportScreen
import dev.zerotermux.settings.AppPermission
import dev.zerotermux.settings.AppearanceSettings
import dev.zerotermux.settings.NavigationSettings
import dev.zerotermux.settings.data.LicenseAssets
import dev.zerotermux.settings.ui.rememberPermissionRequester
import dev.zerotermux.settings.ui.rememberPermissionStates
import dev.zerotermux.files.FileLocation
import dev.zerotermux.files.PaneContent
import dev.zerotermux.ssh.SshConnection
import dev.zerotermux.ssh.SshPreviewState
import dev.zerotermux.ssh.data.SshKeyStore
import dev.zerotermux.ssh.ui.SshConnectionBar
import dev.zerotermux.ssh.ui.SshHostDialog
import dev.zerotermux.ssh.ui.SshHostIcon
import dev.zerotermux.ssh.ui.SshKeyAddButton
import dev.zerotermux.sync.SyncConfiguration
import dev.zerotermux.terminal.TermuxExtraKey
import dev.zerotermux.terminal.data.termuxExtraKeyRows
import dev.zerotermux.terminal.ExtraKeyRows
import dev.zerotermux.terminal.TerminalScreen
import dev.zerotermux.terminal.TerminalTab
import dev.zerotermux.plugins.ui.PluginHome
import dev.zerotermux.plugins.settings
import androidx.compose.runtime.key
import dev.zerotermux.access.ui.McpConfirmationDialog
import dev.zerotermux.common.facts
import androidx.compose.foundation.layout.WindowInsets
import dev.zerotermux.common.appSystemBars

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
    val pageStates = rememberSaveableStateHolder()
    // Automatic sync gets one check per return to the foreground; the engine applies its own gates.
    LifecycleResumeEffect(Unit) {
        model.syncService.onForegrounded()
        onPauseOrDispose { }
    }
    val sshKeys by model.sshKeys.keys.collectAsStateWithLifecycle()
    val ai by model.ai.settings.collectAsStateWithLifecycle()
    val profiles by model.profiles.profiles.collectAsStateWithLifecycle()
    val profilesUnreadable by model.profiles.storedProfilesUnreadable.collectAsStateWithLifecycle()
    // An unreadable store takes no edits, so the pickers offer no way to make or change one.
    val profileActions = model.profileActions.takeUnless { profilesUnreadable }
    val chrootCanLeave by model.chrootCanLeave.collectAsStateWithLifecycle()
    val catalogState by model.catalogRepository.state.collectAsStateWithLifecycle()
    val rootfsInstallStates by model.rootfsInstalls.states.collectAsStateWithLifecycle()
    val runtimeChecks by model.runtimeChecks.collectAsStateWithLifecycle()
    // The package list both the first-run card and the creation page read.
    val catalogItems = environmentCatalog(catalogState)
    val recommendedPackage = firstRunRecommendation(catalogItems)
    var showAdd by rememberSaveable { mutableStateOf(false) }
    // Unreadable SSH stores take no writes, so the entries that would add to them are not offered.
    val sshHostsUnreadable by model.ssh.storedHostsUnreadable.collectAsStateWithLifecycle()
    val sshKeysUnreadable by model.sshKeys.storedKeysUnreadable.collectAsStateWithLifecycle()
    var showNewTemplate by rememberSaveable { mutableStateOf(false) }
    var showNewMcpService by rememberSaveable { mutableStateOf(false) }
    // The plugin market's two top-bar buttons each open their card; pressing the same one again closes it.
    var marketCard by rememberSaveable { mutableStateOf<PluginMarketCard?>(null) }
    val installedPlugins by model.plugins.installed.collectAsStateWithLifecycle()
    val realPlugins by model.plugins.plugins.collectAsStateWithLifecycle()
    val regionPlan by model.pluginRegionPlan.collectAsStateWithLifecycle()
    val behaviorOverview by model.pluginBehaviorOverview.collectAsStateWithLifecycle()
    val regionSuspensions by model.pluginRegionSuspensions.collectAsStateWithLifecycle()
    val callMarks by model.pluginCallMarks.collectAsStateWithLifecycle()
    // The call whose before and after a mark opened; the sheet reads it from the call history.
    var openedCall by remember { mutableStateOf<Pair<RegionId, String>?>(null) }
    val pluginEntryOffers by model.pluginEntryOffers.collectAsStateWithLifecycle()
    val pluginBootOffers by model.pluginBootOffers.collectAsStateWithLifecycle()
    val pluginBootEnabled by model.pluginBootEnabled.collectAsStateWithLifecycle()
    val pluginPinnedKeys by model.pluginPinnedKeys.collectAsStateWithLifecycle()
    val pluginHomeEntries by model.pluginHomeEntries.collectAsStateWithLifecycle()
    val pluginDepsProgress by model.pluginDepsProgress.collectAsStateWithLifecycle()
    val pluginDownloadStates by model.pluginDownloads.states.collectAsStateWithLifecycle()
    val colorSchemes by model.colorSchemes.collectAsStateWithLifecycle()
    val keyLayouts by model.keyLayouts.collectAsStateWithLifecycle()
    val colorSelection by model.plugins.colorSelection.collectAsStateWithLifecycle()
    val keySelection by model.plugins.keySelection.collectAsStateWithLifecycle()
    val terminalLayouts by model.terminalLayouts.collectAsStateWithLifecycle()
    val layoutSelection by model.plugins.layoutSelection.collectAsStateWithLifecycle()
    val terminalLayoutFailure by model.terminalLayoutFailure.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val licenseCatalog = remember { LicenseAssets.load(context.assets) }
    val keyActions = model.keyActions
    val permissionStates = rememberPermissionStates()
    val requestPermission = rememberPermissionRequester()
    TermuxStorageHost(requestPermission)
    val dismissedReminders by model.permissionReminders.dismissed.collectAsStateWithLifecycle()
    val missingPermissions = AppPermission.entries.filter { it.checkable && permissionStates[it] == false }
    val remindPermissions = missingPermissions.filter { it.remind && it.name !in dismissedReminders }
    // Plugin actions started from any page: their sheet, settings confirmation and result.
    val pluginHost = rememberPluginActionHost()
    val blockedNotifiers by PluginNotifyDenials.plugins.collectAsStateWithLifecycle()
    var stopTarget by rememberSaveable { mutableStateOf<Long?>(null) }
    // Runs only when the stop dialog is confirmed; a dismissed dialog drops it.
    // Not saveable: a restored stopTarget just stops, it does not replay the action.
    var stopThen by remember { mutableStateOf<(() -> Unit)?>(null) }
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
    val authFlow by model.sshAuthFlow.collectAsStateWithLifecycle()
    val reauthRequest by model.sshReauthRequest.collectAsStateWithLifecycle()
    val filesController by model.files.page.collectAsStateWithLifecycle()
    val filesSelection = filesController?.selection?.collectAsStateWithLifecycle()?.value
    val filesSelectionPane = filesSelection?.let { selection ->
        filesController?.pane(selection.side)?.collectAsStateWithLifecycle()?.value
    }
    val sendController by model.files.send.collectAsStateWithLifecycle()
    val filesAuthFlow by model.files.authFlow.collectAsStateWithLifecycle()
    val filesAuthHost by model.files.authHost.collectAsStateWithLifecycle()
    val shareRequest by model.shareRequest.collectAsStateWithLifecycle()
    val storageGranted = permissionStates[AppPermission.Storage] == true
    var selecting by rememberSaveable { mutableStateOf(false) }
    var selectedIds by rememberSaveable { mutableStateOf(emptyList<Long>()) }
    // Environments and SSH hosts share one selection: delete covers both, export only environments.
    var selectedHostIds by rememberSaveable { mutableStateOf(emptyList<String>()) }
    var showBatchDelete by rememberSaveable { mutableStateOf(false) }
    // The sessions tab's own selection (local and SSH sessions by key); null while not selecting.
    var selectedSessionKeys by rememberSaveable { mutableStateOf<List<String>?>(null) }
    var showBatchClose by rememberSaveable { mutableStateOf(false) }
    var showBatchStop by rememberSaveable { mutableStateOf(false) }
    var exportRequestedIds by rememberSaveable { mutableStateOf(emptyList<Long>()) }
    val batchExport by model.batchExport.collectAsStateWithLifecycle()
    val batchExportRunning = batchExport?.let { it.exported == null } == true
    val batchClone by model.batchClone.collectAsStateWithLifecycle()
    val batchCloneRunning = batchClone?.let { it.results == null } == true
    val cloneJobs by model.cloneJobs.collectAsStateWithLifecycle()
    val reportSession by model.reportSession.collectAsStateWithLifecycle()
    val reportConfigured = model.problemReports.configured
    var crashReportJson by remember { mutableStateOf<String?>(null) }
    /** Environments whose delete is running; rows show progress until the backend answers. */
    val deletingIds by model.deletingEnvironmentIds.collectAsStateWithLifecycle()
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
    val sessionKeys = snapshot.terminals.associateBy { localSessionKey(it) }
    val sshSessionKeys = ssh.sessions.associateBy { sshSessionKey(it.id) }
    // A session closed from elsewhere leaves the selection with it.
    val selectedSessions = selectedSessionKeys?.filter { it in sessionKeys || it in sshSessionKeys }
    val sessionSelectionVisible = selectedSessions != null && nav.page == null && nav.destination == Destination.Sessions
    val canBatchDelete = selectedCount > 0 && deletingIds.isEmpty()
    // SSH hosts have nothing to pack or locally start/stop, so any host in the selection turns those actions off.
    val canBatchExport = selected.isNotEmpty() && selectedHosts.isEmpty()
    // Ready is installed with no session running and nothing mounted: idle, as its row shows with
    // Start, so the selection starts it and offers no Stop for it.
    val batchStartable = selected.filter {
        (it.install == null || it.install is RootfsInstall.Installed) &&
            it.status in setOf(EnvironmentStatus.Stopped, EnvironmentStatus.Failed, EnvironmentStatus.Ready) &&
            it.id !in deletingIds &&
            it.id !in exportJobs.keys
    }
    val batchStoppable = selected.filter {
        it.status == EnvironmentStatus.Running &&
            it.id !in deletingIds
    }
    val canBatchStart = selectedHosts.isEmpty() && batchStartable.isNotEmpty() && !batchExportRunning
    val canBatchStop = selectedHosts.isEmpty() && batchStoppable.isNotEmpty() && !batchExportRunning
    // The market lists catalog plugins first, then installed plugins the catalog does not list.
    val catalogPluginItems = (catalogState as? CatalogState.Ready)
        ?.catalog?.items?.filterIsInstance<PluginItem>().orEmpty()
    // Dependency rows name plugins by what the person sees: installed ones by their own
    // manifest, offered ones by the catalog's.
    val pluginNames = remember(catalogPluginItems, realPlugins) {
        catalogPluginItems.associate { it.id to it.manifest.name } +
            realPlugins.associate { it.id to it.manifest.name }
    }
    val pluginEntries = pluginMarketEntries(catalogPluginItems, realPlugins)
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
    val termuxStyle by rememberTermuxStyle(environment?.id, environment?.runtime == RuntimeKind.Termux)
    // The terminal views of Termux sessions follow the same reload as the colors above.
    val termuxReloads by TermuxStyleReloads.revision.collectAsStateWithLifecycle()
    LaunchedEffect(termuxReloads) { model.workspace.reloadTermuxViews() }
    val terminalColors = BuiltInSchemes.resolve(colorSelection, colorSchemes, customColors)
        .withTermuxColors(termuxStyle?.colors)
    val terminalFontSize by model.plugins.fontSize.collectAsStateWithLifecycle()
    val terminalA11yControls by model.plugins.accessibilityControls.collectAsStateWithLifecycle()
    val terminalBellVibrate by model.bellVibrate.collectAsStateWithLifecycle()
    val terminalKeyVibrate by model.keyVibrate.collectAsStateWithLifecycle()
    val terminalGestureMode by model.gestureMode.collectAsStateWithLifecycle()
    val terminalDoubleTapChrome by model.doubleTapChrome.collectAsStateWithLifecycle()
    val shownTerminalTips by model.terminalTips.shown.collectAsStateWithLifecycle()
    val barDark by model.plugins.barDark.collectAsStateWithLifecycle()
    val terminalStatuses by model.terminalPluginStatuses.collectAsStateWithLifecycle()
    val pushedSurfaces by model.pushedSurfaces.collectAsStateWithLifecycle()
    // A selected plugin layout's keys are plain labels; without one a written `extra-keys` decides, else the app's own rows.
    // The environment's termux.properties, read from its files; a new terminal session reads it again.
    val termuxProperties = remember(environment?.id, nav.terminalSessionId) {
        environment?.let { readTermuxProperties(context.filesDir, it.id) } ?: TermuxProperties()
    }
    val officialExtraKeyRows = remember(termuxProperties) { termuxExtraKeyRows(termuxProperties) }
    // What a plugin applied or chose lies over termux.properties: the applied rows, else the chosen layout.
    val appliedKeyLayout by model.plugins.appliedKeyLayout.collectAsStateWithLifecycle()
    val extraKeyRows = (appliedKeyLayout ?: keyLayouts.firstOrNull { it.key == keySelection }?.rows)
        ?.map { row -> row.map { TermuxExtraKey.plain(it) } }
        ?: officialExtraKeyRows
        ?: ExtraKeyRows.map { row -> row.map { TermuxExtraKey.plain(it) } }
    var pluginImportError by remember { mutableStateOf<PluginImportResult?>(null) }
    val sshConnect by model.sshConnectResult.collectAsStateWithLifecycle()
    // The picked or downloaded package waits for the confirm page; the path is saveable so a
    // restored confirm page re-reads the same file. pendingPluginScope is the environment set
    // the user picked for a catalog install, applied once the package lands.
    var pendingPluginImport by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingPluginScope by rememberSaveable { mutableStateOf<List<Long>?>(null) }
    var pluginInspection by remember { mutableStateOf<PluginInspection?>(null) }
    val pluginImportBusy by model.pluginImportBusy.collectAsStateWithLifecycle()
    LaunchedEffect(pendingPluginImport) {
        pluginInspection = null
        val path = pendingPluginImport
        pluginInspection = if (path == null) {
            null
        } else {
            try {
                model.inspectPluginPackage(path)
            } catch (e: IOException) {
                Log.w("PluginImport", "inspecting plugin package failed", e)
                PluginInspection.Rejected(PluginRejectReason.IoError)
            }
        }
    }
    // A verified catalog package hands off to the same confirm page a picked file uses.
    // While that page is open it belongs to the package it shows, so a second Ready
    // download waits for the page to close instead of replacing it under the user's eyes.
    val readyPluginDownload = pluginImportHandoff(
        pluginDownloadStates,
        importPageOpen = nav.page == Page.PluginImport,
    )
    LaunchedEffect(readyPluginDownload?.first) {
        val ready = readyPluginDownload ?: return@LaunchedEffect
        val state = ready.second
        model.pluginDownloads.consume(ready.first)
        pendingPluginScope = state.installScope?.toList()
        model.stagePluginImport()
        pendingPluginImport = state.file.absolutePath
        nav.page = Page.PluginImport
    }
    fun clearPendingPluginImport() {
        pendingPluginImport?.let { path -> File(path).delete() }
        pendingPluginImport = null
        pendingPluginScope = null
        pluginInspection = null
    }
    // One builder for the shown page and the one back would reveal, so the predictive back
    // preview seeks toward exactly the key the navigation then lands on.
    fun keyFor(page: Page?) = ScreenKey(
        page = page,
        environmentId = nav.environmentId.takeIf {
            page == Page.Terminal || page == Page.Details || (page == Page.Files && nav.filesHostId == null)
        },
        itemId = nav.pluginId.takeIf { page == Page.PluginDetail || page == Page.PluginHome }
            ?: nav.filesHostId.takeIf { page == Page.Files }
            ?: nav.sshKeyId.takeIf { page == Page.SshKeyDetail }
            ?: nav.accessTemplateId.takeIf { page == Page.AccessTemplateDetail }
            ?: nav.runtimeProfileId.takeIf { page == Page.RuntimeProfileDetail }
            ?: nav.mcpServiceId.takeIf { page == Page.McpService || page == Page.McpServicePermission }
            ?: nav.licenseId.takeIf { page == Page.LicenseDetail },
        sshHostId = sshHost?.id.takeIf { page == Page.SshTerminal },
        depth = nav.depthOf(page),
    )
    val screenKey = keyFor(nav.page)
    fun closePage() {
        // Leaving the import confirm any way but a finished install drops the pending package.
        if (nav.page == Page.PluginImport) clearPendingPluginImport()
        // Repair context ends with the page however it was left — the exit button or the
        // back gesture — so plugins and the work repair deferred come back together.
        if (nav.page == Page.Repair) model.exitRepairMode()
        // A session whose process exited stays only while its terminal is on screen, where the
        // "Session ended" bar keeps its last output; leaving the page closes it.
        val shownSession = nav.terminalSessionId
        if (nav.page == Page.Terminal && shownSession != null && model.workspace.isEnded(shownSession.toString())) {
            model.workspace.close(shownSession.toString())
            model.backend.closeSession(shownSession)
        }
        if (nav.page == Page.Files) model.files.closePage()
        if (nav.page == Page.SendTo) model.files.endShare()
        if (nav.page != null) pageStates.removeState(screenKey.toString())
        nav.back(environmentExists = environment != null)
    }
    fun openFiles(location: FileLocation, fromDetails: Boolean) {
        nav.filesFromDetails = fromDetails
        nav.filesHostId = (location as? FileLocation.SshHost)?.hostId
        if (location is FileLocation.Environment) nav.environmentId = location.environmentId
        model.files.openPage(location)
        nav.page = Page.Files
    }
    fun confirmPluginImport() {
        val path = pendingPluginImport ?: return
        val installScope = pendingPluginScope?.toSet()
        pendingPluginScope = null
        model.confirmPluginImport(path, installScope)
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
        Destination.Plugins -> R.string.plugins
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

    fun stopSelectingSessions() {
        selectedSessionKeys = null
        showBatchClose = false
    }

    fun toggleSessionSelection(key: String) {
        val current = selectedSessions.orEmpty()
        selectedSessionKeys = if (key in current) current - key else current + key
    }

    /** Sessions in the selection that still run a program or that the AI operates; closing them asks first. */
    fun busySelectedSessions(): Int = selectedSessions.orEmpty().count { key ->
        sessionKeys[key]?.let { it.runningProgram != null || model.workspace.agentActive(it.id.toString()) }
            ?: sshSessionKeys[key]?.let { model.workspace.agentActive(it.id) }
            ?: false
    }

    fun toggleHostSelection(id: String) {
        selecting = true
        selectedHostIds = if (id in selectedHostIds) selectedHostIds - id else selectedHostIds + id
    }

    fun showTerminal(environment: Long, session: Long) = nav.showTerminal(environment, session)

    var openWhenRunning by rememberSaveable { mutableStateOf<Long?>(null) }
    var createdProfileIdForCreation by rememberSaveable { mutableStateOf<String?>(null) }
    fun openProfileEditor(origin: Page?, id: String, runtime: RuntimeKind?) {
        nav.runtimeProfileOrigin = origin
        nav.runtimeProfileId = id
        nav.runtimeProfileRuntime = runtime
        nav.page = Page.RuntimeProfileDetail
    }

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
            EnvironmentStatus.Stopped, EnvironmentStatus.Failed -> {
                openWhenRunning = item.id
                model.start(item.id)
            }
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
        model.clearSshAuth()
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
        model.beginSshAuth(host)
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
        model.beginSshReauth(host, request.sessionId)
    }

    var repairedIds by rememberSaveable { mutableStateOf(emptyList<Long>()) }
    var pluginsDisabled by rememberSaveable { mutableStateOf(false) }
    val shortcutRequest by model.shortcutRequest.collectAsStateWithLifecycle()
    val pluginOpenRequest by model.pluginOpenRequest.collectAsStateWithLifecycle()
    val pluginsRepairing by model.plugins.repairing.collectAsStateWithLifecycle()
    val repairSession by model.repairSession.collectAsStateWithLifecycle()
    val repairSuspectPlugins by model.repairSuspects.collectAsStateWithLifecycle()
    val repairReasonName by model.repairReasonPlugin.collectAsStateWithLifecycle()
    val repairRunEntries by model.repairRuns.collectAsStateWithLifecycle()
    // The repair page stays free of the plugins package: names arrive resolved, outcomes as its own words.
    val locale = LocalConfiguration.current.locales[0]?.toLanguageTag().orEmpty()
    val repairSuspects = repairSuspectPlugins.map {
        RepairSuspect(it.id, it.name.resolve(locale), it.version, it.previousVersion, it.enabled)
    }
    val repairReasonPlugin = repairReasonName?.resolve(locale)
    val repairRuns = repairRunEntries?.map { entry ->
        RepairRun(
            plugin = entry.plugin.resolve(locale),
            outcome = when (entry.record.outcome) {
                PluginRunOutcome.Succeeded -> RepairRunOutcome.Succeeded
                PluginRunOutcome.Failed -> RepairRunOutcome.Failed
                PluginRunOutcome.Cancelled -> RepairRunOutcome.Cancelled
                PluginRunOutcome.Interrupted -> RepairRunOutcome.Interrupted
            },
            startedAt = entry.record.startedAt,
            error = entry.record.error,
        )
    }
    LaunchedEffect(shortcutRequest) {
        val request = shortcutRequest ?: return@LaunchedEffect
        model.shortcutRequest.value = null
        // Each shortcut starts from the top level, the way the launcher icon itself would, with
        // every page argument and dialog the previous state left behind cleared.
        nav.resetToTop()
        stopSelecting()
        stopTarget = null
        stopThen = null
        editTarget = null
        deleteTarget = null
        showAdd = false
        showAddSsh = false
        editSshId = null
        authHostId = null
        reauthSessionId = null
        showBatchDelete = false
        exportRequestedIds = emptyList()
        // Any shortcut but repair leaves repair context too: resetToTop already dropped
        // the repair page without closePage, so the exit runs here explicitly.
        if (request.action != ShortcutAction.Repair) model.exitRepairMode()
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
                if (host != null) connectToSshHost(host.id) else if (!sshHostsUnreadable) showAddSsh = true
            }
            ShortcutAction.Plugins -> nav.destination = Destination.Plugins
            ShortcutAction.Repair -> {
                repairedIds = emptyList()
                pluginsDisabled = false
                // A cold repair launch already built the store dormant; on a warm start
                // this unloads every plugin for the session without touching saved choices.
                // The store is process-wide, so the backend and task scheduler go dormant too.
                model.plugins.enterRepair()
                model.loadRepairSuspects()
                nav.page = Page.Repair
            }
        }
    }

    // A .ztplugin another app opened takes the same confirm page the file picker uses;
    // the document grant only lives as long as the activity, so the copy starts at once.
    // Repair mode comes first: the request stays pending while the store is dormant
    // instead of installing into a session whose plugins are deliberately off.
    LaunchedEffect(pluginOpenRequest, pluginsRepairing) {
        val uri = pluginOpenRequest ?: return@LaunchedEffect
        if (pluginsRepairing) return@LaunchedEffect
        model.pluginOpenRequest.value = null
        model.importPlugin(uri)
    }

    // A pinned shortcut, home row or boot toggle arrives as a pending entry target; the
    // view model resolves it fresh and hands back what still needs the interface. Repair
    // mode holds it like the plugin-open request does — the store is dormant then.
    val pluginEntryPending by PluginEntryRequests.pending.collectAsStateWithLifecycle()
    LaunchedEffect(pluginEntryPending, pluginsRepairing) {
        val target = pluginEntryPending ?: return@LaunchedEffect
        if (pluginsRepairing) return@LaunchedEffect
        PluginEntryRequests.consume()
        model.dispatchPluginEntry(target)
    }

    // The dispatch's presentation: a panel sheet, a session to navigate to, a failure
    // dialog, or the destination a stale target routes to.
    val pluginEntryPresentation by model.pluginEntryPresentation.collectAsStateWithLifecycle()
    var entryStartFailure by rememberSaveable { mutableStateOf<EntryStartFailure?>(null) }
    entryStartFailure?.let { failure ->
        AlertDialog(
            onDismissRequest = { entryStartFailure = null },
            text = {
                Text(
                    stringResource(
                        when (failure) {
                            EntryStartFailure.StartFailed -> R.string.plugin_entry_env_failed
                            EntryStartFailure.Exporting -> R.string.plugin_entry_env_exporting
                            EntryStartFailure.TimedOut -> R.string.plugin_entry_env_timeout
                        },
                    ),
                )
            },
            confirmButton = {
                ActionTextButton(onClick = { entryStartFailure = null }) { Text(stringResource(R.string.close)) }
            },
        )
    }
    LaunchedEffect(pluginEntryPresentation) {
        when (val presentation = pluginEntryPresentation) {
            null -> Unit
            is PluginEntryPresentation.Panel -> {
                model.pluginEntryPresentation.value = null
                val launch = presentation.launch
                pluginHost.open = PluginActionRequest(
                    plugin = launch.plugin,
                    environment = launch.environment,
                    actionId = launch.panel.id,
                    title = launch.panel.title,
                    script = null,
                    run = launch.panel.run,
                    target = PluginUiTarget.Panel(launch.panel),
                )
            }
            is PluginEntryPresentation.Page -> {
                model.pluginEntryPresentation.value = null
                val launch = presentation.launch
                pluginHost.open = PluginActionRequest(
                    plugin = launch.plugin,
                    environment = launch.environment,
                    actionId = launch.page.id,
                    title = launch.page.title,
                    script = null,
                    run = launch.page.run,
                    target = PluginUiTarget.Page(launch.page),
                )
            }
            is PluginEntryPresentation.Session -> {
                model.pluginEntryPresentation.value = null
                showTerminal(presentation.environmentId, presentation.sessionId)
            }
            is PluginEntryPresentation.Failed -> {
                model.pluginEntryPresentation.value = null
                pluginHost.last = if (presentation.plugin != null && presentation.environment != null) {
                    PluginActionRequest(
                        plugin = presentation.plugin,
                        environment = presentation.environment,
                        actionId = presentation.contributionId.orEmpty(),
                        title = LocalizedText(emptyMap()),
                        script = null,
                        run = null,
                        target = null,
                    )
                } else {
                    null
                }
                pluginHost.result = presentation.result
            }
            is PluginEntryPresentation.EnvironmentNotStarted -> {
                model.pluginEntryPresentation.value = null
                entryStartFailure = presentation.reason
            }
            is PluginEntryPresentation.Invalid -> {
                model.pluginEntryPresentation.value = null
                nav.resetToTop()
                nav.destination = when (presentation.reason) {
                    PluginEntryInvalidReason.EnvironmentMissing,
                    PluginEntryInvalidReason.EnvironmentUnsupported -> Destination.Environments
                    else -> Destination.Plugins
                }
            }
        }
    }

    // A pin request the launcher took shows its own dialog and the row then reads "Added";
    // only a refusal or a target that stopped resolving needs saying here.
    val pluginPinResult by model.pluginPinResult.collectAsStateWithLifecycle()
    when (val result = pluginPinResult) {
        null -> Unit
        PluginEntryPinResult.Requested, is PluginEntryPinResult.AlreadyPinned ->
            LaunchedEffect(result) { model.pluginPinResult.value = null }
        PluginEntryPinResult.UnsupportedTarget ->
            error("boot entries are switched on, never offered for pinning")
        PluginEntryPinResult.Unsupported, is PluginEntryPinResult.Invalid -> AlertDialog(
            onDismissRequest = { model.pluginPinResult.value = null },
            text = {
                Text(
                    stringResource(
                        if (result is PluginEntryPinResult.Invalid) {
                            entryInvalidReasonRes(result.reason)
                        } else {
                            R.string.plugin_entry_pin_refused
                        },
                    ),
                )
            },
            confirmButton = {
                ActionTextButton(onClick = { model.pluginPinResult.value = null }) {
                    Text(stringResource(R.string.close))
                }
            },
        )
    }

    // A picked or externally opened .ztplugin arrives as a copied file; the confirm page
    // reads it like a picker result, a failed copy reports like a rejected pick did.
    val pluginPickResult by model.pluginPickResult.collectAsStateWithLifecycle()
    LaunchedEffect(pluginPickResult) {
        when (val result = pluginPickResult) {
            is PluginPickResult.Ready -> {
                model.pluginPickResult.value = null
                model.stagePluginImport()
                pendingPluginImport = result.file.absolutePath
                nav.page = Page.PluginImport
            }
            PluginPickResult.Failed -> {
                model.pluginPickResult.value = null
                pluginImportError = PluginImportResult.Rejected(PluginRejectReason.IoError)
            }
            null -> Unit
        }
    }

    // The install ran on the view model's scope; its outcome still routes the way the
    // confirm callback did — the plugin page on success, back plus the error dialog else.
    // An installed plugin with a settings interface opens on its own page; one without, or one
    // that is only offered, opens on its details, which then carry "installed in" and "enabled".
    fun hasPluginPage(id: String) = realPlugins.find { it.id == id }
        ?.settings(
            snapshot.environments, profiles::profileFor,
            pushedOpens = pushedSettingsOpens(pushedSurfaces, id),
            supportsScripts = model.pluginRuntime::supportsScripts,
        ) != null
    fun pluginPageFor(id: String) = if (hasPluginPage(id)) Page.PluginHome else Page.PluginDetail
    val pluginSettingsRows = rememberPluginSettingsRows(
        rows = realPlugins.settingsRowsFor(snapshot.environments, profiles::profileFor, model.pluginRuntime::supportsScripts) +
            pushedSettingsRows(pushedSurfaces, model.surfaceOrdered(RegionContracts.SettingsEntries.id, realPlugins)),
        environments = snapshot.environments,
        profiles = profiles,
        runtime = model.pluginRuntime,
        revision = pluginHost.revision,
    )
    val pluginImportResult by model.pluginImportResult.collectAsStateWithLifecycle()
    LaunchedEffect(pluginImportResult) {
        val result = pluginImportResult ?: return@LaunchedEffect
        model.pluginImportResult.value = null
        clearPendingPluginImport()
        when (result) {
            is PluginImportResult.Installed -> {
                nav.pluginId = result.pluginId
                nav.pluginFromDetails = false
                nav.page = pluginPageFor(result.pluginId)
            }
            else -> {
                closePage()
                pluginImportError = result
            }
        }
    }

    // Deletes run on the view model's scope; the outcome arrives as state so a rotation
    // mid-delete still performs the follow-up the confirm chose.
    val environmentDeleteResult by model.environmentDeleteResult.collectAsStateWithLifecycle()
    LaunchedEffect(environmentDeleteResult) {
        val result = environmentDeleteResult
        if (result != null) model.environmentDeleteResult.value = null
        when (result) {
            is EnvironmentDeleteResult.Single -> if (result.deleted) closePage()
            is EnvironmentDeleteResult.Batch -> if (result.deleted) stopSelecting()
            null -> Unit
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
    val useSideRail = configuration.orientation == Configuration.ORIENTATION_LANDSCAPE &&
        configuration.screenWidthDp > configuration.screenHeightDp &&
        configuration.screenHeightDp < 600
    // The 2-second activity sampler rewrites the snapshot constantly; publishing keys on the
    // content the shortcuts actually show so an unchanged set is never rewritten to disk.
    val shortcutContent = appShortcutContent(snapshot, ssh.hosts)
    LaunchedEffect(shortcutContent, configuration) {
        publishAppShortcuts(context, shortcutContent)
    }

    LaunchedEffect(nav.page, sshSession) {
        if (nav.page == Page.SshTerminal && sshSession == null) closePage()
    }

    // Closing the last session ends the selection: an empty list has nothing left to select.
    LaunchedEffect(sessionKeys.isEmpty() && sshSessionKeys.isEmpty()) {
        if (sessionKeys.isEmpty() && sshSessionKeys.isEmpty()) stopSelectingSessions()
    }

    BackHandler(
        enabled = nav.page != null || nav.destination != Destination.Environments || selectionVisible ||
            sessionSelectionVisible,
    ) {
        when {
            // Back first ends a selection, and in "Send to" returns from the folder to the choice.
            nav.page == Page.Files && filesSelection != null -> filesController?.clearSelection()
            nav.page == Page.SendTo && sendController != null -> model.files.clearSendTarget()
            nav.page != null -> closePage()
            selectionVisible -> stopSelecting()
            sessionSelectionVisible -> stopSelectingSessions()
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
    LaunchedEffect(nav.page, nav.pluginId, realPlugins, catalogPluginItems, regionPlan, behaviorOverview) {
        if (nav.page == Page.PluginDetail &&
            catalogPluginItems.none { it.id == nav.pluginId } && realPlugins.none { it.id == nav.pluginId }
        ) {
            closePage()
        }
        // An uninstalled plugin has no page of its own: its details stay for reinstalling,
        // and back from them goes where the plugin was opened from.
        if (nav.page == Page.PluginHome && realPlugins.none { it.id == nav.pluginId }) closePage()
        // With fewer than two plugins left in every region there is nothing to order.
        if (nav.page == Page.PluginOrder && regionPlan.orders.isEmpty()) closePage()
        // The page is only reachable while a plugin changes something, and closes when the last one goes.
        if (nav.page == Page.PluginBehaviors && behaviorOverview.isEmpty()) closePage()
        if (nav.page == Page.PluginDetail && nav.pluginDetailFromHome && realPlugins.none { it.id == nav.pluginId }) {
            nav.pluginDetailFromHome = false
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
    AnimatedContent(
        targetState = screenKey,
        modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background),
        transitionSpec = {
            if (targetState.depth >= initialState.depth) pageForward() else pageBackward()
        },
        label = "page",
    ) { key ->
        pageStates.SaveableStateProvider(key.toString()) {
            Box(
                Modifier.fillMaxSize()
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
                Page.RuntimeProfileDetail, Page.TerminalSettings, Page.Community, Page.Appearance, Page.TerminalColors, Page.AccessTemplates, Page.AccessTemplateDetail,
                Page.Mcp, Page.McpService, Page.McpServicePermission, Page.RemoteAccess, Page.RemoteAccessPermission -> settingsTitle(key.page)
                Page.Repair -> stringResource(R.string.repair_mode)
                Page.RepairRuns -> stringResource(R.string.repair_run_records)
                Page.Creation -> stringResource(R.string.create_environment_title)
                Page.Details -> stringResource(R.string.environment_details)
                Page.PluginDetail -> stringResource(R.string.plugin_details)
                Page.PluginHome -> realPlugins.find { it.id == key.itemId }?.manifest?.name?.resolve().orEmpty()
                Page.PluginImport -> stringResource(R.string.plugin_import_title)
                Page.PluginOrder -> stringResource(R.string.plugin_order_title)
                Page.PluginBehaviors -> stringResource(R.string.plugin_behaviors_title)
                Page.ProblemReport -> stringResource(R.string.problem_report)
                Page.Terminal -> environment?.displayName()
                    ?: stringResource(parentTitle)
                Page.SshTerminal -> sshHost?.name ?: stringResource(R.string.ssh_terminal)
                Page.Files -> filesSelection?.let { pluralStringResource(R.plurals.selection_count, it.paths.size, it.paths.size) }
                    ?: stringResource(R.string.files)
                Page.SendTo -> stringResource(R.string.share_send_to)
                null -> stringResource(parentTitle)
            }

            if (key.page == Page.Terminal && environment != null && terminalSession != null) {
                val terminalEnvironment = environment
                val envSessions = snapshot.terminalsOf(terminalEnvironment.id)
                // A restart can publish the session record before its new process is ready.
                LaunchedEffect(envSessions, terminalEnvironment.status) {
                    val profile = profiles.profileFor(terminalEnvironment)
                    envSessions.forEach { session ->
                        model.attachTerminal(session, terminalEnvironment, profile, terminalColors)
                    }
                }
                // Plugin contributions only reach sessions whose environment can really host scripts.
                val scriptCapable = remember(terminalEnvironment.id) {
                    model.pluginRuntime.supportsScripts(terminalEnvironment)
                }
                // Schema 2 contributions first, then what programs pushed, in the regions' order.
                val pluginActions = (if (scriptCapable) {
                    realPlugins.terminalActionsFor(
                        terminalEnvironment,
                        profiles.profileFor(terminalEnvironment),
                    )
                } else {
                    emptyList()
                }) + menuActionsOf(
                    pushedSurfaces, terminalEnvironment, terminalSession.id,
                    model.surfaceOrdered(RegionContracts.TerminalMenu.id, realPlugins),
                )
                val pluginKeys = realPlugins.extraKeysFor(
                    terminalEnvironment,
                    profiles.profileFor(terminalEnvironment),
                    scripts = scriptCapable,
                ) + extraKeysOf(
                    pushedSurfaces, terminalEnvironment,
                    model.surfaceOrdered(RegionContracts.TerminalKeys.id, realPlugins),
                )
                val pluginStatuses = terminalStatuses[terminalSession.id].orEmpty()
                val layoutState = terminalLayoutFor(
                    layoutSelection, terminalLayouts, realPlugins, terminalEnvironment,
                    regionSuspensions, terminalLayoutFailure, pluginsRepairing,
                )
                val interaction = remember(realPlugins, terminalEnvironment, regionSuspensions) {
                    terminalInteractionFor(realPlugins, terminalEnvironment, regionSuspensions, model::surfaceOrdered)
                }
                val sessionMarks by remember(terminalEnvironment.id, terminalSession.id) {
                    model.pluginMarksOfSession(terminalEnvironment.id, terminalSession.id)
                }.collectAsStateWithLifecycle(SessionPluginMarks())
                TerminalPageTheme(
                    barDark, appearance.color,
                    TermuxViewRules.forcedDark(model.workspace.termuxViewOf(terminalSession.id.toString())?.properties),
                ) {
                    TerminalScreen(
                        pluginLayout = layoutState as? TerminalLayoutState.Applied,
                        onLayoutDrawFailed = model::terminalLayoutDrawFailed,
                        pluginPage = { pluginId, page, sessionKey, slot ->
                            realPlugins.find { it.id == pluginId }?.let { plugin ->
                                TerminalLayoutPage(
                                    model, plugin, page, terminalEnvironment,
                                    profiles.profileFor(terminalEnvironment), sessionKey, slot,
                                )
                            }
                        },
                        interaction = interaction,
                        onPluginTerminalAction = { pluginId, action ->
                            action.request(pluginId, realPlugins, pluginActions, terminalEnvironment)
                                ?.let { pluginHost.start(it, model, profiles) }
                        },
                        onOpenMcp = { nav.page = Page.Mcp },
                        aiModel = ai.connection?.model?.takeIf { ai.ready },
                        aiLoadModels = ai.connection?.takeIf { ai.ready }?.let { connection ->
                            suspend { model.aiClient.models(connection.format, connection.address) }
                        },
                        aiSendsContext = ai.sendContext,
                        aiSystem = terminalEnvironment.rootfs?.distribution
                            ?: terminalEnvironment.distribution.name.lowercase(),
                        aiEnabled = ai.ready,
                        aiNext = if (ai.ready) {
                            val context = AgentContext(
                                system = terminalEnvironment.rootfs?.distribution
                                    ?: terminalEnvironment.distribution.name.lowercase(),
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
                        sessionMarks = sessionMarks,
                        pluginNames = pluginNames,
                        onPauseInSession = { model.pausePluginInSession(it, terminalSession.id) },
                        onResumeInSession = { model.resumePluginInSession(it, terminalSession.id) },
                        onOpenPluginCall = { region, invocation -> openedCall = region to invocation },
                        blockedOpen = callMarks.firstOrNull {
                            it.region == RegionContracts.SessionOpen.id && it.sessionId == terminalSession.id && it.kind == CallMarkKind.Blocked
                        }?.let { pluginMarkText(it.kind, it.plugins.map { id -> pluginNames[id]?.resolve() ?: id }, it.reason) },
                        onRetryOpen = { model.retrySessionOpen(terminalSession, terminalEnvironment, profiles.profileFor(terminalEnvironment), terminalColors) },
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
                        termuxProperties = termuxProperties,
                        terminalColors = terminalColors,
                        fontSize = terminalFontSize,
                        bellVibrate = terminalBellVibrate,
                        keyVibrate = terminalKeyVibrate,
                        gestureMode = terminalGestureMode,
                        doubleTapHidesBar = terminalDoubleTapChrome,
                        shownTips = shownTerminalTips,
                        onTipShown = model.terminalTips::markShown,
                        accessibilityControls = terminalA11yControls,
                        onFontSize = model.plugins::setFontSize,
                        pluginActions = pluginActions,
                        onPluginAction = { pluginHost.start(it.request(terminalEnvironment), model, profiles) },
                        pluginActionRunning = { it.request(terminalEnvironment).key == pluginHost.running },
                        pluginKeys = pluginKeys,
                        onPluginKey = { key -> key.request(terminalEnvironment)?.let { pluginHost.start(it, model, profiles) } },
                        pluginKeyRunning = { key -> key.request(terminalEnvironment)?.key == pluginHost.running },
                        pluginStatuses = pluginStatuses,
                        pluginStatusOpens = { it.request(realPlugins, pluginActions, terminalEnvironment) != null },
                        onPluginStatus = { status ->
                            status.request(realPlugins, pluginActions, terminalEnvironment)?.let { pluginHost.start(it, model, profiles) }
                        },
                        onBack = ::closePage,
                        onSelect = { key ->
                            model.backend.touchSession(key.toLong())
                            nav.terminalSessionId = key.toLong()
                        },
                        onNew = {
                            model.backend.newSession(terminalEnvironment.id, fromSession = nav.terminalSessionId)
                                ?.let { nav.terminalSessionId = it }
                        },
                        sessionRunningProgram = { key ->
                            key.toLongOrNull()?.let { model.backend.sessionRunningProgram(it) }
                        },
                        onClose = { key ->
                            model.workspace.close(key)
                            val remaining = snapshot.terminalsOf(terminalEnvironment.id).filterNot { it.id == key.toLong() }
                            model.backend.closeSession(key.toLong())
                            if (key.toLong() == nav.terminalSessionId) {
                                val next = remaining.firstOrNull()
                                if (next == null) closePage() else nav.terminalSessionId = next.id
                            }
                        },
                        openAiOnStart = nav.terminalOpenAi,
                        onAiOpened = { nav.terminalOpenAi = false },
                    )
                }
            } else if (key.page == Page.SshTerminal && sshSession != null && sshHost != null) {
                val hostSessions = ssh.sessions.filter { it.hostId == sshHost.id }
                // A real session's transport is the session host's wrapper, which survives
                // reconnects.
                LaunchedEffect(hostSessions) {
                    hostSessions.forEach { session ->
                        model.attachSshTerminal(session.id)
                    }
                }
                TerminalPageTheme(barDark, appearance.color) {
                    TerminalScreen(
                        onOpenMcp = { nav.page = Page.Mcp },
                        extraKeyRows = extraKeyRows,
                        termuxProperties = termuxProperties,
                        terminalColors = terminalColors,
                        fontSize = terminalFontSize,
                        bellVibrate = terminalBellVibrate,
                        keyVibrate = terminalKeyVibrate,
                        gestureMode = terminalGestureMode,
                        doubleTapHidesBar = terminalDoubleTapChrome,
                        shownTips = shownTerminalTips,
                        onTipShown = model.terminalTips::markShown,
                        accessibilityControls = terminalA11yControls,
                        onFontSize = model.plugins::setFontSize,
                        aiModel = ai.connection?.model?.takeIf { ai.ready },
                        aiLoadModels = ai.connection?.takeIf { ai.ready }?.let { connection ->
                            suspend { model.aiClient.models(connection.format, connection.address) }
                        },
                        aiSendsContext = ai.sendContext,
                        aiSystem = sshHost.system?.id,
                        aiEnabled = ai.ready,
                        aiNext = if (ai.ready) {
                            val context = AgentContext(
                                system = sshHost.system?.id,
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
                    onCreate = { distribution, name, runtime, declared, profileId, rootfs, pluginRuntime ->
                        model.backend.createEnvironment(
                            RegionCallOrigin.Person,
                            EnvironmentCreateRequest(distribution, name, runtime, declared, profileId, rootfs, pluginRuntime),
                        )
                    },
                    checks = runtimeChecks,
                    onRequestRoot = model::requestRoot,
                    profiles = profiles,
                    profileUsage = profileUsage(snapshot.environments),
                    profileActions = profileActions,
                    createdProfileId = createdProfileIdForCreation,
                    onConsumedCreatedProfile = { createdProfileIdForCreation = null },
                    onEditProfile = { id, rt -> openProfileEditor(Page.Creation, id, rt) },
                    catalog = catalogItems,
                    catalogState = catalogState,
                    catalogConfigured = model.catalogRepository.configured,
                    onRefreshCatalog = model.catalogRepository::refresh,
                    installStates = model.rootfsInstalls.states,
                    pluginRuntimes = pluginRuntimeOptions,
                    onSendReport = if (reportConfigured) { draft -> openReport(draft) } else null,
                    onAddTermux = ::addTermux,
                    probeBackup = model::probeBackup,
                    onImportTermux = model::importTermuxBackup,
                    onInstallBootstrap = model::installTermuxBootstrap,
                    onResumeInstall = model.backend::install,
                    onCancelInstall = model::cancelInstall,
                    onStart = { id ->
                        // Starting ends this creation: the next "Add environment" opens a fresh
                        // flow instead of restoring the finished one.
                        pageStates.removeState(screenKey.toString())
                        nav.environmentId = id
                        nav.page = Page.Details
                        openWhenRunning = id
                        model.start(id)
                    },
                )
            } else {
                val barState = when {
                    selectionVisible -> BottomBar.EnvironmentSelection
                    sessionSelectionVisible -> BottomBar.SessionSelection
                    else -> BottomBar.Tabs
                }
                val closeSelectedSessions = {
                    if (busySelectedSessions() > 0) showBatchClose = true else {
                        val keys = selectedSessions.orEmpty()
                        stopSelectingSessions()
                        keys.forEach { key ->
                            sessionKeys[key]?.let(::closeLocalSession)
                            sshSessionKeys[key]?.let { closeSshSession(it.id) }
                        }
                    }
                }
                val startSelectedEnvironments = {
                    val ids = batchStartable.map { it.id }
                    stopSelecting()
                    ids.forEach { model.start(it) }
                }
                val exportSelectedEnvironments = {
                    if (exportRequestedIds.isEmpty()) {
                        exportRequestedIds = selected.map { it.id }
                        exportFolder.launch(null)
                    }
                }
                val cloneSelectedEnvironments = {
                    val sources = selected.toList()
                    stopSelecting()
                    model.cloneEnvironments(sources)
                }
                val showSideRail = useSideRail && key.page == null
                val layoutDirection = LocalLayoutDirection.current
                Scaffold(
                contentWindowInsets = WindowInsets.appSystemBars,
                topBar = {
                    AppTopBar(
                        title = if (selectionVisible) {
                            pluralStringResource(R.plurals.selection_count, selectedCount, selectedCount)
                        } else if (sessionSelectionVisible) {
                            val count = selectedSessions.orEmpty().size
                            pluralStringResource(R.plurals.selection_count, count, count)
                        } else title,
                        brandMark = !selectionVisible && key.page == null && nav.destination == Destination.Environments,
                        navigationIcon = {
                            if (sessionSelectionVisible) {
                                ActionIconButton(onClick = ::stopSelectingSessions) {
                                    AppIcon(R.drawable.ic_back, description = stringResource(R.string.exit_selection))
                                }
                            } else if (selectionVisible) {
                                ActionIconButton(onClick = ::stopSelecting) {
                                    AppIcon(R.drawable.ic_back, description = stringResource(R.string.exit_selection))
                                }
                            } else if (key.page == Page.Files && filesSelection != null) {
                                ActionIconButton(onClick = { filesController?.clearSelection() }) {
                                    AppIcon(R.drawable.ic_back, description = stringResource(R.string.exit_selection))
                                }
                            } else if (key.page != null) {
                                ActionIconButton(onClick = ::closePage) {
                                    AppIcon(R.drawable.ic_back, description = stringResource(R.string.back))
                                }
                            }
                        },
                        actions = {
                            if (sessionSelectionVisible) {
                                val all = sessionKeys.keys + sshSessionKeys.keys
                                val allSelected = selectedSessions.orEmpty().size == all.size
                                ActionTextButton(onClick = {
                                    selectedSessionKeys = if (allSelected) emptyList() else all.toList()
                                }) {
                                    Text(stringResource(if (allSelected) R.string.clear_selection else R.string.select_all))
                                }
                            } else if (selectionVisible) {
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
                            } else if (key.page == Page.Files && filesSelection != null) {
                                val content = filesSelectionPane?.content as? PaneContent.Listed
                                val listed = content?.entries.orEmpty().filterNot { it.mountPoint || it.path in content?.fixed.orEmpty() }
                                val allSelected = listed.isNotEmpty() && filesSelection.paths.size == listed.size
                                ActionTextButton(onClick = { filesController?.selectAll(filesSelection.side) }) {
                                    Text(stringResource(if (allSelected) R.string.clear_selection else R.string.select_all))
                                }
                            } else if (key.page == Page.PluginHome) {
                                ActionIconButton(onClick = {
                                    nav.pluginDetailFromHome = true
                                    nav.page = Page.PluginDetail
                                }) {
                                    AppIcon(R.drawable.ic_info, description = stringResource(R.string.plugin_details))
                                }
                            } else if (key.page == Page.AccessTemplates) {
                                AddButton { showNewTemplate = true }
                            } else if (key.page == Page.Mcp) {
                                AddButton { showNewMcpService = true }
                            } else if (key.page == Page.SshKeys) {
                                if (!sshKeysUnreadable) SshKeyAddButton(keyActions, onCreated = {})
                            } else if (key.page == null) {
                                if (nav.destination == Destination.Environments &&
                                    (snapshot.environments.isNotEmpty() || ssh.hosts.isNotEmpty())
                                ) {
                                    AddButton { if (sshHostsUnreadable) nav.page = Page.Creation else showAdd = true }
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
                    if (!useSideRail) {
                        AnimatedContent(
                            targetState = barState,
                            transitionSpec = { fadeIn(tween(SHORT_UI_TRANSITION_MS)) togetherWith fadeOut(tween(SHORT_UI_TRANSITION_MS)) },
                            label = "bottom bar",
                        ) { bar ->
                            if (bar == BottomBar.SessionSelection) {
                                SessionBatchBar(
                                    canClose = selectedSessions.orEmpty().isNotEmpty(),
                                    onClose = closeSelectedSessions,
                                )
                            } else if (bar == BottomBar.EnvironmentSelection) {
                                EnvironmentBatchBar(
                                    canStart = canBatchStart,
                                    canStop = canBatchStop,
                                    canExport = canBatchExport &&
                                        !batchExportRunning && exportRequestedIds.isEmpty(),
                                    // Clone packs the same way export does, so it is offered where export is.
                                    canClone = canBatchExport &&
                                        !batchExportRunning && !batchCloneRunning,
                                    canDelete = canBatchDelete && !batchExportRunning && !batchCloneRunning,
                                    onStart = startSelectedEnvironments,
                                    onStop = { showBatchStop = true },
                                    onExport = exportSelectedEnvironments,
                                    onClone = cloneSelectedEnvironments,
                                    onDelete = { showBatchDelete = true },
                                )
                            } else if (key.page == null) {
                                EnvironmentNavigation(selected = nav.destination, onSelect = { nav.destination = it })
                            }
                        }
                    }
                },
            ) { padding ->
                val contentInsets = if (showSideRail) {
                    PaddingValues(
                        top = padding.calculateTopPadding(),
                        bottom = padding.calculateBottomPadding(),
                        end = padding.calculateEndPadding(layoutDirection),
                    )
                } else {
                    padding
                }
                val modifier = Modifier.fillMaxSize().padding(contentInsets).consumeWindowInsets(contentInsets)
                Row(Modifier.fillMaxSize()) {
                    if (showSideRail) {
                        NavigationRailSlot(topPadding = padding.calculateTopPadding()) {
                            AnimatedContent(
                                targetState = barState,
                                transitionSpec = { fadeIn(tween(SHORT_UI_TRANSITION_MS)) togetherWith fadeOut(tween(SHORT_UI_TRANSITION_MS)) },
                                label = "navigation rail",
                            ) { bar ->
                                when (bar) {
                                    BottomBar.SessionSelection -> SessionBatchRail(
                                        canClose = selectedSessions.orEmpty().isNotEmpty(),
                                        onClose = closeSelectedSessions,
                                    )
                                    BottomBar.EnvironmentSelection -> EnvironmentBatchRail(
                                        canStart = canBatchStart,
                                        canStop = canBatchStop,
                                        canExport = canBatchExport &&
                                            !batchExportRunning && exportRequestedIds.isEmpty(),
                                        canClone = canBatchExport &&
                                            !batchExportRunning && !batchCloneRunning,
                                        canDelete = canBatchDelete && !batchExportRunning && !batchCloneRunning,
                                        onStart = startSelectedEnvironments,
                                        onStop = { showBatchStop = true },
                                        onExport = exportSelectedEnvironments,
                                        onClone = cloneSelectedEnvironments,
                                        onDelete = { showBatchDelete = true },
                                    )
                                    BottomBar.Tabs -> EnvironmentNavigationRail(
                                        selected = nav.destination,
                                        onSelect = { nav.destination = it },
                                    )
                                }
                            }
                        }
                    }
                    Box(if (showSideRail) Modifier.weight(1f).fillMaxHeight() else Modifier.fillMaxSize()) {
                when (key.page) {
                    Page.Creation -> Unit
                    Page.Settings, Page.Debug, Page.HomeDisplay, Page.StartPage, Page.Language, Page.Permissions,
                    Page.Sync, Page.SshKeys, Page.SshKeyDetail, Page.About, Page.Licenses, Page.LicenseDetail, Page.Ai,
                    Page.RuntimeProfiles, Page.RuntimeProfileDetail, Page.TerminalSettings, Page.Community, Page.Appearance, Page.TerminalColors, Page.AccessTemplates, Page.AccessTemplateDetail,
                    Page.Mcp, Page.McpService, Page.McpServicePermission, Page.RemoteAccess, Page.RemoteAccessPermission -> SettingsRoute(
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
                        profiles = profiles,
                        profileUsage = profileUsage(snapshot.environments),
                        sshKeys = sshKeys,
                        ai = ai,
                        licenses = licenseCatalog,
                        sshHosts = ssh.hosts,
                        keyActions = keyActions,
                        permissionStates = permissionStates,
                        onGrantPermission = requestPermission,
                        pluginRows = pluginSettingsRows,
                        onPluginRow = { row ->
                            when {
                                row is PluginSettingsRow.OwnPage -> {
                                    nav.pluginId = row.plugin.id
                                    nav.pluginFromDetails = false
                                    nav.page = Page.PluginHome
                                }
                                row is PluginSettingsRow.Toggle && row.action is SettingsRowAction.Program ->
                                    (row.action as SettingsRowAction.Program).let { program ->
                                        val pushed = program.pushed ?: PushedItem(RegionContracts.SettingsEntries.id, null)
                                        program.environmentId?.let { model.activateSurface(row.plugin, it, pushed, row.id, row.checked != true) }
                                    }
                                else -> row.request(snapshot.environments)?.let { pluginHost.start(it, model, profiles) }
                            }
                        },
                        onClose = ::closePage,
                        onProfileSaved = { saved, isNew ->
                            if (isNew) {
                                when (nav.runtimeProfileOrigin) {
                                    Page.Creation -> createdProfileIdForCreation = saved.id
                                    Page.Details -> nav.environmentId?.let { model.backend.setProfile(it, saved.id) }
                                    else -> Unit
                                }
                            }
                        },
                        modifier = modifier,
                    )
                    Page.RepairRuns -> RepairRunsPage(runs = repairRuns, modifier = modifier)
                    Page.Repair -> RepairPage(
                        environments = snapshot.environments,
                        repaired = repairedIds.toSet(),
                        pluginsDisabled = pluginsDisabled,
                        session = repairSession,
                        reasonPlugin = repairReasonPlugin,
                        suspects = repairSuspects,
                        onDisableSuspect = model::disableRepairSuspect,
                        onRollbackSuspect = model::rollbackRepairSuspect,
                        onUninstallSuspect = model::uninstallRepairSuspect,
                        onResetTerminal = model::resetTerminalSettings,
                        onOpenRuns = {
                            model.loadRepairRuns()
                            nav.open(Page.RepairRuns)
                        },
                        onReport = if (reportConfigured) {
                            { model.prepareRepairReport(::openReport) }
                        } else null,
                        onRepair = {
                            model.backend.repair(it)
                            repairedIds = repairedIds + it
                        },
                        onDisablePlugins = {
                            model.plugins.disableAll()
                            pluginsDisabled = true
                        },
                        onExit = {
                            model.exitRepairMode()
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
                            infoRows = rememberPluginInfoRows(
                                environment, realPlugins, model.pluginRuntime, profiles, pluginHost.revision,
                            ) + environmentRowsOf(
                                pushedSurfaces, environment,
                                model.surfaceOrdered(RegionContracts.EnvironmentDetails.id, realPlugins),
                            ),
                            // Only an environment that can host scripts offers actions that run there.
                            pluginActions = (
                                if (model.pluginRuntime.supportsScripts(environment)) {
                                    realPlugins.environmentActionsFor(environment, profiles.profileFor(environment))
                                } else {
                                    emptyList()
                                }
                                ) + environmentActionsOf(
                                pushedSurfaces, environment,
                                model.surfaceOrdered(RegionContracts.EnvironmentDetails.id, realPlugins),
                            ),
                            onPluginAction = { pluginHost.start(it.request(environment), model, profiles) },
                            pluginActionRunning = { it.request(environment).key == pluginHost.running },
                            // A stopped start shows as the start's own failure; the rest is labeled here.
                            pluginMarks = callMarks.filter {
                                it.environmentId == environment.id && it.sessionId == null && it.kind != CallMarkKind.Blocked
                            },
                            pluginNames = pluginNames,
                            onOpenPluginMark = { openedCall = it.region to it.invocation },
                            onPrimary = { primaryAction(environment) },
                            onNewSession = { model.backend.newSession(environment.id)?.let { showTerminal(environment.id, it) } },
                            onOpenSession = ::resume,
                            onCloseSession = ::closeLocalSession,
                            sessionAiActive = model.workspace::agentActive,
                            onOpenPlugin = {
                                nav.pluginId = it
                                nav.pluginFromDetails = true
                                nav.page = pluginPageFor(it)
                            },
                            onStop = { then -> stopThen = then; stopTarget = environment.id },
                            onEdit = { editTarget = environment.id },
                            onChangeRuntime = { runtimeTarget = environment.id },
                            onDelete = { deleteTarget = environment.id },
                            deleting = environment.id in deletingIds,
                            profiles = profiles,
                            profileUsage = profileUsage(snapshot.environments),
                            profileActions = profileActions,
                            onProfile = { model.backend.setProfile(environment.id, it) },
                            onEditProfile = { id, rt -> openProfileEditor(Page.Details, id, rt) },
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
                            onOpenFiles = if (model.files.hasFiles(environment)) {
                                { openFiles(FileLocation.Environment(environment.id), fromDetails = true) }
                            } else {
                                null
                            },
                            modifier = modifier,
                        )
                    }
                    Page.Terminal, Page.SshTerminal -> Unit
                    Page.Files -> latestNonNull(filesController)?.let { controller ->
                        FilesRoute(
                            controller = controller,
                            environments = snapshot.environments,
                            hosts = ssh.hosts,
                            onGrantStorage = { requestPermission(AppPermission.Storage) },
                            modifier = modifier,
                        )
                    }
                    Page.SendTo -> latestNonNull(shareRequest)?.let { files ->
                        SendToRoute(
                            files = files,
                            controller = sendController,
                            environments = snapshot.environments.filter(model.files::hasFiles),
                            hosts = ssh.hosts,
                            onPick = model.files::pickSendTarget,
                            onSend = { model.files.send(files) },
                            onGrantStorage = { requestPermission(AppPermission.Storage) },
                            onDone = ::closePage,
                            modifier = modifier,
                        )
                    }
                    // The last package and inspection stay on screen through the exit transition:
                    // a finished install clears them as it navigates away.
                    Page.PluginOrder -> PluginOrderPage(
                        plan = regionPlan,
                        names = pluginNames,
                        onOrder = model::setPluginRegionOrder,
                        modifier = modifier,
                    )
                    Page.PluginBehaviors -> PluginBehaviorOverviewPage(
                        groups = behaviorOverview,
                        names = pluginNames,
                        onPause = model::pausePluginRegion,
                        onResume = model::resumePluginRegion,
                        modifier = modifier,
                    )
                    Page.PluginImport -> latestNonNull(pendingPluginImport)?.let {
                        val inspected = latestNonNull(pluginInspection)
                        val importContests = remember(inspected, regionPlan) {
                            (inspected as? PluginInspection.Ready)?.let { model.pluginReplacerContests(it.manifest) }.orEmpty()
                        }
                        PluginImportConfirm(
                            inspection = inspected,
                            contests = importContests,
                            onChooseReplacer = model::choosePluginReplacer,
                            busy = pluginImportBusy,
                            pluginNames = pluginNames,
                            installedVersions = realPlugins.associate { it.id to it.manifest.version },
                            dependencyProgress = pluginDepsProgress,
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
                    Page.PluginHome -> pluginEntries.find { it.id == key.itemId }?.let { entry ->
                        val plugin = realPlugins.find { it.id == entry.id } ?: return@let
                        val install = installedPlugins[entry.id] ?: return@let
                        val settings = remember(plugin, snapshot.environments, profiles) {
                            plugin.settings(
                                snapshot.environments, profiles::profileFor,
                                pushedOpens = pushedSettingsOpens(pushedSurfaces, plugin.id),
                                supportsScripts = model.pluginRuntime::supportsScripts,
                            )
                        }
                        val pendingChanges = remember(entry.id) { PluginPendingChanges() }
                        // Closing the interface's first entry reopens it: the page has nothing else to show.
                        var opened by remember(entry.id) { mutableStateOf(0) }
                        PluginHome(
                            entry = entry,
                            install = install,
                            environments = snapshot.environments,
                            onEnabled = { model.plugins.setEnabled(entry.id, it) },
                            onScope = { model.plugins.setScope(entry.id, it) },
                            disableAffects = remember(realPlugins, entry.id) {
                                model.plugins.affectedByDisable(entry.id).map { it.pluginId }
                            }.map { pluginNames[it]?.resolve() ?: it },
                            replacers = plugin.takeIf { !it.enabled }?.let { disabled ->
                                ReplacerEnable(model.pluginReplacerContests(disabled.manifest), pluginNames, model::choosePluginReplacer)
                            },
                            settings = settings?.let { found ->
                                { slot ->
                                    val profile = profiles.profileFor(found.environment)
                                    key(found, opened) {
                                        PluginPageSheet(
                                            pluginId = plugin.id,
                                            start = found.target,
                                            resolve = plugin.manifest::uiTarget,
                                            open = { target, onEvent ->
                                                model.openPluginTarget(plugin, target, found.environment, profile, onEvent)
                                            },
                                            send = { target, component, values, row, onEvent ->
                                                model.sendPluginTarget(plugin, target, found.environment, profile, component, values, row, onEvent)
                                            },
                                            onApply = { pendingChanges.apply = it },
                                            onEnvironment = { change ->
                                                pendingChanges.requestEnvironment(
                                                    model, plugin, found.environment, change,
                                                )
                                            },
                                            onDismiss = { opened++ },
                                            embedded = true,
                                            modifier = slot,
                                        )
                                    }
                                }
                            },
                            modifier = modifier,
                        )
                        PluginPendingChangesDialogs(pendingChanges, plugin.manifest.name.resolve(), model)
                    }
                    Page.PluginDetail -> pluginEntries.find { it.id == key.itemId }?.let { entry ->
                        val secretsRevision by model.pluginSecretsRevision.collectAsStateWithLifecycle()
                        val secretRows = remember(entry.installed, secretsRevision) {
                            entry.installed?.let(model::pluginSecretRows).orEmpty()
                        }
                        val traceRevision by model.pluginTraceRevision.collectAsStateWithLifecycle()
                        val callHistory by produceState(emptyList<PluginHookTrace>(), entry.id, traceRevision) {
                            value = model.pluginCallHistory(entry.id)
                        }
                        val programStates by model.programStates.collectAsStateWithLifecycle()
                        val programEnvironmentNames = snapshot.environments.associate { it.id to it.displayName() }
                        val programRows = remember(realPlugins, snapshot.environments, programStates, entry.id, programEnvironmentNames) {
                            realPlugins.firstOrNull { it.id == entry.id && it.manifest.contributions.program != null }
                                ?.let { plugin ->
                                    snapshot.environments.filter(plugin::appliesTo).map { environment ->
                                        PluginProgramRow(
                                            environment.id,
                                            programEnvironmentNames.getValue(environment.id),
                                            programStates[ProgramKey(plugin.id, environment.id)] ?: ProgramState.Stopped,
                                        )
                                    }
                                }.orEmpty()
                        }
                        PluginDetail(
                            entry = entry,
                            install = installedPlugins[entry.id],
                            download = pluginDownloadStates[entry.id]
                                ?.takeIf { it !is PluginDownloadState.Ready },
                            environments = snapshot.environments,
                            onInstall = { envs -> model.installPlugin(entry, envs) },
                            onCancelDownload = { model.pluginDownloads.cancel(entry.id) },
                            onUninstall = { model.plugins.uninstall(entry.id) },
                            onRollback = { model.rollbackPlugin(entry.id) },
                            tasks = pluginTaskStates[entry.id].orEmpty(),
                            onTaskStop = { taskId, stopped ->
                                model.setPluginTaskStopped(entry.id, taskId, stopped)
                            },
                            notificationsOff = permissionStates[AppPermission.Notifications] != true &&
                                entry.id in blockedNotifiers,
                            onAllowNotifications = { requestPermission(AppPermission.Notifications) },
                            secrets = secretRows,
                            onSaveSecret = { name, value -> model.savePluginSecret(entry.id, name, value) },
                            onClearSecret = { name -> model.clearPluginSecret(entry.id, name) },
                            entries = pluginEntryRows(
                                pluginId = entry.id,
                                offers = pluginEntryOffers,
                                homeEntries = pluginHomeEntries,
                                pinnedKeys = pluginPinnedKeys,
                                plugins = realPlugins,
                                environments = snapshot.environments,
                            ),
                            bootEntries = pluginBootRows(entry.id, pluginBootOffers, pluginBootEnabled),
                            canPin = model.canPinPluginShortcuts,
                            onPin = { key ->
                                pluginEntryOffers.firstOrNull { it.target.key == key }?.let(model::pinPluginEntry)
                            },
                            onShowOnHome = model::setPluginEntryOnHome,
                            onBoot = model::setPluginBootEnabled,
                            pluginNames = pluginNames,
                            uninstallAffects = remember(realPlugins, entry.id) {
                                model.plugins.affectedByUninstall(entry.id).map { it.pluginId }
                            }.map { pluginNames[it]?.resolve() ?: it },
                            traces = callHistory,
                            onRestoreDefaultTerminal = realPlugins.firstOrNull { it.id == entry.id }
                                ?.let { terminalChangesOf(it, layoutSelection, keySelection, regionSuspensions) }
                                ?.takeIf { it.any }
                                ?.let { changes -> { model.restoreDefaultTerminal(entry.id, changes) } },
                            programs = programRows,
                            onProgramRestart = { environmentId -> model.restartProgram(entry.id, environmentId) },
                            regions = PluginRegionDetail(
                                contests = regionPlan.contestsOf(entry.id),
                                supersededBy = regionPlan.supersededBy(entry.id),
                                suspensions = regionSuspensions.filter { it.pluginId == entry.id },
                                onChooseReplacer = model::choosePluginReplacer,
                                onResume = { region -> model.resumePluginRegion(entry.id, region) },
                            ),
                            controls = if (!nav.pluginDetailFromHome && realPlugins.any { it.id == entry.id }) {
                                PluginControls(
                                    onEnabled = { model.plugins.setEnabled(entry.id, it) },
                                    onScope = { model.plugins.setScope(entry.id, it) },
                                    disableAffects = remember(realPlugins, entry.id) {
                                        model.plugins.affectedByDisable(entry.id).map { it.pluginId }
                                    }.map { pluginNames[it]?.resolve() ?: it },
                                    replacers = entry.installed?.takeIf { !it.enabled }?.let { disabled ->
                                        ReplacerEnable(model.pluginReplacerContests(disabled.manifest), pluginNames, model::choosePluginReplacer)
                                    },
                                )
                            } else {
                                null
                            },
                            modifier = modifier,
                        )
                    }
                    null -> AnimatedContent(
                        targetState = nav.destination,
                        transitionSpec = { fadeThrough() },
                        label = "destination",
                    ) { shown ->
                        pageStates.SaveableStateProvider(shown.name) {
                            Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) { when (shown) {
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
                            sshHostsUnreadable = sshHostsUnreadable,
                            onReportSshHosts = if (reportConfigured) {
                                { openReport(sshHostsReportDraft()) }
                            } else {
                                null
                            },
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
                            cloningIds = cloneJobs.values
                                .mapNotNullTo(HashSet()) { (it as? CloneJob.Running)?.environmentId },
                            pluginEntries = homeEntryRows(pluginHomeEntries, realPlugins, snapshot.environments),
                            onPluginEntry = { key ->
                                PluginEntryTarget.parse(key)?.let(model::dispatchPluginEntry)
                            },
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
                            aiChat = model.workspace::chatState,
                            onOpenAi = { session ->
                                nav.terminalOpenAi = true
                                resume(session)
                            },
                            onEnvironmentTab = { nav.destination = Destination.Environments },
                            selectedKeys = if (sessionSelectionVisible) selectedSessions.orEmpty().toSet() else null,
                            onToggle = ::toggleSessionSelection,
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
                                nav.page = pluginPageFor(it)
                            },
                            onImportFile = model::importPlugin,
                            onRefreshCatalog = model.catalogRepository::refresh,
                            card = marketCard,
                            onOpenOrder = if (regionPlan.orders.isNotEmpty()) ({ nav.page = Page.PluginOrder }) else null,
                            onOpenBehaviors = if (behaviorOverview.isNotEmpty()) ({ nav.page = Page.PluginBehaviors }) else null,
                            modifier = modifier,
                        )
                    } } }
                        }
                    }
                }
                }
            }
            }
        }
        }
    }

    pluginImportError?.let { PluginImportErrorDialog(it, onDismiss = { pluginImportError = null }) }
    // A command an MCP client is waiting to run: asked over whatever page is open, oldest first.
    val mcpConfirmations by AppMcpBackend.pendingConfirmations.collectAsStateWithLifecycle()
    mcpConfirmations.firstOrNull()?.let { request ->
        val environmentName = snapshot.environments.find { it.id == request.environmentId }?.displayName()
        val session = snapshot.terminals.find { it.id.toString() == request.sessionKey }
        McpConfirmationDialog(
            serviceName = request.serviceName,
            target = environmentName?.let { name ->
                facts(name, session?.let { stringResource(R.string.session_number, it.number) })
            },
            command = request.command,
            onAnswer = request.answer,
        )
    }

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
        SshHostDialog(
            host = editingHost,
            hosts = ssh.hosts,
            keys = sshKeys,
            keyActions = keyActions,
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
            onOpenFiles = editingHost?.let { host ->
                {
                    editSshId = null
                    openFiles(FileLocation.SshHost(host.id), fromDetails = false)
                }
            },
        )
    }
    // The Files page's own sign-in: the same dialog as a terminal's, ending in an SFTP pane.
    val filesFlow = filesAuthFlow
    val filesHost = filesAuthHost
    if (filesFlow != null && filesHost != null) {
        SshAuthenticationDialog(
            host = filesHost,
            key = sshKeys.find { it.id == filesHost.authentication.keyId },
            flow = filesFlow,
            onComplete = model.files::authCompleted,
            onChangeMethod = {
                model.files.authEnded()
                editSshId = filesHost.id
            },
            onClose = model.files::authEnded,
        )
    }
    // A grant given in system settings shows the phone's files as soon as the app is back.
    LaunchedEffect(storageGranted) { model.files.storageChanged() }
    // Files shared from another app open "Send to" from the top, like a launcher shortcut.
    LaunchedEffect(shareRequest) {
        if (shareRequest != null && nav.page != Page.SendTo) {
            nav.resetToTop()
            nav.page = Page.SendTo
        }
    }
    // A restored Files page (process death, rotation) reopens its trees from the saved navigation.
    LaunchedEffect(nav.page, filesController) {
        if (nav.page == Page.Files && filesController == null) {
            val location = nav.filesHostId?.let(FileLocation::SshHost)
                ?: nav.environmentId?.let(FileLocation::Environment)
            if (location == null) closePage() else model.files.openPage(location)
        }
        if (nav.page == Page.SendTo && shareRequest == null) closePage()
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
    if (showNewTemplate) {
        val templates by model.accessTemplates.templates.collectAsStateWithLifecycle()
        NewAccessTemplateDialog(
            templates = templates,
            onCreate = { name, from ->
                showNewTemplate = false
                // The new template opens at once: starting one is the first step of editing it.
                model.accessTemplates.duplicate(from, name)?.let {
                    nav.accessTemplateId = it.id
                    nav.page = Page.AccessTemplateDetail
                }
            },
            onDismiss = { showNewTemplate = false },
        )
    }
    openedCall?.let { (region, invocation) ->
        PluginCallSheet(
            region = region,
            invocation = invocation,
            load = model::pluginCall,
            names = pluginNames,
            onDismiss = { openedCall = null },
        )
    }
    if (showNewMcpService) {
        val templates by model.accessTemplates.templates.collectAsStateWithLifecycle()
        NewMcpServiceDialog(
            templates = templates,
            defaultTemplateId = BuiltInAccessTemplate.Everyday.id,
            onCreate = { name, templateId ->
                showNewMcpService = false
                // The service opens at once: its token and permission are the next things to set.
                val service = model.mcpServices.addService(name, ServicePermission.TemplateRef(templateId))
                nav.mcpServiceId = service.id
                nav.page = Page.McpService
            },
            onDismiss = { showNewMcpService = false },
        )
    }
    PluginActionHost(
        state = pluginHost,
        model = model,
        profiles = profiles,
        onReport = if (reportConfigured) { failure, request ->
            openReport(pluginFailureReport(failure, request.plugin, request.actionId, request.environment))
        } else {
            null
        },
        notificationsAllowed = permissionStates[AppPermission.Notifications] == true,
        onAllowNotifications = { requestPermission(AppPermission.Notifications) },
    )
    if (stopEnvironment != null) {
        StopEnvironmentDialog(
            environment = stopEnvironment,
            sessionCount = snapshot.terminalsOf(stopEnvironment.id).size,
            onDismiss = { stopTarget = null; stopThen = null },
            onConfirm = {
                if (openWhenRunning == stopEnvironment.id) openWhenRunning = null
                model.backend.stop(stopEnvironment.id)
                stopTarget = null
                stopThen?.invoke()
                stopThen = null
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
                deleteTarget = null
                model.deleteEnvironment(id)
            },
        )
    }
    if (showBatchClose && sessionSelectionVisible) {
        val keys = selectedSessions.orEmpty()
        CloseSessionsDialog(
            count = keys.size,
            busy = busySelectedSessions(),
            onDismiss = { showBatchClose = false },
            onConfirm = {
                stopSelectingSessions()
                keys.forEach { key ->
                    sessionKeys[key]?.let(::closeLocalSession)
                    sshSessionKeys[key]?.let { closeSshSession(it.id) }
                }
            },
        )
    }
    if (showBatchStop && batchStoppable.isNotEmpty()) {
        BatchStopDialog(
            environments = batchStoppable,
            sessionCount = batchStoppable.sumOf { snapshot.terminalsOf(it.id).size },
            onDismiss = { showBatchStop = false },
            onConfirm = {
                val ids = batchStoppable.map { it.id }
                showBatchStop = false
                if (openWhenRunning in ids) openWhenRunning = null
                stopSelecting()
                ids.forEach { model.backend.stop(it) }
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
                    model.deleteEnvironments(ids)
                }
            },
        )
    }
    batchClone?.takeIf { it.results != null || !it.hidden }?.let { clone ->
        BatchCloneDialog(
            sources = clone.sourceIds.mapNotNull { id -> snapshot.environments.find { it.id == id } },
            jobs = cloneJobs,
            results = clone.results,
            cloneNames = snapshot.environments.associate { it.id to it.displayName() },
            onCancel = model::cancelClones,
            onHide = { model.batchClone.value = clone.copy(hidden = true) },
            onDismiss = { model.batchClone.value = null },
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

/** What the home page's bottom bar shows: the tabs or one of the two selection bars. */
private enum class BottomBar { Tabs, EnvironmentSelection, SessionSelection }
