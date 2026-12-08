package io.zerotermux.next.app

import android.app.Application
import io.zerotermux.next.R
import android.content.Context
import androidx.core.content.edit
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.zerotermux.next.ai.data.AiKeyStore
import io.zerotermux.next.ai.data.AiSettingsStore
import io.zerotermux.next.ai.data.RealAi
import io.zerotermux.next.catalog.data.CatalogRepository
import io.zerotermux.next.settings.Destination
import io.zerotermux.next.settings.data.PermissionReminders
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import io.zerotermux.next.common.ThemeColor
import io.zerotermux.next.common.ThemeMode
import io.zerotermux.next.common.supportsSystemColors
import io.zerotermux.next.environment.data.EnvironmentBackend
import io.zerotermux.next.environment.data.EnvironmentListing
import io.zerotermux.next.environment.data.RootfsInstalls
import io.zerotermux.next.environment.RuntimeProfileActions
import io.zerotermux.next.environment.data.MockRuntimeProbe
import io.zerotermux.next.environment.data.RuntimeProfileStore
import io.zerotermux.next.plugins.data.PluginRuntime
import io.zerotermux.next.plugins.data.PluginStore
import io.zerotermux.next.settings.AppearanceSettings
import io.zerotermux.next.settings.HomeDisplaySettings
import io.zerotermux.next.settings.NavigationSettings
import io.zerotermux.next.ssh.data.MockSshAuthenticator
import io.zerotermux.next.ssh.data.MockSshBackend
import io.zerotermux.next.ssh.data.RealSshBackend
import io.zerotermux.next.ssh.data.SshBackends
import io.zerotermux.next.ssh.data.SshKeyStore
import io.zerotermux.next.sync.data.LocalSyncSettings
import io.zerotermux.next.terminal.TerminalWorkspace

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
    val profiles = RuntimeProfileStore(
        application.getSharedPreferences("runtime_profiles", Context.MODE_PRIVATE),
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
    /** The real assistant backend; the mock-data switch will pick between this and the mocks. */
    val aiClient = RealAi(aiKeys, ai.settings)
    val permissionReminders = PermissionReminders(
        application.getSharedPreferences("permissions", Context.MODE_PRIVATE),
    )
    val sync = LocalSyncSettings(application.getSharedPreferences("sync_config", Context.MODE_PRIVATE))
    /** Each terminal session's command line and AI, kept here so they survive the terminal page. */
    val workspace = TerminalWorkspace(viewModelScope)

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

    fun start(id: Long) {
        viewModelScope.launch { backend.start(id) }
    }

    /** Set from a launcher shortcut's intent; the app performs it once and clears it. */
    val shortcutRequest = MutableStateFlow<ShortcutAction?>(null)
}
