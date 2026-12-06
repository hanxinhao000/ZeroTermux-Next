package io.zerotermux.next.common

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.background
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.res.pluralStringResource
import kotlinx.coroutines.delay
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.zerotermux.next.R
import io.zerotermux.next.environment.data.Distribution
import io.zerotermux.next.environment.data.LinuxEnvironment
import io.zerotermux.next.environment.ui.label

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AppTopBar(
    title: String,
    brandMark: Boolean = false,
    navigationIcon: @Composable () -> Unit = {},
    actions: @Composable RowScope.() -> Unit = {},
) {
    val scale = LocalDensity.current.fontScale
    val height = if (scale >= 1.4f) (80 + (scale - 1.4f) * 80).dp else 64.dp
    TopAppBar(
        title = {
            // The branded title and plain titles share one transition, so every page change fades the title.
            AnimatedContent(
                targetState = title to brandMark,
                transitionSpec = {
                    fadeIn(tween(SHORT_UI_TRANSITION_MS)) togetherWith fadeOut(tween(SHORT_UI_TRANSITION_MS))
                },
                label = "top bar title",
            ) { (shown, branded) ->
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(shown, modifier = Modifier.weight(1f, fill = false), maxLines = 2, overflow = TextOverflow.Ellipsis)
                    if (branded) AppIcon(R.drawable.zt_prompt_mark)
                }
            }
        },
        expandedHeight = height,
        navigationIcon = navigationIcon,
        actions = actions,
        colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.surface),
    )
}

@Composable
internal fun SectionHeading(
    title: String,
    modifier: Modifier = Modifier,
    style: TextStyle = MaterialTheme.typography.titleLarge,
) {
    Text(title, modifier = modifier.semantics { heading() }, style = style)
}

@Composable
internal fun EnvironmentMetadata(environment: LinuxEnvironment, compact: Boolean, modifier: Modifier = Modifier) {
    // The runtime reads as a plain word first ("Virtual machine"), with its technical name beside it.
    val method = stringResource(environment.runtime.label)
    val distribution = stringResource(environment.distribution.label)
    val named = environment.customName != null && environment.customName != distribution
    val details = if (!compact && named) facts(distribution, method, environment.storage)
    else facts(method, environment.storage)
    Text(
        text = details,
        modifier = modifier,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
internal fun AppActionRow(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    value: String? = null,
    icon: Int? = null,
    destructive: Boolean = false,
    containerColor: Color = Color.Unspecified,
    supporting: String? = null,
    leading: (@Composable () -> Unit)? = null,
) {
    val colors = MaterialTheme.colorScheme
    val labelColor = if (destructive) colors.error else colors.onSurface
    BoxWithConstraints(modifier.fillMaxWidth()) {
        val stackValue = maxWidth < 320.dp || LocalDensity.current.fontScale >= 1.4f
        val valueContent: (@Composable () -> Unit)? = value?.let { status ->
            {
                Text(status, style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
            }
        }
        val leadingContent: (@Composable () -> Unit)? = leading ?: icon?.let { drawable ->
            { Icon(painterResource(drawable), contentDescription = null, tint = labelColor) }
        }
        ListItem(
            modifier = Modifier.actionRow(onClick = onClick),
            headlineContent = { Text(label, color = labelColor) },
            colors = ListItemDefaults.colors(containerColor = containerColor),
            leadingContent = leadingContent,
            supportingContent = when {
                supporting != null -> { { Text(supporting, color = colors.onSurfaceVariant) } }
                stackValue -> valueContent
                else -> null
            },
            trailingContent = if (stackValue) null else valueContent,
        )
    }
}

@Composable
internal fun LinuxEnvironment.displayName(): String =
    customName ?: stringResource(distribution.label)

@Composable
internal fun AddButton(onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    ActionTextButton(
        onClick = onClick,
        modifier = Modifier.heightIn(min = 48.dp),
        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
        containerColor = colors.primary.copy(alpha = 0.10f).compositeOver(colors.background),
    ) {
        AppIcon(R.drawable.ic_add, modifier = Modifier.size(20.dp))
        Text(
            text = stringResource(R.string.add),
            modifier = Modifier.padding(start = 4.dp),
        )
    }
}

@Composable
internal fun DistributionIcon(distribution: Distribution, size: Dp = 40.dp) {
    val mark = when (distribution) {
        Distribution.Debian -> R.drawable.logo_debian
        Distribution.Ubuntu -> R.drawable.logo_ubuntu
        Distribution.Alpine, Distribution.Termux -> null
    }
    val accent = distribution.accent()
    Surface(
        shape = CircleShape,
        color = if (mark == null) accent.copy(alpha = 0.16f) else Color.White,
        border = if (mark == null) null else BorderStroke(size / 20, accent.copy(alpha = 0.55f)),
    ) {
        Box(Modifier.size(size), contentAlignment = Alignment.Center) {
            if (mark != null) {
                Image(painterResource(mark), contentDescription = null, modifier = Modifier.size(size * 0.6f))
            } else {
                val icon = if (distribution == Distribution.Termux) R.drawable.ic_terminal
                else R.drawable.ic_layers
                Icon(painterResource(icon), contentDescription = null, tint = accent, modifier = Modifier.size(size * 0.55f))
            }
        }
    }
}

@Composable
internal fun AppIcon(icon: Int, modifier: Modifier = Modifier, description: String? = null) {
    Icon(painterResource(icon), contentDescription = description, modifier = modifier)
}


@Composable
internal fun SelectionCircle(selected: Boolean) {
    val colors = MaterialTheme.colorScheme
    Box(
        Modifier.size(20.dp)
            .background(if (selected) colors.primary else Color.Transparent, CircleShape)
            .border(1.5.dp, if (selected) colors.primary else colors.outline, CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        if (selected) {
            Icon(
                painterResource(R.drawable.ic_check),
                contentDescription = null,
                tint = colors.onPrimary,
                modifier = Modifier.size(14.dp),
            )
        }
    }
}


/** Each environment keeps its distribution's own color so people can tell environments apart at a glance. */
@Composable
internal fun Distribution.accent(): Color = when (this) {
    Distribution.Debian -> Color(0xFFC70036)
    Distribution.Ubuntu -> Color(0xFFE95420)
    Distribution.Alpine -> Color(0xFF0D7FB0)
    Distribution.Termux -> MaterialTheme.colorScheme.primary
}

/** Current time, refreshed every 30 seconds so relative times stay accurate on screen. */
@Composable
internal fun rememberNow(): Long {
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(30_000)
            now = System.currentTimeMillis()
        }
    }
    return now
}

@Composable
/**
 * Joins short facts with " · ". Each fact keeps its words together, so a line breaks only between
 * facts, never inside one ("Up 42 min" stays whole).
 */
internal fun facts(vararg parts: String?): String =
    parts.filter { !it.isNullOrEmpty() }
        .flatMap { it!!.split(FACT_SEPARATOR) }
        .joinToString(FACT_SEPARATOR) { fact -> keepTogether(fact) }

/**
 * Chinese text may break between any two characters, so a no-break space alone is not enough:
 * a word joiner goes between every character of the fact, and spaces become no-break spaces.
 */
internal fun keepTogether(fact: String): String = buildString {
    fact.forEachIndexed { index, char ->
        if (index > 0) append(WORD_JOINER)
        append(if (char == ' ') NO_BREAK_SPACE else char)
    }
}

private const val FACT_SEPARATOR = " · "
private const val NO_BREAK_SPACE = '\u00A0'
private const val WORD_JOINER = '\u2060'

@Composable
internal fun relativeTime(time: Long, now: Long): String {
    val elapsed = (now - time).coerceAtLeast(0)
    return when {
        elapsed < MINUTE -> stringResource(R.string.just_now)
        elapsed < HOUR -> (elapsed / MINUTE).toInt().let { pluralStringResource(R.plurals.minutes_ago, it, it) }
        elapsed < DAY -> (elapsed / HOUR).toInt().let { pluralStringResource(R.plurals.hours_ago, it, it) }
        else -> (elapsed / DAY).toInt().let { pluralStringResource(R.plurals.days_ago, it, it) }
    }
}

@Composable
internal fun durationText(millis: Long): String {
    val minutes = (millis / MINUTE).toInt().coerceAtLeast(1)
    return if (minutes < 60) {
        pluralStringResource(R.plurals.duration_minutes, minutes, minutes)
    } else {
        val hours = minutes / 60
        pluralStringResource(R.plurals.duration_hours, hours, hours)
    }
}

internal class SegmentOption(val label: String, val icon: Int? = null, val compactLabel: String? = null)

/**
 * The one segmented control of the app (appearance mode, SSH authentication): every option stays
 * visible and one tap picks it. Labels move under their icons when the row gets too narrow.
 */
@Composable
internal fun SegmentedChoice(
    options: List<SegmentOption>,
    selected: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
    containerColor: Color = MaterialTheme.colorScheme.surfaceContainerLow,
) {
    val colors = MaterialTheme.colorScheme
    val style = MaterialTheme.typography.labelLarge
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    Surface(modifier = modifier.fillMaxWidth(), shape = CircleShape, color = containerColor) {
        BoxWithConstraints {
            val iconSpace = if (options.any { it.icon != null }) 38.dp else 12.dp
            val available = with(density) { ((maxWidth - 16.dp) / options.size - iconSpace).roundToPx() }
            val stacked = options.any {
                measurer.measure(it.label, style.copy(fontWeight = FontWeight.SemiBold), softWrap = false).size.width > available
            }
            // Each segment gets room in proportion to its label, so a long word is never cut while short ones idle.
            val widths = options.map { option ->
                val shown = if (stacked) option.compactLabel ?: option.label else option.label
                measurer.measure(shown, style.copy(fontWeight = FontWeight.SemiBold), softWrap = false).size.width
                    .coerceAtLeast(1)
            }
            Row(Modifier.padding(4.dp).selectableGroup(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                options.forEachIndexed { index, option ->
                    val active = selected == index
                    val visibleLabel = if (stacked) option.compactLabel ?: option.label else option.label
                    val tint by animateColorAsState(
                        if (active) colors.onSurface else colors.onSurfaceVariant,
                        tween(SHORT_UI_TRANSITION_MS), label = "segment content",
                    )
                    val fill by animateColorAsState(
                        if (active) colors.primary.copy(alpha = 0.18f).compositeOver(containerColor)
                        else containerColor.copy(alpha = 0f),
                        tween(SHORT_UI_TRANSITION_MS), label = "segment fill",
                    )
                    val weight = if (options.any { it.icon != null }) 1f else widths[index].toFloat()
                    Surface(modifier = Modifier.weight(weight), shape = CircleShape, color = fill) {
                        Box(
                            Modifier.heightIn(min = 48.dp)
                                .actionSelection(selected = active, role = Role.RadioButton, onClick = { onSelect(index) })
                                .padding(horizontal = 6.dp, vertical = 8.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            val icon: @Composable () -> Unit = {
                                option.icon?.let {
                                    Icon(painterResource(it), contentDescription = null, tint = tint, modifier = Modifier.size(20.dp))
                                }
                            }
                            val label: @Composable () -> Unit = {
                                Text(
                                    visibleLabel, color = tint, style = style, maxLines = 1, softWrap = false,
                                    fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
                                    textAlign = TextAlign.Center,
                                    modifier = if (visibleLabel == option.label) Modifier
                                    else Modifier.clearAndSetSemantics { contentDescription = option.label },
                                )
                            }
                            if (stacked && option.icon != null) {
                                Column(horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.spacedBy(4.dp)) { icon(); label() }
                            } else {
                                Row(verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)) { icon(); label() }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun ChoiceRow(
    label: Int,
    selected: Boolean,
    onClick: () -> Unit,
    trailingContent: (@Composable () -> Unit)? = null,
) {
    ListItem(
        headlineContent = { Text(stringResource(label)) },
        leadingContent = { RadioButton(selected = selected, onClick = null) },
        trailingContent = trailingContent,
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = Modifier.actionSelection(selected = selected, role = Role.RadioButton, onClick = onClick),
    )
}

@Composable
internal fun CenteredList(
    modifier: Modifier,
    content: androidx.compose.foundation.lazy.LazyListScope.() -> Unit,
) {
    Box(modifier, contentAlignment = Alignment.TopCenter) {
        LazyColumn(
            modifier = Modifier.widthIn(max = 720.dp).fillMaxWidth(),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            content = content,
        )
    }
}
