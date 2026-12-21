package dev.zerotermux.plugins.ui

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.net.toUri
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.platform.LocalContext
import android.content.Intent
import androidx.compose.ui.res.painterResource
import androidx.compose.material3.Icon
import androidx.compose.runtime.setValue
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.dp
import dev.zerotermux.R
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.foundation.lazy.rememberLazyListState
import dev.zerotermux.common.AppDialog
import dev.zerotermux.common.CenteredList
import dev.zerotermux.common.FieldSupportingText
import dev.zerotermux.common.LineMark
import dev.zerotermux.common.StateSwap
import dev.zerotermux.common.rowBleed
import dev.zerotermux.common.ActionTextButton
import dev.zerotermux.common.AppActionRow
import dev.zerotermux.common.AppIcon
import dev.zerotermux.common.TRAILING_ICON_SIZE
import dev.zerotermux.common.AppInfoRow
import dev.zerotermux.common.SHORT_UI_TRANSITION_MS
import dev.zerotermux.common.SearchField
import dev.zerotermux.common.SectionHeading
import dev.zerotermux.common.CheckRow
import dev.zerotermux.common.Reveal
import dev.zerotermux.common.actionRow
import dev.zerotermux.common.SwitchRow
import dev.zerotermux.common.facts
import dev.zerotermux.common.keepTogether
import dev.zerotermux.common.pluralStringResource
import dev.zerotermux.common.rememberNow
import dev.zerotermux.common.relativeTime
import dev.zerotermux.common.pluralStringResource
import dev.zerotermux.common.stringResource
import dev.zerotermux.environment.Distribution
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.PackageOrigin
import dev.zerotermux.environment.distributionOfId
import dev.zerotermux.environment.formatBytes
import dev.zerotermux.environment.label
import dev.zerotermux.environment.ui.DistributionIcon
import dev.zerotermux.environment.ui.displayName
import dev.zerotermux.environment.ui.shortLabel
import dev.zerotermux.plugins.PluginCatalogState
import dev.zerotermux.plugins.PluginDownloadFailure
import dev.zerotermux.plugins.PluginDownloadState
import dev.zerotermux.plugins.PluginEntry
import dev.zerotermux.plugins.runsEnvironmentCode
import dev.zerotermux.plugins.usesJsEngine
import dev.zerotermux.plugins.PluginImportResult
import dev.zerotermux.plugins.PluginInspection
import dev.zerotermux.plugins.PluginInstall
import dev.zerotermux.plugins.PluginRejectReason
import dev.zerotermux.plugins.PluginTaskInfo
import dev.zerotermux.plugins.runs.PluginHookTrace
import dev.zerotermux.plugins.capabilityChanges
import dev.zerotermux.plugins.compareVersions
import dev.zerotermux.plugins.declaredChanges
import dev.zerotermux.plugins.execLabels
import dev.zerotermux.plugins.labelRes
import java.text.DateFormat
import java.util.Date
import dev.zerotermux.common.FACT_SEPARATOR
import dev.zerotermux.common.formatTransferRate
import dev.zerotermux.common.rememberTransferRate
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.OutlinedTextField
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import dev.zerotermux.common.ActionIconButton
import dev.zerotermux.common.fieldError
import dev.zerotermux.plugins.PluginSecretRow
import dev.zerotermux.plugins.PluginSecretState
import dev.zerotermux.plugins.LocalizedText
import dev.zerotermux.plugins.ReplacerContest
import dev.zerotermux.plugins.region.RegionId
import dev.zerotermux.plugins.deps.PluginDependencyResolution
import dev.zerotermux.plugins.deps.RuntimeDependencyReason
import dev.zerotermux.plugins.deps.UnmetDependencyReason
import dev.zerotermux.plugins.PluginDependencyFailure
import dev.zerotermux.plugins.PluginDependencyProgress
import androidx.compose.foundation.layout.fillMaxSize

/** Which card the market's top bar asked for; the market shows none until one is chosen. */
internal enum class PluginMarketCard { Install, Upload }

/** Where plugins are submitted and reviewed before they are listed in the market. */
private const val PLUGIN_REPOSITORY_URL = "https://github.com/ixcmstudio/ZeroTermux-Plugin"

@Composable
private fun MarketCard(icon: Int, title: String, body: String, onClick: () -> Unit) {
    ListItem(
        modifier = Modifier.padding(bottom = 4.dp).clip(RoundedCornerShape(20.dp))
            .actionRow(onClickLabel = title, onClick = onClick),
        leadingContent = {
            Surface(shape = RoundedCornerShape(12.dp), color = MaterialTheme.colorScheme.primary.copy(alpha = 0.14f)) {
                Box(Modifier.size(44.dp), contentAlignment = Alignment.Center) {
                    Icon(
                        painterResource(icon),
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(22.dp),
                    )
                }
            }
        },
        headlineContent = { Text(title) },
        supportingContent = { Text(body) },
        colors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
    )
}

private enum class PluginFilter(val label: Int) { All(R.string.filter_all), Installed(R.string.filter_installed), Updates(R.string.filter_updates) }

/** The os-release words an entry declares, shown as their distribution names when known. */
@Composable
private fun environmentWordsText(words: Set<String>?): List<String>? =
    words?.sorted()?.map { word -> distributionOfId(word)?.let { stringResource(it.label) } ?: word }

@Composable
private fun worksInText(entry: PluginEntry): String = pluginScopeText(
    environments = environmentWordsText(entry.environments),
    runtimes = entry.runtimes?.map { stringResource(it.shortLabel) },
)

@Composable
internal fun PluginMarket(
    catalog: List<PluginEntry>,
    catalogState: PluginCatalogState,
    installed: Map<String, PluginInstall>,
    environments: List<LinuxEnvironment>,
    onOpen: (String) -> Unit,
    onImportFile: (Uri) -> Unit,
    onRefreshCatalog: () -> Unit,
    card: PluginMarketCard?,
    /** Opens the behavior order page; null while no region has two plugins to order. */
    onOpenOrder: (() -> Unit)? = null,
    /** Opens the behavior changes overview; null while no plugin changes anything. */
    onOpenBehaviors: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    var showUploadSteps by rememberSaveable { mutableStateOf(false) }
    if (showUploadSteps) {
        val context = LocalContext.current
        AlertDialog(
            onDismissRequest = { showUploadSteps = false },
            title = { Text(stringResource(R.string.plugin_upload)) },
            text = { Text(stringResource(R.string.plugin_upload_steps)) },
            dismissButton = {
                ActionTextButton(onClick = { showUploadSteps = false }) { Text(stringResource(R.string.close)) }
            },
            confirmButton = {
                ActionTextButton(onClick = {
                    showUploadSteps = false
                    context.startActivity(Intent(Intent.ACTION_VIEW, PLUGIN_REPOSITORY_URL.toUri()))
                }) { Text(stringResource(R.string.plugin_open_repository)) }
            },
        )
    }
    var query by rememberSaveable { mutableStateOf("") }
    var filter by rememberSaveable { mutableStateOf(PluginFilter.All) }
    var mineOnly by rememberSaveable { mutableStateOf(false) }
    val importPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri -> if (uri != null) onImportFile(uri) }
    val names = catalog.associate { it.id to it.name.resolve() + " " + it.summary.resolve() }
    val shown = catalog.filter { entry ->
        val install = installed[entry.id]
        val matchesFilter = when (filter) {
            PluginFilter.All -> true
            PluginFilter.Installed -> install != null
            PluginFilter.Updates -> install != null && entry.updateAvailable(install)
        }
        val matchesMine = !mineOnly || environments.any { entry.appliesTo(it) }
        matchesFilter && matchesMine && (query.isBlank() || names.getValue(entry.id).contains(query.trim(), ignoreCase = true))
    }
    val listState = rememberLazyListState()
    // The card is the first item and has no height until asked for, so the list holds the
    // search field as its first visible item and a card opening above it stayed out of view.
    // Only a card that just opened scrolls: coming back from a plugin finds the same card and
    // keeps the place the list was left at.
    var scrolledFor by rememberSaveable { mutableStateOf(card) }
    LaunchedEffect(card) {
        if (card != null && card != scrolledFor) listState.animateScrollToItem(0)
        scrolledFor = card
    }
    Box(modifier, contentAlignment = Alignment.TopCenter) {
        LazyColumn(
            modifier = Modifier.widthIn(max = 720.dp).fillMaxWidth(),
            state = listState,
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 24.dp),
        ) {
            item(key = "card") {
                // The top bar's two buttons open these cards; neither shows until asked for.
                AnimatedContent(
                    targetState = card,
                    modifier = Modifier.animateItem(),
                    transitionSpec = {
                        fadeIn(tween(SHORT_UI_TRANSITION_MS)) togetherWith fadeOut(tween(SHORT_UI_TRANSITION_MS)) using
                            SizeTransform(clip = false)
                    },
                    label = "market card",
                ) { shown ->
                    when (shown) {
                        PluginMarketCard.Install -> MarketCard(
                            icon = R.drawable.ic_file_import,
                            title = stringResource(R.string.plugin_install_from_file),
                            body = stringResource(R.string.plugin_install_from_file_body),
                        ) { importPicker.launch(arrayOf("*/*")) }
                        PluginMarketCard.Upload -> MarketCard(
                            icon = R.drawable.ic_cloud_upload,
                            title = stringResource(R.string.plugin_upload),
                            body = stringResource(R.string.plugin_upload_body),
                        ) { showUploadSteps = true }
                        null -> Spacer(Modifier.fillMaxWidth())
                    }
                }
            }
            item(key = "catalog-state") {
                StateSwap(
                    targetState = catalogState,
                    modifier = Modifier.animateItem(),
                    contentKey = { it::class to ((it as? PluginCatalogState.Ready)?.cachedAt != null) },
                    label = "plugin catalog state",
                ) { shownCatalog ->
                    when (shownCatalog) {
                        PluginCatalogState.Loading -> {
                            LinearProgressIndicator(Modifier.fillMaxWidth().padding(vertical = 8.dp))
                        }
                        PluginCatalogState.Unreachable -> Column(
                            Modifier.padding(start = 16.dp, end = 16.dp, top = 4.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Text(
                                stringResource(R.string.catalog_unreachable),
                                color = MaterialTheme.colorScheme.error,
                            )
                            ActionTextButton(onClick = onRefreshCatalog) {
                                Text(stringResource(R.string.retry))
                            }
                        }
                        is PluginCatalogState.Ready -> shownCatalog.cachedAt?.let { writtenAt ->
                            Text(
                                stringResource(
                                    R.string.catalog_cached,
                                    DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT)
                                        .format(Date(writtenAt)),
                                ),
                                modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 4.dp),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        PluginCatalogState.Unconfigured -> Unit
                    }
                }
            }
            if (onOpenOrder != null) {
                item(key = "order") {
                    AppActionRow(
                        label = stringResource(R.string.plugin_order_title),
                        supporting = stringResource(R.string.plugin_order_entry_summary),
                        onClick = onOpenOrder,
                        modifier = Modifier.animateItem(),
                        trailing = { AppIcon(R.drawable.ic_chevron, Modifier.size(TRAILING_ICON_SIZE)) },
                    )
                }
            }
            if (onOpenBehaviors != null) {
                item(key = "behaviors") {
                    AppActionRow(
                        label = stringResource(R.string.plugin_behaviors_title),
                        supporting = stringResource(R.string.plugin_behaviors_entry_summary),
                        onClick = onOpenBehaviors,
                        modifier = Modifier.animateItem(),
                        trailing = { AppIcon(R.drawable.ic_chevron, Modifier.size(TRAILING_ICON_SIZE)) },
                    )
                }
            }
            item(key = "search") {
                SearchField(
                    query = query,
                    onQueryChange = { query = it },
                    placeholder = stringResource(R.string.plugin_search),
                    modifier = Modifier.animateItem().padding(top = 8.dp),
                )
            }
            item(key = "filters") {
                FlowRow(
                    Modifier.animateItem().padding(vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    PluginFilter.entries.forEach { option ->
                        FilterChip(
                            selected = filter == option,
                            onClick = { filter = option },
                            label = { Text(stringResource(option.label)) },
                        )
                    }
                    FilterChip(
                        selected = mineOnly,
                        onClick = { mineOnly = !mineOnly },
                        label = { Text(stringResource(R.string.plugin_for_my_environments)) },
                        leadingIcon = if (mineOnly) { { AppIcon(R.drawable.ic_check, Modifier.size(18.dp)) } } else null,
                    )
                }
            }
            if (shown.isEmpty() && catalogState !is PluginCatalogState.Loading) {
                item(key = "empty") {
                    Text(
                        stringResource(R.string.plugin_no_results),
                        modifier = Modifier.animateItem().padding(16.dp),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            items(shown, key = PluginEntry::id) { entry ->
                Box(Modifier.animateItem()) { PluginRow(entry, installed[entry.id], onClick = { onOpen(entry.id) }) }
            }
        }
    }
}

@Composable
internal fun PluginIcon(entry: PluginEntry, size: androidx.compose.ui.unit.Dp = 44.dp) {
    val accent = MaterialTheme.colorScheme.primary
    Surface(shape = RoundedCornerShape(12.dp), color = accent.copy(alpha = 0.14f)) {
        // The initial stands in for a picture; the name beside it is what a reader should say.
        Box(Modifier.size(size).clearAndSetSemantics {}, contentAlignment = Alignment.Center) {
            when {
                entry.vectorIcon != null -> Icon(entry.vectorIcon, contentDescription = null, tint = accent, modifier = Modifier.size(size * 0.5f))
                entry.icon != null -> Icon(painterResource(entry.icon), contentDescription = null, tint = accent, modifier = Modifier.size(size * 0.5f))
                else -> Text(entry.name.resolve().take(1), style = MaterialTheme.typography.titleMedium, color = accent)
            }
        }
    }
}

@Composable
private fun PluginRow(entry: PluginEntry, install: PluginInstall?, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val updatable = install != null && entry.updateAvailable(install)
    // The install state sits at the row's end like every other list's status; AppActionRow
    // moves it under the name when the row is too narrow for a trailing column.
    val status = when {
        install == null -> null
        entry.installed?.tampered == true -> R.string.plugin_tampered
        updatable -> R.string.plugin_update_available
        !install.enabled -> R.string.plugin_disabled
        else -> R.string.plugin_installed
    }
    AppActionRow(
        label = entry.name.resolve(),
        tag = entry.origin?.let { stringResource(originTagRes(it)) },
        value = status?.let { stringResource(it) },
        valueColor = if (updatable) colors.primary else null,
        supportingContent = {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(entry.summary.resolve())
                Text(
                    facts(
                        entry.developer,
                        entry.installs?.let { stringResource(R.string.plugin_installs, it) },
                        entry.sharedBy?.let {
                            stringResource(R.string.package_shared_by, keepTogether(it))
                        },
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant,
                )
                Text(
                    worksInText(entry),
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant,
                )
            }
        },
        leading = { PluginIcon(entry) },
        onClick = onClick,
        containerColor = colors.surfaceContainerLow,
        modifier = Modifier.padding(bottom = 4.dp).clip(RoundedCornerShape(20.dp)),
    )
}

/** The market tag for a catalog item's origin, the same wording the distribution list uses. */
private fun originTagRes(origin: PackageOrigin): Int = when (origin) {
    PackageOrigin.Official -> R.string.origin_official
    PackageOrigin.Community -> R.string.origin_community
}

@Composable
internal fun PluginDetail(
    entry: PluginEntry,
    install: PluginInstall?,
    /** The running or failed package download for a catalog entry; null when none. */
    download: PluginDownloadState?,
    environments: List<LinuxEnvironment>,
    onInstall: (Set<Long>?) -> Unit,
    onCancelDownload: () -> Unit,
    onUninstall: () -> Unit,
    /** Restores the plugin's previous version; only offered when one exists on disk. */
    onRollback: () -> Unit,
    /** The plugin's background tasks with their run state; empty when it declares none. */
    tasks: List<PluginTaskInfo> = emptyList(),
    /** Stops or resumes one task; the schedule follows on the next reconcile. */
    onTaskStop: (String, Boolean) -> Unit = { _, _ -> },
    /** A notification from this plugin was refused because the app's notifications are off. */
    notificationsOff: Boolean = false,
    onAllowNotifications: () -> Unit = {},
    /** The secrets the installed plugin declares, with whether each has a usable value. */
    secrets: List<PluginSecretRow> = emptyList(),
    /** Stores a typed value under the secret's name, replacing any earlier one. */
    onSaveSecret: (String, String) -> Unit = { _, _ -> },
    /** Removes the secret's stored value. */
    onClearSecret: (String) -> Unit = {},
    /** The plugin's entries (its `shortcuts`) in each environment it applies to. */
    entries: List<PluginEntryRow> = emptyList(),
    /** Its `onBoot` scripts in each environment; empty unless it may run in the background. */
    bootEntries: List<PluginBootRow> = emptyList(),
    /** Whether the launcher accepts pinned shortcuts; "Add to home screen" is offered only then. */
    canPin: Boolean = false,
    onPin: (String) -> Unit = {},
    onShowOnHome: (String, Boolean) -> Unit = { _, _ -> },
    onBoot: (String, Boolean) -> Unit = { _, _ -> },
    /** Plugin names by id, installed and offered, so dependency rows can name what they need. */
    pluginNames: Map<String, LocalizedText> = emptyMap(),
    /** Installed plugins that would stop working if this one were uninstalled, by name. */
    uninstallAffects: List<String> = emptyList(),
    /**
     * "Installed in" and "Enabled" for a plugin that declares no settings and so has no page of
     * its own; null when its page carries them.
     */
    controls: PluginControls? = null,
    /** The plugin's program in each environment it applies to; empty when it has none. */
    programs: List<PluginProgramRow> = emptyList(),
    /** Restarts the paused program in the environment with this id. */
    onProgramRestart: (Long) -> Unit = {},
    /** The calls the plugin took part in, newest first. */
    traces: List<PluginHookTrace> = emptyList(),
    /** The plugin's replacer contests, paused regions and the plugin that took its place; null for plugins with none. */
    regions: PluginRegionDetail? = null,
    /**
     * Puts the default terminal back while the person's terminal layout is this plugin's; null
     * otherwise. It sits here, outside the terminal, because a layout may leave out every way
     * back inside it.
     */
    onRestoreDefaultTerminal: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val name = entry.name.resolve()
    val dependencyBlocked = entry.installed?.dependencyBlocked == true
    var confirmUninstall by rememberSaveable { mutableStateOf(false) }
    var editingSecret by rememberSaveable { mutableStateOf<String?>(null) }
    var choosingTargets by rememberSaveable { mutableStateOf(false) }
    val targets = environments.filter { entry.appliesTo(it) }
    // A plugin that only contributes data files ignores environment scope, so offering
    // "installed in" would promise a choice that changes nothing.
    val scopeMatters = !entry.dataOnly
    val needsChoice = scopeMatters && (entry.environments != null || entry.runtimes != null)
    val isInstalled = entry.installed != null
    val tampered = entry.installed?.tampered == true
    fun requestInstall() {
        if (needsChoice) choosingTargets = true else onInstall(null)
    }
    val colors = MaterialTheme.colorScheme
    val environmentNames = environments.associate { it.id to it.displayName() }
    CenteredList(modifier) {
        item(key = "header") {
            // The same 16 dp inset as the environment and key details: the name lines up with the rows.
            Row(
                Modifier.animateItem().padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                PluginIcon(entry)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    SectionHeading(name, style = MaterialTheme.typography.headlineSmall)
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(entry.developer, style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
                        if (entry.verified) {
                            AppIcon(R.drawable.ic_verified, modifier = Modifier.size(16.dp), description = stringResource(R.string.plugin_verified))
                        }
                    }
                    Text(
                        facts(
                            stringResource(R.string.plugin_version, install?.version ?: entry.version),
                            entry.installs?.let { stringResource(R.string.plugin_installs, it) },
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant,
                    )
                }
            }
        }
        item(key = "download") {
            StateSwap(
                targetState = download,
                modifier = Modifier.animateItem(),
                contentKey = {
                    when (it) {
                        is PluginDownloadState.Downloading -> 0
                        is PluginDownloadState.Failed -> 1
                        is PluginDownloadState.Ready, null -> 2
                    }
                },
                label = "plugin download state",
            ) { shownDownload ->
                when (shownDownload) {
                    is PluginDownloadState.Downloading -> Column(
                        Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        LinearProgressIndicator(
                            progress = {
                                if (shownDownload.totalBytes > 0) {
                                    (shownDownload.downloadedBytes.toFloat() / shownDownload.totalBytes).coerceIn(0f, 1f)
                                } else {
                                    0f
                                }
                            },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        val rate = rememberTransferRate(shownDownload.downloadedBytes)
                        Row {
                            // Before the first byte the count would sit at 0 B; say what is being waited for.
                            // Keyed by the kind of line, so a progress update changes the numbers in place
                            // and only waiting, connecting and downloading swap with a transition.
                            val status = when {
                                shownDownload.waitingForNetwork ->
                                    0 to stringResource(R.string.download_waiting_network)
                                shownDownload.downloadedBytes == 0L ->
                                    1 to stringResource(R.string.download_connecting)
                                else -> 2 to stringResource(
                                    R.string.install_bytes,
                                    formatBytes(shownDownload.downloadedBytes),
                                    formatBytes(shownDownload.totalBytes),
                                )
                            }
                            StateSwap(
                                targetState = status,
                                label = "plugin download status",
                                contentKey = { it.first },
                            ) { shown ->
                                Text(
                                    text = shown.second,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = colors.onSurfaceVariant,
                                )
                            }
                            AnimatedVisibility(visible = rate != null, enter = fadeIn(tween(SHORT_UI_TRANSITION_MS)), exit = fadeOut(tween(SHORT_UI_TRANSITION_MS))) {
                                Row {
                                    Text(FACT_SEPARATOR, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                                    Text(
                                        text = formatTransferRate(rate ?: 0L),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = colors.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                        ActionTextButton(onClick = onCancelDownload) {
                            Text(stringResource(R.string.cancel))
                        }
                    }
                    else -> Column(Modifier.padding(horizontal = 16.dp)) {
                        (shownDownload as? PluginDownloadState.Failed)?.let { failed ->
                            Text(
                                pluginDownloadFailureText(failed.kind),
                                modifier = Modifier.padding(bottom = 8.dp),
                                style = MaterialTheme.typography.bodySmall,
                                color = colors.error,
                            )
                        }
                        // Install, update and the enabled switch replace each other in place.
                        StateSwap(
                            targetState = install,
                            contentKey = { it == null to (it?.version == entry.version) },
                            label = "plugin install state",
                        ) { shown ->
                            when {
                                shown == null -> Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Button(
                                        onClick = ::requestInstall,
                                        enabled = !needsChoice || targets.isNotEmpty(),
                                        modifier = Modifier.fillMaxWidth(),
                                        elevation = null,
                                    ) {
                                        Text(stringResource(R.string.install))
                                    }
                                    if (needsChoice && targets.isEmpty()) {
                                        Text(
                                            stringResource(R.string.plugin_no_target, worksInText(entry)),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = colors.onSurfaceVariant,
                                        )
                                    }
                                }
                                else -> Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    if (entry.updateAvailable(shown)) {
                                        Button(
                                            onClick = { onInstall(shown.environments) },
                                            modifier = Modifier.fillMaxWidth(),
                                            elevation = null,
                                        ) {
                                            Text(stringResource(R.string.update_to, entry.version))
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        if (install != null && controls != null) {
            item(key = "controls") {
                Column(Modifier.animateItem()) {
                    PluginInstallControls(entry, install, environments, controls.onEnabled, controls.onScope, controls.disableAffects, controls.replacers)
                }
            }
        }
        if (install != null && !tampered && (entries.isNotEmpty() || bootEntries.isNotEmpty())) {
            item(key = "entries") {
                Box(Modifier.animateItem()) {
                    PluginEntriesSection(entries, bootEntries, canPin, onPin, onShowOnHome, onBoot)
                }
            }
        }
        if (tampered) {
            item(key = "tampered") {
                Box(Modifier.animateItem()) {
                    DetailSection(stringResource(R.string.plugin_tampered_title)) {
                        Text(
                            stringResource(R.string.plugin_tampered_body),
                            style = MaterialTheme.typography.bodyMedium,
                            color = colors.onSurfaceVariant,
                        )
                    }
                }
            }
        }
        entry.installed?.let { installed ->
            if (installed.manifest.dependencies.isNotEmpty()) {
                item(key = "dependencies") {
                    Box(Modifier.animateItem()) {
                        DetailSection(stringResource(R.string.plugin_dependencies)) {
                            installed.manifest.dependencies.forEach { dependency ->
                                val issue = installed.dependencyIssues.firstOrNull { it.dependency == dependency }
                                DependencyLine(
                                    name = pluginNames[dependency.pluginId]?.resolve() ?: dependency.pluginId,
                                    status = when (issue?.reason) {
                                        null -> stringResource(R.string.plugin_dep_met)
                                        RuntimeDependencyReason.NotInstalled -> stringResource(R.string.plugin_dep_not_installed)
                                        RuntimeDependencyReason.VersionTooLow ->
                                            stringResource(R.string.plugin_dep_needs_version, dependency.minVersion)
                                        RuntimeDependencyReason.DependencyInactive -> stringResource(R.string.plugin_dep_inactive)
                                    },
                                    problem = issue != null,
                                )
                            }
                        }
                    }
                }
            }
        }
        item(key = "works-in") {
            Box(Modifier.animateItem()) {
                DetailSection(stringResource(R.string.plugin_works_in)) {
                    Text(worksInText(entry), style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
        // Termux environments isolate nothing, so a plugin that can run scripts in one
        // gets told plainly what they can reach before anyone installs it.
        // A plugin whose only code is JS intercepts never runs in the environment, so the
        // warning about file access there would be false.
        if ((entry.runsEnvironmentCode || !entry.usesJsEngine) &&
            environments.any { it.distribution == Distribution.Termux && entry.appliesTo(it) }
        ) {
            item(key = "termux-access") {
                Box(Modifier.animateItem()) {
                    DetailSection(stringResource(R.string.plugin_termux_access)) {
                        Text(
                            stringResource(R.string.plugin_termux_access_body),
                            style = MaterialTheme.typography.bodyMedium,
                            color = colors.onSurfaceVariant,
                        )
                    }
                }
            }
        }
        if (install != null && notificationsOff) {
            item(key = "notifications-off") {
                Box(Modifier.animateItem()) {
                    DetailSection(stringResource(R.string.plugin_notify_off_title)) {
                        Text(
                            stringResource(R.string.plugin_notify_off_body, keepTogether(entry.name.resolve())),
                            style = MaterialTheme.typography.bodyMedium,
                            color = colors.onSurfaceVariant,
                        )
                        ActionTextButton(onClick = onAllowNotifications) { Text(stringResource(R.string.go_to_settings)) }
                    }
                }
            }
        }
        item(key = "changes") {
            Box(Modifier.animateItem()) {
                DetailSection(stringResource(R.string.plugin_changes)) {
                    Text(
                        stringResource(R.string.plugin_changes_note),
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant,
                    )
                    if (entry.uiChanges.isNotEmpty()) ChangeGroup(stringResource(R.string.plugin_changes_ui), entry.uiChanges)
                    if (entry.execChanges.isNotEmpty()) ChangeGroup(stringResource(R.string.plugin_changes_exec), entry.execChanges)
                    if (entry.behaviors.isNotEmpty()) BehaviorChangeGroup(entry.behaviors)
                }
            }
        }
        if (install != null && regions != null && regions.suspensions.isNotEmpty()) {
            item(key = "paused") {
                Box(Modifier.animateItem()) {
                    DetailSection(stringResource(R.string.plugin_paused_title)) {
                        regions.suspensions.forEach { suspension ->
                            Box(Modifier.rowBleed()) {
                                PausedBehaviorRow(suspension, onResume = { regions.onResume(suspension.region) })
                            }
                        }
                    }
                }
            }
        }
        if (install != null && regions != null && (regions.contests.isNotEmpty() || regions.supersededBy.isNotEmpty())) {
            item(key = "replacer") {
                Box(Modifier.animateItem()) {
                    DetailSection(stringResource(R.string.plugin_replacer_title)) {
                        PluginReplacerSection(regions, entry.id, pluginNames)
                    }
                }
            }
        }
        if (install != null && tasks.isNotEmpty()) {
            item(key = "tasks") {
                Box(Modifier.animateItem()) {
                    DetailSection(stringResource(R.string.plugin_tasks)) {
                        tasks.forEach { task ->
                            SwitchRow(
                                label = task.title.resolve(),
                                modifier = Modifier.rowBleed(),
                                checked = !task.stopped,
                                supporting = taskStatusText(task),
                                onChecked = { onTaskStop(task.taskId, !it) },
                            )
                        }
                    }
                }
            }
        }
        if (install != null && programs.isNotEmpty()) programItems(programs, onProgramRestart)
        if (install != null && (traces.isNotEmpty() || programs.isNotEmpty() || entry.installed?.manifest?.intercepts?.isNotEmpty() == true)) {
            traceItems(traces, pluginNames, environmentNames)
        }
        if (install != null && secrets.isNotEmpty()) {
            item(key = "secrets") {
                Box(Modifier.animateItem()) {
                    DetailSection(stringResource(R.string.plugin_secrets)) {
                        secrets.forEach { secret ->
                            AppActionRow(
                                label = secret.description.resolve(),
                                modifier = Modifier.rowBleed(),
                                value = stringResource(
                                    when (secret.state) {
                                        PluginSecretState.Saved -> R.string.plugin_secret_saved
                                        PluginSecretState.NotSet -> R.string.plugin_secret_not_set
                                        PluginSecretState.Unreadable -> R.string.plugin_secret_enter_again
                                    },
                                ),
                                valueColor = if (secret.state == PluginSecretState.Unreadable) colors.error else null,
                                onClick = { editingSecret = secret.name },
                            )
                        }
                    }
                }
            }
        }
        item(key = "about") {
            Box(Modifier.animateItem()) {
                DetailSection(stringResource(R.string.plugin_about)) {
                    Text(entry.about.resolve(), style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
        entry.whatsNew?.let { whatsNew ->
            item(key = "changelog") {
                Box(Modifier.animateItem()) {
                    DetailSection(stringResource(R.string.plugin_changelog)) {
                        Text(whatsNew.resolve(), style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }
        }
        item(key = "source") {
            Box(Modifier.animateItem()) {
                DetailSection(stringResource(R.string.plugin_source)) {
                    LinkLine(stringResource(R.string.source_code), entry.sourceUrl)
                    entry.feedbackUrl?.let { feedback ->
                        LinkLine(stringResource(R.string.plugin_feedback), feedback)
                    }
                    AppInfoRow(stringResource(R.string.plugin_license), value = entry.license, modifier = Modifier.rowBleed())
                }
            }
        }
        if (install != null) {
            item(key = "actions") {
                Column(Modifier.animateItem()) {
                    HorizontalDivider(Modifier.padding(vertical = 8.dp))
                    Reveal(visible = onRestoreDefaultTerminal != null) {
                        AppActionRow(
                            stringResource(R.string.terminal_layout_restore_default),
                            onClick = { onRestoreDefaultTerminal?.invoke() },
                            icon = R.drawable.ic_terminal,
                        )
                    }
                    entry.installed?.previousVersion?.let { previous ->
                        AppActionRow(
                            stringResource(R.string.plugin_rollback),
                            value = previous,
                            onClick = onRollback,
                            icon = R.drawable.ic_history,
                        )
                    }
                    AppActionRow(
                        stringResource(R.string.uninstall),
                        onClick = { confirmUninstall = true },
                        icon = R.drawable.ic_delete,
                        destructive = true,
                    )
                }
            }
        }
    }
    if (choosingTargets) {
        PluginTargetsDialog(
            targets = targets,
            initial = targets.map { it.id }.toSet(),
            confirmLabel = R.string.install,
            onConfirm = { chosen ->
                choosingTargets = false
                onInstall(chosen)
            },
            onDismiss = { choosingTargets = false },
        )
    }
    secrets.firstOrNull { it.name == editingSecret }?.let { secret ->
        PluginSecretDialog(
            secret = secret,
            onSave = { value ->
                editingSecret = null
                onSaveSecret(secret.name, value)
            },
            onClear = {
                editingSecret = null
                onClearSecret(secret.name)
            },
            onDismiss = { editingSecret = null },
        )
    }
    if (confirmUninstall) {
        AlertDialog(
            onDismissRequest = { confirmUninstall = false },
            title = { Text(stringResource(R.string.uninstall_confirm, name)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.uninstall_body))
                    if (uninstallAffects.isNotEmpty()) {
                        Text(
                            stringResource(
                                R.string.plugin_uninstall_affects,
                                uninstallAffects.joinToString(stringResource(R.string.list_separator)) { keepTogether(it) },
                            ),
                        )
                    }
                }
            },
            dismissButton = {
                ActionTextButton(onClick = { confirmUninstall = false }) { Text(stringResource(R.string.cancel)) }
            },
            confirmButton = {
                ActionTextButton(
                    onClick = {
                        confirmUninstall = false
                        onUninstall()
                    },
                    contentColor = colors.error,
                ) { Text(stringResource(R.string.uninstall)) }
            },
        )
    }
}

/** Why a catalog plugin package could not be downloaded, as one sentence for people. */
@Composable
private fun pluginDownloadFailureText(kind: PluginDownloadFailure): String = when (kind) {
    PluginDownloadFailure.Unreachable -> stringResource(R.string.catalog_unreachable)
    PluginDownloadFailure.Failed -> stringResource(R.string.failure_install_download)
    PluginDownloadFailure.NoProgress -> stringResource(R.string.plugin_download_stalled)
    PluginDownloadFailure.Verify -> stringResource(R.string.failure_install_verify)
    PluginDownloadFailure.Space -> stringResource(R.string.failure_install_space)
}

/** Why a picked `.ztplugin` file could not be installed, as one sentence for people. */
@Composable
internal fun pluginImportErrorText(result: PluginImportResult): String = when (result) {
    is PluginImportResult.Rejected -> when (result.reason) {
        PluginRejectReason.NotAZip -> stringResource(R.string.plugin_import_not_zip)
        PluginRejectReason.MissingManifest -> stringResource(R.string.plugin_import_missing_manifest)
        PluginRejectReason.InvalidManifest -> stringResource(R.string.plugin_import_invalid_manifest)
        PluginRejectReason.UnsafePath -> stringResource(R.string.plugin_import_unsafe_path)
        PluginRejectReason.SymbolicLink -> stringResource(R.string.plugin_import_symlink)
        PluginRejectReason.TooManyEntries -> stringResource(R.string.plugin_import_too_many)
        PluginRejectReason.FileTooLarge -> stringResource(R.string.plugin_import_file_too_large)
        PluginRejectReason.PackageTooLarge -> stringResource(R.string.plugin_import_package_too_large)
        PluginRejectReason.MissingFile -> stringResource(R.string.plugin_import_missing_file)
        PluginRejectReason.IoError -> stringResource(R.string.plugin_import_io_error)
    }
    is PluginImportResult.NeedsNewerApp -> stringResource(R.string.plugin_import_needs_newer)
    is PluginImportResult.Installed -> ""
    // The confirm page lists each unmet edge; this only arises when the download site
    // changed between that page and the install.
    is PluginImportResult.DependenciesUnmet -> stringResource(R.string.plugin_import_deps_unmet)
}

/** The failure half of a `.ztplugin` import; success navigates to the plugin page instead. */
@Composable
internal fun PluginImportErrorDialog(result: PluginImportResult, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.plugin_import_failed)) },
        text = { Text(pluginImportErrorText(result)) },
        confirmButton = {
            ActionTextButton(onClick = onDismiss) { Text(stringResource(R.string.close)) }
        },
    )
}

/**
 * The step between picking a `.ztplugin` file and installing it: the parsed manifest, what it
 * declares it changes, and — when the same plugin id is already installed — how the new version
 * relates to it and which capabilities and contribution kinds are new. Nothing is installed
 * until [onConfirm]; [onCancel] leaves without touching the disk.
 */
@Composable
internal fun PluginImportConfirm(
    inspection: PluginInspection?,
    busy: Boolean,
    /** Plugin names by id, installed and offered, so dependency rows can name what they need. */
    pluginNames: Map<String, LocalizedText> = emptyMap(),
    /** Installed plugin versions by id. */
    installedVersions: Map<String, String> = emptyMap(),
    /** The dependency pass of a confirmed install: what is downloading or installing, or where it stopped. */
    dependencyProgress: PluginDependencyProgress? = null,
    /** The plugins that could take over the same actions as this one, which the person picks between before installing. */
    contests: List<ReplacerContest> = emptyList(),
    /** Records the pick for one contest; called for each of [contests] when the install is confirmed. */
    onChooseReplacer: (RegionId, String, List<String>) -> Unit = { _, _, _ -> },
    onConfirm: () -> Unit,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    var confirmingRisk by rememberSaveable { mutableStateOf(false) }
    val readyManifest = (inspection as? PluginInspection.Ready)?.manifest
    val thisPlugin = readyManifest?.id.orEmpty()
    var picks by rememberSaveable(contests) {
        mutableStateOf<Map<String, String>>(defaultReplacerPicks(contests, thisPlugin).mapKeys { it.key.toString() })
    }
    val pickByRegion = contests.associate { it.region to picks[it.region.toString()] }
    fun confirm() {
        contests.forEach { contest -> pickByRegion[contest.region]?.let { onChooseReplacer(contest.region, it, contest.candidates) } }
        onConfirm()
    }
    StateSwap(
        targetState = inspection,
        modifier = modifier,
        contentKey = { it?.let { state -> state::class } },
        label = "plugin inspection",
    ) { result ->
        CenteredList(Modifier.fillMaxWidth()) {
            when (result) {
                null -> item(key = "loading") {
                    Text(
                        stringResource(R.string.plugin_panel_loading),
                        modifier = Modifier.animateItem().padding(16.dp),
                        color = colors.onSurfaceVariant,
                    )
                }
                is PluginInspection.Rejected -> item(key = "rejected") {
                    Text(
                        pluginImportErrorText(PluginImportResult.Rejected(result.reason)),
                        modifier = Modifier.animateItem().padding(16.dp),
                        color = colors.onSurfaceVariant,
                    )
                }
                is PluginInspection.NeedsNewerApp -> item(key = "needs-newer") {
                    Text(
                        stringResource(R.string.plugin_import_needs_newer),
                        modifier = Modifier.animateItem().padding(16.dp),
                        color = colors.onSurfaceVariant,
                    )
                }
                is PluginInspection.Ready -> {
                    val manifest = result.manifest
                    val existing = result.existing
                    val changes = declaredChanges(manifest)
                    item(key = "header") {
                        val name = manifest.name.resolve()
                        Row(
                            Modifier.animateItem(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(16.dp),
                        ) {
                            Surface(
                                shape = RoundedCornerShape(12.dp),
                                color = colors.primary.copy(alpha = 0.14f),
                            ) {
                                Box(Modifier.size(44.dp).clearAndSetSemantics {}, contentAlignment = Alignment.Center) {
                                    Text(name.take(1), style = MaterialTheme.typography.titleMedium, color = colors.primary)
                                }
                            }
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                SectionHeading(name, style = MaterialTheme.typography.headlineSmall)
                                Text(
                                    facts(
                                        manifest.developer,
                                        stringResource(R.string.plugin_version, manifest.version),
                                    ),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = colors.onSurfaceVariant,
                                )
                            }
                        }
                    }
                    item(key = "summary") {
                        Text(manifest.summary.resolve(), modifier = Modifier.animateItem(), style = MaterialTheme.typography.bodyMedium)
                    }
                    if (existing != null) {
                        val relation = compareVersions(manifest.version, existing.manifest.version)
                        item(key = "version-relation") {
                            Text(
                                when {
                                    relation > 0 -> stringResource(
                                        R.string.plugin_import_upgrade,
                                        existing.manifest.version, manifest.version,
                                    )
                                    relation < 0 -> stringResource(
                                        R.string.plugin_import_downgrade,
                                        existing.manifest.version, manifest.version,
                                    )
                                    else -> stringResource(R.string.plugin_import_same_version, manifest.version)
                                },
                                modifier = Modifier.animateItem(),
                                color = if (relation < 0) colors.error else colors.onSurfaceVariant,
                            )
                        }
                    }
                    val added = existing?.let { capabilityChanges(it.manifest, manifest) }
                    val addedBehaviors = added?.addedBehaviors ?: changes.behaviors
                    val addedItems = added?.let {
                        it.addedCapabilities.map { capability -> capability.labelRes } +
                            listOfNotNull(R.string.plugin_exec_modify_environment.takeIf { _ -> it.addedModifyEnvironment }) +
                            it.addedHostCapabilities.map { host -> host.labelRes } +
                            it.addedContributions.map { kind -> kind.labelRes }
                    }.orEmpty()
                    if (addedItems.isNotEmpty() || (existing != null && addedBehaviors.isNotEmpty())) {
                        item(key = "added") {
                            Box(Modifier.animateItem()) {
                                DetailSection(stringResource(R.string.plugin_import_added)) {
                                    addedItems.forEach { label ->
                                        Row(
                                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                                            verticalAlignment = Alignment.Top,
                                        ) {
                                            LineMark(MaterialTheme.typography.bodyMedium) {
                                                Box(Modifier.size(5.dp).background(colors.primary, CircleShape))
                                            }
                                            Text(stringResource(label), style = MaterialTheme.typography.bodyMedium)
                                        }
                                    }
                                    if (existing != null && addedBehaviors.isNotEmpty()) BehaviorChangeGroup(addedBehaviors)
                                }
                            }
                        }
                    }
                    item(key = "changes") {
                        Box(Modifier.animateItem()) {
                            DetailSection(stringResource(R.string.plugin_changes)) {
                                Text(
                                    stringResource(R.string.plugin_changes_note),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = colors.onSurfaceVariant,
                                )
                                if (changes.ui.isNotEmpty()) {
                                    ChangeGroup(
                                        stringResource(R.string.plugin_changes_ui),
                                        changes.ui.map { it.labelRes },
                                    )
                                }
                                if (changes.exec.isNotEmpty()) {
                                    ChangeGroup(
                                        stringResource(R.string.plugin_changes_exec),
                                        changes.execLabels,
                                    )
                                }
                                if (changes.behaviors.isNotEmpty()) BehaviorChangeGroup(changes.behaviors)
                            }
                        }
                    }
                    if (contests.isNotEmpty()) {
                        item(key = "replacer") {
                            Box(Modifier.animateItem()) {
                                DetailSection(stringResource(R.string.plugin_replacer_title)) {
                                    Text(
                                        stringResource(R.string.plugin_replacer_body),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = colors.onSurfaceVariant,
                                    )
                                    ReplacerChoices(
                                        contests, pluginNames + (manifest.id to manifest.name), pickByRegion,
                                        onSelect = { region, id -> picks = picks + (region.toString() to id) },
                                        thisPlugin = manifest.id,
                                    )
                                }
                            }
                        }
                    }
                    item(key = "works-in") {
                        Box(Modifier.animateItem()) {
                            DetailSection(stringResource(R.string.plugin_works_in)) {
                                Text(
                                    pluginScopeText(
                                        environments = environmentWordsText(manifest.environments),
                                        runtimes = null,
                                    ),
                                    style = MaterialTheme.typography.bodyMedium,
                                )
                            }
                        }
                    }
                    val resolution = result.dependencyResolution
                    if (manifest.dependencies.isNotEmpty() && resolution != null) {
                        item(key = "dependencies") {
                            Box(Modifier.animateItem()) {
                                DependencyPlan(manifest.id, manifest.dependencies.map { it.pluginId }, resolution, pluginNames, installedVersions)
                            }
                        }
                    }
                    dependencyProgress?.let { progress ->
                        item(key = "dependency-progress") {
                            Box(Modifier.animateItem()) { DependencyProgressLine(progress, pluginNames) }
                        }
                    }
                    item(key = "actions") {
                        Column(Modifier.animateItem(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            // Dependencies nothing can supply make the install impossible; the
                            // rows above say which, so the button does not appear at all.
                            if (resolution?.satisfied != false) Button(
                                onClick = { if (addedBehaviors.any { it.highRisk }) confirmingRisk = true else confirm() },
                                enabled = !busy,
                                modifier = Modifier.fillMaxWidth(),
                                elevation = null,
                            ) {
                                Text(
                                    if (existing != null &&
                                        compareVersions(manifest.version, existing.manifest.version) > 0
                                    ) {
                                        stringResource(R.string.update_to, manifest.version)
                                    } else {
                                        stringResource(R.string.install)
                                    },
                                )
                            }
                            ActionTextButton(
                                onClick = onCancel,
                                enabled = !busy,
                                modifier = Modifier.fillMaxWidth(),
                            ) { Text(stringResource(R.string.cancel)) }
                        }
                    }
                }
            }
        }
    }
    if (confirmingRisk) {
        BehaviorRiskDialog(
            body = behaviorRiskBody(
                usesJsEngine = readyManifest?.usesJsEngine == true,
                runsEnvironmentCode = readyManifest?.runsEnvironmentCode != false,
            ),
            onConfirm = {
                confirmingRisk = false
                confirm()
            },
            onDismiss = { confirmingRisk = false },
        )
    }
}

/** One `shortcuts` entry of a plugin in one environment, as the details page lists it. */
internal data class PluginEntryRow(
    val key: String,
    val title: String,
    val environment: String,
    val pinned: Boolean,
    val onHome: Boolean,
    /** False for an entry left on the home page that no longer runs; it can only be taken off. */
    val runnable: Boolean = true,
)

/** One `onBoot` script of a plugin in one environment. */
internal data class PluginBootRow(
    val key: String,
    val title: String,
    val environment: String,
    val enabled: Boolean,
)

/**
 * Where a plugin's entries can be reached from outside the plugin page: the home page's
 * plugin entries and the launcher, plus the scripts it may run after the phone boots.
 * Each row represents one entry across all environments; tapping it opens a dialog to
 * toggle each environment individually.
 */
@Composable
private fun PluginEntriesSection(
    entries: List<PluginEntryRow>,
    bootEntries: List<PluginBootRow>,
    canPin: Boolean,
    onPin: (String) -> Unit,
    onShowOnHome: (String, Boolean) -> Unit,
    onBoot: (String, Boolean) -> Unit,
) {
    val entryGroups = entries.groupBy { it.title }
    val bootGroups = bootEntries.groupBy { it.title }
    var activeEntryTitle by rememberSaveable { mutableStateOf<String?>(null) }
    var activeBootTitle by rememberSaveable { mutableStateOf<String?>(null) }

    DetailSection(stringResource(R.string.plugin_entries)) {
        entryGroups.forEach { (title, items) ->
            val activeCount = items.count { it.onHome || it.pinned }
            AppActionRow(
                label = title,
                value = if (activeCount > 0) {
                    pluralStringResource(R.plurals.plugin_entry_environments, activeCount, activeCount)
                } else {
                    null
                },
                onClick = { activeEntryTitle = title },
                modifier = Modifier.rowBleed(),
            )
        }
        bootGroups.forEach { (title, items) ->
            val enabledCount = items.count { it.enabled }
            AppActionRow(
                label = stringResource(R.string.plugin_boot_run, keepTogether(title)),
                value = if (enabledCount > 0) {
                    pluralStringResource(R.plurals.plugin_entry_environments, enabledCount, enabledCount)
                } else {
                    null
                },
                onClick = { activeBootTitle = title },
                modifier = Modifier.rowBleed(),
            )
        }
    }

    val selectedEntries = activeEntryTitle?.let { entryGroups[it] }?.takeIf { it.isNotEmpty() }
    if (selectedEntries != null) {
        PluginEntryDialog(
            title = selectedEntries.first().title,
            entries = selectedEntries,
            canPin = canPin,
            onPin = onPin,
            onShowOnHome = onShowOnHome,
            onDismiss = { activeEntryTitle = null },
        )
    }

    val selectedBoots = activeBootTitle?.let { bootGroups[it] }?.takeIf { it.isNotEmpty() }
    if (selectedBoots != null) {
        PluginBootDialog(
            title = selectedBoots.first().title,
            entries = selectedBoots,
            onBoot = onBoot,
            onDismiss = { activeBootTitle = null },
        )
    }
}

@Composable
private fun PluginEntryDialog(
    title: String,
    entries: List<PluginEntryRow>,
    canPin: Boolean,
    onPin: (String) -> Unit,
    onShowOnHome: (String, Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                entries.forEach { entry ->
                    Column {
                        Text(
                            entry.environment,
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Column(Modifier.rowBleed()) {
                            SwitchRow(
                                label = stringResource(R.string.plugin_entry_on_home),
                                checked = entry.onHome,
                                onChecked = { onShowOnHome(entry.key, it) },
                            )
                            AnimatedVisibility(
                                visible = canPin && entry.runnable,
                                enter = fadeIn(tween(SHORT_UI_TRANSITION_MS)),
                                exit = fadeOut(tween(SHORT_UI_TRANSITION_MS)),
                            ) {
                                AppActionRow(
                                    label = stringResource(R.string.plugin_entry_add_to_home_screen),
                                    onClick = { onPin(entry.key) },
                                    value = if (entry.pinned) stringResource(R.string.plugin_entry_pinned) else null,
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            ActionTextButton(onClick = onDismiss) { Text(stringResource(R.string.close)) }
        },
    )
}

@Composable
private fun PluginBootDialog(
    title: String,
    entries: List<PluginBootRow>,
    onBoot: (String, Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.plugin_boot_run, keepTogether(title))) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Column(Modifier.rowBleed()) {
                    entries.forEach { boot ->
                        SwitchRow(
                            label = boot.environment,
                            supporting = stringResource(R.string.plugin_boot_run_note, keepTogether(boot.environment)),
                            checked = boot.enabled,
                            onChecked = { onBoot(boot.key, it) },
                        )
                    }
                }
            }
        },
        confirmButton = {
            ActionTextButton(onClick = onDismiss) { Text(stringResource(R.string.close)) }
        },
    )
}

@Composable
internal fun DetailSection(title: String, content: @Composable () -> Unit) {
    // Text sits 16 dp in, on the line of the rows' text; rows inside reach back out with
    // rowBleed(). The heading reads like the group headings of the other detail pages.
    Column(Modifier.padding(start = 16.dp, end = 16.dp, top = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SectionHeading(
            title,
            style = MaterialTheme.typography.titleSmall.copy(color = MaterialTheme.colorScheme.onSurfaceVariant),
        )
        content()
    }
}

@Composable
private fun ChangeGroup(title: String, items: List<Int>) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(title, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
        items.forEach { item ->
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.Top) {
                LineMark(MaterialTheme.typography.bodyMedium) {
                    Box(Modifier.size(5.dp).background(MaterialTheme.colorScheme.onSurfaceVariant, CircleShape))
                }
                Text(stringResource(item), style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
}

/**
 * A background task's status line: its schedule, then whether it is stopped, has never run,
 * or how the last run ended — the script's own error follows on its own line when it failed.
 */
@Composable
private fun taskStatusText(task: PluginTaskInfo): String {
    val now = rememberNow()
    val schedule = pluralStringResource(R.plurals.plugin_task_schedule, task.everyMinutes, task.everyMinutes)
    val status = when {
        task.stopped -> stringResource(R.string.plugin_task_stopped)
        task.lastRunAt == null -> stringResource(R.string.plugin_task_never_run)
        else -> facts(
            stringResource(R.string.plugin_task_last_run, relativeTime(task.lastRunAt, now)),
            when (task.lastOk) {
                true -> stringResource(R.string.plugin_task_ok)
                false -> stringResource(R.string.plugin_task_failed)
                null -> null
            },
        )
    }
    val message = task.lastMessage?.takeIf { task.lastOk == false }
    return if (message == null) facts(schedule, status) else "$schedule\n$status\n$message"
}

/** A link out of the app, drawn like the About page's: the address under its name, the external-link icon at the end. */
@Composable
private fun LinkLine(label: String, url: String) {
    val context = LocalContext.current
    AppActionRow(
        label = label,
        supporting = url.removePrefix("https://").removePrefix("http://"),
        onClick = { context.startActivity(Intent(Intent.ACTION_VIEW, url.toUri())) },
        modifier = Modifier.rowBleed(),
        trailing = { AppIcon(R.drawable.ic_open_in_new, modifier = Modifier.size(20.dp)) },
    )
}

/**
 * Enters one plugin secret. A saved value is never shown again: the field keeps dots as its
 * placeholder and typing replaces the value, the same as the sync token and the AI key.
 */
@Composable
private fun PluginSecretDialog(
    secret: PluginSecretRow,
    onSave: (String) -> Unit,
    onClear: () -> Unit,
    onDismiss: () -> Unit,
) {
    var value by rememberSaveable(secret.name) { mutableStateOf("") }
    var shown by rememberSaveable(secret.name) { mutableStateOf(false) }
    AppDialog(
        onDismissRequest = onDismiss,
        title = { Text(secret.description.resolve()) },
        text = {
            OutlinedTextField(
                value = value,
                onValueChange = { value = it },
                modifier = Modifier.fieldError(
                    stringResource(R.string.plugin_secret_unreadable).takeIf { secret.state == PluginSecretState.Unreadable },
                ).fillMaxWidth(),
                label = { Text(stringResource(R.string.plugin_secret_value)) },
                placeholder = if (secret.state == PluginSecretState.Saved) { { Text("••••••••••••", Modifier.clearAndSetSemantics {}) } } else null,
                isError = secret.state == PluginSecretState.Unreadable,
                supportingText = {
                    FieldSupportingText(
                        if (secret.state == PluginSecretState.Unreadable) {
                            stringResource(R.string.plugin_secret_unreadable)
                        } else {
                            null
                        },
                    )
                },
                singleLine = true,
                visualTransformation = if (shown) VisualTransformation.None else PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
                trailingIcon = {
                    ActionIconButton(onClick = { shown = !shown }) {
                        AppIcon(
                            if (shown) R.drawable.ic_visibility_off else R.drawable.ic_visibility,
                            description = stringResource(if (shown) R.string.plugin_secret_hide else R.string.plugin_secret_show),
                        )
                    }
                },
            )
        },
        dismissButton = {
            Row {
                if (secret.state != PluginSecretState.NotSet) {
                    ActionTextButton(onClick = onClear, contentColor = MaterialTheme.colorScheme.error) {
                        Text(stringResource(R.string.plugin_secret_clear))
                    }
                }
                ActionTextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
            }
        },
        confirmButton = {
            ActionTextButton(enabled = value.isNotEmpty(), onClick = { onSave(value) }) {
                Text(stringResource(R.string.save))
            }
        },
    )
}

/**
 * What installing this plugin does about its dependencies: each one already installed, each
 * plugin that comes along from the download site (transitive ones too), and each that
 * nothing can supply, in the error color with the reason.
 */
@Composable
private fun DependencyPlan(
    targetId: String,
    declared: List<String>,
    resolution: PluginDependencyResolution,
    names: Map<String, LocalizedText>,
    installedVersions: Map<String, String>,
) {
    @Composable
    fun nameOf(id: String) = names[id]?.resolve() ?: id
    val incoming = resolution.installs.filter { it.id != targetId }
    val unmetIds = resolution.unmet.mapTo(HashSet()) { it.dependency.pluginId }
    val incomingIds = incoming.mapTo(HashSet()) { it.id }
    DetailSection(stringResource(R.string.plugin_dependencies)) {
        declared.filter { it !in incomingIds && it !in unmetIds }.forEach { id ->
            DependencyLine(
                nameOf(id),
                installedVersions[id]?.let { stringResource(R.string.plugin_dep_installed, it) }
                    ?: stringResource(R.string.plugin_dep_met),
                problem = false,
            )
        }
        incoming.forEach { node ->
            DependencyLine(nameOf(node.id), stringResource(R.string.plugin_dep_will_install, node.version), problem = false)
        }
        resolution.unmet.forEach { unmet ->
            DependencyLine(
                nameOf(unmet.dependency.pluginId),
                when (val reason = unmet.reason) {
                    UnmetDependencyReason.NotFound -> stringResource(R.string.plugin_dep_not_found)
                    is UnmetDependencyReason.NotInCatalog -> stringResource(
                        R.string.plugin_dep_not_offered, unmet.dependency.minVersion, reason.installedVersion,
                    )
                    is UnmetDependencyReason.VersionTooLow -> stringResource(
                        R.string.plugin_dep_offered_too_low, unmet.dependency.minVersion, reason.availableVersion,
                    )
                    is UnmetDependencyReason.Circular -> stringResource(R.string.plugin_dep_circular)
                },
                problem = true,
            )
        }
    }
}

/** One dependency: the plugin's name, and below it what state it is in. */
@Composable
private fun DependencyLine(name: String, status: String, problem: Boolean) {
    Column {
        Text(name, style = MaterialTheme.typography.bodyLarge)
        Text(
            status,
            style = MaterialTheme.typography.bodyMedium,
            color = if (problem) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/**
 * Where the dependency pass of a confirmed install is: the plugin downloading with its
 * progress, the one installing, or the one that stopped the pass and why.
 */
@Composable
private fun DependencyProgressLine(progress: PluginDependencyProgress, names: Map<String, LocalizedText>) {
    val colors = MaterialTheme.colorScheme
    @Composable
    fun nameOf(id: String) = keepTogether(names[id]?.resolve() ?: id)
    // Downloading, installing and failed replace each other in place; bytes update without a fade.
    AnimatedContent(
        targetState = progress,
        contentKey = { it::class to ((it as? PluginDependencyProgress.Downloading)?.pluginId ?: (it as? PluginDependencyProgress.Installing)?.pluginId) },
        transitionSpec = { fadeIn(tween(SHORT_UI_TRANSITION_MS)) togetherWith fadeOut(tween(SHORT_UI_TRANSITION_MS)) },
        label = "dependency progress",
    ) { progress ->
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        when (progress) {
            is PluginDependencyProgress.Downloading -> {
                Text(
                    stringResource(R.string.plugin_dep_downloading, nameOf(progress.pluginId), progress.version),
                    style = MaterialTheme.typography.bodyMedium,
                )
                LinearProgressIndicator(
                    progress = {
                        if (progress.totalBytes > 0) {
                            (progress.downloadedBytes.toFloat() / progress.totalBytes).coerceIn(0f, 1f)
                        } else {
                            0f
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    stringResource(R.string.install_bytes, formatBytes(progress.downloadedBytes), formatBytes(progress.totalBytes)),
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant,
                )
            }
            is PluginDependencyProgress.Installing -> Text(
                stringResource(R.string.plugin_dep_installing, nameOf(progress.pluginId), progress.version),
                style = MaterialTheme.typography.bodyMedium,
            )
            is PluginDependencyProgress.Failed -> Text(
                stringResource(
                    R.string.plugin_dep_install_failed,
                    nameOf(progress.pluginId),
                    when (val failure = progress.failure) {
                        is PluginDependencyFailure.Download -> pluginDownloadFailureText(failure.kind)
                        is PluginDependencyFailure.Install -> pluginImportErrorText(failure.result)
                    },
                ),
                style = MaterialTheme.typography.bodyMedium,
                color = colors.error,
            )
        }
    }
    }
}

/**
 * Chooses the environments a plugin goes into: every applicable one starts checked when
 * installing, the current scope when changing it. Confirming with all of them checked means
 * "all environments", so one added later is covered too.
 */
@Composable
internal fun PluginTargetsDialog(
    targets: List<LinuxEnvironment>,
    initial: Set<Long>,
    confirmLabel: Int,
    /** The chosen ids, or null when every applicable environment is checked. */
    onConfirm: (Set<Long>?) -> Unit,
    onDismiss: () -> Unit,
) {
    var chosen by rememberSaveable { mutableStateOf(initial.toList()) }
    val targetIds = targets.mapTo(HashSet()) { it.id }
    // Saved or restored choices can name environments that no longer exist; only live
    // targets count toward "all" and the submitted scope.
    val chosenIds = chosen.filterTo(LinkedHashSet()) { it in targetIds }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.plugin_install_to)) },
        text = {
            Column {
                Text(stringResource(R.string.plugin_install_to_body), color = MaterialTheme.colorScheme.onSurfaceVariant)
                // The rows' own inset is taken back so their names line up with the text above.
                Column(Modifier.rowBleed()) {
                    targets.forEach { environment ->
                        val checked = environment.id in chosen
                        CheckRow(
                            label = environment.displayName(),
                            checked = checked,
                            trailing = { DistributionIcon(environment.distribution, size = 32.dp) },
                            onChecked = { on ->
                                chosen = if (on) chosen + environment.id else chosen - environment.id
                            },
                        )
                    }
                }
            }
        },
        dismissButton = { ActionTextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
        confirmButton = {
            ActionTextButton(
                enabled = chosenIds.isNotEmpty(),
                onClick = { onConfirm(if (chosenIds.size == targetIds.size) null else chosenIds) },
            ) { Text(stringResource(confirmLabel)) }
        },
    )
}

/**
 * An installed plugin's own page (doc/design.md, "插件"): where it is installed and whether it
 * is on, then the settings interface its author declared, drawn in place. The page's top bar
 * carries the info button to [PluginDetail]. A plugin that declares no settings has no page of
 * its own and opens on [PluginDetail], which then carries the same two rows.
 */
@Composable
internal fun PluginHome(
    entry: PluginEntry,
    install: PluginInstall,
    environments: List<LinuxEnvironment>,
    onEnabled: (Boolean) -> Unit,
    /** Changes which environments the plugin applies to; null means every supported one. */
    onScope: (Set<Long>?) -> Unit,
    /** Installed plugins that would stop working if this one were turned off, by name. */
    disableAffects: List<String>,
    /** The author's settings interface, in place; null when there is none to show. */
    settings: (@Composable (Modifier) -> Unit)?,
    /** Asked before enabling when another enabled plugin can take over the same actions. */
    replacers: ReplacerEnable? = null,
    modifier: Modifier = Modifier,
) {
    Column(modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
        Column(Modifier.widthIn(max = 720.dp).fillMaxWidth().weight(1f)) {
            // The two rows take the list's 16 dp inset like every other page, so their text
            // lines up at the same edge; the plugin's own settings below keep their own.
            Column(Modifier.padding(horizontal = 16.dp)) {
                PluginInstallControls(entry, install, environments, onEnabled, onScope, disableAffects, replacers)
            }
            AnimatedVisibility(
                visible = install.enabled && settings != null,
                modifier = Modifier.weight(1f),
                enter = fadeIn(tween(SHORT_UI_TRANSITION_MS)),
                exit = fadeOut(tween(SHORT_UI_TRANSITION_MS)),
            ) {
                settings?.invoke(Modifier.fillMaxSize().padding(top = 8.dp))
            }
        }
    }
}

/** The callbacks [PluginInstallControls] needs, handed to [PluginDetail] when it carries them. */
internal class PluginControls(
    val onEnabled: (Boolean) -> Unit,
    val onScope: (Set<Long>?) -> Unit,
    val disableAffects: List<String>,
    val replacers: ReplacerEnable? = null,
)

/** What enabling a plugin needs to ask when another enabled plugin can take over the same actions. */
internal class ReplacerEnable(
    val contests: List<ReplacerContest>,
    val names: Map<String, LocalizedText>,
    val onChoose: (RegionId, String, List<String>) -> Unit,
)

/**
 * "Installed in" and "Enabled" for an installed plugin, with their dialogs. Shown on the
 * plugin's own page, or on its details when it declares no settings and so has no page.
 */
@Composable
internal fun PluginInstallControls(
    entry: PluginEntry,
    install: PluginInstall,
    environments: List<LinuxEnvironment>,
    onEnabled: (Boolean) -> Unit,
    onScope: (Set<Long>?) -> Unit,
    disableAffects: List<String>,
    replacers: ReplacerEnable? = null,
) {
    val name = entry.name.resolve()
    var choosingTargets by rememberSaveable { mutableStateOf(false) }
    var choosingReplacer by rememberSaveable { mutableStateOf(false) }
    var confirmDisable by rememberSaveable { mutableStateOf(false) }
    val targets = environments.filter { entry.appliesTo(it) }
    val tampered = entry.installed?.tampered == true
    val dependencyBlocked = entry.installed?.dependencyBlocked == true
    // A plugin that only contributes data files ignores environment scope, so offering
    // "installed in" would promise a choice that changes nothing.
    if (!entry.dataOnly) {
        val chosen = install.environments
        AppActionRow(
            label = stringResource(R.string.plugin_installed_in),
            value = if (chosen == null) {
                stringResource(R.string.all_environments)
            } else {
                environments.filter { it.id in chosen }.map { it.displayName() }
                    .joinToString(stringResource(R.string.list_separator))
            },
            onClick = { choosingTargets = true },
        )
    }
    // A tampered plugin cannot be switched back on, nor one whose dependencies are
    // unmet: the details say what to fix.
    if (!tampered && !dependencyBlocked) {
        SwitchRow(
            label = stringResource(R.string.plugin_enabled),
            checked = install.enabled,
            onChecked = { on ->
                when {
                    !on && disableAffects.isNotEmpty() -> confirmDisable = true
                    on && replacers?.contests?.isNotEmpty() == true -> choosingReplacer = true
                    else -> onEnabled(on)
                }
            },
        )
    }
    if (choosingTargets) {
        PluginTargetsDialog(
            targets = targets,
            initial = install.environments ?: targets.map { it.id }.toSet(),
            confirmLabel = R.string.save,
            onConfirm = { scope ->
                choosingTargets = false
                onScope(scope)
            },
            onDismiss = { choosingTargets = false },
        )
    }
    if (choosingReplacer && replacers != null) {
        ReplacerChoiceDialog(
            contests = replacers.contests,
            names = replacers.names,
            thisPlugin = entry.id,
            onConfirm = { picks ->
                choosingReplacer = false
                replacers.contests.forEach { contest ->
                    picks[contest.region]?.let { replacers.onChoose(contest.region, it, contest.candidates) }
                }
                onEnabled(true)
            },
            onDismiss = { choosingReplacer = false },
        )
    }
    if (confirmDisable) {
        AlertDialog(
            onDismissRequest = { confirmDisable = false },
            title = { Text(stringResource(R.string.plugin_disable_confirm, name)) },
            text = {
                Text(
                    stringResource(
                        R.string.plugin_disable_affects,
                        disableAffects.joinToString(stringResource(R.string.list_separator)) { keepTogether(it) },
                    ),
                )
            },
            dismissButton = {
                ActionTextButton(onClick = { confirmDisable = false }) { Text(stringResource(R.string.cancel)) }
            },
            confirmButton = {
                ActionTextButton(onClick = {
                    confirmDisable = false
                    onEnabled(false)
                }) { Text(stringResource(R.string.plugin_disable)) }
            },
        )
    }
}
