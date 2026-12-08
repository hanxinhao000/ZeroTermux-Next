package io.zerotermux.next.app

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import io.zerotermux.next.R
import io.zerotermux.next.ai.AiSettings
import io.zerotermux.next.ai.ui.AiSettingsPage
import io.zerotermux.next.common.stringResource
import io.zerotermux.next.environment.RuntimeProfile
import io.zerotermux.next.environment.ui.RuntimeProfilesPage
import io.zerotermux.next.settings.AppPermission
import io.zerotermux.next.settings.AppearanceSettings
import io.zerotermux.next.settings.NavigationSettings
import io.zerotermux.next.settings.data.AppLanguages
import io.zerotermux.next.settings.ui.AboutPage
import io.zerotermux.next.settings.ui.DebugPage
import io.zerotermux.next.settings.ui.DebugToggle
import io.zerotermux.next.settings.ui.HomeDisplayPage
import io.zerotermux.next.settings.ui.LanguageSettings
import io.zerotermux.next.settings.ui.LicensesPage
import io.zerotermux.next.settings.ui.PermissionsPage
import io.zerotermux.next.plugins.ui.resolve
import io.zerotermux.next.settings.ui.SettingsPage
import io.zerotermux.next.settings.ui.StartPageSettings
import io.zerotermux.next.settings.ui.TerminalSettingsPage
import io.zerotermux.next.ssh.SshHost
import io.zerotermux.next.ssh.SshKey
import io.zerotermux.next.ssh.SshKeyActions
import io.zerotermux.next.ssh.ui.SshKeyDetailPage
import io.zerotermux.next.ssh.ui.SshKeysPage
import io.zerotermux.next.sync.SyncConfiguration
import io.zerotermux.next.sync.ui.SyncSettingsPage

/** Settings and the pages under it, which share one set of inputs from the app layer. */
@Composable
internal fun settingsTitle(page: Page): String = when (page) {
        Page.Settings -> stringResource(R.string.settings)
        Page.Debug -> stringResource(R.string.debug_tools)
        Page.HomeDisplay -> stringResource(R.string.home_display)
        Page.StartPage -> stringResource(R.string.start_page)
        Page.Language -> stringResource(R.string.language)
        Page.Permissions -> stringResource(R.string.permissions)
        Page.SshKeys -> stringResource(R.string.ssh_keys)
        Page.SshKeyDetail -> stringResource(R.string.ssh_key_details)
        Page.About -> stringResource(R.string.about)
        Page.Licenses -> stringResource(R.string.open_source_licenses)
        Page.Sync -> stringResource(R.string.sync)
        Page.Ai -> stringResource(R.string.ai_assistant)
        Page.RuntimeProfiles -> stringResource(R.string.runtime_profiles)
        Page.TerminalSettings -> stringResource(R.string.terminal)
    else -> error("$page is not a settings page")
}

@Composable
internal fun SettingsRoute(
    page: Page,
    keyId: String?,
    nav: AppNavigation,
    model: PrototypeViewModel,
    appearance: AppearanceSettings,
    dark: Boolean,
    navigation: NavigationSettings,
    sync: SyncConfiguration?,
    isDebugBuild: Boolean,
    showExamples: Boolean,
    profiles: List<RuntimeProfile>,
    profileUsage: Map<String, Int>,
    sshKeys: List<SshKey>,
    ai: AiSettings,
    sshHosts: List<SshHost>,
    keyActions: SshKeyActions,
    permissionStates: Map<AppPermission, Boolean>,
    onGrantPermission: (AppPermission) -> Unit,
    onClose: () -> Unit,
    modifier: Modifier,
) {
    val context = LocalContext.current
    val colorSchemes by model.plugins.colorSchemes.collectAsStateWithLifecycle()
    val keyLayouts by model.plugins.keyLayouts.collectAsStateWithLifecycle()
    val colorSelection by model.plugins.colorSelection.collectAsStateWithLifecycle()
    val keySelection by model.plugins.keySelection.collectAsStateWithLifecycle()
    val schemeName = colorSchemes.firstOrNull { it.key == colorSelection }?.name?.resolve()
    val layoutName = keyLayouts.firstOrNull { it.key == keySelection }?.name?.resolve()
    val terminalSummary = listOfNotNull(schemeName, layoutName).joinToString(" · ").takeIf { it.isNotEmpty() }
    when (page) {
        Page.Settings -> SettingsPage(
            appearance = appearance,
            dark = dark,
            onAppearance = model::setAppearance,
            startPage = navigation.startPage,
            onStartPage = { nav.page = Page.StartPage },
            language = AppLanguages.current(context),
            onLanguage = { nav.page = Page.Language },
            missingPermissions = AppPermission.entries.count { it.checkable && permissionStates[it] == false },
            onPermissions = {
                nav.permissionsFromSettings = true
                nav.page = Page.Permissions
            },
            onHomeDisplay = { nav.page = Page.HomeDisplay },
            onTerminal = { nav.page = Page.TerminalSettings },
            terminalSummary = terminalSummary,
            sync = sync,
            onSync = { nav.page = Page.Sync },
            sshKeys = sshKeys.size,
            onSshKeys = { nav.page = Page.SshKeys },
            runtimeProfiles = profiles.size,
            onRuntimeProfiles = { nav.page = Page.RuntimeProfiles },
            ai = ai,
            onAi = { nav.page = Page.Ai },
            onAbout = { nav.page = Page.About },
            onDebug = { nav.page = Page.Debug }.takeIf { isDebugBuild },
            modifier = modifier,
        )
        Page.RuntimeProfiles -> RuntimeProfilesPage(
            profiles = profiles,
            usage = profileUsage,
            actions = model.profileActions,
            modifier = modifier,
        )
        Page.HomeDisplay -> HomeDisplayPage(
            settings = navigation.home,
            onChange = { model.setNavigation(navigation.copy(home = it)) },
            modifier = modifier,
        )
        Page.TerminalSettings -> TerminalSettingsPage(
            colorSchemes = colorSchemes,
            keyLayouts = keyLayouts,
            colorSelection = colorSelection,
            keySelection = keySelection,
            onColorScheme = model.plugins::selectColorScheme,
            onKeyLayout = model.plugins::selectKeyLayout,
            modifier = modifier,
        )
        Page.SshKeys -> SshKeysPage(
            keys = sshKeys,
            hosts = sshHosts,
            onOpen = {
                nav.sshKeyId = it
                nav.page = Page.SshKeyDetail
            },
            modifier = modifier,
        )
        Page.SshKeyDetail -> latestNonNull(sshKeys.find { it.id == keyId })?.let { shownKey ->
            SshKeyDetailPage(
                key = shownKey,
                hosts = sshHosts,
                onRename = { model.sshKeys.rename(shownKey.id, it) },
                onDelete = {
                    onClose()
                    model.deleteKey(shownKey.id)
                },
                modifier = modifier,
            )
        }
        Page.About -> AboutPage(onLicenses = { nav.page = Page.Licenses }, modifier = modifier)
        Page.Licenses -> LicensesPage(modifier = modifier)
        Page.Permissions -> PermissionsPage(
            states = permissionStates,
            onGrant = onGrantPermission,
            modifier = modifier,
        )
        Page.Language -> LanguageSettings(
            selected = AppLanguages.current(context),
            onChange = LocalLanguageSwitcher.current,
            modifier = modifier,
        )
        Page.StartPage -> StartPageSettings(
            selected = navigation.startPage,
            onChange = { model.setNavigation(navigation.copy(startPage = it)) },
            modifier = modifier,
        )
        Page.Sync -> SyncSettingsPage(
            saved = sync,
            keys = sshKeys,
            keyActions = keyActions,
            onSave = model.sync::save,
            modifier = modifier,
        )
        Page.Debug -> DebugPage(
            toggles = listOf(DebugToggle(R.string.demo_data, showExamples, model::setExamples)) +
                model.debugSwitches.map { (label, flow) ->
                    val checked by flow.collectAsStateWithLifecycle()
                    DebugToggle(label, checked) { flow.value = it }
                },
            modifier = modifier,
        )
        Page.Ai -> AiSettingsPage(
            settings = ai,
            onEnabled = model.ai::setEnabled,
            onSendContext = model.ai::setSendContext,
            onApproval = model.ai::setApproval,
            onSave = model.ai::saveConnection,
            onRemove = model.ai::removeConnection,
            // The real client until the mock-data switch picks the backend here.
            check = model.aiClient::check,
            loadModels = model.aiClient::models,
            modifier = modifier,
        )
        else -> error("$page is not a settings page")
    }
}
