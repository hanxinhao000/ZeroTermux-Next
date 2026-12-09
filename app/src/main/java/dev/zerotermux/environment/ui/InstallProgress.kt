package dev.zerotermux.environment.ui

import androidx.annotation.StringRes
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import dev.zerotermux.common.StatusGreen
import kotlin.math.roundToInt
import dev.zerotermux.R
import dev.zerotermux.common.formatTransferRate
import dev.zerotermux.common.rememberTransferRate
import dev.zerotermux.common.ActionTextButton
import dev.zerotermux.common.SHORT_UI_TRANSITION_MS
import dev.zerotermux.common.SectionHeading
import dev.zerotermux.common.FACT_SEPARATOR
import dev.zerotermux.common.RollingNumber
import dev.zerotermux.common.facts
import dev.zerotermux.common.stringResource
import dev.zerotermux.environment.Distribution
import dev.zerotermux.environment.RootfsInstall

/** Ticks of the simulated install: download, then extract, then first-time setup. */
internal const val DOWNLOAD_TICKS = 20
internal const val EXTRACT_TICKS = 6
internal const val CONFIGURE_TICKS = 4
internal const val INSTALL_TICKS = DOWNLOAD_TICKS + EXTRACT_TICKS + CONFIGURE_TICKS
internal const val INSTALL_TICK_MS = 120L

internal enum class PhaseState { Pending, Active, Done, Failed }

/** One row of the install progress: its label resource, marker state, fill and detail line. */
internal data class InstallPhase(
    val label: Int,
    val state: PhaseState,
    val fraction: Float,
    val detail: String? = null,
    /** Bytes per second while this phase transfers, shown after [detail] as a rolling number. */
    val rate: Long? = null,
)

/** The simulated transfer's phases at [tick]; example packages and local imports use these. */
@Composable
internal fun simulatedInstallPhases(tick: Int, fromCloud: Boolean, totalMb: Int): List<InstallPhase> {
    val downloadedMb = (totalMb * tick.coerceAtMost(DOWNLOAD_TICKS) / DOWNLOAD_TICKS.toFloat()).roundToInt()
    val bounds = listOf(0, DOWNLOAD_TICKS, DOWNLOAD_TICKS + EXTRACT_TICKS, INSTALL_TICKS)
    val labels = listOf(
        if (fromCloud) R.string.install_phase_download else R.string.install_phase_read,
        R.string.install_phase_extract,
        R.string.install_phase_configure,
    )
    return labels.mapIndexed { index, label ->
        val start = bounds[index]
        val end = bounds[index + 1]
        val state = when {
            tick >= end -> PhaseState.Done
            tick >= start -> PhaseState.Active
            else -> PhaseState.Pending
        }
        InstallPhase(
            label = label,
            state = state,
            fraction = ((tick - start).coerceIn(0, end - start)) / (end - start).toFloat(),
            detail = if (index == 0 && fromCloud && state != PhaseState.Pending) {
                stringResource(R.string.install_bytes, "$downloadedMb MB", "$totalMb MB")
            } else {
                null
            },
        )
    }
}

private fun rootfsPhaseLabels(fromCloud: Boolean) = listOf(
    if (fromCloud) R.string.install_phase_download else R.string.install_phase_read,
    R.string.install_phase_extract,
    R.string.install_phase_configure,
)

/**
 * A real install's phases, from the catalog or from an imported backup ([fromCloud] false, whose
 * first step reads the local file); [RootfsInstall.Failed] marks the step it stopped in.
 */
@Composable
internal fun rootfsInstallPhases(install: RootfsInstall, fromCloud: Boolean): List<InstallPhase> {
    val labels = rootfsPhaseLabels(fromCloud)
    val downloading = (install as? RootfsInstall.Installing)?.takeIf { it.phase == RootfsInstall.Phase.Download }
    val downloadRate = rememberTransferRate(downloading?.downloadedBytes)
    val current = when (install) {
        is RootfsInstall.Installing -> install.phase.ordinal
        is RootfsInstall.Interrupted -> install.phase.ordinal
        is RootfsInstall.Failed -> install.phase.ordinal
        RootfsInstall.Installed -> labels.size
        RootfsInstall.Idle -> 0
    }
    return labels.mapIndexed { index, label ->
        val state = when {
            install is RootfsInstall.Failed && index == install.phase.ordinal -> PhaseState.Failed
            index < current -> PhaseState.Done
            index == current && install is RootfsInstall.Installing -> PhaseState.Active
            index == current && install is RootfsInstall.Idle -> PhaseState.Active
            else -> PhaseState.Pending
        }
        val (fraction, detail) = when {
            install is RootfsInstall.Installing && index == install.phase.ordinal -> {
                val (done, total) = when (install.phase) {
                    RootfsInstall.Phase.Download -> install.downloadedBytes to install.totalBytes
                    else -> install.unpackedBytes to install.unpackedTotal
                }
                (if (total > 0) (done.toFloat() / total).coerceIn(0f, 1f) else 0f) to
                    if (total > 0) stringResource(R.string.install_bytes, mbText(done), mbText(total)) else null
            }
            install is RootfsInstall.Failed && index == install.phase.ordinal -> 0f to null
            else -> 0f to null
        }
        // The download is the step whose speed people watch; unpacking speed says nothing useful.
        val rate = downloadRate?.takeIf { downloading != null && index == downloading.phase.ordinal }
        InstallPhase(label = label, state = state, fraction = fraction, detail = detail, rate = rate)
    }
}

/** "About 300 MB" style size for the header; the caller picks archive or installed size. */
@Composable
internal fun installSizeText(mb: Int): String = stringResource(R.string.install_size, "$mb MB")

private fun mbText(bytes: Long): String = "${(bytes / (1024 * 1024)).coerceAtLeast(0)} MB"

/**
 * Install shown as the three phases it really has, each with its own state, so people can see where
 * it is and what is left. A failure names its cause beside the phase where it happened and keeps
 * what was already downloaded, so retrying continues from there.
 */
@Composable
internal fun InstallProgress(
    name: String,
    distribution: Distribution,
    sizeText: String?,
    phases: List<InstallPhase>,
    finished: Boolean,
    failureText: String?,
    @StringRes retryLabel: Int,
    onRetry: () -> Unit,
    onCancel: () -> Unit,
    onStart: (() -> Unit)?,
    onDone: () -> Unit,
    /** Shown beside the failure only; null when the build has no report endpoint. */
    onReport: (() -> Unit)? = null,
) {
    Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(20.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.CenterVertically) {
            DistributionIcon(distribution, size = 56.dp)
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                SectionHeading(name, style = MaterialTheme.typography.headlineSmall)
                if (sizeText != null) {
                    Text(
                        sizeText,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        Surface(shape = RoundedCornerShape(20.dp), color = MaterialTheme.colorScheme.surfaceContainerLow) {
            Column(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
                phases.forEach { phase ->
                    PhaseRow(
                        label = stringResource(phase.label),
                        state = phase.state,
                        fraction = phase.fraction,
                        detail = phase.detail,
                        rate = phase.rate,
                    )
                }
            }
        }
        AnimatedContent(
            targetState = when {
                finished -> 2
                failureText != null -> 1
                else -> 0
            },
            transitionSpec = { fadeIn(tween(SHORT_UI_TRANSITION_MS * 2)) togetherWith fadeOut(tween(SHORT_UI_TRANSITION_MS)) },
            label = "install actions",
        ) { phase ->
            val isFailed = phase == 1
            if (phase == 2) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
                    ActionTextButton(onClick = onDone) { Text(stringResource(R.string.back_to_environments)) }
                    if (onStart != null) {
                        Button(onClick = onStart, elevation = null, modifier = Modifier.padding(start = 8.dp)) {
                            Text(stringResource(R.string.start_environment, name))
                        }
                    }
                }
                return@AnimatedContent
            }
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (isFailed && failureText != null) {
                    Text(
                        failureText,
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
                    ActionTextButton(onClick = onCancel) { Text(stringResource(R.string.cancel)) }
                    if (isFailed && onReport != null) {
                        ActionTextButton(onClick = onReport, modifier = Modifier.padding(start = 8.dp)) {
                            Text(stringResource(R.string.problem_report_entry))
                        }
                    }
                    if (isFailed) {
                        Button(onClick = onRetry, elevation = null, modifier = Modifier.padding(start = 8.dp)) {
                            Text(stringResource(retryLabel))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PhaseRow(label: String, state: PhaseState, fraction: Float, detail: String?, rate: Long?) {
    val colors = MaterialTheme.colorScheme
    val animatedFraction by animateFloatAsState(fraction, tween(INSTALL_TICK_MS.toInt()), label = "phase progress")
    val textColor by animateColorAsState(
        when (state) {
            PhaseState.Pending -> colors.onSurfaceVariant
            PhaseState.Failed -> colors.error
            else -> colors.onSurface
        },
        tween(SHORT_UI_TRANSITION_MS),
        label = "phase text",
    )
    // The byte counter under the phase name updates constantly; a live region would read every
    // tick aloud. Only a phase state change is announced, and not on first composition.
    val stateAnnouncement = when (state) {
        PhaseState.Active -> stringResource(R.string.install_state_active)
        PhaseState.Done -> stringResource(R.string.install_state_done)
        PhaseState.Failed -> stringResource(R.string.install_state_failed)
        PhaseState.Pending -> null
    }
    val view = LocalView.current
    val announcementText = facts(label, stateAnnouncement)
    var announced by remember { mutableStateOf(false) }
    LaunchedEffect(state) {
        if (announced && stateAnnouncement != null) {
            view.announceForAccessibility(announcementText)
        }
        announced = true
    }
    Column(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            Box(Modifier.size(24.dp), contentAlignment = Alignment.Center) {
                AnimatedContent(
                    targetState = state,
                    transitionSpec = { fadeIn(tween(SHORT_UI_TRANSITION_MS)) togetherWith fadeOut(tween(SHORT_UI_TRANSITION_MS)) },
                    label = "phase marker",
                ) { shown ->
                    when (shown) {
                        PhaseState.Done -> Box(
                            Modifier.size(22.dp).background(StatusGreen, CircleShape),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(painterResource(R.drawable.ic_check), null, tint = colors.surface, modifier = Modifier.size(16.dp))
                        }
                        PhaseState.Active -> CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.5.dp)
                        PhaseState.Failed -> Box(
                            Modifier.size(22.dp).background(colors.error, CircleShape),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(painterResource(R.drawable.ic_close), null, tint = colors.onError, modifier = Modifier.size(16.dp))
                        }
                        PhaseState.Pending -> Box(Modifier.size(20.dp).border(2.dp, colors.outlineVariant, CircleShape))
                    }
                }
            }
            // The size sits under the phase name, so the name always has the full width.
            Column(Modifier.weight(1f)) {
                Text(label, style = MaterialTheme.typography.bodyLarge, color = textColor)
                if (detail != null) {
                    Row {
                        // The counter only grows while a phase runs, so its fraction gives the roll direction.
                        RollingNumber(
                            text = detail,
                            value = (fraction * 1_000_000).toLong(),
                            style = MaterialTheme.typography.bodyMedium,
                            color = colors.onSurfaceVariant,
                        )
                        AnimatedVisibility(visible = rate != null, enter = fadeIn(tween(SHORT_UI_TRANSITION_MS)), exit = fadeOut(tween(SHORT_UI_TRANSITION_MS))) {
                            Row {
                                Text(FACT_SEPARATOR, style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
                                RollingNumber(
                                    text = formatTransferRate(rate ?: 0L),
                                    value = rate ?: 0L,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = colors.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            }
        }
        AnimatedVisibility(
            visible = state == PhaseState.Active || (state == PhaseState.Failed && fraction > 0f),
            enter = fadeIn(tween(SHORT_UI_TRANSITION_MS)) + expandVertically(tween(SHORT_UI_TRANSITION_MS)),
            exit = fadeOut(tween(SHORT_UI_TRANSITION_MS)) + shrinkVertically(tween(SHORT_UI_TRANSITION_MS)),
        ) {
            LinearProgressIndicator(
                progress = { animatedFraction },
                modifier = Modifier.fillMaxWidth().padding(start = 40.dp),
                color = if (state == PhaseState.Failed) colors.error else colors.primary,
            )
        }
    }
}
