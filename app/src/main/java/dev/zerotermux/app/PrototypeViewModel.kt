package dev.zerotermux.app

import android.app.Application
import dev.zerotermux.R
import android.content.Context
import androidx.core.content.edit
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.zerotermux.ai.data.AiBackends
import dev.zerotermux.ai.data.AiKeyStore
import dev.zerotermux.ai.data.AiSettingsStore
import dev.zerotermux.ai.data.RealAi
import dev.zerotermux.catalog.data.CatalogRepository
import dev.zerotermux.settings.Destination
import dev.zerotermux.settings.data.AppLanguages
import dev.zerotermux.settings.data.PermissionReminders
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import dev.zerotermux.common.ThemeColor
import dev.zerotermux.common.ThemeMode
import dev.zerotermux.common.supportsSystemColors
import dev.zerotermux.environment.RuntimeSupport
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
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import dev.zerotermux.plugins.data.PluginRuntime
import dev.zerotermux.plugins.data.PluginStore
import dev.zerotermux.settings.AppearanceSettings
import dev.zerotermux.settings.HomeDisplaySettings
import dev.zerotermux.settings.NavigationSettings
import dev.zerotermux.ssh.SshConnection
import dev.zerotermux.ssh.data.MockSshAuthenticator
import dev.zerotermux.ssh.data.MockSshBackend
import dev.zerotermux.ssh.data.RealSshBackend
import dev.zerotermux.ssh.data.SshBackends
import dev.zerotermux.ssh.data.SshKeyStore
import dev.zerotermux.sync.SyncAppConfig
import dev.zerotermux.sync.data.AndroidSyncSecrets
import dev.zerotermux.sync.data.LocalSyncSettings
import dev.zerotermux.sync.data.SyncService
import dev.zerotermux.terminal.TerminalWorkspace

internal class PrototypeViewModel(application: Application) : AndroidViewModel(application) {
    val backend: EnvironmentBackend = EnvironmentListing.backend(application)
    /** The download-site catalog for the creation page; empty-site builds report Unconfigured. */
    val catalogRepository = CatalogRepository(
        cacheDir = File(application.cacheDir, "catalog"),
        scope = viewModelScope,
    )
    /** Rootfs download/install progress per environment id, shared with the environment backend. */
    val rootfsInstalls = RootfsInstalls.installer(application)
    val sshKeys = SshKeyStore(
        application.getSharedPreferences("ssh_keys", Context.MODE_PRIVATE),
        showExamples = backend.snapshot.value.showExamples,
    )
    /** Example hosts and sessions go to the mock; hosts the person added connect for real. */
    val ssh = SshBackends(
        mock = MockSshBackend(showExamples = backend.snapshot.value.showExamples, scope = viewModelScope),
        real = RealSshBackend(application, sshKeys, viewModelScope),
        scope = viewModelScope,
    )
    val plugins = PluginStore(application, showExamples = backend.snapshot.value.showExamples)
    val pluginRuntime = PluginRuntime(application)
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
    val syncService = SyncService(
        settings = sync,
        secrets = syncSecrets,
        keyStore = sshKeys,
        scope = viewModelScope,
        exportConfig = { exportSyncConfig() },
        importConfig = { applySyncConfig(it) },
    )
    /** Each terminal session's command line and AI, kept here so they survive the terminal page. */
    val workspace = TerminalWorkspace(viewModelScope).also { workspace ->
        // An SSH session only takes the AI's input while its link is up; a dropped link means
        // the remote shell and whatever it ran are gone. Local sessions report through exitStatus.
        workspace.linkAlive = { key ->
            val session = ssh.snapshot.value.sessions.find { it.id == key }
            session == null || session.connection == SshConnection.Connected
        }
    }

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

    /** One switch for all example data: environments, sessions, SSH hosts and plugins. */
    fun setExamples(show: Boolean) {
        backend.resetExamples(show)
        ssh.setExamples(show)
        plugins.setExamples(show)
        profiles.setExamples(show)
        sshKeys.setExamples(show)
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
        R.string.debug_device_no_chroot to MockRuntimeProbe.chrootDeviceUnsupported,
        R.string.debug_environment_no_chroot to MockRuntimeProbe.chrootEnvironmentUnsupported,
        R.string.debug_not_responding to MockRuntimeProbe.notResponding,
        R.string.debug_download_interrupted to MockRuntimeProbe.downloadInterrupted,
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

    fun start(id: Long) {
        viewModelScope.launch { backend.start(id) }
    }

    /** Set from a launcher shortcut's intent; the app performs it once and clears it. */
    val shortcutRequest = MutableStateFlow<ShortcutAction?>(null)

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
                    MockRuntimeProbe.chrootNgDeviceUnsupported,
                    MockRuntimeProbe.chrootNgEnvironmentUnsupported,
                    MockRuntimeProbe.rooted,
                    MockRuntimeProbe.chrootDeviceUnsupported,
                    MockRuntimeProbe.chrootEnvironmentUnsupported,
                ) { a, b, c, d, e ->
                    MockRuntimeProbe.checks(a, b, c, d, e)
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
