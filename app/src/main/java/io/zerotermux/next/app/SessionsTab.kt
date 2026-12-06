package io.zerotermux.next.app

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
import io.zerotermux.next.R
import io.zerotermux.next.common.ActionTextButton
import io.zerotermux.next.common.CenteredList
import io.zerotermux.next.common.actionRow
import io.zerotermux.next.common.facts
import io.zerotermux.next.common.relativeTime
import io.zerotermux.next.common.rememberNow
import io.zerotermux.next.common.stringResource
import io.zerotermux.next.environment.EnvironmentSnapshot
import io.zerotermux.next.environment.TerminalSession
import io.zerotermux.next.environment.ui.DistributionIcon
import io.zerotermux.next.environment.ui.EmptyContent
import io.zerotermux.next.environment.ui.HomeGroupHeading
import io.zerotermux.next.environment.ui.displayName
import io.zerotermux.next.ssh.SshPreviewState
import io.zerotermux.next.ssh.ui.SshHostIcon
import io.zerotermux.next.ssh.ui.endpoint
import io.zerotermux.next.terminal.TerminalTextStyle

/** The sessions tab: local sessions by last use, then remote SSH sessions. */
@Composable
internal fun SessionList(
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
