package dev.zerotermux.app

import android.content.Intent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.core.net.toUri
import dev.zerotermux.R
import dev.zerotermux.ai.AiSettings
import dev.zerotermux.ai.ui.AiSettingsPage
import dev.zerotermux.common.facts
import dev.zerotermux.common.stringResource
import dev.zerotermux.environment.RuntimeProfile
import dev.zerotermux.environment.ui.RuntimeProfilesPage
import dev.zerotermux.settings.AppPermission
import dev.zerotermux.settings.AppearanceSettings
import dev.zerotermux.settings.LicenseCatalog
import dev.zerotermux.settings.NavigationSettings
import dev.zerotermux.settings.data.AppLanguages
import dev.zerotermux.settings.data.LicenseAssets
import dev.zerotermux.settings.ui.AboutPage
import dev.zerotermux.settings.ui.DebugPage
import dev.zerotermux.settings.ui.DebugToggle
import dev.zerotermux.settings.ui.HomeDisplayPage
import dev.zerotermux.settings.ui.LanguageSettings
import dev.zerotermux.settings.ui.LicenseDetailPage
import dev.zerotermux.settings.ui.CommunityPage
import dev.zerotermux.settings.ui.LicensesPage
import dev.zerotermux.settings.ui.PermissionsPage
import dev.zerotermux.plugins.ui.resolve
import dev.zerotermux.settings.ui.SettingsPage
import dev.zerotermux.settings.ui.StartPageSettings
import dev.zerotermux.settings.ui.TerminalSettingsPage
import dev.zerotermux.ssh.SshHost
import dev.zerotermux.ssh.SshKey
import dev.zerotermux.ssh.SshKeyActions
import dev.zerotermux.ssh.ui.SshKeyDetailPage
import dev.zerotermux.ssh.ui.SshKeysPage
import dev.zerotermux.sync.SyncConfiguration
import dev.zerotermux.sync.WORKERS_DEPLOY_URL
import dev.zerotermux.sync.data.SyncSecrets
import dev.zerotermux.sync.ui.SyncSettingsPage
import kotlinx.coroutines.launch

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
        Page.Community -> stringResource(R.string.community_groups)
        Page.Licenses, Page.LicenseDetail -> stringResource(R.string.open_source_licenses)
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
    licenses: LicenseCatalog?,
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
    val cursorBlink by model.plugins.cursorBlink.collectAsStateWithLifecycle()
    val keySelection by model.plugins.keySelection.collectAsStateWithLifecycle()
    val schemeName = colorSchemes.firstOrNull { it.key == colorSelection }?.name?.resolve()
    val layoutName = keyLayouts.firstOrNull { it.key == keySelection }?.name?.resolve()
    val terminalSummary = facts(schemeName, layoutName).takeIf { it.isNotEmpty() }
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
            cursorBlink = cursorBlink,
            onCursorBlink = model.plugins::setCursorBlink,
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
        Page.About -> AboutPage(
            onLicenses = { nav.page = Page.Licenses },
            onCommunity = {
                nav.communityFromReport = false
                nav.page = Page.Community
            },
            modifier = modifier,
        )
        Page.Community -> CommunityPage(modifier = modifier)
        Page.Licenses -> LicensesPage(
            components = licenses?.components.orEmpty(),
            onOpen = {
                nav.licenseId = it
                nav.page = Page.LicenseDetail
            },
            modifier = modifier,
        )
        Page.LicenseDetail -> licenses?.let { catalog ->
            keyId?.let { catalog.component(it) }?.let { shown ->
                LicenseDetailPage(
                    component = shown,
                    releasePage = catalog.releasePage.ifEmpty { null },
                    licenseText = remember(shown.id) { LicenseAssets.text(context.assets, shown) },
                    modifier = modifier,
                )
            }
        }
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
        Page.Sync -> {
            val syncStatus by model.syncService.status.collectAsStateWithLifecycle()
            val syncPlan by model.syncService.plan.collectAsStateWithLifecycle()
            val syncConflicts by model.syncService.conflicts.collectAsStateWithLifecycle()
            val syncSnapshots by model.syncService.snapshots.collectAsStateWithLifecycle()
            val exampleConflicts by model.syncService.exampleConflicts.collectAsStateWithLifecycle()
            val exampleSnapshots by model.syncService.exampleSnapshots.collectAsStateWithLifecycle()
            val passphraseRequest by model.syncService.passphraseRequest.collectAsStateWithLifecycle()
            val authRequest by model.syncService.authRequest.collectAsStateWithLifecycle()
            val secretNames by model.syncSecrets.present.collectAsStateWithLifecycle()
            val unreadableSecrets by model.syncSecrets.unreadable.collectAsStateWithLifecycle()
            val keySyncEnabled by model.sync.keySyncEnabled.collectAsStateWithLifecycle()
            val autoSyncEnabled by model.sync.autoSyncEnabled.collectAsStateWithLifecycle()
            val scope = rememberCoroutineScope()
            SyncSettingsPage(
                saved = sync,
                keys = sshKeys,
                keyActions = keyActions,
                status = syncStatus,
                plan = syncPlan,
                conflicts = syncConflicts ?: exampleConflicts,
                snapshots = if (showExamples) exampleSnapshots else syncSnapshots,
                passphraseRequest = passphraseRequest,
                authRequest = authRequest,
                workersTokenSet = SyncSecrets.WORKERS_TOKEN in secretNames,
                workersTokenUnreadable = SyncSecrets.WORKERS_TOKEN in unreadableSecrets,
                webdavPasswordSet = SyncSecrets.WEB_DAV_PASSWORD in secretNames,
                webdavPasswordUnreadable = SyncSecrets.WEB_DAV_PASSWORD in unreadableSecrets,
                keySyncEnabled = keySyncEnabled,
                autoSyncEnabled = autoSyncEnabled,
                onSave = model.sync::save,
                onSaveWorkersToken = model.syncService::setWorkersToken,
                onClearWorkersToken = model.syncService::clearWorkersToken,
                onSaveWebdavPassword = model.syncService::setWebdavPassword,
                onClearWebdavPassword = model.syncService::clearWebdavPassword,
                onDeployToCloudflare = {
                    context.startActivity(Intent(Intent.ACTION_VIEW, WORKERS_DEPLOY_URL.toUri()))
                },
                onSyncNow = model.syncService::syncNow,
                onRestoreRemote = model.syncService::restoreRemote,
                onConfirmPlan = model.syncService::confirmPlan,
                onDismissPlan = model.syncService::dismissPlan,
                onResolveConflicts = model.syncService::resolveConflicts,
                onDismissConflicts = model.syncService::dismissConflicts,
                onRestoreSnapshot = model.syncService::restoreSnapshot,
                onPassphrase = model.syncService::answerPassphrase,
                onCancelPassphrase = model.syncService::cancelPassphrase,
                onSetSyncPassphrase = { passphrase ->
                    scope.launch { model.syncService.setSyncPassphrase(passphrase) }
                },
                onRemoveSyncPassphrase = model.syncService::removeSyncPassphrase,
                onAutoSyncChanged = model.sync::setAutoSyncEnabled,
                onAuthComplete = model.syncService::clearAuthRequest,
                onAuthClose = model.syncService::clearAuthRequest,
                modifier = modifier,
            )
        }
        Page.Debug -> DebugPage(
            // The master switch first; every fault switch sits under it and only shows while on.
            toggles = listOf(DebugToggle(R.string.mock_data, showExamples, model::setExamples)) +
                if (showExamples) {
                    model.debugSwitches.map { (label, flow) ->
                        val checked by flow.collectAsStateWithLifecycle()
                        DebugToggle(label, checked) { flow.value = it }
                    }
                } else {
                    emptyList()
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
            check = model.aiClient::check,
            loadModels = model.aiClient::models,
            modifier = modifier,
        )
        else -> error("$page is not a settings page")
    }
}
