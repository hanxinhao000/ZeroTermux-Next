package dev.zerotermux.app

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import dev.zerotermux.R
import dev.zerotermux.common.ActionTextButton
import dev.zerotermux.common.CenteredList
import dev.zerotermux.common.HomeGroupHeading
import dev.zerotermux.common.actionRow
import dev.zerotermux.common.facts
import dev.zerotermux.common.relativeTime
import dev.zerotermux.common.rememberNow
import dev.zerotermux.common.stringResource
import dev.zerotermux.environment.EnvironmentSnapshot
import dev.zerotermux.environment.TerminalSession
import dev.zerotermux.environment.ui.DistributionIcon
import dev.zerotermux.environment.ui.EmptyContent
import dev.zerotermux.environment.ui.displayName
import dev.zerotermux.ssh.SshPreviewState
import dev.zerotermux.ssh.ui.SshHostIcon
import dev.zerotermux.ssh.ui.endpoint
import dev.zerotermux.terminal.CloseSessionButton
import dev.zerotermux.terminal.rememberSessionCloser
import dev.zerotermux.terminal.TerminalTextStyle

/**
 * The sessions tab: local sessions by last use, then remote SSH sessions. Each row closes its
 * session in place, asking first, as the terminal page does, when a program still runs in it or
 * the AI operates it.
 */
@Composable
internal fun SessionList(
    snapshot: EnvironmentSnapshot,
    ssh: SshPreviewState,
    onOpen: (TerminalSession) -> Unit,
    onOpenSsh: (String) -> Unit,
    onClose: (TerminalSession) -> Unit,
    onCloseSsh: (String) -> Unit,
    /** Whether the AI is operating the session with this terminal key. */
    aiActive: (String) -> Boolean,
    onEnvironmentTab: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val requestClose = rememberSessionCloser(aiActive)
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
                trailingContent = {
                    CloseSessionButton {
                        requestClose(session.number, session.id.toString(), session.runningProgram) { onClose(session) }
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
                    trailingContent = {
                        CloseSessionButton { requestClose(session.number, session.id, null) { onCloseSsh(session.id) } }
                    },
                    colors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                )
            }
        }
    }
}

