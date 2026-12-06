package io.zerotermux.next.plugins.ui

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
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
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
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import io.zerotermux.next.R
import io.zerotermux.next.common.CenteredList
import io.zerotermux.next.common.ActionTextButton
import io.zerotermux.next.common.AppActionRow
import io.zerotermux.next.common.AppIcon
import io.zerotermux.next.common.DistributionIcon
import io.zerotermux.next.common.SHORT_UI_TRANSITION_MS
import io.zerotermux.next.common.SectionHeading
import io.zerotermux.next.common.actionCheckbox
import io.zerotermux.next.common.actionRow
import io.zerotermux.next.common.actionSelection
import io.zerotermux.next.common.displayName
import io.zerotermux.next.common.facts
import io.zerotermux.next.common.stringResource
import io.zerotermux.next.environment.data.Distribution
import io.zerotermux.next.environment.data.LinuxEnvironment
import io.zerotermux.next.environment.ui.label

internal data class Plugin(
    val id: String,
    val name: Int,
    val summary: Int,
    val about: Int,
    val developer: String?,
    val developerRes: Int?,
    val verified: Boolean,
    val version: String,
    val installs: String,
    val license: String,
    val sourceUrl: String,
    /** null means every environment. */
    val worksIn: List<Distribution>?,
    val uiChanges: List<Int>,
    val execChanges: List<Int>,
    val whatsNew: Int,
    /** Icon shipped by the plugin; plugins without one show the first letter of their name. */
    val icon: Int? = null,
) {
    fun appliesTo(environment: LinuxEnvironment) = worksIn == null || environment.distribution in worksIn
}

/** [environments] null means the plugin applies everywhere and has no per-environment choice. */
internal data class PluginInstall(val version: String, val enabled: Boolean, val environments: Set<Long>? = null)

internal val PluginCatalog = listOf(
    Plugin(
        "extra-keys", R.string.plugin_extra_keys, R.string.plugin_extra_keys_summary, R.string.plugin_extra_keys_about,
        null, R.string.zerotermux_team, true, "1.2.0", "18k", "Apache-2.0",
        "github.com/zerotermux/plugin-extra-keys", null,
        listOf(R.string.plugin_extra_keys_ui), emptyList(), R.string.plugin_extra_keys_whatsnew, R.drawable.ic_keyboard,
    ),
    Plugin(
        "colors", R.string.plugin_colors, R.string.plugin_colors_summary, R.string.plugin_colors_about,
        null, R.string.zerotermux_team, true, "2.1.0", "25k", "Apache-2.0",
        "github.com/zerotermux/plugin-colors", null,
        listOf(R.string.plugin_colors_ui), emptyList(), R.string.plugin_colors_whatsnew, R.drawable.ic_palette,
    ),
    Plugin(
        "mirror", R.string.plugin_mirror, R.string.plugin_mirror_summary, R.string.plugin_mirror_about,
        "mirror-tools", null, false, "0.9.4", "9.6k", "MIT",
        "github.com/mirror-tools/zt-mirror", listOf(Distribution.Termux, Distribution.Ubuntu, Distribution.Debian),
        emptyList(), listOf(R.string.plugin_mirror_exec1, R.string.plugin_mirror_exec2), R.string.plugin_mirror_whatsnew,
        R.drawable.ic_speed,
    ),
    Plugin(
        "qemu", R.string.plugin_qemu, R.string.plugin_qemu_summary, R.string.plugin_qemu_about,
        null, R.string.zerotermux_team, true, "3.0.2", "12k", "GPL-3.0",
        "github.com/zerotermux/plugin-qemu", listOf(Distribution.Termux),
        listOf(R.string.plugin_qemu_ui), listOf(R.string.plugin_qemu_exec1, R.string.plugin_qemu_exec2),
        R.string.plugin_qemu_whatsnew, R.drawable.ic_monitor,
    ),
    Plugin(
        "backup", R.string.plugin_backup, R.string.plugin_backup_summary, R.string.plugin_backup_about,
        "backup-kit", null, false, "1.0.1", "4.1k", "MIT",
        "github.com/backup-kit/zt-backup", listOf(Distribution.Ubuntu, Distribution.Debian),
        listOf(R.string.plugin_backup_ui), listOf(R.string.plugin_backup_exec1, R.string.plugin_backup_exec2),
        R.string.plugin_backup_whatsnew, R.drawable.ic_history,
    ),
)

/** Installed plugins for the prototype; kept in memory, two preinstalled to show both states. */
internal class PluginStore(showExamples: Boolean) {
    private val state = MutableStateFlow(if (showExamples) ExampleInstalls else emptyMap())
    val installed = state.asStateFlow()

    /** Example data covers each state: installed everywhere, update available, scoped to some environments, turned off. */
    fun setExamples(show: Boolean) {
        state.value = if (show) ExampleInstalls + state.value.filterKeys { it !in ExampleInstalls } else
            state.value.filterKeys { it !in ExampleInstalls }
    }

    fun install(plugin: Plugin, environments: Set<Long>?) {
        val previous = state.value[plugin.id]
        state.value = state.value + (
            plugin.id to PluginInstall(plugin.version, previous?.enabled ?: true, environments)
        )
    }

    fun setEnabled(id: String, enabled: Boolean) {
        val current = state.value[id] ?: return
        state.value = state.value + (id to current.copy(enabled = enabled))
    }

    fun disableAll() {
        state.value = state.value.mapValues { (_, install) -> install.copy(enabled = false) }
    }

    fun uninstall(id: String) {
        state.value = state.value - id
    }
}

private enum class PluginFilter(val label: Int) { All(R.string.filter_all), Installed(R.string.filter_installed), Updates(R.string.filter_updates) }

@Composable
private fun Plugin.developerName(): String = developer ?: stringResource(developerRes!!)

@Composable
private fun worksInText(plugin: Plugin): String =
    plugin.worksIn?.map { stringResource(it.label) }?.joinToString(stringResource(R.string.list_separator))
        ?: stringResource(R.string.all_environments)

@Composable
internal fun PluginMarket(
    installed: Map<String, PluginInstall>,
    environments: List<LinuxEnvironment>,
    onOpen: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    var query by rememberSaveable { mutableStateOf("") }
    var filter by rememberSaveable { mutableStateOf(PluginFilter.All) }
    var mineOnly by rememberSaveable { mutableStateOf(false) }
    val names = PluginCatalog.associate { it.id to stringResource(it.name) + " " + stringResource(it.summary) }
    val shown = PluginCatalog.filter { plugin ->
        val install = installed[plugin.id]
        val matchesFilter = when (filter) {
            PluginFilter.All -> true
            PluginFilter.Installed -> install != null
            PluginFilter.Updates -> install != null && install.version != plugin.version
        }
        val matchesMine = !mineOnly || environments.any { plugin.appliesTo(it) }
        matchesFilter && matchesMine && (query.isBlank() || names.getValue(plugin.id).contains(query.trim(), ignoreCase = true))
    }
    Box(modifier, contentAlignment = Alignment.TopCenter) {
        LazyColumn(
            modifier = Modifier.widthIn(max = 720.dp).fillMaxWidth(),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 24.dp),
            ) {
            item {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                    placeholder = { Text(stringResource(R.string.plugin_search)) },
                    leadingIcon = { AppIcon(R.drawable.ic_search) },
                    singleLine = true,
                    shape = CircleShape,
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
            items(shown, key = Plugin::id) { plugin ->
                Box(Modifier.animateItem()) { PluginRow(plugin, installed[plugin.id], onClick = { onOpen(plugin.id) }) }
            }
        }
    }
}

@Composable
internal fun PluginIcon(plugin: Plugin, size: androidx.compose.ui.unit.Dp = 44.dp) {
    val accent = MaterialTheme.colorScheme.primary
    Surface(shape = RoundedCornerShape(12.dp), color = accent.copy(alpha = 0.14f)) {
        Box(Modifier.size(size), contentAlignment = Alignment.Center) {
            if (plugin.icon != null) {
                Icon(painterResource(plugin.icon), contentDescription = null, tint = accent, modifier = Modifier.size(size * 0.5f))
            } else {
                Text(stringResource(plugin.name).take(1), style = MaterialTheme.typography.titleMedium, color = accent)
            }
        }
    }
}

@Composable
private fun PluginRow(plugin: Plugin, install: PluginInstall?, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    // Install state sits under the name instead of in a trailing column, so long names keep the full width.
    val status = when {
        install == null -> null
        install.version != plugin.version -> R.string.plugin_update_available
        !install.enabled -> R.string.plugin_disabled
        else -> R.string.plugin_installed
    }
    ListItem(
        modifier = Modifier.padding(bottom = 4.dp).clip(RoundedCornerShape(20.dp)).actionRow(onClick = onClick),
        leadingContent = { PluginIcon(plugin) },
        headlineContent = { Text(stringResource(plugin.name)) },
        overlineContent = status?.let { label ->
            {
                Text(
                    stringResource(label),
                    color = if (label == R.string.plugin_update_available) colors.primary else colors.onSurfaceVariant,
                )
            }
        },
        supportingContent = {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(stringResource(plugin.summary))
                Text(
                    facts(plugin.developerName(), stringResource(R.string.plugin_installs, plugin.installs)),
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant,
                )
                Text(
                    worksInText(plugin),
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant,
                )
            }
        },
        colors = ListItemDefaults.colors(containerColor = colors.surfaceContainerLow),
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun PluginDetail(
    plugin: Plugin,
    install: PluginInstall?,
    environments: List<LinuxEnvironment>,
    onInstall: (Set<Long>?) -> Unit,
    onEnabled: (Boolean) -> Unit,
    onUninstall: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val name = stringResource(plugin.name)
    var confirmUninstall by rememberSaveable { mutableStateOf(false) }
    var choosingTargets by rememberSaveable { mutableStateOf(false) }
    val targets = environments.filter { plugin.appliesTo(it) }
    val needsChoice = plugin.worksIn != null
    fun requestInstall() {
        if (needsChoice) choosingTargets = true else onInstall(null)
    }
    val colors = MaterialTheme.colorScheme
    CenteredList(modifier) {
        item {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                PluginIcon(plugin)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    SectionHeading(name, style = MaterialTheme.typography.headlineSmall)
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(plugin.developerName(), style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
                        if (plugin.verified) {
                            AppIcon(R.drawable.ic_verified, modifier = Modifier.size(16.dp), description = stringResource(R.string.plugin_verified))
                        }
                    }
                    Text(
                        facts(
                            stringResource(R.string.plugin_version, install?.version ?: plugin.version),
                            stringResource(R.string.plugin_installs, plugin.installs),
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant,
                    )
                }
            }
        }
        item {
            // Install, update and the enabled switch replace each other in place.
            AnimatedContent(
                targetState = install,
                contentKey = { it == null to (it?.version == plugin.version) },
                transitionSpec = {
                    fadeIn(tween(SHORT_UI_TRANSITION_MS * 2)) togetherWith fadeOut(tween(SHORT_UI_TRANSITION_MS)) using
                        SizeTransform(clip = false)
                },
                label = "plugin install state",
            ) { install ->
            when {
                install == null -> Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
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
                            stringResource(R.string.plugin_no_target, worksInText(plugin)),
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.onSurfaceVariant,
                        )
                    }
                }
                else -> Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (install.version != plugin.version) {
                        Button(
                            onClick = { onInstall(install.environments) },
                            modifier = Modifier.fillMaxWidth(),
                            elevation = null,
                        ) {
                            Text(stringResource(R.string.update_to, plugin.version))
                        }
                    }
                    val chosen = install.environments
                    if (chosen != null) {
                        val names = environments.filter { it.id in chosen }.map { it.displayName() }
                        AppActionRow(
                            label = stringResource(R.string.plugin_installed_in),
                            value = names.joinToString(stringResource(R.string.list_separator)),
                            onClick = { choosingTargets = true },
                        )
                    }
                    ListItem(
                        modifier = Modifier.actionSelection(install.enabled, Role.Switch) { onEnabled(!install.enabled) },
                        headlineContent = { Text(stringResource(R.string.plugin_enabled)) },
                        trailingContent = { Switch(checked = install.enabled, onCheckedChange = null) },
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    )
                }
            }
            }
        }
        item {
            DetailSection(stringResource(R.string.plugin_works_in)) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    val targets = plugin.worksIn
                    if (targets == null) {
                        Text(stringResource(R.string.all_environments))
                    } else {
                        targets.forEach { distribution ->
                            Row(
                                Modifier.background(colors.surfaceContainerLow, CircleShape).padding(start = 12.dp, end = 14.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                DistributionIcon(distribution, size = 24.dp)
                                Text(stringResource(distribution.label), Modifier.heightIn(min = 32.dp).padding(vertical = 6.dp))
                            }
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
                if (plugin.uiChanges.isNotEmpty()) ChangeGroup(stringResource(R.string.plugin_changes_ui), plugin.uiChanges)
                if (plugin.execChanges.isNotEmpty()) ChangeGroup(stringResource(R.string.plugin_changes_exec), plugin.execChanges)
            }
        }
        item {
            DetailSection(stringResource(R.string.plugin_about)) {
                Text(stringResource(plugin.about), style = MaterialTheme.typography.bodyMedium)
            }
        }
        item {
            DetailSection(stringResource(R.string.plugin_changelog)) {
                Text(stringResource(plugin.whatsNew), style = MaterialTheme.typography.bodyMedium)
            }
        }
        item {
            DetailSection(stringResource(R.string.plugin_source)) {
                InfoLine(stringResource(R.string.plugin_source_code), plugin.sourceUrl, link = true)
                InfoLine(stringResource(R.string.plugin_feedback), plugin.sourceUrl + "/issues", link = true)
                InfoLine(stringResource(R.string.plugin_license), plugin.license)
            }
        }
        if (install != null) {
            item {
                HorizontalDivider(Modifier.padding(vertical = 8.dp))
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
                    enabled = chosen.isNotEmpty(),
                    onClick = {
                        choosingTargets = false
                        onInstall(chosen.toSet())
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

@Composable
private fun InfoLine(label: String, value: String, link: Boolean = false) {
    val context = LocalContext.current
    // Links open in the browser; the value is drawn as a link so it reads as one.
    val row = if (link) {
        Modifier.actionRow(onClick = {
            context.startActivity(Intent(Intent.ACTION_VIEW, "https://$value".toUri()))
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

private val ExampleInstalls = mapOf(
    "extra-keys" to PluginInstall("1.2.0", enabled = true),
    "colors" to PluginInstall("2.0.1", enabled = true),
    "mirror" to PluginInstall("0.9.4", enabled = true, environments = setOf(1L, 2L)),
    "backup" to PluginInstall("1.0.1", enabled = false, environments = setOf(1L)),
)
