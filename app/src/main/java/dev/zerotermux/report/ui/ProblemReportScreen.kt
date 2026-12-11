package dev.zerotermux.report.ui

import dev.zerotermux.common.AppActionRow
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import dev.zerotermux.R
import dev.zerotermux.common.ActionTextButton
import dev.zerotermux.common.CenteredList
import dev.zerotermux.common.facts
import dev.zerotermux.common.stringResource
import dev.zerotermux.report.ProblemKind
import dev.zerotermux.report.ProblemReport
import dev.zerotermux.report.SendState
import java.text.DateFormat
import java.util.Date

/**
 * The report preview: every field the upload will carry, listed so the person can check it
 * before anything is sent. Nothing leaves the device until they tap send; a failed send stays
 * here with a retry, a sent one says so.
 */
@Composable
internal fun ProblemReportScreen(
    report: ProblemReport,
    state: SendState,
    onSend: () -> Unit,
    onClose: () -> Unit,
    onCommunity: () -> Unit,
    modifier: Modifier = Modifier,
) {
    CenteredList(modifier) {
        item(key = "note") {
            Text(
                stringResource(R.string.problem_report_preview),
                modifier = Modifier.padding(horizontal = 16.dp),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        item(key = "fields") {
            Surface(shape = RoundedCornerShape(20.dp), color = MaterialTheme.colorScheme.surfaceContainerLow) {
                Column(
                    Modifier.fillMaxWidth().padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    ReportField(
                        label = stringResource(R.string.problem_report_field_problem),
                        value = facts(kindLabel(report.kind), report.code),
                    )
                    ReportField(
                        label = stringResource(R.string.problem_report_field_time),
                        value = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT)
                            .format(Date(report.occurredAt)),
                    )
                    ReportField(
                        label = stringResource(R.string.problem_report_field_device),
                        value = listOf(report.device.manufacturer, report.device.model)
                            .filter { it.isNotBlank() }
                            .joinToString(" "),
                    )
                    ReportField(
                        label = stringResource(R.string.problem_report_field_android),
                        value = facts(report.device.android, "API ${report.device.sdk}"),
                    )
                    ReportField(
                        label = stringResource(R.string.problem_report_field_app),
                        value = facts(
                            "${report.app.versionName} (${report.app.versionCode})",
                            report.app.buildType,
                        ),
                    )
                    report.environment?.let { env ->
                        ReportField(
                            label = stringResource(R.string.problem_report_field_runtime),
                            value = facts(env.runtime, env.distribution, env.system),
                        )
                    }
                    report.phase?.let { phase ->
                        ReportField(
                            label = stringResource(R.string.problem_report_field_phase),
                            value = phaseLabel(phase),
                        )
                    }
                    report.plugin?.let { plugin ->
                        ReportField(
                            label = stringResource(R.string.problem_report_field_plugin),
                            value = facts(plugin.id, plugin.version, plugin.action),
                        )
                    }
                    // Everything the report sends is listed here, including what su or tar
                    // printed: the page promises the person can check it before sending.
                    report.detail?.let { detail ->
                        ReportField(
                            label = stringResource(R.string.problem_report_field_detail),
                            value = facts(
                                detail.step,
                                detail.kind,
                                detail.exit?.let { stringResource(R.string.problem_report_exit_code, it) },
                                detail.su,
                                detail.manager,
                            ),
                        )
                        detail.output?.let { ReportBlock(stringResource(R.string.problem_report_field_output), it) }
                    }
                    report.stack?.let { ReportBlock(stringResource(R.string.problem_report_field_stack), it) }

                }
            }
        }
        item(key = "privacy") {
            Text(
                stringResource(R.string.problem_report_privacy),
                modifier = Modifier.padding(horizontal = 16.dp),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        item(key = "actions") {
            when (state) {
                SendState.Sending -> Row(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.End),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                    Text(
                        stringResource(R.string.problem_report_sending),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                SendState.Sent -> Row(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.End),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        stringResource(R.string.problem_report_sent),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Button(onClick = onClose, elevation = null) {
                        Text(stringResource(R.string.problem_report_done))
                    }
                }
                else -> Column(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (state == SendState.Failed) {
                        Text(
                            stringResource(R.string.problem_report_failed),
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        ActionTextButton(onClick = onClose) {
                            Text(stringResource(R.string.cancel))
                        }
                        Button(onClick = onSend, elevation = null) {
                            Text(
                                stringResource(
                                    if (state == SendState.Failed) R.string.retry
                                    else R.string.problem_report_confirm,
                                ),
                            )
                        }
                    }
                }
            }
        }
        // Some problems are quicker to sort out by asking people who use the app.
        item(key = "community") {
            AppActionRow(stringResource(R.string.community_open), onCommunity, icon = R.drawable.ic_forum)
        }
    }
}

@Composable
private fun kindLabel(kind: ProblemKind): String = stringResource(
    when (kind) {
        ProblemKind.Crash -> R.string.problem_report_kind_crash
        ProblemKind.Start -> R.string.problem_report_kind_start
        ProblemKind.Install -> R.string.problem_report_kind_install
        ProblemKind.Ssh -> R.string.problem_report_kind_ssh
        ProblemKind.Delete -> R.string.problem_report_kind_delete
        ProblemKind.Export -> R.string.problem_report_kind_export
        ProblemKind.Sync -> R.string.problem_report_kind_sync
        ProblemKind.Plugin -> R.string.problem_report_kind_plugin
        ProblemKind.Data -> R.string.problem_report_kind_data
        ProblemKind.Shell -> R.string.problem_report_kind_shell
        ProblemKind.Ai -> R.string.problem_report_kind_ai
    },
)

@Composable
private fun phaseLabel(phase: String): String {
    val res = when (phase) {
        "download" -> R.string.install_phase_download
        "unpack" -> R.string.install_phase_extract
        "setup" -> R.string.install_phase_configure
        else -> null
    }
    return res?.let { stringResource(it) } ?: phase
}

/** A multi-line field shown as selectable monospace text, for a call stack or a program's output. */
@Composable
private fun ReportBlock(label: String, text: String) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            label,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Surface(
            shape = RoundedCornerShape(12.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHighest,
        ) {
            SelectionContainer {
                Text(
                    text,
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(12.dp),
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                )
            }
        }
    }
}

@Composable
private fun ReportField(label: String, value: String) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
            label,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(value, style = MaterialTheme.typography.bodyMedium)
    }
}
