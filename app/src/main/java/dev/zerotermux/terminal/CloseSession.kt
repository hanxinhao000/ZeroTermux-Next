package dev.zerotermux.terminal

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import dev.zerotermux.R
import dev.zerotermux.common.ActionIconButton
import dev.zerotermux.common.AppIcon
import dev.zerotermux.common.stringResource

/** A session the person asked to close while something still runs in it. */
private data class PendingClose(val number: Int, val running: String?, val aiActive: Boolean, val close: () -> Unit)

/**
 * Closing a session from a list (the sessions tab, an environment's details): asks first, with
 * the terminal page's own dialog, when a program still runs in the session or the AI operates
 * it; otherwise [close] runs at once. Returns the request function; the dialog is part of the
 * caller's composition.
 */
@Composable
internal fun rememberSessionCloser(
    /** Whether the AI is operating the session with this terminal key. */
    aiActive: (String) -> Boolean,
): (number: Int, key: String, running: String?, close: () -> Unit) -> Unit {
    var pending by remember { mutableStateOf<PendingClose?>(null) }
    pending?.let { request ->
        CloseSessionDialog(
            number = request.number,
            running = request.running,
            aiActive = request.aiActive,
            onDismiss = { pending = null },
            onConfirm = {
                pending = null
                request.close()
            },
        )
    }
    return { number, key, running, close ->
        val ai = aiActive(key)
        if (ai || running != null) pending = PendingClose(number, running, ai, close) else close()
    }
}

/** The close button at the end of a session row. */
@Composable
internal fun CloseSessionButton(onClick: () -> Unit) {
    ActionIconButton(onClick = onClick) {
        AppIcon(R.drawable.ic_close, description = stringResource(R.string.close_session))
    }
}
