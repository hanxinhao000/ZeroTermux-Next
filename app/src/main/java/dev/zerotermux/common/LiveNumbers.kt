package dev.zerotermux.common

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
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
