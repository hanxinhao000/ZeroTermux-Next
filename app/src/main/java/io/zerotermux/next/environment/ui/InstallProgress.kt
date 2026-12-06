package io.zerotermux.next.environment.ui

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
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt
import io.zerotermux.next.R
import io.zerotermux.next.common.ActionTextButton
import io.zerotermux.next.common.DistributionIcon
import io.zerotermux.next.common.SHORT_UI_TRANSITION_MS
import io.zerotermux.next.common.SectionHeading
import io.zerotermux.next.common.stringResource
import io.zerotermux.next.environment.data.Distribution

/** Ticks of the simulated install: download, then extract, then first-time setup. */
internal const val DOWNLOAD_TICKS = 20
internal const val EXTRACT_TICKS = 6
internal const val CONFIGURE_TICKS = 4
internal const val INSTALL_TICKS = DOWNLOAD_TICKS + EXTRACT_TICKS + CONFIGURE_TICKS
internal const val INSTALL_TICK_MS = 120L

private enum class PhaseState { Pending, Active, Done, Failed }

/**
 * Install shown as the three phases it really has, each with its own state, so people can see where
 * it is and what is left. A failure names its cause beside the phase where it happened and keeps
 * what was already downloaded, so retrying continues from there.
 */
@Composable
internal fun InstallProgress(
    name: String,
    distribution: Distribution,
    fromCloud: Boolean,
    totalMb: Int,
    tick: Int,
    failed: Boolean,
    onRetry: () -> Unit,
    onCancel: () -> Unit,
    onStart: (() -> Unit)?,
    onDone: () -> Unit,
) {
    val finished = tick >= INSTALL_TICKS
    val downloadedMb = (totalMb * tick.coerceAtMost(DOWNLOAD_TICKS) / DOWNLOAD_TICKS.toFloat()).roundToInt()
    val phases = listOf(
        stringResource(if (fromCloud) R.string.install_phase_download else R.string.install_phase_read),
        stringResource(R.string.install_phase_extract),
        stringResource(R.string.install_phase_configure),
    )
    val bounds = listOf(0, DOWNLOAD_TICKS, DOWNLOAD_TICKS + EXTRACT_TICKS, INSTALL_TICKS)
    Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(20.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.CenterVertically) {
            DistributionIcon(distribution, size = 56.dp)
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                SectionHeading(name, style = MaterialTheme.typography.headlineSmall)
                Text(
                    stringResource(R.string.install_size, "$totalMb MB"),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Surface(shape = RoundedCornerShape(20.dp), color = MaterialTheme.colorScheme.surfaceContainerLow) {
            Column(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
                phases.forEachIndexed { index, label ->
                    val start = bounds[index]
                    val end = bounds[index + 1]
                    val state = when {
                        tick >= end -> PhaseState.Done
                        tick >= start && failed -> PhaseState.Failed
                        tick >= start -> PhaseState.Active
                        else -> PhaseState.Pending
                    }
                    val fraction = ((tick - start).coerceIn(0, end - start)) / (end - start).toFloat()
                    PhaseRow(
                        label = label,
                        state = state,
                        fraction = fraction,
                        detail = when {
                            index == 0 && fromCloud && state != PhaseState.Pending ->
                                stringResource(R.string.install_bytes, "$downloadedMb MB", "$totalMb MB")
                            else -> null
                        },
                    )
                }
            }
        }
        AnimatedContent(
            targetState = when {
                finished -> 2
                failed -> 1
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
                if (isFailed) {
                    Text(
                        stringResource(R.string.install_failed_network, "$downloadedMb MB"),
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
                    ActionTextButton(onClick = onCancel) { Text(stringResource(R.string.cancel)) }
                    if (isFailed) {
                        Button(onClick = onRetry, elevation = null, modifier = Modifier.padding(start = 8.dp)) {
                            Text(stringResource(R.string.install_resume))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PhaseRow(label: String, state: PhaseState, fraction: Float, detail: String?) {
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
    Column(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp).semantics { liveRegion = LiveRegionMode.Polite },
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
                    Text(detail, style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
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
