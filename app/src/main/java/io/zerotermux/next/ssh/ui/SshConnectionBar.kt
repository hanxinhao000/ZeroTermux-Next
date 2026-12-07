package io.zerotermux.next.ssh.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.zerotermux.next.R
import io.zerotermux.next.common.ActionTextButton
import io.zerotermux.next.common.SHORT_UI_TRANSITION_MS
import io.zerotermux.next.common.stringResource
import io.zerotermux.next.ssh.SshConnection
import io.zerotermux.next.terminal.ExtraKeysBackground
import io.zerotermux.next.terminal.TerminalForeground
import io.zerotermux.next.terminal.TerminalMuted

/**
 * Sits under the terminal of an SSH session that is not connected: while it reconnects on its
 * own, and once it has given up. The screen above keeps what the session showed.
 */
@Composable
internal fun SshConnectionBar(
    connection: SshConnection,
    onStop: () -> Unit,
    onReconnect: () -> Unit,
    onClose: () -> Unit,
) {
    AnimatedContent(
        targetState = connection,
        contentKey = { it::class },
        transitionSpec = { fadeIn(tween(SHORT_UI_TRANSITION_MS)) togetherWith fadeOut(tween(SHORT_UI_TRANSITION_MS)) },
        modifier = Modifier.fillMaxWidth().background(ExtraKeysBackground).semantics { liveRegion = LiveRegionMode.Polite },
        label = "ssh connection",
    ) { shown ->
        when (shown) {
            SshConnection.Connected -> Unit
            is SshConnection.Reconnecting -> Column(Modifier.fillMaxWidth()) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(start = 16.dp, end = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            stringResource(R.string.ssh_reconnecting),
                            style = MaterialTheme.typography.bodyMedium,
                            color = TerminalForeground,
                        )
                        Text(
                            stringResource(R.string.ssh_reconnect_attempt, shown.attempt),
                            style = MaterialTheme.typography.labelMedium,
                            color = TerminalMuted,
                        )
                    }
                    ActionTextButton(onClick = onStop, contentColor = TerminalForeground) {
                        Text(stringResource(R.string.ssh_stop_reconnecting))
                    }
                }
            }
            SshConnection.Disconnected -> Row(
                Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(start = 16.dp, end = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    stringResource(R.string.ssh_disconnected),
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.bodyMedium,
                    color = TerminalForeground,
                )
                ActionTextButton(onClick = onClose, contentColor = TerminalMuted) {
                    Text(stringResource(R.string.close_session))
                }
                ActionTextButton(onClick = onReconnect, contentColor = TerminalForeground) {
                    Text(stringResource(R.string.ssh_reconnect))
                }
            }
        }
    }
}
