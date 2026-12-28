package dev.zerotermux.settings.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.zerotermux.R
import dev.zerotermux.common.ActionIconButton
import dev.zerotermux.common.AppIcon
import dev.zerotermux.common.CenteredList
import dev.zerotermux.common.ChoiceRow
import dev.zerotermux.common.FieldLabel
import dev.zerotermux.common.MotionScale
import dev.zerotermux.common.Reveal
import dev.zerotermux.common.RowGroup
import dev.zerotermux.common.SHORT_UI_TRANSITION_MS
import dev.zerotermux.common.SegmentOption
import dev.zerotermux.common.SegmentedChoice
import dev.zerotermux.common.SwitchRow
import dev.zerotermux.common.AppActionRow
import dev.zerotermux.common.actionRow
import dev.zerotermux.common.stringResource
import dev.zerotermux.plugins.PluginColorSchemeEntry
import dev.zerotermux.plugins.PluginTerminalColors
import dev.zerotermux.plugins.ui.resolve
import dev.zerotermux.settings.AppearanceSettings
import dev.zerotermux.settings.Destination
import dev.zerotermux.plugins.TERMINAL_FONT_SIZES
import dev.zerotermux.terminal.BuiltInSchemes
import dev.zerotermux.terminal.terminalColor

/**
 * Everything about how the app and the terminal look, in two groups. The terminal group shows a
 * sample line, then only the three choices most people make: the top bar, light or dark colors,
 * and the font size. Plugin schemes and the person's own colors sit under "Advanced options",
 * closed until opened, and open by themselves when one of them is the current choice so the
 * selection is never hidden.
 */
@Composable
internal fun AppearancePage(
    appearance: AppearanceSettings,
    dark: Boolean,
    onAppearance: (AppearanceSettings) -> Unit,
    colorSchemes: List<PluginColorSchemeEntry>,
    /** The selected scheme's key; null is the built-in dark scheme. */
    colorSelection: String?,
    onColorScheme: (String?) -> Unit,
    customColors: PluginTerminalColors?,
    /** Selects custom colors, starting them from the current scheme the first time. */
    onCustomColors: () -> Unit,
    onEditCustomColors: () -> Unit,
    barDark: Boolean,
    onBarDark: (Boolean) -> Unit,
    fontSize: Int,
    onFontSize: (Int) -> Unit,
    bellVibrate: Boolean,
    onBellVibrate: (Boolean) -> Unit,
    keyVibrate: Boolean,
    onKeyVibrate: (Boolean) -> Unit,
    /** Transition length relative to standard, one of [MotionScale.CHOICES]. */
    motionScale: Float,
    onMotionScale: (Float) -> Unit,
    startPage: Destination,
    onStartPage: () -> Unit,
    onHomeDisplay: () -> Unit,
    modifier: Modifier = Modifier,
) {
    // A plugin scheme whose plugin is gone shows as what the terminal actually uses: dark.
    val selection = colorSelection?.takeIf { key ->
        key == BuiltInSchemes.LIGHT_KEY ||
            key == BuiltInSchemes.CUSTOM_KEY ||
            BuiltInSchemes.extraByKey(key) != null ||
            colorSchemes.any { it.key == key }
    }
    val colors = BuiltInSchemes.resolve(selection, colorSchemes, customColors)
    // Always start collapsed so selecting an extra built-in or custom scheme never opens the
    // advanced section unexpectedly on entry.
    var advanced by rememberSaveable { mutableStateOf(false) }
    CenteredList(modifier) {
        item {
            RowGroup(stringResource(R.string.appearance_app)) {
                Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
                    FieldLabel(stringResource(R.string.appearance))
                    AppearanceModes(
                        appearance.mode,
                        containerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                    ) { onAppearance(appearance.copy(mode = it)) }
                    FieldLabel(
                        stringResource(R.string.theme_color),
                        modifier = Modifier.padding(top = 16.dp),
                    )
                    AppearanceColors(appearance.color, dark) { onAppearance(appearance.copy(color = it)) }
                }
                AppActionRow(
                    label = stringResource(R.string.start_page),
                    value = stringResource(startPage.label),
                    onClick = onStartPage,
                )
                AppActionRow(label = stringResource(R.string.home_display), onClick = onHomeDisplay)
            }
        }
        item {
            RowGroup(stringResource(R.string.terminal)) {
                TerminalSample(colors, fontSize)
                Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                    FieldLabel(stringResource(R.string.terminal_bar))
                    SegmentedChoice(
                        options = listOf(
                            SegmentOption(stringResource(R.string.terminal_bar_app), R.drawable.ic_theme_system),
                            SegmentOption(stringResource(R.string.dark_theme), R.drawable.ic_theme_dark),
                        ),
                        selected = if (barDark) 1 else 0,
                        onSelect = { onBarDark(it == 1) },
                        modifier = Modifier.padding(top = 8.dp),
                        containerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                    )
                    FieldLabel(
                        stringResource(R.string.terminal_color_scheme),
                        modifier = Modifier.padding(top = 16.dp),
                    )
                    SegmentedChoice(
                        options = listOf(
                            SegmentOption(stringResource(R.string.light_theme), R.drawable.ic_theme_light),
                            SegmentOption(stringResource(R.string.dark_theme), R.drawable.ic_theme_dark),
                        ),
                        // Neither is lit while a plugin scheme or custom colors are in use; Advanced options shows which.
                        selected = when (selection) {
                            BuiltInSchemes.LIGHT_KEY -> 0
                            null -> 1
                            else -> -1
                        },
                        onSelect = { onColorScheme(if (it == 0) BuiltInSchemes.LIGHT_KEY else null) },
                        modifier = Modifier.padding(top = 8.dp),
                        containerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                    )
                }
                val sizeLabel = stringResource(R.string.terminal_font_size)
                Row(
                    Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    FieldLabel(sizeLabel, modifier = Modifier.weight(1f))
                    Text(
                        stringResource(R.string.terminal_font_size_value, fontSize),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Slider(
                    value = fontSize.toFloat(),
                    onValueChange = { onFontSize(Math.round(it)) },
                    valueRange = TERMINAL_FONT_SIZES.first.toFloat()..TERMINAL_FONT_SIZES.last.toFloat(),
                    steps = TERMINAL_FONT_SIZES.last - TERMINAL_FONT_SIZES.first - 1,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp).semantics { contentDescription = sizeLabel },
                )
                SwitchRow(
                    label = stringResource(R.string.terminal_bell_vibrate),
                    checked = bellVibrate,
                    onChecked = onBellVibrate,
                    modifier = Modifier.padding(top = 8.dp),
                )
                SwitchRow(
                    label = stringResource(R.string.terminal_key_vibrate),
                    checked = keyVibrate,
                    onChecked = onKeyVibrate,
                )
                AdvancedToggle(advanced) {
                    advanced = !advanced
                }
                Reveal(visible = advanced) {
                    Column(Modifier.selectableGroup()) {
                        MotionScaleSlider(motionScale, onMotionScale)
                        FieldLabel(
                            stringResource(R.string.terminal_colors_heading),
                            modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 16.dp),
                        )
                        BuiltInSchemes.extraSchemes.forEach { entry ->
                            ChoiceRow(
                                label = entry.name,
                                selected = selection == entry.key,
                                onClick = { onColorScheme(entry.key) },
                                trailingContent = { SchemeSwatches(entry.colors) },
                            )
                        }
                        if (colorSchemes.isNotEmpty()) {
                            Text(
                                stringResource(R.string.plugin_color_schemes),
                                modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 8.dp),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            colorSchemes.forEach { entry ->
                                ChoiceRow(
                                    label = entry.name.resolve(),
                                    selected = selection == entry.key,
                                    onClick = { onColorScheme(entry.key) },
                                    trailingContent = { SchemeSwatches(entry.colors) },
                                )
                            }
                        }
                        ChoiceRow(
                            label = stringResource(R.string.custom_colors),
                            selected = selection == BuiltInSchemes.CUSTOM_KEY,
                            onClick = onCustomColors,
                            trailingContent = {
                                ActionIconButton(onClick = onEditCustomColors) {
                                    AppIcon(R.drawable.ic_edit, description = stringResource(R.string.edit_custom_colors))
                                }
                            },
                        )
                    }
                }
            }
        }
    }
}

/** The row that opens and closes the advanced terminal options; its arrow turns with the state. */
@Composable
private fun AdvancedToggle(expanded: Boolean, onToggle: () -> Unit) {
    val turn by animateFloatAsState(if (expanded) 180f else 0f, tween(SHORT_UI_TRANSITION_MS), label = "advanced arrow")
    val state = stringResource(if (expanded) R.string.expanded else R.string.collapsed)
    ListItem(
        headlineContent = { Text(stringResource(R.string.advanced_options)) },
        trailingContent = { AppIcon(R.drawable.ic_expand_more, modifier = Modifier.rotate(turn)) },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = Modifier.padding(top = 8.dp).actionRow(onClick = onToggle).semantics { stateDescription = state },
    )
}

/** Background, text and the first ANSI colors, so a scheme reads at a glance. */
@Composable
private fun SchemeSwatches(colors: PluginTerminalColors) {
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
        val outline = MaterialTheme.colorScheme.outlineVariant
        (listOf(colors.background, colors.foreground) + colors.ansi.take(4)).forEach { argb ->
            Box(Modifier.size(14.dp).border(1.dp, outline, CircleShape).background(terminalColor(argb), CircleShape))
        }
    }
}

/** A prompt and a few colored words drawn in the terminal's font, colors and size. */
@Composable
internal fun TerminalSample(colors: PluginTerminalColors, fontSize: Int) {
    val family = remember { FontFamily(Font(R.font.jetbrains_mono_nerd_font_mono_regular)) }
    val style = TextStyle(fontFamily = family, fontSize = fontSize.sp, lineHeight = (fontSize * 1.35f).sp)
    val foreground = terminalColor(colors.foreground)
    val ansi = colors.ansi.map(::terminalColor)
    Box(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)
            .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(12.dp))
            .background(terminalColor(colors.background), RoundedCornerShape(12.dp)).padding(12.dp),
    ) {
        // One text with colored spans, so a large size wraps like the terminal instead of squeezing words.
        Text(
            buildAnnotatedString {
                fun part(text: String, color: Color) = withStyle(SpanStyle(color = color)) { append(text) }
                part("user@zerotermux", ansi[2])
                part(":", foreground)
                part("~", ansi[4])
                part("$ ls\n", foreground)
                part("docs  ", ansi[12])
                part("build.sh  ", ansi[10])
                part("error.log  ", ansi[1])
                part("notes.txt", foreground)
            },
            style = style,
        )
    }
}

/**
 * Transition length on a five-step bar, like the font size: the middle is standard, left is
 * quicker, right is slower.
 */
@Composable
private fun MotionScaleSlider(factor: Float, onChange: (Float) -> Unit) {
    val label = stringResource(R.string.motion_scale)
    val index = MotionScale.CHOICES.indexOf(factor).coerceAtLeast(0)
    val value = if (factor == 1f) {
        stringResource(R.string.motion_scale_standard)
    } else {
        stringResource(R.string.motion_scale_value, factor.toString().removeSuffix(".0"))
    }
    Row(
        Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        FieldLabel(label, modifier = Modifier.weight(1f))
        Text(value, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    Slider(
        value = index.toFloat(),
        onValueChange = { onChange(MotionScale.CHOICES[Math.round(it)]) },
        valueRange = 0f..(MotionScale.CHOICES.size - 1).toFloat(),
        steps = MotionScale.CHOICES.size - 2,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp).semantics {
            contentDescription = label
            stateDescription = value
        },
    )
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        val labelStyle = MaterialTheme.typography.bodySmall
        val labelColor = MaterialTheme.colorScheme.onSurfaceVariant
        Text(stringResource(R.string.motion_scale_quicker), style = labelStyle, color = labelColor)
        Text(stringResource(R.string.motion_scale_slower), style = labelStyle, color = labelColor)
    }
}
