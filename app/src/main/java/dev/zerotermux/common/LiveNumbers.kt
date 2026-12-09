package dev.zerotermux.common

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.TextStyle
import java.util.Locale
import kotlinx.coroutines.delay

/**
 * The speed a transfer is moving at, in bytes per second, from the byte counts it reports.
 * Averaged over the last few seconds so the number reads steadily instead of jumping with each
 * chunk, and re-measured every second so a stalled transfer falls to zero rather than keeping
 * its last speed. Null until there is a second of samples, or when [bytes] is null (nothing is
 * transferring).
 */
@Composable
internal fun rememberTransferRate(bytes: Long?): Long? {
    val samples = remember { ArrayDeque<Pair<Long, Long>>() }
    var rate by remember { mutableStateOf<Long?>(null) }
    var tick by remember { mutableLongStateOf(0L) }
    LaunchedEffect(bytes == null) {
        samples.clear()
        rate = null
        while (bytes != null) {
            delay(RATE_TICK_MS)
            tick++
        }
    }
    LaunchedEffect(bytes, tick) {
        if (bytes == null) return@LaunchedEffect
        val now = System.nanoTime()
        samples.addLast(now to bytes)
        while (samples.size > 1 && now - samples.first().first > RATE_WINDOW_NS) samples.removeFirst()
        val (startTime, startBytes) = samples.first()
        val elapsed = now - startTime
        rate = if (elapsed >= MIN_SPAN_NS) ((bytes - startBytes).coerceAtLeast(0) * 1_000_000_000L / elapsed) else null
    }
    return rate
}

/** "850 KB/s", "2.3 MB/s", "23 MB/s": one decimal only where it changes what people read. */
internal fun formatTransferRate(bytesPerSecond: Long): String {
    val kib = bytesPerSecond / 1024.0
    val mib = kib / 1024.0
    return when {
        mib >= 10 -> "${mib.toLong()} MB/s"
        mib >= 1 -> "${"%.1f".format(Locale.US, mib)} MB/s"
        else -> "${kib.toLong()} KB/s"
    }
}

private const val RATE_TICK_MS = 1_000L
private const val RATE_WINDOW_NS = 3_000_000_000L
private const val MIN_SPAN_NS = 900_000_000L

/**
 * A reading that changes every few seconds, drawn so each character of [text] that changes
 * rolls like a dial: up when [value] grew, down when it shrank. [value] only gives the
 * direction; [text] is what shows, formatted by the caller. Characters line up from the right, so a
 * value that gains a digit shifts the unit, not the digits people are reading. Figures are
 * tabular so the width does not wobble, and screen readers hear the whole text once.
 */
@Composable
internal fun RollingNumber(
    text: String,
    value: Long,
    style: TextStyle,
    color: Color,
    modifier: Modifier = Modifier,
) {
    var shown by remember { mutableLongStateOf(value) }
    val rising = value >= shown
    SideEffect { shown = value }
    val tabular = style.copy(fontFeatureSettings = "tnum")
    Row(modifier.clearAndSetSemantics { contentDescription = text }) {
        text.forEachIndexed { index, char ->
            key(text.length - index) {
                AnimatedContent(
                    targetState = char,
                    transitionSpec = {
                        val direction = if (rising) 1 else -1
                        (slideInVertically(tween(SHORT_UI_TRANSITION_MS)) { it * direction } + fadeIn(tween(SHORT_UI_TRANSITION_MS))) togetherWith
                            (slideOutVertically(tween(SHORT_UI_TRANSITION_MS)) { -it * direction } + fadeOut(tween(SHORT_UI_TRANSITION_MS))) using
                            SizeTransform(clip = true)
                    },
                    label = "rolling digit",
                ) { shownChar ->
                    Text(shownChar.toString(), style = tabular, color = color)
                }
            }
        }
    }
}

/**
 * The roll direction for a reading that only exists as text ("7 MB / 2.4 GB", "12%"): its
 * first number, kept to thousandths so a decimal step still counts.
 */
internal fun leadingNumber(text: String): Long =
    Regex("""\d+(?:\.\d+)?""").find(text)?.value?.toDouble()?.let { (it * 1000).toLong() } ?: 0L
