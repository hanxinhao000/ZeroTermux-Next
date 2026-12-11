package dev.zerotermux.app

import android.app.Application
import android.net.Uri
import dev.zerotermux.common.documentDisplayName
import dev.zerotermux.environment.data.BackupProbe
import dev.zerotermux.environment.data.BackupImportJobs
import dev.zerotermux.environment.ProbedBackup
import dev.zerotermux.environment.BackupInspection
import android.provider.DocumentsContract
import dev.zerotermux.R
import android.content.Context
import androidx.core.content.edit
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.zerotermux.ai.data.AiBackends
import dev.zerotermux.ai.data.AiKeyStore
import dev.zerotermux.ai.data.AiSettingsStore
import dev.zerotermux.ai.data.RealAi
import dev.zerotermux.catalog.CatalogState
import dev.zerotermux.catalog.PluginItem
import dev.zerotermux.catalog.data.CatalogRepository
import dev.zerotermux.download.DownloadSite
import dev.zerotermux.download.data.NetworkMonitor
import dev.zerotermux.environment.Distribution
import dev.zerotermux.environment.EnvironmentStatus
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.BACKUP_MIME
import dev.zerotermux.environment.ExportJob
import dev.zerotermux.environment.ManifestExport
import dev.zerotermux.environment.RuntimeKind
import dev.zerotermux.environment.RuntimeProfile
import dev.zerotermux.environment.backupFilename
import dev.zerotermux.environment.data.EnvironmentExports
import dev.zerotermux.environment.data.ManifestExportResults
import dev.zerotermux.environment.data.PickedBackups
import dev.zerotermux.environment.data.PendingExportDocuments
import dev.zerotermux.environment.data.deleteExportDocument
import dev.zerotermux.environment.data.safUriInsideEnvironment
import dev.zerotermux.environment.label
import dev.zerotermux.plugins.InstalledPlugin
import dev.zerotermux.plugins.PanelContribution
import dev.zerotermux.plugins.PluginCallResult
import dev.zerotermux.plugins.PluginEntry
import dev.zerotermux.plugins.PluginKind
import dev.zerotermux.plugins.PluginResponse
import dev.zerotermux.plugins.PluginRunMode
import dev.zerotermux.plugins.PluginRunResult
import dev.zerotermux.plugins.PluginRunStart
import dev.zerotermux.plugins.TerminalActionContribution
import dev.zerotermux.settings.Destination
import dev.zerotermux.settings.data.AppLanguages
import dev.zerotermux.settings.data.PermissionReminders
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import dev.zerotermux.common.ThemeColor
import dev.zerotermux.common.ThemeMode
import dev.zerotermux.common.supportsSystemColors
import dev.zerotermux.common.MotionScale
import dev.zerotermux.environment.RuntimeSupport
import dev.zerotermux.environment.TerminalSession
import dev.zerotermux.environment.data.ChrootLeave
import dev.zerotermux.environment.data.EnvironmentBackend
import dev.zerotermux.environment.data.EnvironmentListing
import dev.zerotermux.environment.data.MockData
import dev.zerotermux.environment.data.RootfsInstalls
import dev.zerotermux.environment.RuntimeProfileActions
import dev.zerotermux.environment.data.MockRuntimeProbe
import dev.zerotermux.environment.RuntimeChecks
import dev.zerotermux.environment.data.RuntimeProfiles
import dev.zerotermux.environment.data.RuntimeProbes
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import dev.zerotermux.plugins.data.PluginCatalog
import dev.zerotermux.plugins.data.PluginHosts
import dev.zerotermux.plugins.data.PluginPackageDownloads
import dev.zerotermux.plugins.data.PluginRuntime
import dev.zerotermux.plugins.data.PluginTasks
import dev.zerotermux.report.ProblemReportDraft
import dev.zerotermux.report.ProblemReportSession
import dev.zerotermux.report.SendState
import dev.zerotermux.report.data.ProblemReportService
import dev.zerotermux.report.data.SendResult
import dev.zerotermux.report.parseProblemReport
import dev.zerotermux.report.toJson
import dev.zerotermux.settings.AppearanceSettings
import dev.zerotermux.settings.HomeDisplaySettings
import dev.zerotermux.settings.NavigationSettings
import dev.zerotermux.ssh.SshConnection
import dev.zerotermux.ssh.SshHost
import dev.zerotermux.ssh.SshKeyActions
import dev.zerotermux.ssh.data.MockSshAuthenticator
import dev.zerotermux.ssh.data.MockSshBackend
import dev.zerotermux.ssh.data.RealSshBackend
import dev.zerotermux.ssh.data.SshBackends
import dev.zerotermux.ssh.data.SshKeyStore
import dev.zerotermux.ssh.data.importSshKey
import dev.zerotermux.sync.SyncAppConfig
import dev.zerotermux.sync.data.AndroidSyncSecrets
import dev.zerotermux.sync.data.LocalSyncSettings
import dev.zerotermux.sync.data.SyncBaselineStore
import dev.zerotermux.sync.data.SyncService
import dev.zerotermux.sync.data.SyncSnapshotStore
import dev.zerotermux.terminal.BuiltInSchemes
import dev.zerotermux.terminal.TerminalTransport
import dev.zerotermux.terminal.TerminalWorkspace
import dev.zerotermux.terminal.data.MockShellTransport
import dev.zerotermux.terminal.data.RealSessions
import dev.zerotermux.terminal.data.TermuxConfigResult
import dev.zerotermux.terminal.data.hasTermuxConfig
import dev.zerotermux.terminal.data.mockShellIdentity
import dev.zerotermux.terminal.data.readTermuxConfig
import dev.zerotermux.terminal.data.termuxConfigDir
import dev.zerotermux.terminal.workspaceSessionKeys
import dev.zerotermux.ai.data.MockAiAgent
import dev.zerotermux.environment.data.loginShellSaveFails

internal class PrototypeViewModel(application: Application) : AndroidViewModel(application) {
    private val listing = EnvironmentListing.backend(application)
    val backend: EnvironmentBackend = listing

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
    val catalogRepository = CatalogRepository(
        cacheDir = File(application.cacheDir, "catalog"),
        scope = viewModelScope,
        sites = DownloadSite.all(application),
    )
    /** Rootfs download/install progress per environment id, shared with the environment backend. */
    val rootfsInstalls = RootfsInstalls.installer(application)
    /** The mock probe's download-interrupt fault; the creation page reads it while mock data is on. */
    val downloadInterrupted: StateFlow<Boolean> = MockRuntimeProbe.downloadInterrupted
    val sshKeys = SshKeyStore(
        application.getSharedPreferences("ssh_keys", Context.MODE_PRIVATE),
        showExamples = backend.snapshot.value.showExamples,
    )
    /** The key screens' actions, wired to the store and the mock authenticator. */
    val keyActions = SshKeyActions(
        generate = sshKeys::generateKey,
        import = { uri, passphrase -> importSshKey(application, sshKeys, uri, passphrase) },
        registerSecurityKey = sshKeys::registerSecurityKey,
        authenticator = MockSshAuthenticator,
    )
    /** Example hosts and sessions go to the mock; hosts the person added connect for real. */
    val ssh = SshBackends(
        mock = MockSshBackend(showExamples = backend.snapshot.value.showExamples, scope = viewModelScope),
        real = RealSshBackend(application, sshKeys, viewModelScope),
        scope = viewModelScope,
    )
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
    val pluginRuntime = PluginRuntime(application)
    /** Plugin background-task states by plugin id, for the detail page's task section. */
    val pluginTasks = PluginTasks.states
    /** The built-in example plugins the market merges in while mock data is on. */
    val pluginCatalog = PluginCatalog
    val profiles = RuntimeProfiles.store(
        application,
        showExamples = backend.snapshot.value.showExamples,
    )
    val profileActions = RuntimeProfileActions(
        save = profiles::save,
        delete = { id ->
            profiles.delete(id)
            backend.forgetProfile(id)
        },
        newId = profiles::newId,
    )
    val aiKeys = AiKeyStore(application.getSharedPreferences("ai", Context.MODE_PRIVATE))
    val ai = AiSettingsStore(application.getSharedPreferences("ai", Context.MODE_PRIVATE), aiKeys)
    /** The assistant's backend: real requests, or the mocks while the mock-data switch is on. */
    val aiClient = AiBackends(
        mockData = MockData.settings(application).enabled,
        real = RealAi(aiKeys, ai.settings),
    )
    val permissionReminders = PermissionReminders(
        application.getSharedPreferences("permissions", Context.MODE_PRIVATE),
    )
    val sync = LocalSyncSettings(application.getSharedPreferences("sync_config", Context.MODE_PRIVATE))
    /** Sync secrets (WebDAV password, Workers token) sealed like SSH key material, never in config. */
    val syncSecrets = AndroidSyncSecrets(application.getSharedPreferences("sync_secrets", Context.MODE_PRIVATE))
    /** The last exchanged sync content per destination and the pre-overwrite backups. */
    private val syncBaseline = SyncBaselineStore(File(application.filesDir, "sync-baselines"))
    private val syncSnapshots = SyncSnapshotStore(File(application.filesDir, "sync-snapshots"))
    val syncService = SyncService(
        settings = sync,
        secrets = syncSecrets,
        keyStore = sshKeys,
        scope = viewModelScope,
        exportConfig = { exportSyncConfig() },
        importConfig = { applySyncConfig(it) },
        baselineStore = syncBaseline,
        snapshotStore = syncSnapshots,
    )
    /** The process-lived session host the environment backend and the service share. */
    private val sessions = RealSessions.host(application)
    /**
     * User-triggered plugin runs (protocol 2 `run`): background processes and session
     * launches registered app-wide so closing the panel or page does not stop them.
     */
    val pluginRuns = PluginRuns(
        application, viewModelScope, pluginRuntime, backend, sessions,
    ) { session, environment, profile -> terminalTransport(session, environment, profile) }
    /** Each terminal session's command line and AI, kept here so they survive the terminal page. */
    val workspace = TerminalWorkspace(
        viewModelScope,
        screenTextEnabled = { ai.settings.value.ready },
        cursorBlinkEnabled = { plugins.cursorBlink.value },
        scrollbackLines = { plugins.scrollbackLines.value },
    ).also { workspace ->
        // An SSH session only takes the AI's input while its link is up; a dropped link means
        // the remote shell and whatever it ran are gone. Local sessions report through exitStatus.
        workspace.linkAlive = { key ->
            val session = ssh.snapshot.value.sessions.find { it.id == key }
            session == null || session.connection == SshConnection.Connected
        }
    }
    /** Problem reports: crash capture, the pending-report file and the upload (doc/runtime.md). */
    val problemReports = ProblemReportService(application) { reportSensitiveValues() }

    init {
        problemReports.installCrashHandler()
        PluginTasks.start(application)
        // The shared store always builds without examples; the market's example installs
        // follow the mock-data switch exactly as the old per-view-model store did.
        plugins.setExamples(backend.snapshot.value.showExamples)
        // Sessions can leave the lists without the terminal's close action: stopping or
        // deleting an environment, switching example data, an SSH session going away.
        // Whatever they kept goes too; dormant sessions keep theirs.
        viewModelScope.launch {
            combine(
                listing.openSessions,
                ssh.snapshot.map { it.sessions },
            ) { open, sshSessions ->
                workspaceSessionKeys(open.active, open.dormant, sshSessions)
            }.distinctUntilChanged()
                .collect { workspace.retain(it) }
        }
        // The cursor-blink toggle reaches every live emulator at once; sessions opened
        // later pick the preference up when their runtime starts.
        viewModelScope.launch { plugins.cursorBlink.collect { workspace.applyCursorBlink() } }
    }

    private val reportSessionState = MutableStateFlow<ProblemReportSession?>(null)
    val reportSession = reportSessionState.asStateFlow()

    private val preferences = application.getSharedPreferences("appearance", Context.MODE_PRIVATE)
    private val savedMode = preferences.getString("mode", null)
    private val savedColor = preferences.getString("color", null)
    private val appearanceState = MutableStateFlow(
        AppearanceSettings(
            mode = ThemeMode.entries.firstOrNull { it.name == savedMode } ?: ThemeMode.System,
            color = ThemeColor.entries.firstOrNull {
                it.name == savedColor && (it != ThemeColor.System || supportsSystemColors)
            } ?: if (supportsSystemColors) ThemeColor.System else ThemeColor.Blue,
        ),
    )
    val appearance = appearanceState.asStateFlow()

    /**
     * Whether a back swipe previews the page it returns to. Off by default; it is a matter of
     * taste and of the device, so it stays on this device and is not synced.
     */
    private val predictiveBackState = MutableStateFlow(preferences.getBoolean(KEY_PREDICTIVE_BACK, false))
    val predictiveBack = predictiveBackState.asStateFlow()

    /** How long transitions run, from the Interface and behavior page; kept on this device. */
    private val motionScaleState = MutableStateFlow(
        preferences.getFloat(KEY_MOTION_SCALE, 1f).takeIf { it in MotionScale.CHOICES } ?: 1f,
    ).also { MotionScale.factor = it.value }
    val motionScale = motionScaleState.asStateFlow()

    fun setMotionScale(factor: Float) {
        motionScaleState.value = factor
        MotionScale.factor = factor
        preferences.edit { putFloat(KEY_MOTION_SCALE, factor) }
    }

    fun setPredictiveBack(enabled: Boolean) {
        predictiveBackState.value = enabled
        preferences.edit { putBoolean(KEY_PREDICTIVE_BACK, enabled) }
    }
    private val navigationState = MutableStateFlow(
        NavigationSettings(
            startPage = Destination.entries.firstOrNull {
                it.name == preferences.getString("start_page", null)
            } ?: Destination.Environments,
            home = HomeDisplaySettings(
                // Older saves could hide both groups; one group always stays visible now.
                showLocal = preferences.getBoolean("home_local", true) ||
                    !preferences.getBoolean("home_ssh", true),
                showSsh = preferences.getBoolean("home_ssh", true),
                sshFirst = preferences.getBoolean("home_ssh_first", false),
            ),
        ),
    )
    val navigation = navigationState.asStateFlow()

    // The first run ends once; until then the app opens on it, statement included.
    private val onboardedState = MutableStateFlow(preferences.getBoolean("onboarded", false))
    val onboarded = onboardedState.asStateFlow()

    fun finishOnboarding() {
        onboardedState.value = true
        preferences.edit { putBoolean("onboarded", true) }
    }

    fun setAppearance(settings: AppearanceSettings) {
        appearanceState.value = settings
        preferences.edit {
            putString("mode", settings.mode.name)
            putString("color", settings.color.name)
        }
    }

    fun setNavigation(settings: NavigationSettings) {
        navigationState.value = settings
        preferences.edit {
            putString("start_page", settings.startPage.name)
            putBoolean("home_local", settings.home.showLocal)
            putBoolean("home_ssh", settings.home.showSsh)
            putBoolean("home_ssh_first", settings.home.sshFirst)
        }
    }

    /** The debug-tools switch letting chroot environments move back to PRoot or chroot-ng. */
    private val chrootLeave = ChrootLeave.settings(application)
    val chrootCanLeave: StateFlow<Boolean> = chrootLeave.enabled

    fun setChrootCanLeave(leave: Boolean) = chrootLeave.setEnabled(leave)

    /** One switch for all example data: environments, sessions, SSH hosts and plugins. */
    fun setExamples(show: Boolean) {
        backend.resetExamples(show)
        ssh.setExamples(show)
        plugins.setExamples(show)
        profiles.setExamples(show)
        sshKeys.setExamples(show)
        syncService.setExamples(show)
    }

    /**
     * The debug page's switches for the mock backends, in the order shown. Each lives in its mock
     * so the page always shows what the mock does; they last until the process ends.
     */
    val debugSwitches: List<Pair<Int, MutableStateFlow<Boolean>>> = listOf(
        R.string.debug_key_not_responding to MockSshAuthenticator.keyNotResponding,
        R.string.debug_reject_secrets to MockSshAuthenticator.rejectSecrets,
        R.string.debug_host_key_changed to MockSshAuthenticator.hostKeyChanged,
        R.string.debug_ask_questions to MockSshAuthenticator.askQuestions,
        R.string.debug_network_down to ssh.networkDown,
        R.string.debug_device_no_chroot_ng to MockRuntimeProbe.chrootNgDeviceUnsupported,
        R.string.debug_environment_no_chroot_ng to MockRuntimeProbe.chrootNgEnvironmentUnsupported,
        R.string.debug_rooted to MockRuntimeProbe.rooted,
        R.string.debug_root_manager_needs_grant to MockRuntimeProbe.rootManagerNeedsGrant,
        R.string.debug_device_no_chroot to MockRuntimeProbe.chrootDeviceUnsupported,
        R.string.debug_environment_no_chroot to MockRuntimeProbe.chrootEnvironmentUnsupported,
        R.string.debug_not_responding to MockRuntimeProbe.notResponding,
        R.string.debug_download_interrupted to MockRuntimeProbe.downloadInterrupted,
        R.string.debug_sync_service_error to ReportExamples.syncServiceError,
        R.string.debug_records_unreadable to ReportExamples.recordsUnreadable,
        R.string.debug_login_shell_fails to loginShellSaveFails,
        R.string.debug_ai_unreadable to MockAiAgent.answersUnreadable,
    )

    /** Deleting a key also clears it from the hosts and the SFTP sync that used it. */
    fun deleteKey(id: String) {
        sshKeys.delete(id)
        ssh.forgetKey(id)
        sync.configuration.value?.takeIf { it.authentication.keyId == id }?.let {
            sync.save(it.copy(authentication = it.authentication.copy(keyId = null)))
        }
    }

    /** Everything a sync file's `config.json` carries, gathered from the live stores. */
    private fun exportSyncConfig() = SyncAppConfig(
        sshHostsJson = ssh.exportHosts(),
        runtimeProfilesJson = profiles.exportJson(),
        plugins = plugins.exportSync(),
        appearance = appearance.value,
        navigation = navigation.value,
        language = AppLanguages.current(getApplication()),
    )

    /** Applies a restored `config.json`; sections absent from it stay untouched. */
    private suspend fun applySyncConfig(config: SyncAppConfig) {
        config.sshHostsJson?.let(ssh::importHosts)
        config.runtimeProfilesJson?.let(profiles::importJson)
        config.plugins?.let { plugins.applySynced(it) }
        config.appearance?.let(::setAppearance)
        config.navigation?.let(::setNavigation)
        config.language?.let { AppLanguages.apply(getApplication(), it) }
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
        val item = (catalogRepository.state.value as? CatalogState.Ready)
            ?.catalog?.items?.filterIsInstance<PluginItem>()
            ?.firstOrNull { it.id == pluginId }
            ?: return
        pluginDownloads.start(item.toPackageRequest(installScope))
    }

    /**
     * A market install routes by source: a catalog plugin downloads and verifies its package
     * first — a scope covering every environment the entry applies to means no restriction —
     * while an example plugin installs directly.
     */
    fun installPlugin(entry: PluginEntry, environments: Set<Long>?) {
        val catalogEntry = (catalogRepository.state.value as? CatalogState.Ready)
            ?.catalog?.items?.filterIsInstance<PluginItem>()
            ?.any { it.id == entry.id } == true
        if (catalogEntry) {
            val applicable = entry.applicableEnvironmentIds(backend.snapshot.value.environments)
            installCatalogPlugin(entry.id, environments?.takeIf { it != applicable })
        } else {
            PluginCatalog.find { it.id == entry.id }?.let { plugins.install(it, environments) }
        }
    }

    /** A terminal plugin action's outcome; the terminal page shows it once and clears it. */
    val pluginActionResult = MutableStateFlow<PluginCallResult?>(null)

    /**
     * Runs a terminal action's script contribution: `background` goes through the run
     * registry and this suspends for its outcome; `session` opens a terminal session and
     * returns at once — the session itself is the result the person watches.
     */
    fun runPluginAction(
        plugin: InstalledPlugin,
        environment: LinuxEnvironment,
        profile: RuntimeProfile?,
        action: TerminalActionContribution,
    ) {
        val script = action.script ?: return
        viewModelScope.launch {
            pluginActionResult.value = when (action.run) {
                PluginRunMode.Session -> when (
                    val started = pluginRuns.start(
                        plugin, environment, profile, PluginKind.Action, script,
                        mode = PluginRunMode.Session, title = action.title, contributionId = action.id,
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
                        mode = PluginRunMode.Background, title = action.title, contributionId = action.id,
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
    ): PluginCallResult {
        val script = panel.script
        return when (panel.run) {
            PluginRunMode.Session -> when (
                val started = pluginRuns.start(
                    plugin, environment, profile, PluginKind.PanelSubmit, script, values,
                    mode = PluginRunMode.Session, title = panel.title, contributionId = panel.id,
                )
            ) {
                // A session submit has no reply channel; the terminal session is the report.
                is PluginRunStart.Started -> PluginCallResult.Responded(PluginResponse(ok = true))
                is PluginRunStart.Failed -> PluginCallResult.Failed(started.kind, started.message)
                PluginRunStart.Unsupported -> PluginCallResult.Unsupported
            }
            PluginRunMode.Background -> when (
                val started = pluginRuns.start(
                    plugin, environment, profile, PluginKind.PanelSubmit, script, values,
                    mode = PluginRunMode.Background, title = panel.title, contributionId = panel.id,
                )
            ) {
                is PluginRunStart.Started ->
                    pluginRuns.awaitResult(started.runId)?.toPluginCallResult()
                        ?: PluginCallResult.Failed(kind = null, message = null)
                is PluginRunStart.Failed -> PluginCallResult.Failed(started.kind, started.message)
                PluginRunStart.Unsupported -> PluginCallResult.Unsupported
            }
        }
    }

    /** The registry's terminal state as the call result the existing dialogs understand. */
    private fun PluginRunResult?.toPluginCallResult(): PluginCallResult? = when (this) {
        is PluginRunResult.Succeeded ->
            PluginCallResult.Responded(PluginResponse(ok = true, message = message, open = open))
        is PluginRunResult.Failed -> PluginCallResult.Failed(kind, message, open)
        PluginRunResult.Cancelled, PluginRunResult.Interrupted, null ->
            PluginCallResult.Failed(kind = null, message = null)
        is PluginRunResult.SessionEnded -> PluginCallResult.Responded(PluginResponse(ok = true))
    }

    /** The detail page's task switch; the scheduler reads the same process-wide store. */
    fun setPluginTaskStopped(pluginId: String, taskId: String, stopped: Boolean) {
        PluginTasks.setTaskStopped(getApplication(), pluginId, taskId, stopped)
    }

    /** A batch export in flight or finished; [BatchExport.exported] stays null while it runs. */
    val batchExport = MutableStateFlow<BatchExport?>(null)

    /** The details page's export result, keyed by environment id; consumed once shown. */
    val manifestExport = ManifestExportResults()

    /** Export progress per environment id, shared with the details page's inline indicator. */
    val exportJobs = EnvironmentExports.exporter(getApplication()).states
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyMap())

    /** Cancels [environmentId]'s running export. */
    fun cancelExport(environmentId: Long) {
        EnvironmentExports.exporter(getApplication()).cancel(environmentId)
    }

    /**
     * Copies the picked backup into the app's own storage and classifies it; the creation
     * page's review prefills from the inspection and the import pipeline reads the same
     * copy. It must not live in cacheDir — installd purges oversized cache files at any
     * time, which is what used to break large imports mid-flight. Copies nothing claims
     * any more are swept here and once at startup.
     */
    suspend fun probeBackup(uri: Uri): ProbedBackup? = withContext(Dispatchers.IO) {
        val context = getApplication<Application>()
        val dir = PickedBackups.dir(context.filesDir)
        dir.mkdirs()
        PickedBackups.sweep(context.filesDir, backend.snapshot.value.environments)
        val file = File(dir, "picked-${System.currentTimeMillis()}.tar")
        val copied = runCatching {
            context.contentResolver.openInputStream(uri)?.use { input ->
                file.outputStream().use { input.copyTo(it) }
            } != null
        }.getOrDefault(false)
        if (!copied || file.length() == 0L) {
            file.delete()
            return@withContext null
        }
        val compression = BackupProbe.detectCompression(file)
        val inspection = BackupProbe.probe(file, compression, EnvironmentExports.deviceArchProbe(context))
        if (inspection is BackupInspection.Unsupported || inspection is BackupInspection.ArchMismatch) {
            file.delete()
            null
        } else {
            ProbedBackup(inspection, file, documentDisplayName(context, uri).ifBlank { file.name })
        }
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
            imports.importTermux(id, file, compression)
        }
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
            val succeeded = withContext(Dispatchers.IO) {
                val app = getApplication<Application>()
                val resolver = app.contentResolver
                PendingExportDocuments.track(app, uri)
                try {
                    exporter.export(
                        environment = environment,
                        displayName = name,
                        openOutput = { runCatching { resolver.openOutputStream(uri, "w") }.getOrNull() },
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
                for (environment in environments) {
                    // A live filesystem cannot be packed consistently; running environments
                    // are skipped and the result count tells the user what was written. AVF
                    // has no in-guest tar to pack with, so it is skipped the same way.
                    if (environment.status == EnvironmentStatus.Running ||
                        environment.status == EnvironmentStatus.Starting ||
                        environment.runtime == RuntimeKind.Avf ||
                        // The picked folder can be one environment's own SAF root; packing
                        // that environment into it would feed the backup into itself. The
                        // rest still export into the folder fine — only this one is skipped.
                        safUriInsideEnvironment(app, treeUri, environment.id, tree = true)
                    ) {
                        continue
                    }
                    val displayName = names[environment.id]
                        ?: environment.customName
                        ?: getApplication<Application>().getString(environment.distribution.label)
                    val doc = runCatching {
                        DocumentsContract.createDocument(
                            resolver, treeUri,
                            BACKUP_MIME, backupFilename(displayName),
                        )
                    }.getOrNull()
                    if (doc == null) break
                    PendingExportDocuments.track(app, doc)
                    val ok = try {
                        exporter.export(
                            environment,
                            displayName,
                            openOutput = { runCatching { resolver.openOutputStream(doc, "w") }.getOrNull() },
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
     * The entry point for connecting from a host row or a shortcut: example hosts and hosts
     * without a trusted key can only end at the sign-in dialog, and a host whose sign-in
     * method is incomplete goes back to the editor first.
     */
    fun connectSsh(hostId: String) {
        val host = ssh.snapshot.value.hosts.find { it.id == hostId } ?: return
        when {
            !host.authentication.isReady ->
                sshConnectResult.value = SshConnectResult.EditHost(hostId)
            ssh.isExampleHost(hostId) || host.hostKey == null ->
                sshConnectResult.value = SshConnectResult.SignIn(hostId)
            else -> openSsh(hostId, fallbackToSignIn = true)
        }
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
     */
    fun deleteSshHost(hostId: String) = ssh.delete(hostId)

    /**
     * The transport [session] attaches: its real pty while the environment's files are on the
     * device, the mock shell while example data is on, and an already-ended transport when
     * neither applies — the boundary is the files on disk, not a flag.
     */
    private fun terminalTransport(
        session: TerminalSession,
        environment: LinuxEnvironment,
        profile: RuntimeProfile?,
    ): TerminalTransport =
        sessions.transport(session, environment, profile)
            ?: initialTerminalTransport(session, environment)

    private fun initialTerminalTransport(
        session: TerminalSession,
        environment: LinuxEnvironment,
    ): TerminalTransport = if (backend.snapshot.value.showExamples) {
        val (user, host) = mockShellIdentity(environment)
        MockShellTransport(user, host, session.directory, session.lastCommand)
    } else {
        RealSessions.endedTransport()
    }

    fun attachTerminal(session: TerminalSession, environment: LinuxEnvironment, profile: RuntimeProfile?) {
        val key = session.id.toString()
        val transport = sessions.transport(session, environment, profile)
        if (transport != null) {
            workspace.attach(key, transport)
        } else {
            workspace.attachInitial(key) { initialTerminalTransport(session, environment) }
        }
    }

    /**
     * The transport an SSH session attaches: the session host's wrapper for a real session —
     * which survives reconnects — or the mock shell for example sessions, which have no link.
     */
    fun attachSshTerminal(sessionId: String, host: SshHost) {
        val transport = ssh.transport(sessionId)
        if (transport != null) {
            workspace.attach(sessionId, transport)
        } else {
            workspace.attachInitial(sessionId) {
                MockShellTransport(host.username, host.address.substringBefore('.'), "~", null)
            }
        }
    }

    /** The environment's `.termux` directory on the host; null when the runtime keeps no files here (AVF). */
    fun termuxConfigDir(environment: LinuxEnvironment): File? =
        termuxConfigDir(getApplication<Application>().filesDir, environment, profiles.profiles.value)

    /** Whether the environment's `.termux` holds a terminal config file; cheap enough for the terminal menu. */
    suspend fun hasTermuxConfig(environment: LinuxEnvironment): Boolean = withContext(Dispatchers.IO) {
        termuxConfigDir(environment)?.let { hasTermuxConfig(it) } == true
    }

    /**
     * Reads the environment's `.termux` terminal config and applies what the app supports:
     * the extra-keys layout becomes the selected key layout and the colors the custom scheme.
     * Returns what was read so the caller can show unsupported items and format errors; null
     * when the environment has no config directory, [TermuxConfigResult.NoConfig] when it
     * holds neither file.
     */
    suspend fun loadTermuxConfig(environment: LinuxEnvironment): TermuxConfigResult? {
        val dir = termuxConfigDir(environment) ?: return null
        val result = withContext(Dispatchers.IO) { readTermuxConfig(dir, terminalColors()) }
        if (result is TermuxConfigResult.Loaded) {
            result.config.keyRows?.let(plugins::applyFileKeyLayout)
            result.config.colors?.let { colors ->
                plugins.setCustomColors(colors)
                plugins.selectColorScheme(BuiltInSchemes.CUSTOM_KEY)
            }
        }
        return result
    }

    /** The terminal colors in effect right now; gaps in a `.termux` colors file fill from these. */
    private fun terminalColors() = BuiltInSchemes.resolve(
        plugins.colorSelection.value, plugins.colorSchemes.value, plugins.customColors.value,
    )

    /** Set from a launcher shortcut's intent; the app performs it once and clears it. */
    val shortcutRequest = MutableStateFlow<ShortcutRequest?>(null)

    override fun onCleared() {
        // The workspace's runtimes and agents die with the view model; sessions themselves are
        // process-level and keep running, so their transports are released, not closed.
        workspace.releaseAll()
        // A sign-in that connected but was never opened would leak its connection otherwise.
        ssh.dispose()
        super.onCleared()
    }

    /**
     * The runtime checks the creation and edit screens show: the mock probe's fault switches
     * while example data is on, the real device probe while it is off. The snapshot's
     * showExamples flag is the master switch, so this follows it without a second source.
     */
    val runtimeChecks = backend.snapshot
        .map { it.showExamples }
        .distinctUntilChanged()
        .flatMapLatest { examples ->
            if (examples) {
                combine(
                    listOf(
                        MockRuntimeProbe.chrootNgDeviceUnsupported,
                        MockRuntimeProbe.chrootNgEnvironmentUnsupported,
                        MockRuntimeProbe.rooted,
                        MockRuntimeProbe.chrootDeviceUnsupported,
                        MockRuntimeProbe.chrootEnvironmentUnsupported,
                        MockRuntimeProbe.rootManagerNeedsGrant,
                    ),
                ) { flags ->
                    MockRuntimeProbe.checks(flags[0], flags[1], flags[2], flags[3], flags[4], flags[5])
                }
            } else {
                RuntimeProbes.probe(application).checks
            }
        }
        .stateIn(viewModelScope, SharingStarted.Eagerly, RuntimeChecks(chrootNg = RuntimeSupport.Checking, chroot = RuntimeSupport.Checking))

    /**
     * Asks the device for root on behalf of the chroot runtime — the creation and edit screens
     * call it when the option is picked while unasked or refused. Example data never reaches the
     * real probe: its checks come from the mock switches.
     */
    fun requestRoot() {
        if (backend.snapshot.value.showExamples) return
        viewModelScope.launch { RuntimeProbes.probe(getApplication()).requestRoot() }
    }
}

/** A batch export in flight or finished; [exported] stays null while it runs. */
internal data class BatchExport(val requested: Int, val exported: Int? = null)

/** What a connect attempt produced; the page opens the session, signs in, or edits the host. */
internal sealed interface SshConnectResult {
    data class Opened(val sessionId: String) : SshConnectResult
    data class SignIn(val hostId: String) : SshConnectResult
    data class EditHost(val hostId: String) : SshConnectResult
}

private const val KEY_PREDICTIVE_BACK = "predictive_back"
private const val KEY_MOTION_SCALE = "motion_scale"
