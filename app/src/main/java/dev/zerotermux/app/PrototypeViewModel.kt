package dev.zerotermux.app

import dev.zerotermux.plugins.region.RegionCallOrigin
import dev.zerotermux.remote.data.RemoteCertificates
import dev.zerotermux.server.data.LanAddresses
import android.app.Application
import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.util.Log
import androidx.core.content.edit
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.zerotermux.ai.data.AiKeyStore
import dev.zerotermux.ai.data.AiSettingsStore
import dev.zerotermux.ai.data.RealAi
import dev.zerotermux.catalog.CatalogState
import dev.zerotermux.catalog.PluginItem
import dev.zerotermux.catalog.data.CatalogRepositories
import dev.zerotermux.common.MotionScale
import dev.zerotermux.common.ThemeColor
import dev.zerotermux.common.ThemeMode
import dev.zerotermux.catalog.data.CatalogRepository
import dev.zerotermux.common.documentDisplayName
import dev.zerotermux.common.documentSize
import dev.zerotermux.download.DownloadSite
import dev.zerotermux.download.data.NetworkMonitor
import dev.zerotermux.environment.BACKUP_MIME
import dev.zerotermux.environment.BackupInspection
import dev.zerotermux.environment.Distribution
import dev.zerotermux.environment.TERMUX_FILES_ENTRY_PREFIX
import dev.zerotermux.environment.EnvironmentClone
import dev.zerotermux.environment.EnvironmentStatus
import dev.zerotermux.environment.ExportJob
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.ManifestExport
import dev.zerotermux.environment.ProbedBackup
import dev.zerotermux.environment.RuntimeChecks
import dev.zerotermux.environment.RuntimeKind
import dev.zerotermux.files.SharedFiles
import dev.zerotermux.environment.RuntimeProfile
import dev.zerotermux.environment.RuntimeProfileActions
import dev.zerotermux.environment.RuntimeSupport
import dev.zerotermux.environment.TerminalSession
import dev.zerotermux.environment.backupFilename
import dev.zerotermux.environment.data.BackupImportJobs
import dev.zerotermux.environment.data.BackupProbe
import dev.zerotermux.environment.data.ChrootLeave
import dev.zerotermux.environment.data.EnvironmentBackend
import dev.zerotermux.environment.data.EnvironmentClones
import dev.zerotermux.environment.data.EnvironmentExports
import dev.zerotermux.environment.data.EnvironmentListing
import dev.zerotermux.environment.data.ManifestExportResults
import dev.zerotermux.environment.data.PendingExportDocuments
import dev.zerotermux.environment.data.PickedBackups
import dev.zerotermux.environment.data.RootfsInstalls
import dev.zerotermux.environment.data.RuntimeProbes
import dev.zerotermux.environment.data.RuntimeProfiles
import dev.zerotermux.environment.data.deleteRuntimeProfile
import dev.zerotermux.environment.data.TermuxInstalls
import dev.zerotermux.environment.data.uiLocaleTag
import dev.zerotermux.environment.data.deleteExportDocument
import dev.zerotermux.environment.data.safUriInsideEnvironment
import dev.zerotermux.environment.label
import dev.zerotermux.environment.profileFor
import dev.zerotermux.plugins.InstalledPlugin
import dev.zerotermux.plugins.PluginManifest
import dev.zerotermux.plugins.PluginSecretRow
import dev.zerotermux.plugins.PluginSecretState
import dev.zerotermux.plugins.LocalizedText
import dev.zerotermux.plugins.PageContribution
import dev.zerotermux.plugins.PanelContribution
import dev.zerotermux.plugins.PanelItem
import dev.zerotermux.plugins.PluginCallResult
import dev.zerotermux.plugins.PluginEnvironmentChange
import dev.zerotermux.plugins.PluginEnvironmentPlan
import dev.zerotermux.plugins.PluginEnvironmentPlanResult
import dev.zerotermux.plugins.PluginEntry
import dev.zerotermux.plugins.PluginImportResult
import dev.zerotermux.plugins.PluginInspection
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
import dev.zerotermux.plugins.PluginSessionContext
import dev.zerotermux.plugins.PluginTerminalApply
import dev.zerotermux.plugins.PluginTerminalColors
import dev.zerotermux.plugins.PluginTerminalContext
import dev.zerotermux.plugins.PluginUiTarget
import dev.zerotermux.plugins.PluginUiUpdate
import dev.zerotermux.update.AppUpdate
import dev.zerotermux.update.data.AppUpdateManager
import dev.zerotermux.plugins.TerminalActionContribution
import dev.zerotermux.plugins.TerminalPluginStatus
import dev.zerotermux.plugins.components
import dev.zerotermux.plugins.data.AndroidPluginSecrets
import dev.zerotermux.plugins.data.PluginBoot
import dev.zerotermux.plugins.data.PluginEntryHome
import dev.zerotermux.plugins.data.PluginEntryPinResult
import dev.zerotermux.plugins.data.PluginEntryRunner
import dev.zerotermux.plugins.data.PluginEntryShortcuts
import dev.zerotermux.plugins.data.PluginEntryStore
import dev.zerotermux.plugins.data.PluginEntrySupport
import dev.zerotermux.plugins.data.PluginRunRecords
import dev.zerotermux.plugins.runs.PluginHookTrace
import dev.zerotermux.plugins.data.PluginSecretSealer
import dev.zerotermux.plugins.data.PluginSecrets
import dev.zerotermux.plugins.data.PluginTerminalStatusManager
import dev.zerotermux.plugins.data.program.SurfaceKey
import dev.zerotermux.plugins.data.program.colorSchemesOf
import dev.zerotermux.plugins.data.program.homeShortcutsOf
import dev.zerotermux.plugins.data.program.keyLayoutsOf
import dev.zerotermux.plugins.data.program.terminalStatusesOf
import dev.zerotermux.plugins.deps.PluginDepNode
import dev.zerotermux.plugins.entry.PluginBootOffer
import dev.zerotermux.plugins.entry.PluginEntryInvalidReason
import dev.zerotermux.plugins.entry.PluginEntryLaunch
import dev.zerotermux.plugins.entry.PluginEntryOffer
import dev.zerotermux.plugins.entry.PluginEntryPlan
import dev.zerotermux.plugins.entry.PluginEntryResolution
import dev.zerotermux.plugins.entry.PluginEntryTarget
import dev.zerotermux.plugins.entry.PluginHomeEntry
import dev.zerotermux.plugins.data.PluginDirs
import dev.zerotermux.plugins.data.removePluginMountPoints
import dev.zerotermux.plugins.data.PluginHosts
import dev.zerotermux.plugins.data.PluginHookTraces
import dev.zerotermux.plugins.ProgramState
import dev.zerotermux.plugins.ProgramKey
import dev.zerotermux.plugins.data.PluginPackageDownloads
import dev.zerotermux.plugins.data.PluginPageFiles
import dev.zerotermux.plugins.data.PluginRuntime
import dev.zerotermux.plugins.data.PluginRuntimeCall
import dev.zerotermux.plugins.data.DecodedResponse
import dev.zerotermux.plugins.data.PluginScriptProtocol
import dev.zerotermux.plugins.data.program.ProgramCall
import dev.zerotermux.plugins.data.rpc.RpcResult
import dev.zerotermux.plugins.PushedItem
import dev.zerotermux.plugins.ScriptFailureKind
import dev.zerotermux.plugins.data.PluginTasks
import dev.zerotermux.plugins.failureId
import dev.zerotermux.plugins.panelFieldDefault
import dev.zerotermux.plugins.panelFieldValue
import dev.zerotermux.plugins.panelItems
import dev.zerotermux.plugins.panelResponseOptions
import dev.zerotermux.plugins.pluginPageEvent
import dev.zerotermux.plugins.toPluginResponse
import dev.zerotermux.common.RepairMode
import dev.zerotermux.common.RepairSession
import dev.zerotermux.plugins.RepairPlugin
import dev.zerotermux.plugins.region.RegionId
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flow
import dev.zerotermux.plugins.region.SessionPluginMarks
import dev.zerotermux.plugins.data.sessionPluginMarks
import dev.zerotermux.plugins.region.CallMark
import dev.zerotermux.plugins.OverviewGroup
import dev.zerotermux.plugins.RegionPlan
import dev.zerotermux.plugins.ReplacerContest
import dev.zerotermux.plugins.buildBehaviorOverview
import dev.zerotermux.plugins.buildRegionPlan
import dev.zerotermux.plugins.data.regionDeclarations
import dev.zerotermux.plugins.region.RegionSuspension
import dev.zerotermux.plugins.region.RegionContracts
import dev.zerotermux.plugins.PluginColorSchemeEntry
import dev.zerotermux.plugins.PluginKeyLayoutEntry
import dev.zerotermux.report.ProblemKind
import dev.zerotermux.report.ReportDetail
import dev.zerotermux.report.ReportPlugin
import dev.zerotermux.report.pluginReportDraft
import dev.zerotermux.report.ProblemReportDraft
import dev.zerotermux.report.ProblemReportSession
import dev.zerotermux.report.SendState
import dev.zerotermux.report.data.ProblemReportService
import dev.zerotermux.report.data.SendResult
import dev.zerotermux.report.parseProblemReport
import dev.zerotermux.report.toJson
import dev.zerotermux.runtime.data.TermuxBootstrap
import dev.zerotermux.settings.AppearanceSettings
import dev.zerotermux.settings.NavigationSettings
import dev.zerotermux.settings.data.AppSettings
import dev.zerotermux.settings.data.PermissionReminders
import dev.zerotermux.terminal.data.TerminalTips
import dev.zerotermux.ssh.SshAuthFlow
import dev.zerotermux.ssh.SshConnection
import dev.zerotermux.ssh.SshHost
import dev.zerotermux.ssh.SshKeyActions
import dev.zerotermux.ssh.SshReauthRequest
import dev.zerotermux.ssh.data.AndroidKeyStoreSealer
import dev.zerotermux.ssh.data.RealSshBackend
import dev.zerotermux.ssh.data.SshKeyStore
import dev.zerotermux.ssh.data.importSshKey
import dev.zerotermux.sync.data.AndroidSyncSecrets
import dev.zerotermux.sync.data.LocalSyncSettings
import dev.zerotermux.terminal.BuiltInSchemes
import dev.zerotermux.terminal.TerminalWorkspace
import dev.zerotermux.terminal.data.RealSessions
import dev.zerotermux.terminal.workspaceSessionKeys
import java.io.File
import java.io.IOException
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import dev.zerotermux.plugins.layout.PluginTerminalLayoutEntry
import dev.zerotermux.plugins.layout.TerminalLayoutFailure
import dev.zerotermux.plugins.data.program.terminalLayoutsOf
import dev.zerotermux.plugins.layout.TerminalLayoutKey
import dev.zerotermux.plugins.runs.HookTraceOutcome
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import kotlinx.coroutines.withContext

internal class PrototypeViewModel(application: Application) : AndroidViewModel(application) {
    val backend: EnvironmentBackend = EnvironmentListing.backend(application)

    init {
        // Installs only resume once the app is really in front: the backend may have been
        // built earlier by the documents provider while the process was in the background,
        // where starting a foreground service is not allowed.
        backend.resumeInstalls()
        // Picked backup copies whose import died with the last process are orphans; records
        // still point at the ones an interrupted install has to stage again.
        viewModelScope.launch(Dispatchers.IO) {
            PickedBackups.sweep(application.filesDir, backend.snapshot.value.environments)
            // Export documents a killed process was still writing are partial packages.
            PendingExportDocuments.sweep(application)
        }
    }
    /** The download-site catalog for the creation page; empty-site builds report Unconfigured. */
    val catalogRepository = CatalogRepositories.repository(application)
    private val updateDownloadMonitor = NetworkMonitor(application)
    private val appUpdateManager = AppUpdateManager.create(
        context = application,
        scope = viewModelScope,
        catalogState = catalogRepository.state,
        refreshCatalog = { catalogRepository.refreshAwait() },
        sites = DownloadSite.all(application),
        networkState = updateDownloadMonitor.state,
    )
    val appUpdate: StateFlow<AppUpdate> = appUpdateManager.state
    /** Builds without a download site never check, so the About page shows no update row. */
    val updatesConfigured: Boolean = DownloadSite.all(application).isNotEmpty()

    fun checkForUpdate() {
        appUpdateManager.checkForUpdate()
    }

    fun downloadUpdate() {
        appUpdateManager.download()
    }

    fun installUpdate() {
        appUpdateManager.install()
    }
    /** Rootfs download/install progress per environment id, shared with the environment backend. */
    val rootfsInstalls = RootfsInstalls.installer(application)
    /** The process-wide key store the SSH backend and the sync engine share. */
    val sshKeys = SshKeyStore.shared(application)

    /** The full data package; process-wide because its work must outlive this screen. */
    val fullBackup = FullBackupController.get(application)
    /**
     * Who may reach the app from outside (MCP services and remote access) and the templates
     * they share: the running access server's own stores, so an edit here is what it serves.
     */
    private val accessServer = AccessServers.server(application)
    val accessTemplates = accessServer.templateStore
    val mcpServices = accessServer.mcpStore
    val remoteAccess = accessServer.remoteStore
    /** The servers' live state (addresses, clients, why one is not running) for the settings pages. */
    val accessStatus = accessServer.status
    /** Browser pairing codes; the remote access page's dialog issues and retires them. */
    val accessPairing = accessServer.pairingManager

    /**
     * The remote access switch. The first time it goes on without a certificate, one is
     * generated on the phone (RSA-2048 keypair + self-signed cert, so it runs off the main
     * thread) before the server is enabled. A failed generation is logged and the switch still
     * turns on: the page then says the certificate cannot be used, which is what happened.
     */
    fun setRemoteAccessEnabled(enabled: Boolean) {
        if (!enabled || remoteAccess.config.value.certificate != null) {
            remoteAccess.setEnabled(enabled)
            return
        }
        viewModelScope.launch(Dispatchers.Default) {
            generateRemoteCertificate()
            remoteAccess.setEnabled(true)
        }
    }

    /**
     * Replaces the remote access certificate with a fresh self-signed one; the server picks
     * up the new certificate and rebinds by itself. Paired browsers stay paired and only have
     * to trust the new fingerprint.
     */
    fun regenerateRemoteCertificate() {
        viewModelScope.launch(Dispatchers.Default) { generateRemoteCertificate() }
    }

    /** A failed generation is logged; the page keeps saying the certificate cannot be used. */
    private fun generateRemoteCertificate() {
        try {
            RemoteCertificates(remoteAccess)
                .generateSelfSigned(ipAddresses = LanAddresses.current(getApplication()))
        } catch (e: Exception) {
            Log.e("RemoteAccess", "could not generate the remote access certificate", e)
        }
    }
    /** The key screens' actions, wired to the store. */
    val keyActions = SshKeyActions(
        generate = sshKeys::generateKey,
        import = { uri, passphrase -> importSshKey(application, sshKeys, uri, passphrase) },
        storeUnreadable = sshKeys.storedKeysUnreadable,
    )
    /** Hosts the person added, their sign-in attempts and their live sessions. */
    val ssh = RealSshBackend(application, sshKeys, viewModelScope)
    /** The running sign-in attempt, if the dialog is open; survives rotation via the view model. */
    val sshAuthFlow = MutableStateFlow<SshAuthFlow?>(null)
    /** A session waiting for the person to sign in again; the app turns it into [sshAuthFlow]. */
    val sshReauthRequest = MutableStateFlow<SshReauthRequest?>(null)
    private var sshReauthSeq = 0L
    /** The host the running [sshAuthFlow] signs in to, so deleting that host can end the attempt. */
    private var sshAuthHostId: String? = null
    // The process-wide store: the environment backend and the task scheduler read the same
    // instance, so enable/disable/scope changes reach them without a second source of truth.
    val plugins = PluginHosts.store(application)
    private val pluginDownloadMonitor = NetworkMonitor(application)
    /** Catalog plugin package downloads; a verified file waits for the install confirm page. */
    val pluginDownloads = PluginPackageDownloads(
        downloadDir = File(application.filesDir, "plugin-downloads"),
        scope = viewModelScope,
        sites = DownloadSite.all(application),
        networkState = pluginDownloadMonitor.state,
    )
    /** Downloads and installs a confirmed package's declared dependencies ahead of the package itself. */
    private val pluginDependencyInstaller = PluginDependencyInstaller(
        store = plugins,
        downloads = pluginDownloads,
        catalogItems = { catalogPluginItems() },
    )
    /** The dependency pass's live state for the confirm page; null while idle or finished. */
    val pluginDepsProgress = pluginDependencyInstaller.progress
    val pluginRuntime = PluginRuntime(application)
    private val pluginSealer = AndroidKeyStoreSealer(AndroidPluginSecrets.SECRETS_ALIAS)
    val pluginSecrets: PluginSecrets = AndroidPluginSecrets(
        application.getSharedPreferences(AndroidPluginSecrets.PREFERENCES, Context.MODE_PRIVATE),
        object : PluginSecretSealer {
            override fun seal(plain: ByteArray): ByteArray = pluginSealer.seal(plain)
            override fun open(sealed: ByteArray): ByteArray = pluginSealer.open(sealed)
        },
    )
    val pluginRunRecords: PluginRunRecords = PluginHosts.runRecords(application)
    private val pluginHookTraces = PluginHosts.hookTraces(application)

    /** Counts the call traces written so far; the call history reads again when it changes. */
    val pluginTraceRevision: StateFlow<Long> = PluginHookTraces.revision

    /** The state of every plugin program instance; the backend above started the program host. */
    val programStates: StateFlow<Map<ProgramKey, ProgramState>> = checkNotNull(PluginHosts.programs).states

    /** A person's restart of [pluginId]'s program in [environmentId]. */
    fun restartProgram(pluginId: String, environmentId: Long) {
        viewModelScope.launch { PluginHosts.programs?.restart(ProgramKey(pluginId, environmentId)) }
    }

    /** The calls [pluginId] took part in, newest first, for the plugin's call history. */
    suspend fun pluginCallHistory(pluginId: String): List<PluginHookTrace> = pluginHookTraces.listByPlugin(pluginId)
    private val pluginRegionBreaker = PluginHosts.regionBreaker(application.filesDir)
    /** Which regions the breaker holds each plugin back in, and why and since when. */
    val pluginRegionSuspensions: StateFlow<List<RegionSuspension>> = pluginRegionBreaker.suspensions
    fun resumePluginRegion(pluginId: String, region: RegionId) {
        pluginRegionBreaker.resume(pluginId, region)
    }

    /** The person holds [pluginId] back in [region] from the behavior overview. */
    fun pausePluginRegion(pluginId: String, region: RegionId) {
        pluginRegionBreaker.pause(pluginId, region)
    }

    /** The in-place marks of the latest environment and session calls; results are labeled with them. */
    val pluginCallMarks: StateFlow<List<CallMark>> = PluginHosts.callMarks.marks

    /** The recorded call [invocation] of [region], for the sheet that shows what plugins changed in it. */
    suspend fun pluginCall(region: RegionId, invocation: String): PluginHookTrace? = pluginHookTraces.find(region, invocation)

    /**
     * The plugin marks of one session, refreshed as registrations, pauses and marks change and
     * once a second for the stream counts, which only the live session knows.
     */
    fun pluginMarksOfSession(environmentId: Long, sessionId: Long): Flow<SessionPluginMarks> {
        val streams = PluginHosts.programs?.streams ?: return flowOf(SessionPluginMarks())
        val ticks = flow { while (true) { emit(Unit); delay(SESSION_MARKS_REFRESH_MS) } }
        return combine(
            pluginRegionRegistry.revision, streams.sessionPauses, streams.suspensions, PluginHosts.callMarks.marks, ticks,
        ) { _, _, _, marks, _ ->
            sessionPluginMarks(environmentId, sessionId, pluginRegionRegistry, streams, marks, plugins.plugins.value)
        }.distinctUntilChanged()
    }

    /** Holds [pluginId] back in one session only: its stream links and observation stop there. */
    fun pausePluginInSession(pluginId: String, sessionId: Long) {
        PluginHosts.programs?.streams?.pauseInSession(pluginId, sessionId)
    }

    fun resumePluginInSession(pluginId: String, sessionId: Long) {
        PluginHosts.programs?.streams?.resumeInSession(pluginId, sessionId)
    }

    private val pluginRegionRegistry = PluginHosts.regionRegistry(application.filesDir)

    /** Region orders and replacer contests among the enabled plugins, rebuilt when plugins or the person's choices change. */
    val pluginRegionPlan: StateFlow<RegionPlan> = combine(plugins.plugins, pluginRegionRegistry.choicesFlow) { installed, choices ->
        buildRegionPlan(enabledRegionDeclarations(installed), choices)
    }.stateIn(viewModelScope, SharingStarted.Eagerly, RegionPlan())

    /** Where enabled plugins change what the app does, by area; empty while nothing does. */
    val pluginBehaviorOverview: StateFlow<List<OverviewGroup>> =
        combine(plugins.plugins, pluginRegionRegistry.choicesFlow, pluginRegionBreaker.suspensions) { installed, choices, held ->
            buildBehaviorOverview(enabledRegionDeclarations(installed), choices, held)
        }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    private fun enabledRegionDeclarations(installed: List<InstalledPlugin>) =
        installed.filter { it.enabled }.associate { it.id to it.manifest.regionDeclarations() }

    /** The replacer contests [manifest] would join if it were installed or enabled now; empty when it replaces nothing that another plugin replaces. */
    fun pluginReplacerContests(manifest: PluginManifest): List<ReplacerContest> {
        val others = enabledRegionDeclarations(plugins.plugins.value) - manifest.id
        val choices = pluginRegionRegistry.choices()
        val without = buildRegionPlan(others, choices)
        return buildRegionPlan(others + (manifest.id to manifest.regionDeclarations()), choices).contestsOf(manifest.id).map { contest ->
            val rivals = contest.candidates - manifest.id
            // Alone, a rival replaces; among several it is the one the person already chose.
            contest.copy(incumbent = if (rivals.size == 1) rivals.single() else without.contests.firstOrNull { it.region == contest.region }?.chosen)
        }
    }

    fun setPluginRegionOrder(region: RegionId, pluginIds: List<String>) = pluginRegionRegistry.setOrder(region, pluginIds)

    fun choosePluginReplacer(region: RegionId, chosen: String, rivals: Collection<String>) =
        pluginRegionRegistry.chooseReplacer(region, chosen, rivals)
    private val _terminalLayoutFailure = MutableStateFlow<TerminalLayoutFailure?>(null)

    /**
     * The picked terminal layout the app last failed to draw, in this process: the default
     * terminal stands in until the person picks a layout again (spec 6.3, rule 3).
     */
    val terminalLayoutFailure: StateFlow<TerminalLayoutFailure?> = _terminalLayoutFailure

    fun terminalLayoutDrawFailed(key: TerminalLayoutKey, detail: String) {
        Log.w("TerminalLayout", "layout ${key.key} could not be drawn: $detail")
        _terminalLayoutFailure.value = TerminalLayoutFailure(key, detail)
    }

    /**
     * The person's pick in terminal settings, or the default terminal for null. Picking a
     * layout again is the retry: it clears a draw failure and lifts a suspension of its
     * plugin's part in terminal.layout@1.
     */
    fun selectTerminalLayout(key: TerminalLayoutKey?) {
        _terminalLayoutFailure.value = null
        key?.let { pluginRegionBreaker.resume(it.pluginId, RegionContracts.TerminalLayout.id) }
        plugins.selectTerminalLayout(key?.key)
    }

    /**
     * Puts the terminal back to its default where [pluginId] changes it: its picked layout and
     * key layout are dropped, and it is held back in the regions whose contributions apply on
     * their own. Resuming is in the behavior overview.
     */
    fun restoreDefaultTerminal(pluginId: String, changes: TerminalChanges) {
        if (changes.layout) selectTerminalLayout(null)
        if (changes.keyLayout) plugins.selectKeyLayout(null)
        changes.regions.forEach { pluginRegionBreaker.pause(pluginId, it) }
    }

    /**
     * How a page drawn inside the picked layout loaded: failures and timeouts count toward
     * suspending the plugin's part in terminal.layout@1, which puts the default terminal back.
     */
    fun observeTerminalLayout(pluginId: String, outcome: HookTraceOutcome) {
        pluginRegionBreaker.observe(pluginId, RegionContracts.TerminalLayout.id, outcome)
    }
    val pluginHostUi = PluginHostUiBridge()
    /** Plugin background-task states by plugin id, for the detail page's task section. */
    val pluginTasks = PluginTasks.states
    val profiles = RuntimeProfiles.store(application)
    val profileActions = RuntimeProfileActions(
        save = profiles::save,
        delete = { id -> deleteRuntimeProfile(profiles, backend::forgetProfile, id) },
        newId = profiles::newId,
    )
    val aiKeys = AppAiHost.keys(application)
    val ai = AppAiHost.settings(application)
    /** The assistant's backend: real requests to the configured service. */
    val aiClient = AppAiHost.client(application)
    val permissionReminders = PermissionReminders(
        application.getSharedPreferences("permissions", Context.MODE_PRIVATE),
    )
    val terminalTips = TerminalTips(
        application.getSharedPreferences("terminal_tips", Context.MODE_PRIVATE),
    )
    val sync = LocalSyncSettings.shared(application)
    /** Sync secrets (WebDAV password, Workers token) sealed like SSH key material, never in config. */
    val syncSecrets = AndroidSyncSecrets.shared(application)
    /** The process-wide service the MCP sync tools share with this view model. */
    val syncService = SyncServices.service(application)
    /** The process-lived session host the environment backend and the service share. */
    private val sessions = RealSessions.host(application)
    private val terminalStatusManager = PluginTerminalStatusManager(
        runtime = pluginRuntime,
        plugins = plugins.plugins,
        environments = backend.snapshot,
        profiles = profiles.profiles,
        scope = viewModelScope,
    )
    /** Live plugin status entries per open terminal session id: the status scripts' and what programs pushed. */
    val terminalPluginStatuses: StateFlow<Map<Long, List<TerminalPluginStatus>>> = combine(
        terminalStatusManager.statuses,
        checkNotNull(PluginHosts.programs).surfaces.values,
        backend.snapshot,
        plugins.plugins,
    ) { scripts, pushed, snapshot, installed ->
        val programs = terminalStatusesOf(
            pushed, snapshot.terminals, snapshot.environments,
            surfaceOrdered(RegionContracts.TerminalStatus.id, installed),
        )
        if (programs.isEmpty()) scripts else (scripts.keys + programs.keys).associateWith { scripts[it].orEmpty() + programs[it].orEmpty() }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyMap())

    /** What programs pushed into interface regions, for the pages that draw them. */
    val pushedSurfaces: StateFlow<Map<SurfaceKey, JSONObject>> = checkNotNull(PluginHosts.programs).surfaces.values

    /** [installed] in the order [region]'s items draw: the person's order of plugins, then install time. */
    fun surfaceOrdered(region: RegionId, installed: List<InstalledPlugin>): List<InstalledPlugin> {
        val byId = installed.associateBy { it.id }
        return checkNotNull(PluginHosts.programs).registry.surfaceOrder(region, byId.keys).map { byId.getValue(it) }
    }

    /** The terminal color schemes the person may pick: the plugins' files, then what programs pushed. */
    val colorSchemes: StateFlow<List<PluginColorSchemeEntry>> =
        combine(plugins.colorSchemes, pushedSurfaces, plugins.plugins) { files, pushed, installed ->
            files + colorSchemesOf(pushed, surfaceOrdered(RegionContracts.TerminalColorScheme.id, installed))
        }.stateIn(viewModelScope, SharingStarted.Eagerly, plugins.colorSchemes.value)

    /**
     * The terminal layouts the person may pick: the plugins' package files, then what programs
     * pushed; a pushed layout with the id of a package one is left out.
     */
    val terminalLayouts: StateFlow<List<PluginTerminalLayoutEntry>> =
        combine(plugins.terminalLayouts, pushedSurfaces, plugins.plugins) { files, pushed, installed ->
            (files + terminalLayoutsOf(pushed, surfaceOrdered(RegionContracts.TerminalLayout.id, installed))).distinctBy { it.key }
        }.stateIn(viewModelScope, SharingStarted.Eagerly, plugins.terminalLayouts.value)

    /** The extra-key layouts the person may pick: the plugins' files, then what programs pushed. */
    val keyLayouts: StateFlow<List<PluginKeyLayoutEntry>> =
        combine(plugins.keyLayouts, pushedSurfaces, plugins.plugins) { files, pushed, installed ->
            files + keyLayoutsOf(pushed, surfaceOrdered(RegionContracts.TerminalKeys.id, installed))
        }.stateIn(viewModelScope, SharingStarted.Eagerly, plugins.keyLayouts.value)
    /**
     * User-triggered plugin runs (protocol 2 `run`): background processes and session
     * launches registered app-wide so closing the panel or page does not stop them.
     */
    val pluginRuns = PluginRuns(
        application, viewModelScope, pluginRuntime, backend, sessions,
    ) { session, environment, profile -> sessions.transport(session, environment, profile) }
    private val pluginUiRunner = PluginUiRunner(
        pluginsRoot = File(application.filesDir, PluginDirs.ROOT),
        pluginRuntime = pluginRuntime,
        pluginRuns = pluginRuns,
        scope = viewModelScope,
    )
    /** Each terminal session's command line and AI, kept here so they survive the terminal page. */
    val workspace = AppAiHost.workspace(application)
    /** Problem reports: crash capture, the pending-report file and the upload (doc/runtime.md). */
    val problemReports = ProblemReportService(application) { reportSensitiveValues() }

    init {
        problemReports.installCrashHandler()
        PluginTasks.start(application)
        // A reconnect that hit a sign-in wall asks for the dialog; the flow it starts swaps
        // the new connection into the waiting session, so the screen and history survive.
        ssh.onReauthNeeded = { sessionId, hostId ->
            sshReauthRequest.value = SshReauthRequest(sessionId, hostId, ++sshReauthSeq)
        }
        // Sessions can leave the lists without the terminal's close action: stopping or
        // deleting an environment, an SSH session going away. Whatever they kept goes too.
        viewModelScope.launch {
            combine(
                backend.snapshot.map { it.terminals },
                ssh.snapshot.map { it.sessions },
            ) { terminals, sshSessions ->
                workspaceSessionKeys(terminals, sshSessions)
            }.distinctUntilChanged()
                .collect { workspace.retain(it) }
        }
        // The cursor-blink toggle reaches every live emulator at once; sessions opened
        // later pick the preference up when their runtime starts.
        viewModelScope.launch { plugins.cursorBlink.collect { workspace.applyCursorBlink() } }
        plugins.secrets = pluginSecrets
        plugins.runRecords = pluginRunRecords
        plugins.entryCleanup = { id -> PluginEntryStore.dropPlugin(application, id) }
        plugins.mountPointCleanup = { id ->
            removePluginMountPoints(application.filesDir, backend.snapshot.value.environments, id)
        }
        // The entry-point flows below read the process-wide stores; starting them here
        // keeps them live even before MainActivity's own ensureStarted calls.
        PluginEntryStore.init(application)
        PluginEntryHome.ensureStarted(application)
        PluginHosts.secrets = pluginSecrets
        PluginHosts.hostUi = pluginHostUi
        PluginHosts.profileProvider = { env -> profiles.profiles.value.profileFor(env) }
        pluginRuntime.secrets = pluginSecrets
        pluginRuntime.runRecords = pluginRunRecords
        pluginRuntime.hostUi = pluginHostUi
        pluginRuntime.installedPluginsProvider = { plugins.plugins.value }
        pluginRuntime.profileProvider = { env -> profiles.profiles.value.profileFor(env) }
        sessions.onSessionClosed = { sessionId -> terminalStatusManager.onSessionClosed(sessionId) }
    }

    private val reportSessionState = MutableStateFlow<ProblemReportSession?>(null)
    val reportSession = reportSessionState.asStateFlow()

    private val preferences = application.getSharedPreferences("appearance", Context.MODE_PRIVATE)
    // The settings pages and the sync engine share the process-wide store, so a save from
    // either side — including a synced config.json — is what both read.
    private val appSettings = AppSettings.store(application)
    val appearance = appSettings.appearance

    /** How long transitions run, from the Interface and behavior page; kept on this device. */
    val motionScale = appSettings.motionScale

    /** Whether terminal BEL triggers light haptic feedback; kept on this device. */
    val bellVibrate = appSettings.bellVibrate

    /** Whether tapping terminal extra keys triggers light haptic feedback; kept on this device. */
    val keyVibrate = appSettings.keyVibrate

    /** Whether optional terminal gesture mode (swipe up/down for arrows, double-tap for Tab) is enabled. */
    val gestureMode = appSettings.gestureMode

    /** Whether a double tap on the terminal hides the top bar. */
    val doubleTapChrome = appSettings.doubleTapChrome

    fun setDoubleTapChrome(enabled: Boolean) = appSettings.setDoubleTapChrome(enabled)

    fun setMotionScale(factor: Float) = appSettings.setMotionScale(factor)

    fun setBellVibrate(enabled: Boolean) = appSettings.setBellVibrate(enabled)

    fun setKeyVibrate(enabled: Boolean) = appSettings.setKeyVibrate(enabled)

    fun setGestureMode(enabled: Boolean) = appSettings.setGestureMode(enabled)

    val navigation = appSettings.navigation

    // The first run ends once; until then the app opens on it, statement included.
    private val onboardedState = MutableStateFlow(preferences.getBoolean("onboarded", false))
    val onboarded = onboardedState.asStateFlow()

    fun finishOnboarding() {
        onboardedState.value = true
        preferences.edit { putBoolean("onboarded", true) }
    }

    fun setAppearance(settings: AppearanceSettings) = appSettings.setAppearance(settings)

    fun setNavigation(settings: NavigationSettings) = appSettings.setNavigation(settings)

    /** The debug-tools switch letting chroot environments move back to PRoot or chroot-ng. */
    private val chrootLeave = ChrootLeave.settings(application)
    val chrootCanLeave: StateFlow<Boolean> = chrootLeave.enabled

    fun setChrootCanLeave(leave: Boolean) = chrootLeave.setEnabled(leave)

    /** Deleting a key also clears it from the hosts and the SFTP sync that used it. */
    fun deleteKey(id: String) {
        sshKeys.delete(id)
        ssh.forgetKey(id)
        sync.configuration.value?.takeIf { it.authentication.keyId == id }?.let {
            sync.save(it.copy(authentication = it.authentication.copy(keyId = null)))
        }
    }

    /** Values a stack trace must never carry, read live so a crash sees the current stores. */
    private fun reportSensitiveValues(): List<String> = buildList {
        ssh.snapshot.value.hosts.forEach { host ->
            add(host.address)
            add(host.username)
            add(host.name)
        }
        backend.snapshot.value.environments.forEach { environment ->
            environment.customName?.let { add(it) }
        }
        sshKeys.keys.value.forEach { add(it.name) }
        sync.configuration.value?.let { config ->
            add(config.address)
            add(config.username)
            add(config.directory)
        }
    }

    /** Opens a failure surface's report on the preview page; navigation is the caller's. */
    fun openReport(draft: ProblemReportDraft) {
        if (!problemReports.configured) return
        val report = problemReports.assemble(draft)
        reportSessionState.value = ProblemReportSession(report, report.toJson(), SendState.Idle)
    }

    /** The crash report saved at crash time; a stored file that is not a report is dropped. */
    fun openCrashReport(json: String) {
        val report = parseProblemReport(json)
        if (report == null) {
            problemReports.discardPendingCrash()
            return
        }
        reportSessionState.value = ProblemReportSession(report, json, SendState.Idle, pendingCrash = true)
    }

    fun pendingCrashReport(): String? = problemReports.pendingCrashJson()

    fun discardPendingCrashReport() = problemReports.discardPendingCrash()

    fun sendReport() {
        val session = reportSessionState.value ?: return
        if (session.state == SendState.Sending || session.state == SendState.Sent) return
        reportSessionState.value = session.copy(state = SendState.Sending)
        viewModelScope.launch {
            val result = problemReports.send(session.json)
            val current = reportSessionState.value ?: return@launch
            // A newer report may have replaced this one while the send was in flight.
            if (current.json != session.json) return@launch
            reportSessionState.value = when (result) {
                SendResult.Sent -> {
                    if (session.pendingCrash) problemReports.discardPendingCrash()
                    current.copy(state = SendState.Sent)
                }
                SendResult.Failed -> current.copy(state = SendState.Failed)
            }
        }
    }

    fun closeReport() {
        reportSessionState.value = null
    }

    fun start(id: Long) {
        viewModelScope.launch { backend.start(id) }
    }

    /**
     * Leaves repair mode however the repair page was exited — its button, the back
     * gesture, or a shortcut that reset navigation. The plugin store's exit moves both
     * repair flags and rescans; the installs repair deferred resume here. A no-op
     * outside repair mode, so callers need no check of their own.
     */
    fun exitRepairMode() {
        if (!plugins.inRepair) return
        plugins.exitRepair()
        backend.resumeInstalls()
        repairSuspectsState.value = emptyList()
        repairReasonState.value = null
        repairRunsState.value = null
    }

    /** How the running repair session began; null outside repair mode. */
    val repairSession: StateFlow<RepairSession?> = RepairMode.session

    private val repairSuspectsState = MutableStateFlow<List<RepairPlugin>>(emptyList())

    /** The plugins an automatic repair session names that are still installed, latest suspect first. */
    val repairSuspects: StateFlow<List<RepairPlugin>> = repairSuspectsState.asStateFlow()

    private val repairReasonState = MutableStateFlow<LocalizedText?>(null)

    /** The name of the one plugin an automatic session named, once read. */
    val repairReasonPlugin: StateFlow<LocalizedText?> = repairReasonState.asStateFlow()

    private val repairRunsState = MutableStateFlow<List<RepairRunEntry>?>(null)

    /** The latest plugin script calls of every installed plugin; null until read. */
    val repairRuns: StateFlow<List<RepairRunEntry>?> = repairRunsState.asStateFlow()

    /** Reads the suspects from disk; repair mode publishes no plugin list to take them from. */
    fun loadRepairSuspects() {
        val ids = (RepairMode.session.value as? RepairSession.Automatic)?.repair?.pluginIds.orEmpty()
        viewModelScope.launch {
            val found = plugins.repairPlugins(ids)
            // The reason names the plugin as it was found first, so uninstalling it later
            // does not turn the sentence into a generic one.
            if (ids.size == 1 && repairReasonState.value == null) repairReasonState.value = found.firstOrNull()?.name
            repairSuspectsState.value = found
        }
    }

    fun disableRepairSuspect(id: String) {
        plugins.setEnabled(id, false)
        loadRepairSuspects()
    }

    fun rollbackRepairSuspect(id: String) {
        viewModelScope.launch {
            plugins.rollback(id)
            loadRepairSuspects()
        }
    }

    fun uninstallRepairSuspect(id: String) {
        viewModelScope.launch {
            plugins.uninstall(id).join()
            loadRepairSuspects()
        }
    }

    fun resetTerminalSettings() = plugins.resetTerminalSettings()

    fun loadRepairRuns() {
        viewModelScope.launch {
            repairRunsState.value = plugins.repairPlugins(null)
                .flatMap { plugin ->
                    pluginRunRecords.list(plugin.id).map { RepairRunEntry(plugin.name, it) }
                }
                .sortedByDescending { it.record.startedAt }
                .take(REPAIR_RUN_LIMIT)
        }
    }

    fun clearRepairRuns() {
        repairRunsState.value = null
    }

    /**
     * The report of a repair session, handed to [onReady]: the plugin first named as a
     * suspect with its version, and the outcome words of its latest calls. Only ids, kinds
     * and outcomes go in; what a script printed never does.
     */
    fun prepareRepairReport(onReady: (ProblemReportDraft) -> Unit) {
        viewModelScope.launch {
            val automatic = (RepairMode.session.value as? RepairSession.Automatic)?.repair
            val suspect = repairSuspectsState.value.firstOrNull()
            val summary = suspect?.let { plugin ->
                pluginRunRecords.list(plugin.id).take(REPAIR_REPORT_RECORDS).joinToString("\n") { record ->
                    listOfNotNull(
                        record.kind.wireName,
                        record.outcome.wireName,
                        record.failureKind?.name?.lowercase(),
                        record.exitCode?.let { "exit $it" },
                    ).joinToString(" ")
                }
            }.orEmpty()
            val draft = if (suspect != null) {
                pluginReportDraft("repair_mode", ReportPlugin(suspect.id, suspect.version), null)
            } else {
                ProblemReportDraft(
                    kind = ProblemKind.Crash,
                    code = if (automatic != null) "crash.repair_automatic" else "crash.repair_manual",
                )
            }
            onReady(
                if (summary.isEmpty()) draft else draft.copy(
                    detail = ReportDetail(step = "records", su = null, exit = null, output = summary),
                ),
            )
        }
    }

    /**
     * Long operations run on the view model's scope so a rotation cannot cancel them; their
     * results are published as state the pages collect, since composition state dies on rotation.
     */

    fun rollbackPlugin(id: String) {
        viewModelScope.launch { plugins.rollback(id) }
    }

    /**
     * Starts downloading the catalog package for [pluginId]; a verified file goes to the
     * install confirm page with [installScope] — the environments picked on the detail page,
     * or null for every applicable one.
     */
    fun installCatalogPlugin(pluginId: String, installScope: Set<Long>?) {
        val item = catalogPluginItems().firstOrNull { it.id == pluginId } ?: return
        pluginDownloads.start(item.toPackageRequest(installScope))
    }

    /**
     * A market install routes by source: a catalog plugin downloads and verifies its package
     * first — a scope covering every environment the entry applies to means no restriction.
     */
    fun installPlugin(entry: PluginEntry, environments: Set<Long>?) {
        val catalogEntry = catalogPluginItems().any { it.id == entry.id }
        if (!catalogEntry) return
        val applicable = entry.applicableEnvironmentIds(backend.snapshot.value.environments)
        installCatalogPlugin(entry.id, environments?.takeIf { it != applicable })
    }

    /** True while a picked `.ztplugin` is being installed; the confirm page's buttons wait on it. */
    private val pluginImportBusyState = MutableStateFlow(false)
    val pluginImportBusy = pluginImportBusyState.asStateFlow()

    /** A finished `.ztplugin` install; the page layer routes to the plugin or reports the failure. */
    val pluginImportResult = MutableStateFlow<PluginImportResult?>(null)

    /** A `.ztplugin` copy picked or handed over by another app: ready for the confirm page, or failed. */
    val pluginPickResult = MutableStateFlow<PluginPickResult?>(null)

    /**
     * Copies a picked or externally opened `.ztplugin` into the app's files directory and
     * publishes it for the confirm page. Runs on the view model's scope so a rotation
     * cannot drop the copy.
     */
    fun importPlugin(uri: Uri) {
        viewModelScope.launch {
            pluginPickResult.value = copyPluginPackage(getApplication(), uri)
                ?.let(PluginPickResult::Ready) ?: PluginPickResult.Failed
        }
    }

    /** The download manifest's plugin entries; empty while the catalog is not ready. */
    private fun catalogPluginItems(): List<PluginItem> =
        (catalogRepository.state.value as? CatalogState.Ready)
            ?.catalog?.items?.filterIsInstance<PluginItem>().orEmpty()

    /**
     * Inspects a picked `.ztplugin` for the confirm page. The download manifest's plugin
     * versions go in as the dependency catalog, so the inspection can say which declared
     * dependencies the market could supply alongside the package.
     */
    suspend fun inspectPluginPackage(path: String): PluginInspection {
        val catalog = catalogPluginItems()
            .map { PluginDepNode(it.id, it.version, it.manifest.dependencies) }
        return plugins.inspectPackage(File(path), catalog)
    }

    /**
     * Installs the package at [path] — the staged copy a pick or download produced —
     * together with the dependencies its manifest declares: each catalog-supplied
     * dependency downloads, verifies and installs in dependency order first, and any
     * failure stops the pass with the picked package uninstalled while dependencies
     * already installed stay. [pluginDepsProgress] reports which dependency is
     * downloading or installing and where a failure stopped; the copy is single-use
     * and deleted here however the install ends, and [installScope] applies the
     * environment set picked on the catalog page once the plugin lands. The outcome
     * publishes through [pluginImportResult] so a rotation cannot cancel it.
     */
    /** A new package reached the confirm page; the previous install's busy state ends here. */
    fun stagePluginImport() {
        pluginImportBusyState.value = false
    }

    fun confirmPluginImport(path: String, installScope: Set<Long>?) {
        pluginImportBusyState.value = true
        viewModelScope.launch {
            val file = File(path)
            val result = try {
                pluginDependencyInstaller.install(file)
            } finally {
                // The staged copy is single-use; the sweep in copyPluginPackage covers crashes.
                file.delete()
            }
            // A finished install stays busy: the page leaves on the result, and freeing the
            // button first showed "Install" clickable for a frame or two before it went.
            if (result !is PluginImportResult.Installed) pluginImportBusyState.value = false
            // A null result means a dependency install failed first; pluginDepsProgress
            // carries which one and why, and the confirm page stays on it.
            if (result != null) {
                if (result is PluginImportResult.Installed) {
                    installScope?.let { plugins.setScope(result.pluginId, it) }
                }
                pluginImportResult.value = result
            }
        }
    }

    /** A terminal plugin action's outcome; the terminal page shows it once and clears it. */
    val pluginActionResult = MutableStateFlow<PluginCallResult?>(null)

    /**
     * Runs a terminal action's script contribution: `background` goes through the run
     * registry and this suspends for its outcome; `session` opens a terminal session and
     * returns at once — the session itself is the result the person watches.
     */
    /**
     * Runs a menu action's [script] in [environment] (a terminal or environment action);
     * [run] null is the protocol default, a background run.
     */
    /**
     * Tells the program that pushed an item that the person tapped it (`surface/activate`, spec 4.3)
     * and shows its answer like a script action's. [checked] is a switch's new state.
     */
    fun activateSurface(plugin: InstalledPlugin, environmentId: Long, pushed: PushedItem, item: String, checked: Boolean?) {
        val params = JSONObject().put("region", pushed.region.toString())
            .put("scope", JSONObject().apply { pushed.session?.let { put("session", it) } })
            .put("item", item)
        checked?.let { params.put("checked", it) }
        viewModelScope.launch {
            val call = checkNotNull(PluginHosts.programs).activate(ProgramKey(plugin.id, environmentId), params)
            pluginActionResult.value = when (call) {
                is ProgramCall.NotStarted -> PluginCallResult.Failed(ScriptFailureKind.EarlyExit, null)
                is ProgramCall.Answered -> when (val result = call.result) {
                    is RpcResult.Ok -> {
                        val body = (result.result as? JSONObject ?: JSONObject()).also { if (!it.has("ok")) it.put("ok", true) }
                        when (val decoded = PluginScriptProtocol.decodeResponse(body.toString())) {
                            is DecodedResponse.Response -> PluginCallResult.Responded(decoded.response)
                            else -> PluginCallResult.Failed(ScriptFailureKind.InvalidJson, null)
                        }
                    }
                    is RpcResult.Error -> PluginCallResult.Failed(null, result.error.message)
                    RpcResult.TimedOut -> PluginCallResult.Failed(ScriptFailureKind.Timeout, null)
                    RpcResult.Closed -> PluginCallResult.Failed(ScriptFailureKind.EarlyExit, null)
                }
            }
        }
    }

    fun runPluginAction(
        plugin: InstalledPlugin,
        environment: LinuxEnvironment,
        profile: RuntimeProfile?,
        actionId: String,
        title: LocalizedText,
        script: String,
        run: PluginRunMode?,
    ) {
        val terminal = currentTerminalContext()
        val session = backend.snapshot.value.terminals
            .firstOrNull { it.environmentId == environment.id }
            ?.let { PluginSessionContext(it.title, environment.id) }
        viewModelScope.launch {
            pluginActionResult.value = when (run ?: PluginRunMode.Background) {
                PluginRunMode.Session -> when (
                    val started = pluginRuns.start(
                        plugin, environment, profile, PluginKind.Action, script,
                        mode = PluginRunMode.Session, title = title, contributionId = actionId,
                        terminal = terminal, session = session,
                    )
                ) {
                    // The session itself is the result the person watches; only a start
                    // that never happened reports back through the dialog.
                    is PluginRunStart.Started -> null
                    is PluginRunStart.Failed -> PluginCallResult.Failed(started.kind, started.message)
                    PluginRunStart.Unsupported -> PluginCallResult.Unsupported
                }
                PluginRunMode.Background -> when (
                    val started = pluginRuns.start(
                        plugin, environment, profile, PluginKind.Action, script,
                        mode = PluginRunMode.Background, title = title, contributionId = actionId,
                        terminal = terminal, session = session,
                    )
                ) {
                    is PluginRunStart.Started ->
                        pluginRuns.awaitResult(started.runId)?.toPluginCallResult()
                    is PluginRunStart.Failed -> PluginCallResult.Failed(started.kind, started.message)
                    PluginRunStart.Unsupported -> PluginCallResult.Unsupported
                }
            }
        }
    }

    /** A panel submit goes through the same run dispatch; a session submit has no reply channel. */
    suspend fun submitPluginPanel(
        plugin: InstalledPlugin,
        panel: PanelContribution,
        environment: LinuxEnvironment,
        profile: RuntimeProfile?,
        values: Map<String, Any?>,
        onEvent: (PluginScriptEvent) -> Unit,
    ): PluginCallResult = pluginUiRunner.submitPluginPanel(plugin, panel, environment, profile, values, onEvent)

    /** Opens [page] via [PluginUiRunner]. */
    suspend fun openPluginPage(
        plugin: InstalledPlugin,
        page: PageContribution,
        environment: LinuxEnvironment,
        profile: RuntimeProfile?,
        onEvent: (PluginScriptEvent) -> Unit,
    ): PluginPageOpen = pluginUiRunner.openPluginPage(plugin, page, environment, profile, onEvent)

    /** Opens a page or a panel for the shared plugin sheet, both as component-model pages. */
    suspend fun openPluginTarget(
        plugin: InstalledPlugin,
        target: PluginUiTarget,
        environment: LinuxEnvironment,
        profile: RuntimeProfile?,
        /** The load's status and progress lines, for the sheet to show while it waits. */
        onEvent: (PluginScriptEvent) -> Unit,
    ): PluginPageOpen = pluginUiRunner.openPluginTarget(plugin, target, environment, profile, onEvent)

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
        /** The submit's status and progress lines while it runs in the background. */
        onEvent: (PluginScriptEvent) -> Unit,
    ): PluginCallResult = pluginUiRunner.sendPluginTarget(plugin, target, environment, profile, component, values, row, onEvent)

    /** A page submit ([pluginPageEvent] as [event]) through the same run dispatch as panels. */
    suspend fun sendPluginPageEvent(
        plugin: InstalledPlugin,
        page: PageContribution,
        environment: LinuxEnvironment,
        profile: RuntimeProfile?,
        event: Map<String, Any?>,
        onEvent: (PluginScriptEvent) -> Unit,
    ): PluginCallResult = pluginUiRunner.sendPluginPageEvent(plugin, page, environment, profile, event, onEvent)

    /**
     * What a dispatched plugin entry still needs the interface to present; the app
     * layer collects [pluginEntryPresentation], acts on it once and clears it.
     */
    val pluginEntryPresentation = MutableStateFlow<PluginEntryPresentation?>(null)

    /**
     * Runs the entry target a launcher shortcut, pinned shortcut or home row asked for
     * ([PluginEntryRequests]). Resolution is fresh — the stored target may predate the
     * last plugin or environment change — and a stale one reports
     * [PluginEntryPresentation.Invalid] instead of dying silently. Script runs wait
     * for their environment the way boot runs do ([PluginEntryRunner]); panels and
     * session runs hand their presentation back through the flow.
     */
    fun dispatchPluginEntry(target: PluginEntryTarget) {
        viewModelScope.launch {
            when (val resolution = PluginEntrySupport.resolve(getApplication(), target)) {
                is PluginEntryResolution.Invalid ->
                    pluginEntryPresentation.value = PluginEntryPresentation.Invalid(resolution.reason)
                is PluginEntryResolution.Ready -> when (val launch = resolution.launch) {
                    is PluginEntryLaunch.Action -> runPluginEntryAction(launch)
                    is PluginEntryLaunch.Panel ->
                        pluginEntryPresentation.value = PluginEntryPresentation.Panel(launch)
                    is PluginEntryLaunch.Page ->
                        pluginEntryPresentation.value = PluginEntryPresentation.Page(launch)
                    is PluginEntryLaunch.Boot ->
                        (target as? PluginEntryTarget.Boot)
                            ?.let { PluginBoot.runEntry(getApplication(), it) }
                }
            }
        }
    }

    /**
     * One entry action end to end: a panel-only action opens the sheet the terminal's
     * More menu uses; a script waits for its environment, then goes through the same
     * run registry terminal actions use, so progress, records and cancellation behave
     * identically. `session` runs report their new session for navigation; `background`
     * runs surface through the registry alone.
     */
    private fun runPluginEntryAction(launch: PluginEntryLaunch.Action) {
        val script = launch.script
        val panel = launch.panel
        when {
            script == null && panel != null ->
                pluginEntryPresentation.value = PluginEntryPresentation.Panel(
                    PluginEntryLaunch.Panel(launch.plugin, launch.environment, panel),
                )
            script != null -> viewModelScope.launch {
                fun failed(result: PluginCallResult) {
                    pluginEntryPresentation.value = PluginEntryPresentation.Failed(
                        result, launch.plugin, launch.actionId, launch.environment,
                    )
                }
                val environment = when (
                    val awaited = PluginEntryRunner.awaitRunning(
                        backend.snapshot, { id -> backend.start(id, RegionCallOrigin.Plugin) }, launch.environment.id,
                    )
                ) {
                    is PluginEntryRunner.AwaitResult.Running -> awaited.environment
                    PluginEntryRunner.AwaitResult.Missing -> {
                        pluginEntryPresentation.value = PluginEntryPresentation.Invalid(
                            PluginEntryInvalidReason.EnvironmentMissing,
                        )
                        return@launch
                    }
                    is PluginEntryRunner.AwaitResult.StartThrew,
                    is PluginEntryRunner.AwaitResult.StartFailed -> {
                        pluginEntryPresentation.value =
                            PluginEntryPresentation.EnvironmentNotStarted(EntryStartFailure.StartFailed)
                        return@launch
                    }
                    PluginEntryRunner.AwaitResult.Exporting -> {
                        pluginEntryPresentation.value =
                            PluginEntryPresentation.EnvironmentNotStarted(EntryStartFailure.Exporting)
                        return@launch
                    }
                    PluginEntryRunner.AwaitResult.TimedOut -> {
                        pluginEntryPresentation.value =
                            PluginEntryPresentation.EnvironmentNotStarted(EntryStartFailure.TimedOut)
                        return@launch
                    }
                }
                val profile = profiles.profiles.value.profileFor(environment)
                val session = backend.snapshot.value.terminals
                    .firstOrNull { it.environmentId == environment.id }
                    ?.let { PluginSessionContext(it.title, environment.id) }
                when (
                    val started = pluginRuns.start(
                        launch.plugin, environment, profile, PluginKind.Action, script,
                        mode = launch.run, title = launch.title, contributionId = launch.actionId,
                        terminal = currentTerminalContext(), session = session,
                    )
                ) {
                    is PluginRunStart.Started -> {
                        if (launch.run == PluginRunMode.Session) {
                            pluginRuns.run(started.runId)?.sessionId?.let { sessionId ->
                                pluginEntryPresentation.value = PluginEntryPresentation.Session(
                                    environment.id, sessionId,
                                )
                            }
                        }
                    }
                    is PluginRunStart.Failed ->
                        failed(PluginCallResult.Failed(started.kind, started.message))
                    PluginRunStart.Unsupported -> failed(PluginCallResult.Unsupported)
                }
            }
        }
    }

    // -- plugin entry points ---------------------------------------------------

    /**
     * The plugin, environment and profile lists every entry flow resolves against,
     * collected once so the offer lists never disagree about what is installed or
     * runnable. [PluginEntrySupport.environmentFlow] already filters out changes
     * resolution cannot see, like session status flips.
     */
    private val pluginEntryInputs = combine(
        PluginEntrySupport.pluginsFlow(application),
        PluginEntrySupport.environmentFlow(application),
        PluginEntrySupport.profilesFlow(application),
    ) { plugins, environments, profiles -> PluginEntryInputs(plugins, environments, profiles) }
        .stateIn(
            viewModelScope,
            SharingStarted.Eagerly,
            PluginEntryInputs(
                plugins = PluginEntrySupport.plugins(application),
                environments = PluginEntrySupport.environments(application),
                profiles = PluginEntrySupport.profiles(application),
            ),
        )

    /** Runnable entry targets the "add to desktop" and home pickers may offer. */
    val pluginEntryOffers: StateFlow<List<PluginEntryOffer>> = combine(pluginEntryInputs, pushedSurfaces) { inputs, pushed ->
        pluginEntryOffersOf(inputs, pushed)
    }.stateIn(
        viewModelScope,
        SharingStarted.Eagerly,
        pluginEntryOffersOf(pluginEntryInputs.value, pushedSurfaces.value),
    )

    /** `onBoot` scripts toggleable per environment; only `background` plugins offer them. */
    val pluginBootOffers: StateFlow<List<PluginBootOffer>> = pluginEntryInputs
        .map { pluginBootOffersOf(it) }
        .stateIn(
            viewModelScope,
            SharingStarted.Eagerly,
            pluginBootOffersOf(pluginEntryInputs.value),
        )

    /** The stored boot-enabled target keys; [setPluginBootEnabled] mutates them. */
    val pluginBootEnabled: StateFlow<Set<String>> = PluginEntryStore.bootEnabled

    /** The target keys behind the confirmed launcher pins. */
    val pluginPinnedKeys: StateFlow<Set<String>> = PluginEntryStore.pins
        .map { pins -> pins.values.mapTo(HashSet()) { it.target.key } }
        .stateIn(
            viewModelScope,
            SharingStarted.Eagerly,
            PluginEntryStore.pins.value.values.mapTo(HashSet()) { it.target.key },
        )

    /** Whether this device's launcher can pin shortcuts at all. */
    val canPinPluginShortcuts: Boolean = PluginEntryShortcuts.canPin(application)

    /** What the last [pinPluginEntry] produced; the page clears it once shown. */
    val pluginPinResult = MutableStateFlow<PluginEntryPinResult?>(null)

    /** The stored home keys in the user's order. */
    val pluginHomeKeys: StateFlow<List<String>> = PluginEntryStore.home

    /** Home rows resolved against live state; rows that went stale stay listed with their reason. */
    val pluginHomeEntries: StateFlow<List<PluginHomeEntry>> = PluginEntryHome.entries

    /** [PluginEntryPlan.offered] over the shared inputs. */
    private fun pluginEntryOffersOf(inputs: PluginEntryInputs, pushed: Map<SurfaceKey, JSONObject>): List<PluginEntryOffer> =
        PluginEntryPlan.offered(
            plugins = inputs.plugins,
            environments = inputs.environments,
            canHostScripts = { PluginEntrySupport.canHostScripts(getApplication(), it) },
            profileFor = { inputs.profiles.profileFor(it) },
            pushed = { plugin -> homeShortcutsOf(pushed, plugin) },
        )

    /** [PluginEntryPlan.bootOffers] over the shared inputs. */
    private fun pluginBootOffersOf(inputs: PluginEntryInputs): List<PluginBootOffer> =
        PluginEntryPlan.bootOffers(
            plugins = inputs.plugins,
            environments = inputs.environments,
            canHostScripts = { PluginEntrySupport.canHostScripts(getApplication(), it) },
            profileFor = { inputs.profiles.profileFor(it) },
        )

    /** Toggles [key]'s boot flag; only boot-target keys are stored. */
    fun setPluginBootEnabled(key: String, enabled: Boolean) {
        PluginEntryStore.setBootEnabled(getApplication(), key, enabled)
    }

    /**
     * Asks the launcher to pin [offer]'s target; the outcome lands on
     * [pluginPinResult] for the page to show once.
     */
    fun pinPluginEntry(offer: PluginEntryOffer) {
        viewModelScope.launch {
            pluginPinResult.value = PluginEntryShortcuts.pin(
                getApplication(), offer.target, offer.shortcut,
            )
        }
    }

    /** Adds [key] to the home list's end, or removes it when [shown] is false. */
    fun setPluginEntryOnHome(key: String, shown: Boolean) {
        if (shown) PluginEntryStore.addHome(getApplication(), key)
        else PluginEntryStore.removeHome(getApplication(), key)
    }

    /** The detail page's task switch; the scheduler reads the same process-wide store. */
    fun setPluginTaskStopped(pluginId: String, taskId: String, stopped: Boolean) {
        PluginTasks.setTaskStopped(getApplication(), pluginId, taskId, stopped)
    }

    /** Bumped on every secret write so the detail page re-reads which secrets are set. */
    val pluginSecretsRevision = MutableStateFlow(0)

    /** The installed plugin's declared secrets with the state of each stored value. */
    fun pluginSecretRows(plugin: InstalledPlugin): List<PluginSecretRow> {
        val declared = plugin.manifest.contributions.secrets
        if (declared.isEmpty()) return emptyList()
        val saved = pluginSecrets.names(plugin.id)
        val unreadable = pluginSecrets.unreadable(plugin.id)
        return declared.map { secret ->
            PluginSecretRow(
                name = secret.name,
                description = secret.description,
                state = when (secret.name) {
                    in saved -> PluginSecretState.Saved
                    in unreadable -> PluginSecretState.Unreadable
                    else -> PluginSecretState.NotSet
                },
            )
        }
    }

    fun savePluginSecret(pluginId: String, name: String, value: String) {
        pluginSecrets.write(pluginId, name, value)
        pluginSecretsRevision.value++
    }

    fun clearPluginSecret(pluginId: String, name: String) {
        pluginSecrets.delete(pluginId, name)
        pluginSecretsRevision.value++
    }

    /** A batch export in flight or finished; [BatchExport.exported] stays null while it runs. */
    val batchExport = MutableStateFlow<BatchExport?>(null)

    /** The multi-select bar's clone batch: its sources and, once it ends, each one's result. */
    val batchClone = MutableStateFlow<BatchClone?>(null)

    /** Clone progress per source environment id, for the batch dialog. */
    val cloneJobs = EnvironmentClones.cloner(getApplication()).states

    /** Clones [environments] one after another into new environments next to them. */
    fun cloneEnvironments(environments: List<LinuxEnvironment>) {
        if (batchClone.value?.results == null && batchClone.value != null) return
        batchClone.value = BatchClone(environments.map { it.id })
        viewModelScope.launch {
            val results = EnvironmentClones.cloner(getApplication()).cloneAll(environments)
            batchClone.value = batchClone.value?.copy(results = results)
        }
    }

    fun cancelClones() = EnvironmentClones.cloner(getApplication()).cancelAll()

    /** The details page's export result, keyed by environment id; consumed once shown. */
    val manifestExport = ManifestExportResults()

    /** Export progress per environment id, shared with the details page's inline indicator. */
    val exportJobs = EnvironmentExports.exporter(getApplication()).states
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyMap())

    /** The Files page and "Send to", on the phone's storage, the environments and SSH hosts. */
    val files = AppFiles(
        app = getApplication(),
        scope = viewModelScope,
        environments = { backend.snapshot.value.environments },
        profiles = { profiles.profiles.value },
        ssh = ssh,
        exportJobs = exportJobs,
        cloneJobs = cloneJobs,
        onShareEnded = { shareRequest.value = null },
    )

    /** Cancels [environmentId]'s running export. */
    fun cancelExport(environmentId: Long) {
        EnvironmentExports.exporter(getApplication()).cancel(environmentId)
    }

    /** Environments mid-delete; the home rows and the details page show progress until the backend answers. */
    private val deletingEnvironmentIdsState = MutableStateFlow<Set<Long>>(emptySet())
    val deletingEnvironmentIds = deletingEnvironmentIdsState.asStateFlow()

    /** A finished environment delete the page layer still has to act on; consumed once shown. */
    val environmentDeleteResult = MutableStateFlow<EnvironmentDeleteResult?>(null)

    /**
     * Deletes and install cancels run on the view model's scope so a rotation cannot
     * interrupt them; [deletingEnvironmentIds] carries the in-flight mark and
     * [environmentDeleteResult] the outcome for the page layer to act on once composition
     * is back.
     */
    fun deleteEnvironment(id: Long) {
        viewModelScope.launch {
            deletingEnvironmentIdsState.value += id
            val deleted = try {
                backend.delete(id)
            } finally {
                deletingEnvironmentIdsState.value -= id
            }
            environmentDeleteResult.value = EnvironmentDeleteResult.Single(deleted)
        }
    }

    fun deleteEnvironments(ids: Set<Long>) {
        viewModelScope.launch {
            deletingEnvironmentIdsState.value += ids
            val deleted = try {
                backend.deleteAll(ids)
            } finally {
                deletingEnvironmentIdsState.value -= ids
            }
            environmentDeleteResult.value = EnvironmentDeleteResult.Batch(deleted)
        }
    }

    /** Cancels a running install; the creation page's cancel button calls it. */
    fun cancelInstall(id: Long) {
        viewModelScope.launch { backend.cancelInstall(id) }
    }

    /**
     * Copies the picked backup into the app's own storage and classifies it; the creation
     * page's review prefills from the inspection and the import pipeline reads the same
     * copy. It must not live in cacheDir — installd purges oversized cache files at any
     * time, which is what used to break large imports mid-flight. Copies nothing claims
     * any more are swept here and once at startup.
     */
    suspend fun probeBackup(uri: Uri): ProbedBackup = withContext(Dispatchers.IO) {
        val context = getApplication<Application>()
        val dir = PickedBackups.dir(context.filesDir)
        dir.mkdirs()
        PickedBackups.sweep(context.filesDir, backend.snapshot.value.environments)
        // A document whose size is known and does not fit is refused before a byte is
        // copied; a provider that reports no size still gets the copy, where a full
        // disk fails the write honestly instead of leaving a truncated pick behind.
        val size = documentSize(context, uri)
        val displayName = documentDisplayName(context, uri)
        if (size != null && size > dir.usableSpace) {
            // Nothing is copied; a refusal never reaches the review page, which is the only
            // reader of the file.
            return@withContext ProbedBackup(BackupInspection.NoSpace, File(dir, "picked-none"), displayName)
        }
        // createTempFile's unique name keeps two picks in the same millisecond from
        // sharing — and overwriting or deleting — one staged copy.
        val file = File.createTempFile("picked-", ".tar", dir)
        val job = coroutineContext
        val copied = try {
            context.contentResolver.openInputStream(uri)?.use { input ->
                file.outputStream().use { output ->
                    val buffer = ByteArray(COPY_BUFFER_BYTES)
                    while (true) {
                        if (!job.isActive) throw CancellationException()
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                    }
                }
            } != null
        } catch (e: CancellationException) {
            // A cancelled pick leaves no partial copy behind either.
            file.delete()
            throw e
        } catch (e: Exception) {
            Log.w(BACKUP_IO_TAG, "could not copy the picked backup into app storage", e)
            false
        }
        if (!copied || file.length() == 0L) {
            file.delete()
            return@withContext ProbedBackup(BackupInspection.Unreadable, file, displayName)
        }
        val compression = BackupProbe.detectCompression(file)
        val inspection = BackupProbe.probe(
            file,
            compression,
            EnvironmentExports.deviceArchProbe(context),
            // The pinned release decides whether a bootstrap-shaped pick imports; without
            // a readable registry such a file simply reads as unsupported.
            bootstrap = TermuxBootstrap.load(context.assets),
        ) {
            if (!job.isActive) throw CancellationException()
        }
        // Only a file that can go on to the review page keeps its copy.
        when (inspection) {
            BackupInspection.Unsupported, BackupInspection.Unreadable, BackupInspection.NoSpace,
            is BackupInspection.ArchMismatch, BackupInspection.BootstrapMismatch -> file.delete()
            is BackupInspection.Distro, is BackupInspection.TermuxEnv, is BackupInspection.Bootstrap -> Unit
        }
        ProbedBackup(inspection, file, displayName.ifBlank { file.name })
    }

    /**
     * Restores the already-copied backup [probed] points at into a new Termux environment named [name] —
     * a backup never overwrites an existing one. Its progress shows on the new
     * environment's card. The copy is claimed under the new environment's id before the
     * job queues: a distro install sharing the file may finish staging and release its own
     * claim while this job waits, and the last release is what deletes the file.
     */
    fun importTermuxBackup(probed: ProbedBackup, name: String) {
        val context = getApplication<Application>()
        val file = probed.file
        val id = backend.createEnvironment(
            Distribution.Termux, name, RuntimeKind.Termux, null, null, null,
        )
        PickedBackups.claimTermux(id, file)
        viewModelScope.launch(Dispatchers.IO) {
            val imports = BackupImportJobs.imports(context)
            val compression = BackupProbe.detectCompression(file)
            val entryPrefix = (probed.inspection as? BackupInspection.TermuxEnv)?.entryPrefix
                ?: TERMUX_FILES_ENTRY_PREFIX
            imports.importTermux(id, file, compression, entryPrefix)
        }
    }

    /**
     * Creates a native Termux environment whose bootstrap installs from the already-copied
     * archive [probed] points at — a bootstrap pick verified against the pinned release.
     * The copy is claimed under the new environment's id like a restore's; the installer
     * stages it into the environment's state directory and every retry reads that copy.
     */
    fun installTermuxBootstrap(probed: ProbedBackup, name: String) {
        val context = getApplication<Application>()
        val file = probed.file
        val id = backend.createEnvironment(
            Distribution.Termux, name, RuntimeKind.Termux, null, null, null,
        )
        PickedBackups.claimTermux(id, file)
        TermuxInstalls.installer(context).installFromFile(id, file)
    }

    /**
     * Exports one environment's real backup package into the SAF document [uri] points at.
     * The environment must be stopped — running sessions would make the tar inconsistent.
     */
    fun exportEnvironment(environmentId: Long, uri: Uri, name: String) {
        val environment = backend.snapshot.value.environments.find { it.id == environmentId }
            ?: run {
                manifestExport.publish(environmentId, ManifestExport.Outcome.WriteFailed)
                return
            }
        // A destination inside the environment's own SAF root lands in the rootfs tar is
        // packing: the growing backup would be packed into itself. Refuse before the
        // document is touched; the page reports it like any other failed export. The
        // picker already created the empty document, so it is removed like any other
        // export that never wrote a byte — and like those, a document that cannot be
        // removed is reported as a write failure so the leftover is not silently kept.
        if (safUriInsideEnvironment(getApplication(), uri, environmentId, tree = false)) {
            val removed = deleteExportDocument(getApplication<Application>().contentResolver, uri)
            manifestExport.publish(
                environmentId,
                if (removed) ManifestExport.Outcome.InvalidTarget else ManifestExport.Outcome.WriteFailed,
            )
            return
        }
        viewModelScope.launch {
            val exporter = EnvironmentExports.exporter(getApplication())
            // An environment that cannot be packed at all is refused before the
            // document is touched; the created empty file is removed like any other
            // export that never wrote a byte — and like those, one that cannot be
            // removed is reported as a write failure so the leftover is not silently kept.
            val exportable = try {
                withContext(Dispatchers.IO) {
                    exporter.canExport(environment, name)
                }
            } catch (e: CancellationException) {
                // The picker already created the empty document; a cancelled check must
                // not leave it behind any more than a cancelled pack may.
                deleteExportDocument(getApplication<Application>().contentResolver, uri)
                throw e
            }
            if (!exportable) {
                val removed = deleteExportDocument(getApplication<Application>().contentResolver, uri)
                manifestExport.publish(
                    environmentId,
                    if (removed) ManifestExport.Outcome.Unsupported else ManifestExport.Outcome.WriteFailed,
                )
                return@launch
            }
            val succeeded = withContext(Dispatchers.IO) {
                val app = getApplication<Application>()
                val resolver = app.contentResolver
                PendingExportDocuments.track(app, uri)
                try {
                    exporter.export(
                        environment = environment,
                        displayName = name,
                        openOutput = {
                            resolver.openOutputStream(uri, "w")
                                ?: throw IOException("provider returned no stream")
                        },
                        deleteOutput = { deleteExportDocument(resolver, uri) },
                    )
                } finally {
                    PendingExportDocuments.settle(app, uri)
                }
            }
            val failed = exporter.states.value[environmentId] as? ExportJob.Failed
            val outcome = when {
                succeeded -> ManifestExport.Outcome.Exported
                failed?.reason == ExportJob.Reason.Cancelled -> ManifestExport.Outcome.Cancelled
                failed?.reason == ExportJob.Reason.Pack -> ManifestExport.Outcome.PackFailed
                failed?.reason == ExportJob.Reason.Unsupported -> ManifestExport.Outcome.Unsupported
                else -> ManifestExport.Outcome.WriteFailed
            }
            manifestExport.publish(environmentId, outcome)
        }
    }

    /**
     * Exports several environments into the SAF folder [treeUri] points at: each gets its own
     * document created inside it, packed one after another so progress stays readable.
     */
    fun exportEnvironments(treeUri: Uri, environments: List<LinuxEnvironment>, names: Map<Long, String>) {
        batchExport.value = BatchExport(environments.size)
        viewModelScope.launch {
            var written = 0
            withContext(Dispatchers.IO) {
                val app = getApplication<Application>()
                val resolver = app.contentResolver
                val exporter = EnvironmentExports.exporter(app)
                // createDocument rejects the bare tree URI OpenDocumentTree returns and
                // the plain /document/ form sits outside the tree grant; the folder has
                // to be addressed through the tree, and handing it the tree form is what
                // made every batch export write nothing.
                val folderUri = exportFolderDocumentUri(treeUri.toString())?.let(Uri::parse)
                if (folderUri == null) {
                    Log.w(BACKUP_IO_TAG, "the picked export folder is not a tree document URI")
                }
                for (environment in environments) {
                    val displayName = names[environment.id]
                        ?: environment.customName
                        ?: getApplication<Application>().getString(environment.distribution.label)
                    // A live filesystem cannot be packed consistently; running environments
                    // are skipped and the result count tells the user what was written. AVF
                    // has no in-guest tar to pack with, and an environment that cannot be
                    // packed at all (no rootfs yet, no tar inside, no su) is skipped the
                    // same way — before a document is even created for it.
                    if (environment.status == EnvironmentStatus.Running ||
                        environment.status == EnvironmentStatus.Starting ||
                        environment.runtime == RuntimeKind.Avf ||
                        // The picked folder can be one environment's own SAF root; packing
                        // that environment into it would feed the backup into itself. The
                        // rest still export into the folder fine — only this one is skipped.
                        safUriInsideEnvironment(app, treeUri, environment.id, tree = true) ||
                        !exporter.canExport(environment, displayName)
                    ) {
                        continue
                    }
                    val doc = folderUri?.let { dir ->
                        try {
                            DocumentsContract.createDocument(
                                resolver, dir,
                                BACKUP_MIME, backupFilename(displayName, environment.runtime),
                            ) ?: throw IOException("provider returned no document")
                        } catch (e: Exception) {
                            Log.w(BACKUP_IO_TAG, "could not create the export document in the picked folder", e)
                            null
                        }
                    }
                    if (doc == null) break
                    PendingExportDocuments.track(app, doc)
                    val ok = try {
                        exporter.export(
                            environment,
                            displayName,
                            openOutput = {
                                resolver.openOutputStream(doc, "w")
                                    ?: throw IOException("provider returned no stream")
                            },
                            deleteOutput = { deleteExportDocument(resolver, doc) },
                        )
                    } finally {
                        PendingExportDocuments.settle(app, doc)
                    }
                    if (!ok) {
                        // An environment that cannot be packed at all (no rootfs yet, no tar
                        // inside, no su) is skipped like a running one; a real write failure
                        // stops the batch so the rest is not silently dropped.
                        val failed = exporter.states.value[environment.id] as? ExportJob.Failed
                        if (failed?.reason != ExportJob.Reason.Unsupported) break
                        continue
                    }
                    written++
                }
            }
            batchExport.value = BatchExport(environments.size, written)
        }
    }

    /** The host whose silent connect is in flight; its row shows it and swallows repeat taps. */
    val sshConnectingId = MutableStateFlow<String?>(null)

    /** What a connect attempt produced; the page opens the session or shows the sign-in dialog. */
    val sshConnectResult = MutableStateFlow<SshConnectResult?>(null)

    /**
     * The entry point for connecting from a host row or a shortcut: a host without a trusted
     * key can only end at the sign-in dialog, and a host whose sign-in method is incomplete
     * goes back to the editor first.
     */
    fun connectSsh(hostId: String) {
        val host = ssh.snapshot.value.hosts.find { it.id == hostId } ?: return
        when {
            !host.authentication.isReady ->
                sshConnectResult.value = SshConnectResult.EditHost(hostId)
            host.hostKey == null ->
                sshConnectResult.value = SshConnectResult.SignIn(hostId)
            else -> openSsh(hostId, fallbackToSignIn = true)
        }
    }

    /** Starts sign-in for [host]; the flow drives the dialog's steps. */
    fun beginSshAuth(host: SshHost) {
        // Only one attempt runs at a time; a stale one would keep connecting unseen.
        sshAuthFlow.value?.cancel()
        sshAuthHostId = host.id
        sshAuthFlow.value = ssh.beginAuth(host)
    }

    /**
     * The interactive half of a reconnect: sign in again for [host] and swap the connection
     * into [sessionId] when it succeeds, keeping the session's screen and history.
     */
    fun beginSshReauth(host: SshHost, sessionId: String) {
        sshAuthFlow.value?.cancel()
        sshAuthHostId = host.id
        sshAuthFlow.value = ssh.beginAuth(host, sessionId)
    }

    /** Ends the attempt and drops the flow; safe to call when nothing is running. */
    fun clearSshAuth() {
        sshAuthFlow.value?.cancel()
        sshAuthFlow.value = null
        sshAuthHostId = null
    }

    /**
     * A silent connect on the view model's scope so rotation cannot cancel it; the result
     * arrives through [sshConnectResult]. [fallbackToSignIn] is for first connects and new
     * sessions, where a failed silent connect should surface the dialog; after sign-in it
     * only reports success.
     */
    fun openSsh(hostId: String, fallbackToSignIn: Boolean) {
        if (sshConnectingId.value == hostId) return
        sshConnectingId.value = hostId
        viewModelScope.launch {
            try {
                val sessionId = ssh.open(hostId)
                sshConnectResult.value = when {
                    sessionId != null -> SshConnectResult.Opened(sessionId)
                    fallbackToSignIn -> SshConnectResult.SignIn(hostId)
                    else -> null
                }
            } finally {
                if (sshConnectingId.value == hostId) sshConnectingId.value = null
            }
        }
    }

    /**
     * Deletes the SSH host [hostId]: the backend closes its sessions and drops everything
     * keyed to it — trusted host key, remembered password, pending sign-in. The host, its
     * sessions and the workspace entries they kept leave the lists through the same flows
     * a manual close uses, so the home, sessions and shortcut state need no second step.
     * A sign-in attempt aimed at the host ends first so a connection completing mid-delete
     * cannot slip a pending connection past the backend's sweep.
     */
    fun deleteSshHost(hostId: String) {
        if (sshAuthHostId == hostId) clearSshAuth()
        if (sshReauthRequest.value?.hostId == hostId) sshReauthRequest.value = null
        ssh.delete(hostId)
    }

    /**
     * Connects [session]'s terminal to its process. Getting the process can spawn it — the
     * launch spec reads the rootfs and writes the session's stand-in files, then the engine
     * forks — so it runs off the main thread: done there it froze the terminal page's
     * entrance on every first start.
     */
    suspend fun attachTerminal(
        session: TerminalSession,
        environment: LinuxEnvironment,
        profile: RuntimeProfile?,
        colors: PluginTerminalColors,
    ) {
        val key = session.id.toString()
        // The person's open goes through session.open@1; the AI's, MCP's and plugin runs' do not.
        val transport = withContext(Dispatchers.IO) { sessions.open(session, environment, profile, RegionCallOrigin.Person) }
        if (transport != null) {
            workspace.attachWithRuntime(key, transport, colors)
        } else {
            // The environment's files are not on this device: the tab shows the session ended.
            workspace.attach(key, RealSessions.endedTransport())
        }
    }

    /** Opens [session] again after a plugin cancelled its open; the plugins get to answer afresh. */
    fun retrySessionOpen(
        session: TerminalSession,
        environment: LinuxEnvironment,
        profile: RuntimeProfile?,
        colors: PluginTerminalColors,
    ) {
        viewModelScope.launch {
            if (sessions.reopen(session.id)) attachTerminal(session, environment, profile, colors)
        }
    }

    /**
     * The transport an SSH session attaches: the session host's wrapper for a live session —
     * which survives reconnects — or an already-ended transport once the session is gone.
     */
    fun attachSshTerminal(sessionId: String) {
        val transport = ssh.transport(sessionId)
        if (transport != null) {
            workspace.attach(sessionId, transport)
        } else {
            workspace.attach(sessionId, RealSessions.endedTransport())
        }
    }

    /**
     * Writes a terminal-settings change a plugin asked for, after the person confirmed it:
     * colors become the custom scheme (and the selected one), extra keys the layout applied over
     * the `extra-keys` property, the font size the terminal's own setting.
     */
    fun applyTerminalChange(change: PluginTerminalApply) {
        change.colorScheme?.let { colors ->
            plugins.setCustomColors(colors)
            plugins.selectColorScheme(BuiltInSchemes.CUSTOM_KEY)
        }
        change.extraKeys?.let(plugins::applyKeyLayout)
        change.fontSize?.let(plugins::setFontSize)
    }

    /**
     * Checks an `environment` response and builds what the person confirms. The shells are
     * read only when the response asks for a login shell: that is a call into the guest.
     */
    suspend fun planPluginEnvironment(
        plugin: InstalledPlugin,
        environment: LinuxEnvironment,
        change: PluginEnvironmentChange,
    ): PluginEnvironmentPlanResult {
        // The environment as it is now: the response may be minutes old by the time it is read.
        val current = backend.snapshot.value.environments.firstOrNull { it.id == environment.id }
            ?: return PluginEnvironmentPlanResult.Invalid("environment ${environment.id} is gone")
        val wantsShell = change.loginShell != null
        return planPluginEnvironmentChange(
            plugin, plugin.manifest.name.resolve(uiLocaleTag(getApplication())), current, change, profiles.profiles.value, profiles::newId,
            currentShell = if (wantsShell) backend.loginShell(current.id) else null,
            availableShells = if (wantsShell) backend.availableShells(current.id) else null,
        )
    }

    /**
     * Writes a confirmed plan: the name, then the configuration (saved first when new), then
     * the login shell. False when a part could not be stored; parts written before it stay.
     */
    suspend fun applyPluginEnvironment(plan: PluginEnvironmentPlan): Boolean =
        writePluginEnvironmentPlan(
            plan,
            object : PluginEnvironmentWriter {
                override fun rename(id: Long, name: String) = backend.rename(id, name)
                override fun clearName(id: Long) = backend.clearName(id)
                override fun saveProfile(profile: RuntimeProfile): Boolean {
                    if (profiles.storedProfilesUnreadable.value) return false
                    profiles.save(profile)
                    return true
                }
                override fun setProfile(id: Long, profileId: String) = backend.setProfile(id, profileId)
                override suspend fun setLoginShell(id: Long, shell: String) = backend.setLoginShell(id, shell)
            },
        )

    /** The terminal colors in effect right now; gaps in a `.termux` colors file fill from these. */
    private fun terminalColors() = BuiltInSchemes.resolve(
        plugins.colorSelection.value, colorSchemes.value, plugins.customColors.value,
    )

    private fun currentTerminalContext(): PluginTerminalContext {
        val selection = plugins.keySelection.value
        val layoutRows = plugins.appliedKeyLayout.value
            ?: keyLayouts.value
                .firstOrNull { "${it.pluginId}/${it.contributionId}" == selection }
                ?.rows
            ?: emptyList()
        return PluginTerminalContext(
            colorScheme = terminalColors(),
            extraKeys = layoutRows,
            fontSize = plugins.fontSize.value,
            cursorBlink = plugins.cursorBlink.value,
            scrollbackLines = plugins.scrollbackLines.value,
            bellVibrate = bellVibrate.value,
        )
    }

    /** Set from a launcher shortcut's intent; the app performs it once and clears it. */
    val shortcutRequest = MutableStateFlow<ShortcutRequest?>(null)

    /**
     * A `.ztplugin` package an external app asked to open through ACTION_VIEW; the app
     * routes it to the same import confirm page the file picker uses, once and then clears it.
     */
    val pluginOpenRequest = MutableStateFlow<Uri?>(null)

    /**
     * Files shared into the app via ACTION_SEND or ACTION_SEND_MULTIPLE; the UI consumes this
     * once to ask which directory to write them to and then clears it.
     */
    val shareRequest = MutableStateFlow<SharedFiles?>(null)

    override fun onCleared() {
        // The workspace's runtimes and agents die with the view model; sessions themselves are
        // process-level and keep running, so their transports are released, not closed.
        workspace.releaseAll()
        // A sign-in that connected but was never opened would leak its connection otherwise.
        ssh.dispose()
        // The Files page's SFTP connections and su processes belong to this view model.
        files.closePage()
        files.clearSendTarget()
        super.onCleared()
    }

    /**
     * The runtime checks the creation and edit screens show, from the real device probe.
     */
    val runtimeChecks = RuntimeProbes.probe(application).checks
        .stateIn(viewModelScope, SharingStarted.Eagerly, RuntimeChecks(chrootNg = RuntimeSupport.Checking, chroot = RuntimeSupport.Checking))

    /**
     * Asks the device for root on behalf of the chroot runtime — the creation and edit screens
     * call it when the option is picked while unasked or refused.
     */
    fun requestRoot() {
        viewModelScope.launch { RuntimeProbes.probe(getApplication()).requestRoot() }
    }
}

/** A batch export in flight or finished; [exported] stays null while it runs. */
internal data class BatchExport(val requested: Int, val exported: Int? = null)

/**
 * A clone batch: [sourceIds] in selection order, [results] once every clone has ended.
 * [hidden] is the person sending the progress behind the page; the results show regardless.
 */
internal data class BatchClone(
    val sourceIds: List<Long>,
    val results: List<EnvironmentClone>? = null,
    val hidden: Boolean = false,
)

/** What a finished environment delete asks the page layer to do; consumed once shown. */
internal sealed interface EnvironmentDeleteResult {
    /** One environment's delete finished; [deleted] is the backend's answer. */
    data class Single(val deleted: Boolean) : EnvironmentDeleteResult
    /** A batch delete finished; [deleted] says whether every requested id was removed. */
    data class Batch(val deleted: Boolean) : EnvironmentDeleteResult
}

/** A `.ztplugin` copy picked or handed over by another app: ready for the confirm page, or failed. */
internal sealed interface PluginPickResult {
    data class Ready(val file: File) : PluginPickResult
    data object Failed : PluginPickResult
}

/** The plugin, environment and profile snapshot the entry flows resolve against. */
private data class PluginEntryInputs(
    val plugins: List<InstalledPlugin>,
    val environments: List<LinuxEnvironment>,
    val profiles: List<RuntimeProfile>,
)

/**
 * What a dispatched plugin entry still needs the interface to present: the panel
 * sheet to show, the session to navigate to, the failure to explain, or the
 * resolution that went stale. Single-slot like the request it answers.
 */
internal sealed interface PluginEntryPresentation {
    /** Show [launch]'s panel sheet. */
    data class Panel(val launch: PluginEntryLaunch.Panel) : PluginEntryPresentation

    /** Show [launch]'s page sheet. */
    data class Page(val launch: PluginEntryLaunch.Page) : PluginEntryPresentation

    /** Navigate to the terminal session a `session`-mode run opened. */
    data class Session(val environmentId: Long, val sessionId: Long) : PluginEntryPresentation

    /** The run could not start or failed; [result] feeds the same dialog actions use. */
    data class Failed(
        val result: PluginCallResult,
        val plugin: InstalledPlugin? = null,
        val contributionId: String? = null,
        val environment: LinuxEnvironment? = null,
    ) : PluginEntryPresentation

    /** The target no longer resolves; [reason] picks the destination to land on. */
    data class Invalid(val reason: PluginEntryInvalidReason) : PluginEntryPresentation

    /**
     * The entry's environment never got running, so nothing of the plugin ran: said as
     * the environment's problem, not dressed up as a plugin script failure.
     */
    data class EnvironmentNotStarted(val reason: EntryStartFailure) : PluginEntryPresentation
}

/** Why an entry's environment was not running when the entry needed it. */
internal enum class EntryStartFailure { StartFailed, Exporting, TimedOut }

/**
 * The document URI of the folder a picked tree URI points at, expressed through the
 * tree: content://<authority>/tree/<docId>/document/<docId>. DocumentsContract
 * .createDocument needs a document URI — the bare tree form is rejected provider-side
 * with "Invalid URI", which is what made every batch export report "Exported 0 of N" —
 * and the tree grant only covers URIs under /tree/, so the plain
 * /document/<docId> form is denied as well. The tree-document form satisfies both:
 * getDocumentId resolves the folder and the prefix grant reaches it. This builds the
 * same URI DocumentsContract.buildDocumentUriUsingTree(treeUri, treeDocId) would.
 * Null for anything that is not a content tree URI carrying exactly one encoded
 * docId segment.
 */
internal fun exportFolderDocumentUri(treeUri: String): String? {
    val prefix = "content://"
    if (!treeUri.startsWith(prefix)) return null
    val rest = treeUri.removePrefix(prefix)
    val authority = rest.substringBefore('/')
    if (authority.isEmpty() || authority == rest) return null
    val path = rest.substringAfter('/').substringBefore('?').substringBefore('#')
    if (!path.startsWith("tree/")) return null
    val docId = path.removePrefix("tree/")
    // A real tree URI's docId is one percent-encoded segment; a literal '/' means the
    // path is not the form OpenDocumentTree returns.
    if (docId.isEmpty() || '/' in docId) return null
    return "$prefix$authority/tree/$docId/document/$docId"
}

/** What a connect attempt produced; the page opens the session, signs in, or edits the host. */
internal sealed interface SshConnectResult {
    data class Opened(val sessionId: String) : SshConnectResult
    data class SignIn(val hostId: String) : SshConnectResult
    data class EditHost(val hostId: String) : SshConnectResult
}

private const val REPAIR_RUN_LIMIT = 100
private const val REPAIR_REPORT_RECORDS = 5
private const val COPY_BUFFER_BYTES = 64 * 1024

private const val BACKUP_IO_TAG = "BackupIO"

/** How often a session's plugin marks are read again for the counts no flow announces. */
private const val SESSION_MARKS_REFRESH_MS = 1_000L
