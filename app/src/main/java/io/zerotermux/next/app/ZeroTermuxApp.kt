package io.zerotermux.next.app

import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.zerotermux.next.R
import io.zerotermux.next.common.ActionIconButton
import io.zerotermux.next.common.ActionTextButton
import io.zerotermux.next.common.AddButton
import io.zerotermux.next.common.AppIcon
import io.zerotermux.next.common.AppTopBar
import io.zerotermux.next.common.AppearanceSettings
import io.zerotermux.next.common.DistributionIcon
import io.zerotermux.next.common.NavigationSettings
import io.zerotermux.next.common.SHORT_UI_TRANSITION_MS
import io.zerotermux.next.common.actionRow
import io.zerotermux.next.common.actionSelection
import io.zerotermux.next.common.displayName
import io.zerotermux.next.common.facts
import io.zerotermux.next.common.plainText
import io.zerotermux.next.common.relativeTime
import io.zerotermux.next.common.rememberNow
import io.zerotermux.next.common.stringResource
import io.zerotermux.next.environment.data.Distribution
import io.zerotermux.next.environment.data.EnvironmentSnapshot
import io.zerotermux.next.environment.data.EnvironmentStatus
import io.zerotermux.next.environment.data.LinuxEnvironment
import io.zerotermux.next.environment.data.PreviewManifest
import io.zerotermux.next.environment.data.TerminalSession
import io.zerotermux.next.environment.data.previewFilename
import io.zerotermux.next.environment.data.writePreviewManifests
import io.zerotermux.next.environment.ui.CreateEnvironmentScreen
import io.zerotermux.next.environment.ui.EmptyContent
import io.zerotermux.next.environment.ui.EnvironmentBatchBar
import io.zerotermux.next.environment.ui.EnvironmentDetails
import io.zerotermux.next.environment.ui.EnvironmentHome
import io.zerotermux.next.environment.ui.HomeGroupHeading
import io.zerotermux.next.environment.ui.label
import io.zerotermux.next.plugins.ui.PluginCatalog
import io.zerotermux.next.plugins.ui.PluginDetail
import io.zerotermux.next.plugins.ui.PluginMarket
import io.zerotermux.next.repair.RepairPage
import io.zerotermux.next.settings.ui.AboutPage
import io.zerotermux.next.settings.ui.AppLanguages
import io.zerotermux.next.settings.ui.AppPermission
import io.zerotermux.next.settings.ui.HomeDisplayPage
import io.zerotermux.next.settings.ui.LanguageSettings
import io.zerotermux.next.settings.ui.LicensesPage
import io.zerotermux.next.settings.ui.LocalLanguageSwitcher
import io.zerotermux.next.settings.ui.PermissionReminders
import io.zerotermux.next.settings.ui.PermissionsPage
import io.zerotermux.next.settings.ui.SettingsPage
import io.zerotermux.next.settings.ui.StartPageSettings
import io.zerotermux.next.settings.ui.rememberPermissionRequester
import io.zerotermux.next.settings.ui.rememberPermissionStates
import io.zerotermux.next.ssh.data.SshPreviewState
import io.zerotermux.next.ssh.ui.AuthStep
import io.zerotermux.next.ssh.ui.SimulatedAuthenticationDialog
import io.zerotermux.next.ssh.ui.SshHostDialog
import io.zerotermux.next.ssh.ui.SshHostIcon
import io.zerotermux.next.ssh.ui.SshKeyAddButton
import io.zerotermux.next.ssh.ui.SshKeyDetailPage
import io.zerotermux.next.ssh.ui.SshKeysPage
import io.zerotermux.next.ssh.ui.endpoint
import io.zerotermux.next.ssh.ui.initialStep
import io.zerotermux.next.sync.ui.SyncConfiguration
import io.zerotermux.next.sync.ui.SyncSettingsPage
import io.zerotermux.next.terminal.TerminalScreen
import io.zerotermux.next.terminal.TerminalTab
import io.zerotermux.next.terminal.TerminalTextStyle

/** Identifies one screen; a change of key is a page transition, anything else updates in place. */
private data class ScreenKey(
    val page: Page?,
    val environmentId: Long?,
    val pluginId: String?,
    val sshHostId: String?,
    val depth: Int,
)

private const val PAGE_TRANSITION_MS = 300

/** Going deeper: the new page comes in from the right while the old one drifts left and fades. */
private fun pageForward(): ContentTransform =
    (slideInHorizontally(tween(PAGE_TRANSITION_MS, easing = FastOutSlowInEasing)) { it / 3 } +
        fadeIn(tween(PAGE_TRANSITION_MS / 2, delayMillis = PAGE_TRANSITION_MS / 6))) togetherWith
        (slideOutHorizontally(tween(PAGE_TRANSITION_MS, easing = FastOutSlowInEasing)) { -it / 6 } +
            fadeOut(tween(PAGE_TRANSITION_MS / 2)))

private fun pageBackward(): ContentTransform =
    (slideInHorizontally(tween(PAGE_TRANSITION_MS, easing = FastOutSlowInEasing)) { -it / 6 } +
        fadeIn(tween(PAGE_TRANSITION_MS / 2, delayMillis = PAGE_TRANSITION_MS / 6))) togetherWith
        (slideOutHorizontally(tween(PAGE_TRANSITION_MS, easing = FastOutSlowInEasing)) { it / 3 } +
            fadeOut(tween(PAGE_TRANSITION_MS / 2)))

/** Material fade-through for switching between top-level destinations. */
internal fun fadeThrough(): ContentTransform =
    (fadeIn(tween(210, delayMillis = 90)) + scaleIn(tween(210, delayMillis = 90), initialScale = 0.94f)) togetherWith
        fadeOut(tween(90))

@Composable
private fun <T : Any> latestNonNull(value: T?): T? {
    val held = remember { arrayOfNulls<Any>(1) }
    if (value != null) held[0] = value
    @Suppress("UNCHECKED_CAST")
    return held[0] as T?
}

private enum class Page { Settings, Debug, HomeDisplay, StartPage, Language, Permissions, Repair, Sync, SshKeys, SshKeyDetail, About, Licenses, Details, Terminal, SshTerminal, Creation, PluginDetail }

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
    var destination by rememberSaveable { mutableStateOf(navigation.startPage) }
    var page by rememberSaveable { mutableStateOf<Page?>(null) }
    var environmentId by rememberSaveable { mutableStateOf<Long?>(null) }
    var terminalSessionId by rememberSaveable { mutableStateOf<Long?>(null) }
    var pluginId by rememberSaveable { mutableStateOf<String?>(null) }
    var sshKeyId by rememberSaveable { mutableStateOf<String?>(null) }
    val sshKeys by model.sshKeys.keys.collectAsStateWithLifecycle()
    var showAdd by rememberSaveable { mutableStateOf(false) }
    var createFor by rememberSaveable { mutableStateOf<Distribution?>(null) }
    val installedPlugins by model.plugins.installed.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val permissionStates = rememberPermissionStates()
    val requestPermission = rememberPermissionRequester()
    var dismissedReminders by remember { mutableStateOf(PermissionReminders.dismissed(context)) }
    var permissionsFromSettings by rememberSaveable { mutableStateOf(false) }
    val missingPermissions = AppPermission.entries.filter { it.checkable && permissionStates[it] == false }
    val remindPermissions = missingPermissions.filter { it.remind && it.name !in dismissedReminders }
    var terminalFromDetails by rememberSaveable { mutableStateOf(false) }
    var stopTarget by rememberSaveable { mutableStateOf<Long?>(null) }
    var renameTarget by rememberSaveable { mutableStateOf<Long?>(null) }
    var deleteTarget by rememberSaveable { mutableStateOf<Long?>(null) }
    var sshSessionId by rememberSaveable { mutableStateOf<String?>(null) }
    var showAddSsh by rememberSaveable { mutableStateOf(false) }
    var editSshId by rememberSaveable { mutableStateOf<String?>(null) }
    var authHostId by rememberSaveable { mutableStateOf<String?>(null) }
    var authStep by rememberSaveable { mutableStateOf<AuthStep?>(null) }
    var selecting by rememberSaveable { mutableStateOf(false) }
    var selectedIds by rememberSaveable { mutableStateOf(emptyList<Long>()) }
    var showBatchDelete by rememberSaveable { mutableStateOf(false) }
    var exportRequestedIds by rememberSaveable { mutableStateOf(emptyList<Long>()) }
    var exportingBatch by remember { mutableStateOf(false) }
    var batchExported by rememberSaveable { mutableStateOf<Int?>(null) }
    var batchRequestedCount by rememberSaveable { mutableIntStateOf(0) }

    val environment = snapshot.environments.find { it.id == environmentId }
    val stopEnvironment = snapshot.environments.find { it.id == stopTarget }
    val renameEnvironment = snapshot.environments.find { it.id == renameTarget }
    val deleteEnvironment = snapshot.environments.find { it.id == deleteTarget }
    val sshSession = ssh.sessions.find { it.id == sshSessionId }
    val sshHost = ssh.hosts.find { it.id == sshSession?.hostId }
    val authHost = ssh.hosts.find { it.id == authHostId }
    val selected = snapshot.environments.filter { it.id in selectedIds }
    val selectionVisible = selecting && page == null && destination == Destination.Environments
    val canBatchDelete = selected.isNotEmpty()
    val canBatchExport = selected.isNotEmpty()
    val scope = rememberCoroutineScope()
    val exportFolder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        val requested = snapshot.environments.filter { it.id in exportRequestedIds }
        exportRequestedIds = emptyList()
        if (uri != null && requested.isNotEmpty()) {
            val manifests = requested.map { environment ->
                val name = environment.customName ?: context.getString(environment.distribution.label)
                PreviewManifest(environment.distribution, name, previewFilename(name))
            }
            exportingBatch = true
            scope.launch {
                batchRequestedCount = manifests.size
                batchExported = withContext(Dispatchers.IO) { writePreviewManifests(context, uri, manifests) }
                exportingBatch = false
            }
        }
    }
    val parentTitle = when (destination) {
        Destination.Environments -> R.string.app_name
        Destination.Sessions -> R.string.sessions
        Destination.Plugins -> R.string.plugin_market
    }
    fun closePage() {
        if (page == Page.SshKeyDetail) {
            page = Page.SshKeys
            return
        }
        if (page == Page.Licenses) {
            page = Page.About
            return
        }
        if (page == Page.Debug || page == Page.StartPage || page == Page.Language || page == Page.Sync ||
            page == Page.SshKeys || page == Page.About ||
            (page == Page.Permissions && permissionsFromSettings) ||
            page == Page.HomeDisplay
        ) {
            page = Page.Settings
            return
        }
        if (page == Page.PluginDetail) {
            page = null
            pluginId = null
            return
        }
        if (page == Page.Terminal && terminalFromDetails && environment != null) {
            terminalFromDetails = false
            page = Page.Details
            return
        }
        page = null
        environmentId = null
        terminalSessionId = null
        sshSessionId = null
        createFor = null
    }

    fun stopSelecting() {
        selectedIds = emptyList()
        selecting = false
    }

    fun toggleSelection(id: Long) {
        selecting = true
        selectedIds = if (id in selectedIds) selectedIds - id else selectedIds + id
    }

    fun showTerminal(environment: Long, session: Long) {
        terminalFromDetails = page == Page.Details
        environmentId = environment
        terminalSessionId = session
        page = Page.Terminal
    }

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

    fun openSshSession(id: String) {
        sshSessionId = id
        page = Page.SshTerminal
    }

    fun clearAuthentication() {
        authHostId = null
        authStep = null
    }

    fun connectToSshHost(hostId: String) {
        val host = ssh.hosts.find { it.id == hostId } ?: return
        // A host whose key was deleted asks for a sign-in method again before connecting.
        if (!host.authentication.isReady) {
            editSshId = hostId
            return
        }
        val requiredStep = host.authentication.initialStep(model.sshKeys)
        if (requiredStep == null) {
            model.ssh.open(hostId)?.let(::openSshSession)
        } else {
            authHostId = hostId
            authStep = requiredStep
        }
    }

    val screenKey = ScreenKey(
        page = page,
        environmentId = environmentId.takeIf { page == Page.Terminal || page == Page.Details },
        pluginId = pluginId.takeIf { page == Page.PluginDetail } ?: sshKeyId.takeIf { page == Page.SshKeyDetail },
        sshHostId = sshHost?.id.takeIf { page == Page.SshTerminal },
        depth = when (page) {
            null -> 0
            Page.Debug, Page.StartPage, Page.Language, Page.Sync, Page.SshKeys, Page.About -> 2
            Page.SshKeyDetail, Page.Licenses -> 3
            Page.Permissions -> if (permissionsFromSettings) 2 else 1
            Page.HomeDisplay -> 2
            Page.Terminal -> if (terminalFromDetails) 2 else 1
            else -> 1
        },
    )

    var repairedIds by rememberSaveable { mutableStateOf(emptyList<Long>()) }
    val shortcutRequest by model.shortcutRequest.collectAsStateWithLifecycle()
    LaunchedEffect(shortcutRequest) {
        val request = shortcutRequest ?: return@LaunchedEffect
        model.shortcutRequest.value = null
        // Each shortcut starts from the top level, the way the launcher icon itself would.
        page = null
        environmentId = null
        terminalSessionId = null
        sshSessionId = null
        pluginId = null
        stopSelecting()
        when (request) {
            ShortcutAction.Continue -> {
                destination = Destination.Environments
                snapshot.latest?.let(::resume)
            }
            ShortcutAction.NewSession -> {
                destination = Destination.Environments
                val environment = snapshot.latest?.environmentId
                if (environment != null) model.backend.newSession(environment)?.let { showTerminal(environment, it) }
            }
            ShortcutAction.Ssh -> {
                destination = Destination.Environments
                val host = ssh.hosts.filter { it.lastConnectedAt != null }.maxByOrNull { it.lastConnectedAt!! }
                    ?: ssh.hosts.firstOrNull()
                if (host != null) connectToSshHost(host.id) else showAddSsh = true
            }
            ShortcutAction.Plugins -> destination = Destination.Plugins
            ShortcutAction.Repair -> {
                repairedIds = emptyList()
                page = Page.Repair
            }
        }
    }
    val configuration = LocalConfiguration.current
    LaunchedEffect(snapshot.latest?.environmentId, snapshot.environments, ssh.hosts, configuration) {
        publishAppShortcuts(context, snapshot, ssh.hosts)
    }

    LaunchedEffect(page, sshSession) {
        if (page == Page.SshTerminal && sshSession == null) closePage()
    }

    BackHandler(enabled = page != null || destination != Destination.Environments || selectionVisible) {
        when {
            page != null -> closePage()
            selectionVisible -> stopSelecting()
            else -> destination = Destination.Environments
        }
    }

    val terminalEnvironment = environment
    val terminalSession = snapshot.terminals.find { it.id == terminalSessionId }
    LaunchedEffect(page, terminalSession) {
        if (page == Page.Terminal && terminalSession == null) closePage()
    }
    AnimatedContent(
        targetState = screenKey,
        transitionSpec = {
            if (targetState.depth >= initialState.depth) pageForward() else pageBackward()
        },
        label = "page",
    ) { key ->
        // The leaving page keeps drawing what it showed, even after its state was cleared.
        val environment = latestNonNull(snapshot.environments.find { it.id == key.environmentId })
        val terminalSession = latestNonNull(
            snapshot.terminals.find { it.id == terminalSessionId && it.environmentId == key.environmentId },
        )
        val sshHost = latestNonNull(ssh.hosts.find { it.id == key.sshHostId })
        val sshSession = latestNonNull(ssh.sessions.find { it.id == sshSessionId && it.hostId == key.sshHostId })
        val title = when (key.page) {
            Page.Settings -> stringResource(R.string.settings)
            Page.Debug -> stringResource(R.string.debug_tools)
            Page.HomeDisplay -> stringResource(R.string.home_display)
            Page.StartPage -> stringResource(R.string.start_page)
            Page.Language -> stringResource(R.string.language)
            Page.Permissions -> stringResource(R.string.permissions)
            Page.Repair -> stringResource(R.string.repair_mode)
            Page.SshKeys -> stringResource(R.string.ssh_keys)
            Page.SshKeyDetail -> stringResource(R.string.ssh_key_details)
            Page.About -> stringResource(R.string.about)
            Page.Licenses -> stringResource(R.string.open_source_licenses)
            Page.Sync -> stringResource(R.string.sync)
            Page.Creation -> stringResource(R.string.create_environment_title)
            Page.Details -> stringResource(R.string.environment_details)
            Page.PluginDetail -> stringResource(R.string.plugin_details)
            Page.Terminal -> environment?.displayName()
                ?: stringResource(parentTitle)
            Page.SshTerminal -> sshHost?.name ?: stringResource(R.string.ssh_terminal)
            null -> stringResource(parentTitle)
        }

        if (key.page == Page.Terminal && environment != null && terminalSession != null) {
            val terminalEnvironment = environment
            val (user, host) = when (terminalEnvironment.distribution) {
                Distribution.Termux -> "u0_a312" to "localhost"
                Distribution.Debian -> "dev" to "debian"
                Distribution.Ubuntu -> "dev" to "ubuntu"
                Distribution.Alpine -> "root" to "alpine"
            }
            TerminalScreen(
                title = terminalEnvironment.displayName(),
                user = user,
                host = host,
                leading = { DistributionIcon(terminalEnvironment.distribution) },
                tabs = snapshot.terminalsOf(terminalEnvironment.id).sortedBy { it.number }.map {
                    TerminalTab(it.id.toString(), it.number, it.directory, it.lastCommand, it.lastActiveAt, it.runningProgram)
                },
                currentKey = terminalSession.id.toString(),
                onBack = ::closePage,
                onSelect = { key ->
                    model.backend.touchSession(key.toLong())
                    terminalSessionId = key.toLong()
                },
                onNew = { model.backend.newSession(terminalEnvironment.id)?.let { terminalSessionId = it } },
                onClose = { key ->
                    val remaining = snapshot.terminalsOf(terminalEnvironment.id).filterNot { it.id == key.toLong() }
                    model.backend.closeSession(key.toLong())
                    if (key.toLong() == terminalSessionId) {
                        val next = remaining.firstOrNull()
                        if (next == null) closePage() else terminalSessionId = next.id
                    }
                },
            )
        } else if (key.page == Page.SshTerminal && sshSession != null && sshHost != null) {
            val hostSessions = ssh.sessions.filter { it.hostId == sshHost.id }
            TerminalScreen(
                title = sshHost.name,
                user = sshHost.username,
                host = sshHost.address.substringBefore('.'),
                leading = { SshHostIcon(sshHost) },
                tabs = hostSessions.map { TerminalTab(it.id, it.number, "~", null, it.openedAt) },
                currentKey = sshSession.id,
                onBack = ::closePage,
                onSelect = { sshSessionId = it },
                onNew = { model.ssh.open(sshHost.id)?.let { sshSessionId = it } },
                onClose = { key ->
                    val remaining = hostSessions.filterNot { it.id == key }
                    model.ssh.close(key)
                    if (key == sshSessionId) {
                        val next = remaining.firstOrNull()
                        if (next == null) closePage() else sshSessionId = next.id
                    }
                },
            )
        } else if (key.page == Page.Creation) {
            CreateEnvironmentScreen(
                initialDistribution = createFor,
                existingNames = snapshot.environments.map { it.displayName() },
                onExit = ::closePage,
                onCreate = model.backend::createEnvironment,
                onEnableTermux = { openTerminal(model.backend.enableTermux()) },
                onStart = { id ->
                    environmentId = id
                    page = Page.Details
                    model.start(id)
                },
            )
        } else Scaffold(
            topBar = {
                AppTopBar(
                    title = if (selectionVisible) {
                        pluralStringResource(R.plurals.selection_count, selected.size, selected.size)
                    } else title,
                    brandMark = !selectionVisible && key.page == null && destination == Destination.Environments,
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
                            val selectable = snapshot.environments.filter { it.canDelete }
                            val allSelected = selected.size == selectable.size
                            ActionTextButton(onClick = {
                                selectedIds = if (allSelected) emptyList() else selectable.map { it.id }
                            }) {
                                Text(stringResource(if (allSelected) R.string.clear_selection else R.string.select_all))
                            }
                        } else if (key.page == Page.SshKeys) {
                            SshKeyAddButton(onCreated = {})
                        } else if (key.page == null) {
                            if (destination == Destination.Environments &&
                                (snapshot.environments.isNotEmpty() || ssh.hosts.isNotEmpty())
                            ) {
                                AddButton { showAdd = true }
                            }
                            ActionIconButton(onClick = { page = Page.Settings }) {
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
                        canExport = canBatchExport && !exportingBatch && exportRequestedIds.isEmpty(),
                        canDelete = canBatchDelete && !exportingBatch,
                        onExport = {
                            if (exportRequestedIds.isEmpty()) {
                                exportRequestedIds = selected.map { it.id }
                                exportFolder.launch(null)
                            }
                        },
                        onDelete = { showBatchDelete = true },
                    )
                } else if (key.page == null) {
                    EnvironmentNavigation(selected = destination, onSelect = { destination = it })
                } }
            },
        ) { padding ->
            val modifier = Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding)
            when (key.page) {
                Page.Creation -> Unit
                Page.Settings -> SettingsPage(
                    appearance = appearance,
                    dark = dark,
                    onAppearance = model::setAppearance,
                    startPage = navigation.startPage,
                    onStartPage = { page = Page.StartPage },
                    language = AppLanguages.current(context),
                    onLanguage = { page = Page.Language },
                    missingPermissions = missingPermissions.size,
                    onPermissions = {
                        permissionsFromSettings = true
                        page = Page.Permissions
                    },
                    onHomeDisplay = { page = Page.HomeDisplay },
                    sync = sync,
                    onSync = { page = Page.Sync },
                    sshKeys = sshKeys.size,
                    onSshKeys = { page = Page.SshKeys },
                    onAbout = { page = Page.About },
                    onDebug = { page = Page.Debug }.takeIf { isDebugBuild },
                    modifier = modifier,
                )
                Page.HomeDisplay -> HomeDisplayPage(
                    settings = navigation.home,
                    onChange = { model.setNavigation(navigation.copy(home = it)) },
                    modifier = modifier,
                )
                Page.SshKeys -> SshKeysPage(
                    keys = sshKeys,
                    hosts = ssh.hosts,
                    onOpen = {
                        sshKeyId = it
                        page = Page.SshKeyDetail
                    },
                    modifier = modifier,
                )
                Page.SshKeyDetail -> latestNonNull(sshKeys.find { it.id == key.pluginId })?.let { shownKey ->
                    SshKeyDetailPage(
                        key = shownKey,
                        hosts = ssh.hosts,
                        onRename = { model.sshKeys.rename(shownKey.id, it) },
                        onDelete = {
                            closePage()
                            model.deleteKey(shownKey.id)
                        },
                        modifier = modifier,
                    )
                }
                Page.About -> AboutPage(onLicenses = { page = Page.Licenses }, modifier = modifier)
                Page.Licenses -> LicensesPage(modifier = modifier)
                Page.Repair -> RepairPage(
                    environments = snapshot.environments,
                    repaired = repairedIds.toSet(),
                    enabledPlugins = installedPlugins.values.count { it.enabled },
                    onRepair = {
                        model.backend.repair(it)
                        repairedIds = repairedIds + it
                    },
                    onDisablePlugins = model.plugins::disableAll,
                    onExit = ::closePage,
                    modifier = modifier,
                )
                Page.Permissions -> PermissionsPage(
                    states = permissionStates,
                    onGrant = requestPermission,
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
                Page.Sync -> SyncSettingsPage(saved = sync, onSave = model.sync::save, modifier = modifier)
                Page.Debug -> DebugPage(
                    showExamples = snapshot.showExamples,
                    onShowExamples = model::setExamples,
                    modifier = modifier,
                )
                Page.Details -> if (environment != null) {
                    EnvironmentDetails(
                        environment = environment,
                        sessions = snapshot.terminalsOf(environment.id),
                        plugins = PluginCatalog.mapNotNull { plugin ->
                            installedPlugins[plugin.id]?.takeIf { install ->
                                plugin.appliesTo(environment) && (install.environments == null || environment.id in install.environments)
                            }?.let { plugin to it }
                        },
                        onPrimary = { primaryAction(environment) },
                        onNewSession = { model.backend.newSession(environment.id)?.let { showTerminal(environment.id, it) } },
                        onOpenSession = ::resume,
                        onOpenPlugin = {
                            pluginId = it
                            page = Page.PluginDetail
                        },
                        onStop = { stopTarget = environment.id },
                        onRename = { renameTarget = environment.id },
                        onDelete = { deleteTarget = environment.id },
                        modifier = modifier,
                    )
                }
                Page.Terminal, Page.SshTerminal -> Unit
                Page.PluginDetail -> PluginCatalog.find { it.id == key.pluginId }?.let { plugin ->
                    PluginDetail(
                        plugin = plugin,
                        install = installedPlugins[plugin.id],
                        environments = snapshot.environments,
                        onInstall = { model.plugins.install(plugin, it) },
                        onEnabled = { model.plugins.setEnabled(plugin.id, it) },
                        onUninstall = { model.plugins.uninstall(plugin.id) },
                        modifier = modifier,
                    )
                }
                null -> AnimatedContent(
                    targetState = destination,
                    transitionSpec = { fadeThrough() },
                    label = "destination",
                ) { shown -> when (shown) {
                    Destination.Environments -> EnvironmentHome(
                        snapshot = snapshot,
                        sshHosts = ssh.hosts,
                        display = navigation.home,
                        showAdd = showAdd,
                        onShowAdd = { showAdd = it },
                        onCreate = { page = Page.Creation },
                        onInstallUbuntu = {
                            createFor = Distribution.Ubuntu
                            page = Page.Creation
                        },
                        onEnableTermux = { openTerminal(model.backend.enableTermux()) },
                        onResume = ::resume,
                        missingPermissions = remindPermissions,
                        onDismissPermissions = {
                            PermissionReminders.dismiss(context, remindPermissions)
                            dismissedReminders = PermissionReminders.dismissed(context)
                        },
                        onOpenPermissions = {
                            permissionsFromSettings = false
                            page = Page.Permissions
                        },
                        onDetails = {
                            environmentId = it
                            page = Page.Details
                        },
                        onPrimary = ::primaryAction,
                        onAddSsh = { showAddSsh = true },
                        onOpenSsh = ::connectToSshHost,
                        onEditSsh = { editSshId = it },
                        selectedIds = if (selectionVisible) selectedIds.toSet() else null,
                        onSelect = ::toggleSelection,
                        modifier = modifier,
                    )
                    Destination.Sessions -> SessionList(
                        snapshot = snapshot,
                        ssh = ssh,
                        onOpen = ::resume,
                        onOpenSsh = ::openSshSession,
                        onEnvironmentTab = { destination = Destination.Environments },
                        modifier = modifier,
                    )
                    Destination.Plugins -> PluginMarket(
                        installed = installedPlugins,
                        environments = snapshot.environments,
                        onOpen = {
                            pluginId = it
                            page = Page.PluginDetail
                        },
                        modifier = modifier,
                    )
                } }
            }
        }
    }

    if (showAddSsh || editSshId != null) {
        SshHostDialog(
            host = ssh.hosts.find { it.id == editSshId },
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
    val step = authStep
    if (authHost != null && step != null) {
        SimulatedAuthenticationDialog(
            host = authHost,
            step = step,
            onStep = { authStep = it },
            onComplete = {
                clearAuthentication()
                model.ssh.open(authHost.id)?.let(::openSshSession)
            },
            onChangeMethod = {
                clearAuthentication()
                editSshId = authHost.id
            },
            onClose = ::clearAuthentication,
        )
    }
    if (stopEnvironment != null) {
        AlertDialog(
            onDismissRequest = { stopTarget = null },
            title = {
                Text(
                    stringResource(
                        R.string.stop_confirmation,
                        stopEnvironment.displayName(),
                    ),
                )
            },
            text = {
                val body = if (stopEnvironment.id in snapshot.sessions) {
                    R.string.stop_confirmation_active
                } else {
                    R.string.stop_confirmation_idle
                }
                Text(stringResource(body))
            },
            dismissButton = {
                ActionTextButton(onClick = { stopTarget = null }) { Text(stringResource(R.string.cancel)) }
            },
            confirmButton = {
                ActionTextButton(onClick = {
                    model.backend.stop(stopEnvironment.id)
                    stopTarget = null
                }) { Text(stringResource(R.string.stop)) }
            },
        )
    }
    if (renameEnvironment != null) {
        RenameEnvironmentDialog(
            environment = renameEnvironment,
            onDismiss = { renameTarget = null },
            onSave = { name ->
                model.backend.rename(renameEnvironment.id, name)
                renameTarget = null
            },
        )
    }
    if (deleteEnvironment != null) {
        AlertDialog(
            onDismissRequest = { deleteTarget = null },
            title = {
                Text(stringResource(R.string.delete_environment_confirmation, deleteEnvironment.displayName()))
            },
            text = {
                Text(
                    stringResource(
                        if (deleteEnvironment.id in snapshot.sessions) R.string.delete_environment_active
                        else R.string.delete_environment_idle,
                    ),
                )
            },
            dismissButton = {
                ActionTextButton(onClick = { deleteTarget = null }) { Text(stringResource(R.string.cancel)) }
            },
            confirmButton = {
                ActionTextButton(
                    onClick = {
                        if (model.backend.delete(deleteEnvironment.id)) closePage()
                        deleteTarget = null
                    },
                    contentColor = MaterialTheme.colorScheme.error,
                ) { Text(stringResource(R.string.delete_environment)) }
            },
        )
    }
    if (showBatchDelete) {
        val affectedSessions = snapshot.sessions.count { it in selectedIds }
        AlertDialog(
            onDismissRequest = { showBatchDelete = false },
            title = {
                // With one environment selected the dialog names it, like the single delete does.
                Text(
                    selected.singleOrNull()?.let { stringResource(R.string.delete_environment_confirmation, it.displayName()) }
                        ?: pluralStringResource(R.plurals.batch_delete_confirmation, selected.size, selected.size),
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.batch_delete_configs_only))
                    if (affectedSessions > 0) {
                        Text(pluralStringResource(R.plurals.batch_delete_sessions, affectedSessions, affectedSessions))
                    }
                }
            },
            dismissButton = {
                ActionTextButton(onClick = { showBatchDelete = false }) { Text(stringResource(R.string.cancel)) }
            },
            confirmButton = {
                ActionTextButton(
                    enabled = canBatchDelete,
                    onClick = {
                        if (model.backend.deleteAll(selected.map { it.id }.toSet())) stopSelecting()
                        showBatchDelete = false
                    },
                    contentColor = MaterialTheme.colorScheme.error,
                ) { Text(stringResource(R.string.action_delete)) }
            },
        )
    }
    val exported = batchExported
    if (exported != null) {
        AlertDialog(
            onDismissRequest = { batchExported = null },
            title = { Text(stringResource(R.string.action_export)) },
            text = {
                Text(
                    if (exported == batchRequestedCount) {
                        pluralStringResource(R.plurals.batch_export_success, exported, exported)
                    } else {
                        stringResource(R.string.batch_export_result, exported, batchRequestedCount)
                    },
                )
            },
            confirmButton = {
                ActionTextButton(onClick = { batchExported = null }) { Text(stringResource(R.string.close)) }
            },
        )
    }
}

@Composable
private fun RenameEnvironmentDialog(
    environment: LinuxEnvironment,
    onDismiss: () -> Unit,
    onSave: (String) -> Unit,
) {
    val previous = environment.displayName().plainText()
    var name by rememberSaveable(environment.id) { mutableStateOf(previous) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.rename_environment)) },
        text = {
            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                label = { Text(stringResource(R.string.environment_name)) },
                singleLine = true,
            )
        },
        dismissButton = {
            ActionTextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
        },
        confirmButton = {
            ActionTextButton(
                onClick = { onSave(name.trim()) },
                enabled = name.isNotBlank() && name.trim() != previous,
            ) {
                Text(stringResource(R.string.save_environment_name))
            }
        },
    )
}

@Composable
private fun SessionList(
    snapshot: EnvironmentSnapshot,
    ssh: SshPreviewState,
    onOpen: (TerminalSession) -> Unit,
    onOpenSsh: (String) -> Unit,
    onEnvironmentTab: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val sessions = snapshot.terminals.sortedByDescending { it.lastActiveAt }
    if (sessions.isEmpty() && ssh.sessions.isEmpty()) {
        EmptyContent(
            icon = R.drawable.ic_terminal,
            title = stringResource(R.string.no_sessions),
            message = stringResource(R.string.no_sessions_body),
            modifier = modifier,
            action = {
                ActionTextButton(onClick = onEnvironmentTab) {
                    Text(stringResource(R.string.back_to_environments))
                }
            },
        )
        return
    }
    val now = rememberNow()
    CenteredList(modifier) {
        if (sessions.isNotEmpty()) item { HomeGroupHeading(stringResource(R.string.local_sessions)) }
        items(sessions, key = { it.id }) { session ->
            val environment = snapshot.environments.find { it.id == session.environmentId } ?: return@items
            ListItem(
                modifier = Modifier.animateItem().clip(MaterialTheme.shapes.large).actionRow { onOpen(session) },
                leadingContent = { DistributionIcon(environment.distribution) },
                headlineContent = {
                    Text(facts(environment.displayName(), stringResource(R.string.session_number, session.number)))
                },
                supportingContent = {
                    Column {
                        Text(session.directory, style = TerminalTextStyle, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        session.lastCommand?.let { Text("$ $it", style = TerminalTextStyle, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                        Text(relativeTime(session.lastActiveAt, now), style = MaterialTheme.typography.bodySmall)
                    }
                },
                colors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
            )
        }
        if (ssh.sessions.isNotEmpty()) item { HomeGroupHeading(stringResource(R.string.my_ssh_sessions)) }
        items(ssh.sessions, key = { it.id }) { session ->
            val host = ssh.hosts.find { it.id == session.hostId }
            if (host != null) {
                ListItem(
                    modifier = Modifier.animateItem().clip(MaterialTheme.shapes.large).actionRow { onOpenSsh(session.id) },
                    leadingContent = { SshHostIcon(host) },
                    headlineContent = { Text(facts(host.name, stringResource(R.string.session_number, session.number))) },
                    supportingContent = { Text(host.endpoint()) },
                    colors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                )
            }
        }
    }
}

@Composable
private fun DebugPage(
    showExamples: Boolean,
    onShowExamples: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    CenteredList(modifier) {
        item {
            ListItem(
                modifier = Modifier.toggleable(
                    value = showExamples,
                    role = Role.Switch,
                    onValueChange = onShowExamples,
                ),
                headlineContent = { Text(stringResource(R.string.demo_data)) },
                supportingContent = { Text(stringResource(R.string.demo_data_body)) },
                trailingContent = { Switch(checked = showExamples, onCheckedChange = null) },
            )
        }
    }
}

@Composable
internal fun ChoiceRow(
    label: Int,
    selected: Boolean,
    onClick: () -> Unit,
    trailingContent: (@Composable () -> Unit)? = null,
) {
    ListItem(
        headlineContent = { Text(stringResource(label)) },
        leadingContent = { RadioButton(selected = selected, onClick = null) },
        trailingContent = trailingContent,
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = Modifier.actionSelection(selected = selected, role = Role.RadioButton, onClick = onClick),
    )
}

@Composable
internal fun CenteredList(
    modifier: Modifier,
    content: androidx.compose.foundation.lazy.LazyListScope.() -> Unit,
) {
    Box(modifier, contentAlignment = Alignment.TopCenter) {
        LazyColumn(
            modifier = Modifier.widthIn(max = 720.dp).fillMaxWidth(),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            content = content,
        )
    }
}
