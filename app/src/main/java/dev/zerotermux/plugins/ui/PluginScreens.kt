package dev.zerotermux.plugins.ui

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.net.toUri
import androidx.compose.ui.text.style.TextDecoration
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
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
import androidx.compose.ui.unit.dp
import dev.zerotermux.R
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.foundation.lazy.rememberLazyListState
import dev.zerotermux.common.CenteredList
import dev.zerotermux.common.ActionTextButton
import dev.zerotermux.common.AppActionRow
import dev.zerotermux.common.AppIcon
import dev.zerotermux.common.SHORT_UI_TRANSITION_MS
import dev.zerotermux.common.SearchField
import dev.zerotermux.common.SectionHeading
import dev.zerotermux.common.actionCheckbox
import dev.zerotermux.common.actionRow
import dev.zerotermux.common.SwitchRow
import dev.zerotermux.common.facts
import dev.zerotermux.common.keepTogether
import dev.zerotermux.common.rememberNow
import dev.zerotermux.common.relativeTime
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
import dev.zerotermux.plugins.PluginImportResult
import dev.zerotermux.plugins.PluginInspection
import dev.zerotermux.plugins.PluginInstall
import dev.zerotermux.plugins.PluginRejectReason
import dev.zerotermux.plugins.PluginTaskInfo
import dev.zerotermux.plugins.capabilityChanges
import dev.zerotermux.plugins.compareVersions
import dev.zerotermux.plugins.declaredChanges
import dev.zerotermux.plugins.labelRes
import java.text.DateFormat
import java.util.Date
import dev.zerotermux.common.FACT_SEPARATOR
import dev.zerotermux.common.formatTransferRate
import dev.zerotermux.common.rememberTransferRate
import androidx.compose.animation.AnimatedVisibility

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
    LaunchedEffect(card) {
        if (card != null) listState.animateScrollToItem(0)
    }
    Box(modifier, contentAlignment = Alignment.TopCenter) {
        LazyColumn(
            modifier = Modifier.widthIn(max = 720.dp).fillMaxWidth(),
            state = listState,
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 24.dp),
        ) {
            item {
                // The top bar's two buttons open these cards; neither shows until asked for.
                AnimatedContent(
                    targetState = card,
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
            when (catalogState) {
                PluginCatalogState.Unreachable -> item {
                    Column(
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
                }
                is PluginCatalogState.Ready -> catalogState.cachedAt?.let { writtenAt ->
                    item {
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
                }
                else -> Unit
            }
            item {
                SearchField(
                    query = query,
                    onQueryChange = { query = it },
                    placeholder = stringResource(R.string.plugin_search),
                    modifier = Modifier.padding(top = 8.dp),
                )
            }
            item {
                FlowRow(
                    Modifier.padding(vertical = 8.dp),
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
            if (shown.isEmpty()) {
                item {
                    Text(
                        stringResource(R.string.plugin_no_results),
                        modifier = Modifier.padding(16.dp),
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
        Box(Modifier.size(size), contentAlignment = Alignment.Center) {
            if (entry.icon != null) {
                Icon(painterResource(entry.icon), contentDescription = null, tint = accent, modifier = Modifier.size(size * 0.5f))
            } else {
                Text(entry.name.resolve().take(1), style = MaterialTheme.typography.titleMedium, color = accent)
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
    onEnabled: (Boolean) -> Unit,
    onUninstall: () -> Unit,
    /** Changes which environments a real plugin applies to; null means every supported one. */
    onScope: (Set<Long>?) -> Unit,
    /** Restores the plugin's previous version; only offered when one exists on disk. */
    onRollback: () -> Unit,
    /** The plugin's background tasks with their run state; empty when it declares none. */
    tasks: List<PluginTaskInfo> = emptyList(),
    /** Stops or resumes one task; the schedule follows on the next reconcile. */
    onTaskStop: (String, Boolean) -> Unit = { _, _ -> },
    modifier: Modifier = Modifier,
) {
    val name = entry.name.resolve()
    var confirmUninstall by rememberSaveable { mutableStateOf(false) }
    var choosingTargets by rememberSaveable { mutableStateOf(false) }
    val targets = environments.filter { entry.appliesTo(it) }
    // A plugin that only contributes data files ignores environment scope, so offering
    // "installed in" would promise a choice that changes nothing.
    val scopeMatters = !entry.dataOnly
    val needsChoice = scopeMatters && (entry.environments != null || entry.runtimes != null)
    val isReal = entry.installed != null
    val tampered = entry.installed?.tampered == true
    fun requestInstall() {
        if (needsChoice) choosingTargets = true else onInstall(null)
    }
    val colors = MaterialTheme.colorScheme
    CenteredList(modifier) {
        item {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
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
        item {
            when (download) {
                is PluginDownloadState.Downloading -> Column(
                    Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    LinearProgressIndicator(
                        progress = {
                            if (download.totalBytes > 0) {
                                (download.downloadedBytes.toFloat() / download.totalBytes).coerceIn(0f, 1f)
                            } else {
                                0f
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    val rate = rememberTransferRate(download.downloadedBytes)
                    Row {
                        Text(
                            text = stringResource(
                                R.string.install_bytes,
                                formatBytes(download.downloadedBytes),
                                formatBytes(download.totalBytes),
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.onSurfaceVariant,
                        )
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
                else -> Column {
                    (download as? PluginDownloadState.Failed)?.let { failed ->
                        Text(
                            pluginDownloadFailureText(failed.kind),
                            modifier = Modifier.padding(bottom = 8.dp),
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.error,
                        )
                    }
                    // Install, update and the enabled switch replace each other in place.
                    AnimatedContent(
                        targetState = install,
                        contentKey = { it == null to (it?.version == entry.version) },
                        transitionSpec = {
                            fadeIn(tween(SHORT_UI_TRANSITION_MS * 2)) togetherWith fadeOut(tween(SHORT_UI_TRANSITION_MS)) using
                                SizeTransform(clip = false)
                        },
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
                                // A real plugin can always be narrowed; a catalog example only once it has a scope.
                                if (scopeMatters && (isReal || shown.environments != null)) {
                                    val chosen = shown.environments
                                    val names = if (chosen == null) {
                                        stringResource(R.string.all_environments)
                                    } else {
                                        environments.filter { it.id in chosen }.map { it.displayName() }
                                            .joinToString(stringResource(R.string.list_separator))
                                    }
                                    AppActionRow(
                                        label = stringResource(R.string.plugin_installed_in),
                                        value = names,
                                        onClick = { choosingTargets = true },
                                    )
                                }
                                // A tampered plugin cannot be switched back on; reinstalling is the way out.
                                if (!tampered) {
                                    SwitchRow(
                                        label = stringResource(R.string.plugin_enabled),
                                        checked = shown.enabled,
                                        onChecked = onEnabled,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
        if (tampered) {
            item {
                DetailSection(stringResource(R.string.plugin_tampered_title)) {
                    Text(
                        stringResource(R.string.plugin_tampered_body),
                        style = MaterialTheme.typography.bodyMedium,
                        color = colors.onSurfaceVariant,
                    )
                }
            }
        }
        item {
            DetailSection(stringResource(R.string.plugin_works_in)) {
                Text(worksInText(entry), style = MaterialTheme.typography.bodyMedium)
            }
        }
        // Termux environments isolate nothing, so a plugin that can run scripts in one
        // gets told plainly what they can reach before anyone installs it.
        if (environments.any { it.distribution == Distribution.Termux && entry.appliesTo(it) }) {
            item {
                DetailSection(stringResource(R.string.plugin_termux_access)) {
                    Text(
                        stringResource(R.string.plugin_termux_access_body),
                        style = MaterialTheme.typography.bodyMedium,
                        color = colors.onSurfaceVariant,
                    )
                }
            }
        }
        item {
            DetailSection(stringResource(R.string.plugin_changes)) {
                Text(
                    stringResource(R.string.plugin_changes_note),
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant,
                )
                if (entry.uiChanges.isNotEmpty()) ChangeGroup(stringResource(R.string.plugin_changes_ui), entry.uiChanges)
                if (entry.execChanges.isNotEmpty()) ChangeGroup(stringResource(R.string.plugin_changes_exec), entry.execChanges)
            }
        }
        if (install != null && tasks.isNotEmpty()) {
            item {
                DetailSection(stringResource(R.string.plugin_tasks)) {
                    tasks.forEach { task ->
                        SwitchRow(
                            label = task.title.resolve(),
                            checked = !task.stopped,
                            supporting = taskStatusText(task),
                            onChecked = { onTaskStop(task.taskId, !it) },
                        )
                    }
                }
            }
        }
        item {
            DetailSection(stringResource(R.string.plugin_about)) {
                Text(entry.about.resolve(), style = MaterialTheme.typography.bodyMedium)
            }
        }
        entry.whatsNew?.let { whatsNew ->
            item {
                DetailSection(stringResource(R.string.plugin_changelog)) {
                    Text(whatsNew.resolve(), style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
        item {
            DetailSection(stringResource(R.string.plugin_source)) {
                InfoLine(stringResource(R.string.source_code), entry.sourceUrl, link = true)
                entry.feedbackUrl?.let { feedback ->
                    InfoLine(stringResource(R.string.plugin_feedback), feedback, link = true)
                }
                InfoLine(stringResource(R.string.plugin_license), entry.license)
            }
        }
        if (install != null) {
            item {
                HorizontalDivider(Modifier.padding(vertical = 8.dp))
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
    if (choosingTargets) {
        var chosen by rememberSaveable {
            mutableStateOf((install?.environments ?: targets.map { it.id }.toSet()).toList())
        }
        val targetIds = targets.mapTo(HashSet()) { it.id }
        // Saved or restored choices can name environments that no longer exist; only live
        // targets count toward "all" and the submitted scope.
        val chosenIds = chosen.filterTo(LinkedHashSet()) { it in targetIds }
        AlertDialog(
            onDismissRequest = { choosingTargets = false },
            title = { Text(stringResource(R.string.plugin_install_to)) },
            text = {
                Column {
                    Text(stringResource(R.string.plugin_install_to_body), color = colors.onSurfaceVariant)
                    targets.forEach { environment ->
                        val checked = environment.id in chosen
                        ListItem(
                            modifier = Modifier.actionCheckbox(checked) {
                                chosen = if (checked) chosen - environment.id else chosen + environment.id
                            },
                            leadingContent = { DistributionIcon(environment.distribution, size = 32.dp) },
                            headlineContent = { Text(environment.displayName()) },
                            trailingContent = { Checkbox(checked = checked, onCheckedChange = null) },
                            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                        )
                    }
                }
            },
            dismissButton = {
                ActionTextButton(onClick = { choosingTargets = false }) { Text(stringResource(R.string.cancel)) }
            },
            confirmButton = {
                ActionTextButton(
                    enabled = chosenIds.isNotEmpty(),
                    onClick = {
                        choosingTargets = false
                        val scope = if (chosenIds.size == targetIds.size) null else chosenIds
                        if (isReal) onScope(scope) else onInstall(chosenIds)
                    },
                ) { Text(stringResource(if (install == null) R.string.install else R.string.save)) }
            },
        )
    }
    if (confirmUninstall) {
        AlertDialog(
            onDismissRequest = { confirmUninstall = false },
            title = { Text(stringResource(R.string.uninstall_confirm, name)) },
            text = { Text(stringResource(R.string.uninstall_body)) },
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
    onConfirm: () -> Unit,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    CenteredList(modifier) {
        when (val result = inspection) {
            null -> item {
                Text(
                    stringResource(R.string.plugin_panel_loading),
                    modifier = Modifier.padding(16.dp),
                    color = colors.onSurfaceVariant,
                )
            }
            is PluginInspection.Rejected -> item {
                Text(
                    pluginImportErrorText(PluginImportResult.Rejected(result.reason)),
                    modifier = Modifier.padding(16.dp),
                    color = colors.onSurfaceVariant,
                )
            }
            is PluginInspection.NeedsNewerApp -> item {
                Text(
                    stringResource(R.string.plugin_import_needs_newer),
                    modifier = Modifier.padding(16.dp),
                    color = colors.onSurfaceVariant,
                )
            }
            is PluginInspection.Ready -> {
                val manifest = result.manifest
                val existing = result.existing
                val changes = declaredChanges(manifest)
                item {
                    val name = manifest.name.resolve()
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(16.dp),
                    ) {
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = colors.primary.copy(alpha = 0.14f),
                        ) {
                            Box(Modifier.size(44.dp), contentAlignment = Alignment.Center) {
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
                item {
                    Text(manifest.summary.resolve(), style = MaterialTheme.typography.bodyMedium)
                }
                if (existing != null) {
                    val relation = compareVersions(manifest.version, existing.manifest.version)
                    item {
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
                            color = if (relation < 0) colors.error else colors.onSurfaceVariant,
                        )
                    }
                }
                val added = existing?.let { capabilityChanges(it.manifest, manifest) }
                val addedItems = added?.let {
                    it.addedCapabilities.map { capability -> capability.labelRes } +
                        it.addedContributions.map { kind -> kind.labelRes }
                }.orEmpty()
                if (addedItems.isNotEmpty()) {
                    item {
                        DetailSection(stringResource(R.string.plugin_import_added)) {
                            addedItems.forEach { label ->
                                Row(
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                    verticalAlignment = Alignment.Top,
                                ) {
                                    Box(
                                        Modifier.padding(top = 8.dp).size(5.dp)
                                            .background(colors.primary, CircleShape),
                                    )
                                    Text(stringResource(label), style = MaterialTheme.typography.bodyMedium)
                                }
                            }
                        }
                    }
                }
                item {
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
                                changes.exec.map { it.labelRes },
                            )
                        }
                    }
                }
                item {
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
                item {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = onConfirm,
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

@Composable
private fun DetailSection(title: String, content: @Composable () -> Unit) {
    Column(Modifier.padding(top = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SectionHeading(title, style = MaterialTheme.typography.titleSmall)
        content()
    }
}

@Composable
private fun ChangeGroup(title: String, items: List<Int>) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(title, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
        items.forEach { item ->
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.Top) {
                Box(
                    Modifier.padding(top = 8.dp).size(5.dp)
                        .background(MaterialTheme.colorScheme.onSurfaceVariant, CircleShape),
                )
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
    val schedule = stringResource(R.string.plugin_task_schedule, task.everyMinutes)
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

@Composable
private fun InfoLine(label: String, value: String, link: Boolean = false) {
    val context = LocalContext.current
    // Links open in the browser; the value is drawn as a link so it reads as one.
    val row = if (link) {
        Modifier.actionRow(onClick = {
            context.startActivity(Intent(Intent.ACTION_VIEW, value.toUri()))
        })
    } else {
        Modifier
    }
    Row(
        Modifier.fillMaxWidth().then(row).padding(vertical = if (link) 6.dp else 0.dp),
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text(label, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(
            value,
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.bodyMedium.copy(
                textAlign = TextAlign.End,
                textDecoration = if (link) TextDecoration.Underline else null,
            ),
            color = if (link) MaterialTheme.colorScheme.primary else Color.Unspecified,
        )
    }
}
