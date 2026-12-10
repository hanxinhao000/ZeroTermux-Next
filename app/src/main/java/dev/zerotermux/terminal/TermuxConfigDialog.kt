package dev.zerotermux.terminal

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.zerotermux.R
import dev.zerotermux.common.ActionTextButton
import dev.zerotermux.common.facts
import dev.zerotermux.common.keepTogether
import dev.zerotermux.common.stringResource

/**
 * What loading an environment's Termux terminal config did, in terms the terminal page can
 * show: which file each applied setting came from, the entries the app has no setting for,
 * and the format errors that kept a file from loading.
 */
internal class TermuxConfigReport(
    /** The file the extra-keys layout came from; null when none was applied. */
    val keysFrom: String?,
    /** The file the colors came from; null when none were applied. */
    val colorsFrom: String?,
    /** File and entry name of each entry with no matching setting. */
    val skipped: List<Pair<String, String>>,
    /** File and 1-based line of each format error; that file was not applied. */
    val errors: List<Pair<String, Int>>,
    /** The files could not be read at all, so nothing was applied. */
    val unreadable: Boolean = false,
)

/** The outcome of "Load terminal config": what changed, what was skipped, and what could not be read. */
@Composable
internal fun TermuxConfigReportDialog(report: TermuxConfigReport, onDismiss: () -> Unit) {
    val applied = report.keysFrom != null || report.colorsFrom != null
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(stringResource(if (applied) R.string.termux_config_loaded else R.string.termux_config_not_loaded))
        },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (report.unreadable) Text(stringResource(R.string.termux_config_unreadable))
                // A file can be present and still hold no layout or colors, such as an empty
                // extra-keys value; say so rather than show an empty dialog.
                if (!applied && !report.unreadable && report.errors.isEmpty()) {
                    Text(stringResource(R.string.termux_config_nothing))
                }
                report.keysFrom?.let { Text(stringResource(R.string.termux_config_keys_applied, keepTogether(it))) }
                report.colorsFrom?.let { Text(stringResource(R.string.termux_config_colors_applied, keepTogether(it))) }
                if (report.skipped.isNotEmpty()) {
                    Text(stringResource(R.string.termux_config_skipped), style = MaterialTheme.typography.titleSmall)
                    report.skipped.forEach { (file, name) -> Text(facts(file, name)) }
                }
                if (report.errors.isNotEmpty()) {
                    Text(
                        stringResource(R.string.termux_config_errors),
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                    report.errors.forEach { (file, line) ->
                        Text(stringResource(R.string.termux_config_error_line, keepTogether(file), line))
                    }
                }
            }
        },
        confirmButton = {
            ActionTextButton(onClick = onDismiss) { Text(stringResource(R.string.close)) }
        },
    )
}
