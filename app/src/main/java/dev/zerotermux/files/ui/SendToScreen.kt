package dev.zerotermux.files.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.zerotermux.R
import dev.zerotermux.common.ActionTextButton
import dev.zerotermux.common.AppActionRow
import dev.zerotermux.common.CenteredList
import dev.zerotermux.common.EmptyState
import dev.zerotermux.common.FormActions
import dev.zerotermux.common.RowGroup
import dev.zerotermux.common.SHORT_UI_TRANSITION_MS
import dev.zerotermux.common.facts
import dev.zerotermux.common.pluralStringResource
import dev.zerotermux.common.stringResource
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.ui.DistributionIcon
import dev.zerotermux.environment.ui.EnvironmentMetadata
import dev.zerotermux.environment.ui.displayName
import dev.zerotermux.files.FileLocation
import dev.zerotermux.files.FilePane
import dev.zerotermux.files.PaneContent
import dev.zerotermux.files.PaneSide
import dev.zerotermux.files.SharedFiles
import dev.zerotermux.ssh.SshHost
import dev.zerotermux.ssh.ui.SshHostIcon
import dev.zerotermux.ssh.ui.endpoint
import androidx.compose.foundation.layout.WindowInsets
import dev.zerotermux.common.appBottomBar

/**
 * “Send to”: what the system share sheet handed over, then where it goes. The first step lists the
 * environments with files on this device and the SSH hosts; picking one opens its tree to choose a
 * folder, and “Send here” writes the files into the folder the pane shows.
 */
@Composable
internal fun SendToPage(
    files: SharedFiles,
    environments: List<LinuxEnvironment>,
    hosts: List<SshHost>,
    /** The chosen destination's pane, or null while the destination is still being chosen. */
    pane: FilePane?,
    paneActions: FilesPageActions,
    onPick: (FileLocation) -> Unit,
    onSend: () -> Unit,
    onNewFolder: () -> Unit,
    modifier: Modifier = Modifier,
) {
    AnimatedContent(
        targetState = pane != null,
        transitionSpec = { fadeIn(tween(SHORT_UI_TRANSITION_MS)) togetherWith fadeOut(tween(SHORT_UI_TRANSITION_MS)) },
        modifier = modifier.fillMaxSize(),
        label = "send step",
    ) { choosingFolder ->
        val shown = pane
        if (choosingFolder && shown != null) {
            Column(Modifier.fillMaxSize()) {
                FilePaneCard(shown, PaneSide.Right, active = false, selection = null, actions = paneActions,
                    modifier = Modifier.weight(1f).padding(horizontal = 8.dp, vertical = 4.dp), browseOnly = true)
                HorizontalDivider()
                Surface(color = MaterialTheme.colorScheme.surfaceContainer) {
                    FormActions(Modifier.fillMaxWidth().windowInsetsPadding(WindowInsets.appBottomBar).padding(16.dp)) {
                        ActionTextButton(
                            onClick = onNewFolder,
                            enabled = shown.content is PaneContent.Listed && shown.canCreate,
                        ) { Text(stringResource(R.string.files_new_folder)) }
                        Button(
                            onClick = onSend,
                            enabled = shown.content is PaneContent.Listed && shown.directory != null,
                        ) { Text(stringResource(R.string.share_send_here)) }
                    }
                }
            }
        } else if (environments.isEmpty() && hosts.isEmpty()) {
            Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
                EmptyState(
                    icon = R.drawable.ic_send,
                    title = stringResource(R.string.share_no_targets_title),
                    body = stringResource(R.string.share_no_targets_body),
                )
            }
        } else {
            CenteredList(Modifier.fillMaxSize()) {
                item(key = "files") { SharedSummary(files) }
                if (environments.isNotEmpty()) {
                    item(key = "environments") {
                        RowGroup(stringResource(R.string.environments)) {
                            environments.forEach { environment ->
                                AppActionRow(
                                    environment.displayName(),
                                    onClick = { onPick(FileLocation.Environment(environment.id)) },
                                    leading = { DistributionIcon(environment.distribution) },
                                    // Copies share a name; the runtime and size tell them apart, as on the home page.
                                    supportingContent = { EnvironmentMetadata(environment, compact = true) },
                                )
                            }
                        }
                    }
                }
                if (hosts.isNotEmpty()) {
                    item(key = "hosts") {
                        RowGroup(stringResource(R.string.ssh_hosts)) {
                            hosts.forEach { host ->
                                AppActionRow(
                                    host.name,
                                    onClick = { onPick(FileLocation.SshHost(host.id)) },
                                    leading = { SshHostIcon(host) },
                                    supporting = host.endpoint(),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

/** The files being sent: how many and how large, then their names, so the right ones are going. */
@Composable
private fun SharedSummary(files: SharedFiles) {
    val sizes = files.files.mapNotNull { it.sizeBytes }
    val total = if (sizes.size == files.files.size) sizes.sum() else null
    Column(Modifier.widthIn(max = 720.dp).padding(horizontal = 16.dp, vertical = 4.dp)) {
        Text(
            facts(pluralStringResource(R.plurals.share_file_count, files.files.size, files.files.size), total?.let(::fileSize)),
            style = MaterialTheme.typography.titleMedium,
        )
        Text(
            facts(*files.files.map { it.name }.toTypedArray()),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 3,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
