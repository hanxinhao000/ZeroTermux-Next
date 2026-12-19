package dev.zerotermux.common

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.RememberObserver
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos

/**
 * Draws [content] as guarded work for [pluginId]: the mark is set while the composition that
 * takes new [keys] runs, before [content] composes, and ends once the frame showing it has
 * been drawn — composition, layout and drawing are all where host code meets what the
 * plugin supplied. Recompositions under the same keys are not marked; pass as keys the
 * plugin-supplied values [content] draws.
 */
@Composable
internal fun CrashGuarded(
    pluginId: String,
    kind: GuardKind,
    vararg keys: Any?,
    content: @Composable () -> Unit,
) {
    val frame = remember(pluginId, kind, *keys) { GuardedFrame(pluginId, kind) }
    LaunchedEffect(frame) {
        // The effect starts after the composition was applied; the next frame begins only
        // after this one's layout and drawing finished.
        withFrameNanos { }
        frame.end()
    }
    content()
}

/**
 * Also ends when the composition forgets it, so a mark never outlives its keys. A
 * composition that threw abandons what it remembered on the way out, before the throw
 * reaches the thread's handler; that counts as failed work, so a crash keeps the mark.
 */
private class GuardedFrame(pluginId: String, kind: GuardKind) : RememberObserver {
    private val token = CrashGuard.begin(pluginId, kind)

    fun end() = token.end()

    override fun onRemembered() = Unit

    override fun onForgotten() = token.end()

    override fun onAbandoned() = token.failed()
}
