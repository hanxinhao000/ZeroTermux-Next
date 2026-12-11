package dev.zerotermux.terminal

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.zerotermux.R
import dev.zerotermux.ai.AgentText
import dev.zerotermux.common.ActionTextButton
import dev.zerotermux.common.SHORT_UI_TRANSITION_MS
import dev.zerotermux.common.StatusGreen
import dev.zerotermux.common.stringResource
import dev.zerotermux.ai.AiFailure

/** The AI's color in the terminal: its mark here and the ✦ before the commands it ran. */
internal val TerminalAi = Color(0xFFB4A5FF)
private val TerminalPanel = Color(0xFF26272F)

/**
 * Sits above the extra keys while the AI operates the session: what it is doing now and Stop,
 * the command waiting for the person's go-ahead, or how the task ended.
 */
@Composable
internal fun AgentBar(
    state: AgentState,
    onStop: () -> Unit,
    onAnswer: (run: Boolean) -> Unit,
    onDismiss: () -> Unit,
    /**
     * Opens a problem report for a failure on the app's side, given the failure; null hides the
     * entry. Only an unreadable answer or an unexpected error qualifies: network, key, rate-limit
     * and refusal failures are the service's or the person's to sort out.
     */
    onReport: ((AiFailure) -> Unit)? = null,
) {
    AnimatedContent(
        targetState = state,
        contentKey = { it::class to (it as? AgentState.Working)?.step },
        transitionSpec = { fadeIn(tween(SHORT_UI_TRANSITION_MS)) togetherWith fadeOut(tween(SHORT_UI_TRANSITION_MS)) },
        modifier = Modifier.fillMaxWidth().background(ExtraKeysBackground).semantics { liveRegion = LiveRegionMode.Polite },
        label = "agent bar",
    ) { shown ->
        when (shown) {
            AgentState.Idle -> Unit
            is AgentState.Working -> Row(
                Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(start = 16.dp, end = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                AiMark(pulsing = true)
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.ai_agent_working), style = MaterialTheme.typography.labelMedium, color = TerminalMuted)
                    val step = shown.step
                    Text(
                        if (step == null) stringResource(R.string.ai_agent_thinking)
                        else agentText(step.purpose),
                        style = MaterialTheme.typography.bodyMedium,
                        color = TerminalForeground,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                ActionTextButton(onClick = onStop, contentColor = TerminalAi) { Text(stringResource(R.string.ai_stop)) }
            }
            is AgentState.Asking -> Column(
                Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, top = 12.dp, bottom = 4.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    AiMark(pulsing = false)
                    Column(Modifier.weight(1f)) {
                        Text(stringResource(R.string.ai_agent_ask), style = MaterialTheme.typography.labelMedium, color = TerminalMuted)
                        Text(
                            agentText(shown.step.purpose),
                            style = MaterialTheme.typography.bodyMedium,
                            color = TerminalForeground,
                        )
                    }
                }
                Text(
                    "$ ${commandWithVisibleControls(shown.step.command)}",
                    modifier = Modifier.fillMaxWidth().padding(end = 8.dp)
                        .background(TerminalPanel, RoundedCornerShape(8.dp)).padding(horizontal = 12.dp, vertical = 10.dp),
                    style = TerminalTextStyle,
                    color = TerminalForeground,
                )
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
                    ActionTextButton(onClick = onStop, contentColor = TerminalMuted) { Text(stringResource(R.string.ai_stop)) }
                    ActionTextButton(onClick = { onAnswer(false) }, contentColor = TerminalForeground) { Text(stringResource(R.string.ai_skip)) }
                    Button(
                        onClick = { onAnswer(true) },
                        elevation = null,
                        colors = ButtonDefaults.buttonColors(containerColor = TerminalAi, contentColor = TerminalBackground),
                        modifier = Modifier.padding(start = 8.dp),
                    ) { Text(stringResource(R.string.ai_run)) }
                }
            }
            is AgentState.Finished -> Ending(
                icon = R.drawable.ic_check,
                tint = StatusGreen,
                text = agentText(shown.summary),
                onDismiss = onDismiss,
            )
            is AgentState.Failed -> Ending(
                icon = R.drawable.ic_close,
                tint = MaterialTheme.colorScheme.error,
                text = stringResource(shown.failure.label),
                onDismiss = onDismiss,
                onReport = onReport?.takeIf {
                    shown.failure == AiFailure.Malformed || shown.failure == AiFailure.Unexpected
                }?.let { report -> { report(shown.failure) } },
            )
            AgentState.Stopped -> Ending(
                icon = R.drawable.ic_stop,
                tint = TerminalMuted,
                text = stringResource(R.string.ai_agent_stopped),
                onDismiss = onDismiss,
            )
            AgentState.Ended -> Ending(
                icon = R.drawable.ic_close,
                tint = MaterialTheme.colorScheme.error,
                text = stringResource(R.string.ai_agent_session_ended),
                onDismiss = onDismiss,
            )
        }
    }
}

/**
 * The command as the confirmation bar shows it: every control character becomes its Unicode
 * control picture (␍ for CR, ␊ for LF, ␉ for TAB, ␡ for DEL) so nothing invisible hides inside
 * what the person approves. Printable text is untouched.
 */
internal fun commandWithVisibleControls(command: String): String = buildString(command.length) {
    for (c in command) {
        if (c.code < 0x20) append((0x2400 + c.code).toChar())
        else if (c.code == 0x7F) append(0x2421.toChar())
        else append(c)
    }
}

/** The AI's words: fixed strings resolve through resources, model-written text shows as sent. */
@Composable
private fun agentText(text: AgentText): String = when (text) {
    is AgentText.Res -> stringResource(text.id, *text.args.toTypedArray())
    is AgentText.Literal -> text.text
}

@Composable
private fun Ending(icon: Int, tint: Color, text: String, onDismiss: () -> Unit, onReport: (() -> Unit)? = null) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(start = 16.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(painterResource(icon), contentDescription = null, tint = tint, modifier = Modifier.size(20.dp))
        Text(text, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, color = TerminalForeground)
        onReport?.let { report ->
            ActionTextButton(onClick = report, contentColor = TerminalAi) { Text(stringResource(R.string.problem_report_entry)) }
        }
        ActionTextButton(onClick = onDismiss, contentColor = TerminalAi) { Text(stringResource(R.string.ai_agent_done)) }
    }
}

/** The AI mark; it pulses while the AI is working so the bar reads as live. */
@Composable
private fun AiMark(pulsing: Boolean) {
    val alpha = if (pulsing) {
        val pulse by rememberInfiniteTransition(label = "ai mark").animateFloat(
            initialValue = 1f,
            targetValue = 0.35f,
            animationSpec = infiniteRepeatable(tween(800), RepeatMode.Reverse),
            label = "ai mark alpha",
        )
        pulse
    } else {
        1f
    }
    Icon(
        painterResource(R.drawable.ic_ai),
        contentDescription = null,
        tint = TerminalAi,
        modifier = Modifier.size(22.dp).alpha(alpha),
    )
}
