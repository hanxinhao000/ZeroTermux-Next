package dev.zerotermux.app

import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.produceState
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.zerotermux.plugins.PluginTerminalColors
import dev.zerotermux.terminal.TermuxColors
import dev.zerotermux.terminal.TermuxStyle
import dev.zerotermux.terminal.data.TermuxStyleReloads
import dev.zerotermux.terminal.data.readTermuxStyle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The style files of the Termux environment [environmentId], re-read from disk whenever a
 * `reload_style` broadcast arrives and whenever the environment changes; null for any other
 * kind of environment. Screens that follow `termux.properties`, `colors.properties` or
 * `font.ttf` take their input from here so one reload reaches all of them.
 */
@Composable
internal fun rememberTermuxStyle(environmentId: Long?, isTermux: Boolean): State<TermuxStyle?> {
    val filesDir = LocalContext.current.filesDir
    val revision = TermuxStyleReloads.revision.collectAsStateWithLifecycle().value
    return produceState<TermuxStyle?>(null, environmentId, isTermux, revision) {
        value = if (isTermux && environmentId != null) {
            withContext(Dispatchers.IO) { readTermuxStyle(filesDir, environmentId) }
        } else {
            null
        }
    }
}

/**
 * The scheme with what `colors.properties` sets laid over it: foreground, background, cursor and
 * the 16 ANSI colors. Colors the file leaves out keep the terminal settings' value, so a file
 * with one line changes one color. Colors 16 to 255 are carried by [TermuxColors.palette] for the
 * terminal view to draw.
 */
internal fun PluginTerminalColors.withTermuxColors(colors: TermuxColors?): PluginTerminalColors {
    if (colors == null) return this
    return PluginTerminalColors(
        foreground = colors.foreground ?: foreground,
        background = colors.background ?: background,
        cursor = colors.cursor ?: cursor,
        ansi = ansi.mapIndexed { index, color -> colors.palette[index] ?: color },
    )
}
