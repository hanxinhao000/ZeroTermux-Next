package dev.zerotermux.app

import dev.zerotermux.update.AppUpdate
import dev.zerotermux.settings.ui.rememberPermissionStates
import dev.zerotermux.common.facts
import dev.zerotermux.access.PairingCode
import dev.zerotermux.server.AccessListenerError
import dev.zerotermux.server.AccessListenerStatus
import android.content.Intent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.core.net.toUri
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.zerotermux.R
import dev.zerotermux.access.AccessStorageState
import dev.zerotermux.access.ServicePermission
import dev.zerotermux.access.UserAccessTemplate
import dev.zerotermux.access.templateUsers
import dev.zerotermux.access.ui.AccessObject
import dev.zerotermux.access.ui.AccessTemplateDetailPage
import dev.zerotermux.access.ui.AccessTemplatesPage
import dev.zerotermux.access.ui.McpPage
import dev.zerotermux.access.ui.McpServicePage
import dev.zerotermux.access.ui.RemoteAccessPage
import dev.zerotermux.access.ui.ServicePermissionPage
import dev.zerotermux.ai.AiSettings
import dev.zerotermux.ai.ui.AiSettingsPage
import dev.zerotermux.common.pluralStringResource
import dev.zerotermux.common.stringResource
import dev.zerotermux.environment.RuntimeProfile
import dev.zerotermux.environment.ui.RuntimeProfileDetailPage
import dev.zerotermux.environment.ui.RuntimeProfilesPage
import dev.zerotermux.environment.ui.displayName
import dev.zerotermux.fullbackup.FullBackupActions
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import dev.zerotermux.fullbackup.ui.FullBackupHost
import dev.zerotermux.plugins.PluginSettingsRow
import dev.zerotermux.plugins.ui.resolve
import dev.zerotermux.report.ProblemReportDraft
import dev.zerotermux.report.runtimeProfilesReportDraft
import dev.zerotermux.report.sshKeysReportDraft
import dev.zerotermux.report.syncReportDraft
import dev.zerotermux.settings.AppPermission
import dev.zerotermux.settings.AppearanceSettings
import dev.zerotermux.settings.LicenseCatalog
import dev.zerotermux.settings.NavigationSettings
import dev.zerotermux.settings.data.AppLanguages
import dev.zerotermux.settings.data.LicenseAssets
import dev.zerotermux.settings.ui.AboutPage
import dev.zerotermux.settings.ui.AppearancePage
import dev.zerotermux.settings.ui.CommunityPage
import dev.zerotermux.settings.ui.DebugPage
import dev.zerotermux.settings.ui.DebugToggle
import dev.zerotermux.settings.ui.HomeDisplayPage
import dev.zerotermux.settings.ui.LanguageSettings
import dev.zerotermux.settings.ui.LicenseDetailPage
import dev.zerotermux.settings.ui.LicensesPage
import dev.zerotermux.settings.ui.PermissionsPage
import dev.zerotermux.settings.ui.SettingsPage
import dev.zerotermux.settings.ui.StartPageSettings
import dev.zerotermux.settings.ui.TerminalColorsPage
import dev.zerotermux.settings.ui.TerminalSettingsPage
import dev.zerotermux.ssh.SshHost
import dev.zerotermux.ssh.SshKey
import dev.zerotermux.ssh.SshKeyActions
import dev.zerotermux.ssh.ui.SshKeyDetailPage
import dev.zerotermux.ssh.ui.SshKeysPage
import dev.zerotermux.sync.SyncConfiguration
import dev.zerotermux.sync.SyncFailure
import dev.zerotermux.sync.SyncMethod
import dev.zerotermux.sync.SyncOutcome
import dev.zerotermux.sync.SyncStatus
import dev.zerotermux.sync.WORKERS_DEPLOY_URL
import dev.zerotermux.sync.data.SyncSecrets
import dev.zerotermux.sync.ui.SyncSettingsPage
import dev.zerotermux.terminal.BuiltInSchemes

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
        Page.RuntimeProfiles, Page.RuntimeProfileDetail -> stringResource(R.string.runtime_profiles)
        Page.TerminalSettings -> stringResource(R.string.terminal)
        Page.Appearance -> stringResource(R.string.appearance_settings)
        Page.TerminalColors -> stringResource(R.string.custom_colors)
        Page.AccessTemplates -> stringResource(R.string.access_templates)
        Page.AccessTemplateDetail -> stringResource(R.string.access_templates)
        Page.Mcp, Page.McpService -> stringResource(R.string.mcp)
        Page.McpServicePermission, Page.RemoteAccessPermission -> stringResource(R.string.access_permission)
        Page.RemoteAccess -> stringResource(R.string.remote_access)
    else -> error("$page is not a settings page")
}

@Composable
internal fun SettingsRoute(
    page: Page,
    keyId: String?,
    nav: AppNavigation,
    /** Opens a problem report's preview; null when reports are not configured in this build. */
    onSendReport: ((ProblemReportDraft) -> Unit)?,
    model: PrototypeViewModel,
    appearance: AppearanceSettings,
    dark: Boolean,
    navigation: NavigationSettings,
    sync: SyncConfiguration?,
    isDebugBuild: Boolean,
    profiles: List<RuntimeProfile>,
    profileUsage: Map<String, Int>,
    sshKeys: List<SshKey>,
    ai: AiSettings,
    licenses: LicenseCatalog?,
    sshHosts: List<SshHost>,
    keyActions: SshKeyActions,
    permissionStates: Map<AppPermission, Boolean>,
    onGrantPermission: (AppPermission) -> Unit,
    /** The plugin group at the end of the settings page, and what a tap on one of its rows does. */
    pluginRows: List<PluginSettingsRow>,
    onPluginRow: (PluginSettingsRow) -> Unit,
    onClose: () -> Unit,
    onProfileSaved: (RuntimeProfile, Boolean) -> Unit = { _, _ -> },
    modifier: Modifier,
) {
    val context = LocalContext.current
    val accessTemplates by model.accessTemplates.templates.collectAsStateWithLifecycle()
    val sshKeysUnreadable by model.sshKeys.storedKeysUnreadable.collectAsStateWithLifecycle()
    val profilesUnreadable by model.profiles.storedProfilesUnreadable.collectAsStateWithLifecycle()
    val mcpSettings by model.mcpServices.settings.collectAsStateWithLifecycle()
    val mcpServices by model.mcpServices.services.collectAsStateWithLifecycle()
    val remoteConfig by model.remoteAccess.config.collectAsStateWithLifecycle()
    val accessStatus by model.accessStatus.collectAsStateWithLifecycle()
    val colorSchemes by model.colorSchemes.collectAsStateWithLifecycle()
    val keyLayouts by model.keyLayouts.collectAsStateWithLifecycle()
    val colorSelection by model.plugins.colorSelection.collectAsStateWithLifecycle()
    val cursorBlink by model.plugins.cursorBlink.collectAsStateWithLifecycle()
    val accessibilityControls by model.plugins.accessibilityControls.collectAsStateWithLifecycle()
    val keySelection by model.plugins.keySelection.collectAsStateWithLifecycle()
    val terminalLayouts by model.terminalLayouts.collectAsStateWithLifecycle()
    val layoutSelection by model.plugins.layoutSelection.collectAsStateWithLifecycle()
    val layoutFailure by model.terminalLayoutFailure.collectAsStateWithLifecycle()
    val regionSuspensions by model.pluginRegionSuspensions.collectAsStateWithLifecycle()
    val installedPluginList by model.plugins.plugins.collectAsStateWithLifecycle()
    val pluginsRepairing by model.plugins.repairing.collectAsStateWithLifecycle()
    val barDark by model.plugins.barDark.collectAsStateWithLifecycle()
    val motionScale by model.motionScale.collectAsStateWithLifecycle()
    val bellVibrate by model.bellVibrate.collectAsStateWithLifecycle()
    val keyVibrate by model.keyVibrate.collectAsStateWithLifecycle()
    val gestureMode by model.gestureMode.collectAsStateWithLifecycle()
    val doubleTapChrome by model.doubleTapChrome.collectAsStateWithLifecycle()
    val customColors by model.plugins.customColors.collectAsStateWithLifecycle()
    // Custom colors start from what the terminal shows now, so the first edit changes one color only.
    fun startCustomColors() {
        if (customColors == null) {
            model.plugins.setCustomColors(BuiltInSchemes.resolve(colorSelection, colorSchemes, null))
        }
        model.plugins.selectColorScheme(BuiltInSchemes.CUSTOM_KEY)
    }
    val fontSize by model.plugins.fontSize.collectAsStateWithLifecycle()
    val scrollbackLines by model.plugins.scrollbackLines.collectAsStateWithLifecycle()
    val terminalSummary = keyLayouts.firstOrNull { it.key == keySelection }?.name?.resolve()
    val terminalSchemeName = when (colorSelection) {
        null -> stringResource(R.string.dark_theme)
        BuiltInSchemes.LIGHT_KEY -> stringResource(R.string.light_theme)
        BuiltInSchemes.CUSTOM_KEY -> stringResource(R.string.custom_colors)
        else -> BuiltInSchemes.extraByKey(colorSelection)?.name
            ?: colorSchemes.firstOrNull { it.key == colorSelection }?.name?.resolve()
            ?: stringResource(R.string.dark_theme)
    }
    // A template opened from a permission page is edited there and back returns to that page.
    fun openTemplateFrom(origin: Page, templateId: String) {
        nav.templateOrigin = origin
        nav.accessTemplateId = templateId
        nav.page = Page.AccessTemplateDetail
    }

    when (page) {
        Page.Settings -> SettingsPage(
            appearance = appearance,
            terminalSchemeName = terminalSchemeName,
            onAppearance = { nav.page = Page.Appearance },
            language = AppLanguages.current(context),
            onLanguage = { nav.page = Page.Language },
            missingPermissions = AppPermission.entries.count { it.checkable && permissionStates[it] == false },
            onPermissions = {
                nav.permissionsFromSettings = true
                nav.page = Page.Permissions
            },
            onTerminal = { nav.page = Page.TerminalSettings },
            terminalSummary = terminalSummary,
            sync = sync,
            onSync = { nav.page = Page.Sync },
            sshKeys = sshKeys.size.takeUnless { sshKeysUnreadable },
            onSshKeys = { nav.page = Page.SshKeys },
            runtimeProfiles = profiles.size.takeUnless { profilesUnreadable },
            onRuntimeProfiles = { nav.page = Page.RuntimeProfiles },
            ai = ai,
            onAi = { nav.page = Page.Ai },
            accessTemplates = accessTemplates.size,
            onAccessTemplates = { nav.page = Page.AccessTemplates },
            mcpSummary = if (!mcpSettings.enabled) stringResource(R.string.mcp_off)
            else facts(
                pluralStringResource(R.plurals.mcp_services_count, mcpServices.size, mcpServices.size),
                accessStatus.mcp.connectedClients.takeIf { it > 0 }?.let {
                    pluralStringResource(R.plurals.mcp_clients_online, it, it)
                },
            ),
            onMcp = { nav.page = Page.Mcp },
            remoteAccessSummary = when {
                !remoteConfig.enabled -> stringResource(R.string.mcp_off)
                accessStatus.remoteAccess.running -> stringResource(
                    R.string.remote_access_running,
                    "${accessStatus.remoteAccess.addresses.first()}:${accessStatus.remoteAccess.port}",
                )
                else -> stringResource(R.string.remote_access_on)
            },
            onRemoteAccess = { nav.page = Page.RemoteAccess },
            onAbout = { nav.page = Page.About },
            newVersion = (model.appUpdate.collectAsStateWithLifecycle().value as? AppUpdate.Available)?.release?.versionName,
            onDebug = { nav.page = Page.Debug }.takeIf { isDebugBuild },
            onRepairMode = { model.shortcutRequest.value = ShortcutRequest(ShortcutAction.Repair) },
            pluginRows = pluginRows,
            onPluginRow = onPluginRow,
            modifier = modifier,
        )
        Page.RuntimeProfiles -> RuntimeProfilesPage(
            profiles = profiles,
            usage = profileUsage,
            actions = model.profileActions,
            onOpenProfile = { id, runtime ->
                nav.runtimeProfileOrigin = null
                nav.runtimeProfileId = id
                nav.runtimeProfileRuntime = runtime
                nav.page = Page.RuntimeProfileDetail
            },
            modifier = modifier,
            unreadable = profilesUnreadable,
            onReport = onSendReport?.let { send -> { send(runtimeProfilesReportDraft()) } },
        )
        Page.RuntimeProfileDetail -> {
            val target = latestNonNull(
                profiles.find { it.id == nav.runtimeProfileId }
                    ?: nav.runtimeProfileId?.let { id ->
                        nav.runtimeProfileRuntime?.let { runtime -> RuntimeProfile(id, runtime, name = "") }
                    },
            )
            target?.let { initial ->
                RuntimeProfileDetailPage(
                    initial = initial,
                    profiles = profiles,
                    usage = profileUsage,
                    actions = model.profileActions,
                    onSaved = { saved, isNew ->
                        onProfileSaved(saved, isNew)
                        onClose()
                    },
                    onDeleted = onClose,
                    storageAccess = rememberPermissionStates()[AppPermission.Storage] == true,
                    modifier = modifier,
                )
            }
        }
        Page.HomeDisplay -> HomeDisplayPage(
            settings = navigation.home,
            onChange = { model.setNavigation(navigation.copy(home = it)) },
            modifier = modifier,
        )
        Page.Appearance -> AppearancePage(
            appearance = appearance,
            dark = dark,
            onAppearance = model::setAppearance,
            colorSchemes = colorSchemes,
            colorSelection = colorSelection,
            onColorScheme = model.plugins::selectColorScheme,
            customColors = customColors,
            onCustomColors = ::startCustomColors,
            onEditCustomColors = {
                startCustomColors()
                nav.page = Page.TerminalColors
            },
            barDark = barDark,
            onBarDark = model.plugins::setBarDark,
            fontSize = fontSize,
            onFontSize = model.plugins::setFontSize,
            bellVibrate = bellVibrate,
            onBellVibrate = model::setBellVibrate,
            keyVibrate = keyVibrate,
            onKeyVibrate = model::setKeyVibrate,
            motionScale = motionScale,
            onMotionScale = model::setMotionScale,
            startPage = navigation.startPage,
            onStartPage = { nav.page = Page.StartPage },
            onHomeDisplay = { nav.page = Page.HomeDisplay },
            modifier = modifier,
        )
        Page.TerminalColors -> TerminalColorsPage(
            colors = customColors ?: BuiltInSchemes.resolve(colorSelection, colorSchemes, null),
            fontSize = fontSize,
            onChange = { colors ->
                model.plugins.setCustomColors(colors)
                model.plugins.selectColorScheme(BuiltInSchemes.CUSTOM_KEY)
            },
            modifier = modifier,
        )
        Page.TerminalSettings -> TerminalSettingsPage(
            keyLayouts = keyLayouts,
            keySelection = keySelection,
            onKeyLayout = model.plugins::selectKeyLayout,
            cursorBlink = cursorBlink,
            onCursorBlink = model.plugins::setCursorBlink,
            scrollbackLines = scrollbackLines,
            onScrollbackLines = model.plugins::setScrollbackLines,
            accessibilityControls = accessibilityControls,
            onAccessibilityControls = model.plugins::setAccessibilityControls,
            gestureMode = gestureMode,
            onGestureMode = model::setGestureMode,
            doubleTapChrome = doubleTapChrome,
            onDoubleTapChrome = model::setDoubleTapChrome,
            layoutOptions = terminalLayoutOptions(
                layoutSelection, terminalLayouts, installedPluginList, regionSuspensions, layoutFailure, pluginsRepairing,
            ),
            layoutSelection = layoutSelection,
            onTerminalLayout = { model.selectTerminalLayout(parseTerminalLayoutKey(it)) },
            modifier = modifier,
        )
        Page.AccessTemplates -> {
            val stored by model.accessTemplates.storedTemplates.collectAsStateWithLifecycle()
            AccessTemplatesPage(
                templates = accessTemplates,
                damaged = stored is AccessStorageState.Damaged,
                onClearDamaged = model.accessTemplates::clearDamagedTemplates,
                onOpen = {
                    nav.accessTemplateId = it
                    nav.page = Page.AccessTemplateDetail
                },
                modifier = modifier,
            )
        }
        Page.AccessTemplateDetail -> latestNonNull(accessTemplates.find { it.id == nav.accessTemplateId })?.let { template ->
            val services by model.mcpServices.services.collectAsStateWithLifecycle()
            val remote by model.remoteAccess.config.collectAsStateWithLifecycle()
            val environments by model.backend.snapshot.collectAsStateWithLifecycle()
            AccessTemplateDetailPage(
                template = template,
                users = templateUsers(template.id, services, remote.permission),
                environments = environments.environments.map { AccessObject(it.id, it.displayName()) },
                sshHosts = sshHosts.map { AccessObject(it.id, it.name) },
                onRename = { model.accessTemplates.rename(template.id, it) },
                onChange = { permission ->
                    (template as? UserAccessTemplate)?.let { model.accessTemplates.save(it.copy(permission = permission)) }
                },
                onDuplicate = { name ->
                    model.accessTemplates.duplicate(template.id, name)?.let { nav.accessTemplateId = it.id }
                },
                onDelete = {
                    if (model.accessTemplates.delete(template.id)) onClose()
                },
                modifier = modifier,
            )
        }
        Page.Mcp -> {
            val storedServices by model.mcpServices.storedServices.collectAsStateWithLifecycle()
            val storedSettings by model.mcpServices.storedSettings.collectAsStateWithLifecycle()
            McpPage(
                settings = mcpSettings,
                services = mcpServices,
                templates = accessTemplates,
                damaged = storedServices is AccessStorageState.Damaged || storedSettings is AccessStorageState.Damaged,
                onClearDamaged = {
                    if (storedServices is AccessStorageState.Damaged) model.mcpServices.clearDamagedServices()
                    if (storedSettings is AccessStorageState.Damaged) model.mcpServices.clearDamagedSettings()
                },
                onEnabled = model.mcpServices::setEnabled,
                problem = listenerProblem(accessStatus.mcp),
                onOpen = {
                    nav.mcpServiceId = it.id
                    nav.page = Page.McpService
                },
                modifier = modifier,
            )
        }
        Page.McpService -> latestNonNull(mcpServices.find { it.id == nav.mcpServiceId })?.let { service ->
            // Read when the page shows and after each change; the store holds the sealed value.
            var tokenStatus by remember(service.id) { mutableStateOf(model.mcpServices.tokenStatus(service.id)) }
            McpServicePage(
                service = service,
                templates = accessTemplates,
                addresses = accessStatus.mcp.takeIf { it.running }?.let { mcp ->
                    // An IPv6 loopback host needs brackets in a URL; its colons would read as a port.
                    mcp.addresses.map { address ->
                        val host = if (':' in address) "[$address]" else address
                        "http://$host:${mcp.port}/mcp/${service.pathSegment}"
                    }
                }.orEmpty(),
                tokenStatus = tokenStatus,
                onRename = { model.mcpServices.updateService(service.copy(name = it)) },
                onRevealToken = { model.mcpServices.accessToken(service.id) },
                onRegenerateToken = {
                    model.mcpServices.regenerateToken(service.id).also { tokenStatus = model.mcpServices.tokenStatus(service.id) }
                },
                onPermission = { nav.page = Page.McpServicePermission },
                onDisabled = { model.mcpServices.updateService(service.copy(disabled = it)) },
                onDelete = {
                    model.mcpServices.removeService(service.id)
                    onClose()
                },
                modifier = modifier,
            )
        }
        Page.McpServicePermission -> latestNonNull(mcpServices.find { it.id == nav.mcpServiceId })?.let { service ->
            val environments by model.backend.snapshot.collectAsStateWithLifecycle()
            ServicePermissionPage(
                permission = service.permission,
                templates = accessTemplates,
                environments = environments.environments.map { AccessObject(it.id, it.displayName()) },
                sshHosts = sshHosts.map { AccessObject(it.id, it.name) },
                onChange = { model.mcpServices.updateService(service.copy(permission = it)) },
                onSaveAsTemplate = { name, permission ->
                    val template = UserAccessTemplate(model.accessTemplates.newId(), name, permission)
                    model.accessTemplates.save(template)
                    model.mcpServices.updateService(service.copy(permission = ServicePermission.TemplateRef(template.id)))
                },
                onOpenTemplate = { openTemplateFrom(Page.McpServicePermission, it.id) },
                modifier = modifier,
            )
        }
        Page.RemoteAccess -> {
            val stored by model.remoteAccess.storedConfig.collectAsStateWithLifecycle()
            RemoteAccessPage(
                config = remoteConfig,
                templates = accessTemplates,
                now = System.currentTimeMillis(),
                addresses = accessStatus.remoteAccess.takeIf { it.running }?.let { remote ->
                    remote.addresses.map { "https://$it:${remote.port}" }
                }.orEmpty(),
                problem = listenerProblem(accessStatus.remoteAccess),
                onStartPairing = { model.accessPairing.start().let { PairingCode(it.code, it.expiresAt) } },
                onCancelPairing = model.accessPairing::cancel,
                onEnabled = model::setRemoteAccessEnabled,
                onRegenerateCertificate = model::regenerateRemoteCertificate,
                onPermission = { nav.page = Page.RemoteAccessPermission },
                onRemoveBrowser = { model.remoteAccess.removePairedBrowser(it.id) },
                onRemoveAllBrowsers = model.remoteAccess::clearPairedBrowsers,
                damaged = stored is AccessStorageState.Damaged,
                onClearDamaged = model.remoteAccess::clearDamagedConfig,
                modifier = modifier,
            )
        }
        Page.RemoteAccessPermission -> {
            val environments by model.backend.snapshot.collectAsStateWithLifecycle()
            ServicePermissionPage(
                permission = remoteConfig.permission,
                templates = accessTemplates,
                environments = environments.environments.map { AccessObject(it.id, it.displayName()) },
                sshHosts = sshHosts.map { AccessObject(it.id, it.name) },
                onChange = model.remoteAccess::setPermission,
                onSaveAsTemplate = { name, permission ->
                    val template = UserAccessTemplate(model.accessTemplates.newId(), name, permission)
                    model.accessTemplates.save(template)
                    model.remoteAccess.setPermission(ServicePermission.TemplateRef(template.id))
                },
                onOpenTemplate = { openTemplateFrom(Page.RemoteAccessPermission, it.id) },
                modifier = modifier,
            )
        }
        Page.SshKeys -> SshKeysPage(
            keys = sshKeys,
            hosts = sshHosts,
            unreadable = sshKeysUnreadable,
            onReport = onSendReport?.let { send -> { send(sshKeysReportDraft()) } },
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
                usedBySync = sync?.takeIf { it.method == SyncMethod.Sftp }?.authentication?.keyId == shownKey.id,
                onRename = { model.sshKeys.rename(shownKey.id, it) },
                onDelete = {
                    onClose()
                    model.deleteKey(shownKey.id)
                },
                modifier = modifier,
            )
        }
        Page.About -> AboutPage(
            update = if (model.updatesConfigured) { { AppUpdateRow(model) } } else null,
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
            val passphraseRequest by model.syncService.passphraseRequest.collectAsStateWithLifecycle()
            val authRequest by model.syncService.authRequest.collectAsStateWithLifecycle()
            val secretNames by model.syncSecrets.present.collectAsStateWithLifecycle()
            val unreadableSecrets by model.syncSecrets.unreadable.collectAsStateWithLifecycle()
            val keySyncEnabled by model.sync.keySyncEnabled.collectAsStateWithLifecycle()
            val autoSyncEnabled by model.sync.autoSyncEnabled.collectAsStateWithLifecycle()
            val fullBackup = model.fullBackup
            val fullBackupState by fullBackup.state.collectAsStateWithLifecycle()
            val createPackage = rememberLauncherForActivityResult(
                ActivityResultContracts.CreateDocument("application/octet-stream"),
                fullBackup::startExport,
            )
            val openPackage = rememberLauncherForActivityResult(
                ActivityResultContracts.OpenDocument(),
                fullBackup::pickPackage,
            )
            FullBackupHost(
                state = fullBackupState,
                actions = FullBackupActions(
                    onExport = { passphrase ->
                        fullBackup.prepareExport(passphrase)
                        createPackage.launch(fullBackup.exportFileName())
                    },
                    onPickPackage = { openPackage.launch(arrayOf("*/*")) },
                    onImportPassphrase = fullBackup::submitPassphrase,
                    onConfirmImport = fullBackup::confirmImport,
                    onCancel = fullBackup::cancel,
                    onDismiss = fullBackup::dismiss,
                ),
                modifier = modifier,
            ) { pageModifier, fullBackupItems ->
                SyncSettingsPage(
                    saved = sync,
                    keys = sshKeys,
                    keyActions = keyActions,
                    status = syncStatus,
                    // A failed run always has a saved destination; its method is part of the code.
                    onReportFailure = sync?.method?.let { method ->
                        onSendReport?.let { send ->
                            { failure: SyncFailure -> send(syncReportDraft(failure.name.lowercase(), method.name.lowercase())) }
                        }
                    },
                    plan = syncPlan,
                    conflicts = syncConflicts,
                    snapshots = syncSnapshots,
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
                    onSubmitPassphrase = { current, passphrase ->
                        if (current == null) {
                            model.syncService.setSyncPassphrase(passphrase)
                        } else {
                            // With no keys file on the remote there is nothing to re-seal: the new
                            // passphrase simply becomes the shared one.
                            when (val failure = model.syncService.changeSyncPassphrase(current, passphrase)) {
                                SyncFailure.Missing -> model.syncService.setSyncPassphrase(passphrase)
                                else -> failure
                            }
                        }
                    },
                    onRemoveSyncPassphrase = model.syncService::removeSyncPassphrase,
                    onAutoSyncChanged = model.sync::setAutoSyncEnabled,
                    onAuthComplete = model.syncService::clearAuthRequest,
                    onAuthClose = model.syncService::clearAuthRequest,
                    extraItems = fullBackupItems,
                    modifier = pageModifier,
                )
            }
        }
        Page.Debug -> {
            val chrootCanLeave by model.chrootCanLeave.collectAsStateWithLifecycle()
            DebugPage(
                toggles = listOf(
                    DebugToggle(
                        R.string.chroot_can_leave,
                        chrootCanLeave,
                        warning = R.string.chroot_can_leave_body,
                        onChange = model::setChrootCanLeave,
                    ),
                ),
                modifier = modifier,
            )
        }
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

/** Why an enabled listener is not running, in the settings pages' words; null when it runs or is off. */
@Composable
private fun listenerProblem(listener: AccessListenerStatus): String? = when (listener.error) {
    null -> null
    AccessListenerError.NoNetwork -> stringResource(R.string.access_no_network)
    AccessListenerError.BindFailed -> stringResource(R.string.access_bind_failed, listener.port)
    AccessListenerError.NoCertificate -> stringResource(R.string.remote_access_no_certificate)
    AccessListenerError.AcceptFailed -> stringResource(R.string.access_accept_failed)
    AccessListenerError.RepairMode -> stringResource(R.string.access_repair_mode)
}
