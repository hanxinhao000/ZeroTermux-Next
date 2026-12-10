package dev.zerotermux.settings.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import dev.zerotermux.R
import dev.zerotermux.common.CenteredList
import dev.zerotermux.common.SectionHeading
import dev.zerotermux.common.actionRow
import dev.zerotermux.common.stringResource
import dev.zerotermux.plugins.PluginTerminalColors
import dev.zerotermux.terminal.terminalColor

/** Names of the eight ANSI colors; the bright set repeats them under its own heading. */
private val AnsiNames = listOf(
    R.string.ansi_black, R.string.ansi_red, R.string.ansi_green, R.string.ansi_yellow,
    R.string.ansi_blue, R.string.ansi_magenta, R.string.ansi_cyan, R.string.ansi_white,
)

/** Which color of the scheme a row edits: -2 the background, -1 the text, 0..15 an ANSI color. */
private const val BACKGROUND = -2
private const val TEXT = -1

/**
 * The person's own terminal colors: the sample on top, then background, text and the 16 ANSI
 * colors, each opening the color picker. Every change is kept at once, as on the other settings
 * pages. The cursor has no row: the terminal draws it in the text color.
 */
@Composable
internal fun TerminalColorsPage(
    colors: PluginTerminalColors,
    fontSize: Int,
    onChange: (PluginTerminalColors) -> Unit,
    modifier: Modifier = Modifier,
) {
    var editing by rememberSaveable { mutableStateOf<Int?>(null) }
    fun colorOf(slot: Int) = when (slot) {
        BACKGROUND -> colors.background
        TEXT -> colors.foreground
        else -> colors.ansi[slot]
    }
    @Composable
    fun nameOf(slot: Int) = when (slot) {
        BACKGROUND -> stringResource(R.string.terminal_color_background)
        TEXT -> stringResource(R.string.terminal_color_text)
        else -> stringResource(AnsiNames[slot % 8])
    }
    CenteredList(modifier) {
        item { TerminalSample(colors, fontSize) }
        item { ColorRow(nameOf(BACKGROUND), colors.background) { editing = BACKGROUND } }
        item { ColorRow(nameOf(TEXT), colors.foreground) { editing = TEXT } }
        item { Heading(stringResource(R.string.terminal_colors_normal)) }
        itemsIndexed(colors.ansi.take(8)) { index, argb -> ColorRow(nameOf(index), argb) { editing = index } }
        item { Heading(stringResource(R.string.terminal_colors_bright)) }
        itemsIndexed(colors.ansi.drop(8)) { index, argb -> ColorRow(nameOf(index + 8), argb) { editing = index + 8 } }
    }
    editing?.let { slot ->
        ColorPickerDialog(
            title = nameOf(slot),
            initial = colorOf(slot),
            onDismiss = { editing = null },
            onPick = { argb ->
                editing = null
                onChange(
                    when (slot) {
                        BACKGROUND -> colors.copy(background = argb)
                        TEXT -> colors.copy(foreground = argb)
                        else -> colors.copy(ansi = colors.ansi.toMutableList().also { it[slot] = argb })
                    },
                )
            },
        )
    }
}

@Composable
private fun Heading(title: String) {
    SectionHeading(
        title,
        modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 16.dp),
        style = MaterialTheme.typography.titleSmall,
    )
}

@Composable
private fun ColorRow(name: String, argb: Int, onClick: () -> Unit) {
    ListItem(
        headlineContent = { Text(name) },
        supportingContent = { Text(hexOf(argb)) },
        leadingContent = {
            Box(
                Modifier.size(32.dp)
                    .border(1.dp, MaterialTheme.colorScheme.outline, CircleShape)
                    .background(terminalColor(argb), CircleShape),
            )
        },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = Modifier.actionRow(onClick = onClick),
    )
}

/** "#RRGGBB", the form the picker's hex field takes. */
internal fun hexOf(argb: Int): String = "#%06X".format(argb and 0xFFFFFF)
