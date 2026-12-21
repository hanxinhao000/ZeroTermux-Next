package dev.zerotermux.common

import android.content.res.Configuration
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedContentScope
import androidx.compose.animation.AnimatedVisibilityScope
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Checkbox
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import kotlinx.coroutines.delay
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.alpha
import androidx.compose.animation.scaleIn
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.changedToUpIgnoreConsumed
import androidx.compose.ui.input.pointer.changedToDownIgnoreConsumed
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onSizeChanged
import dev.zerotermux.R

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AppTopBar(
    title: String,
    brandMark: Boolean = false,
    navigationIcon: @Composable () -> Unit = {},
    actions: @Composable RowScope.() -> Unit = {},
) {
    val landscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
    val scale = LocalDensity.current.fontScale
    val height = if (!landscape && scale >= 1.4f) (80 + (scale - 1.4f) * 80).dp else 64.dp
    TopAppBar(
        title = {
            // The branded title and plain titles share one transition, so every page change fades the title.
            AnimatedContent(
                targetState = title to brandMark,
                transitionSpec = { inPlaceFade() },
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
internal fun AppActionRow(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    value: String? = null,
    icon: Int? = null,
    destructive: Boolean = false,
    /**
     * Transparent by default, so the row takes the color of whatever holds it: a page, a card
     * or a dialog. Material's own default is the page surface, which showed as a pale strip
     * inside cards and dialogs.
     */
    containerColor: Color = Color.Transparent,
    supporting: String? = null,
    /** Replaces [supporting] when the detail needs more than one styled line. */
    supportingContent: (@Composable () -> Unit)? = null,
    /** [value]'s color when the dimmed default does not fit it, such as an available update. */
    valueColor: Color? = null,
    leading: (@Composable () -> Unit)? = null,
    /** Extra content at the row's end, after [value] — a disclosure icon, say. */
    trailing: (@Composable () -> Unit)? = null,
    /** A short qualifier set beside the label, such as "Community". */
    tag: String? = null,
    onClickLabel: String? = null,
    /** Replaces the animated [label] + [tag] headline when custom inline content is needed. */
    headlineContent: (@Composable () -> Unit)? = null,
) {
    val colors = MaterialTheme.colorScheme
    val labelColor = if (destructive) colors.error else colors.onSurface
    val leadingContent: (@Composable () -> Unit)? = leading ?: icon?.let { drawable ->
        { Icon(painterResource(drawable), contentDescription = null, tint = labelColor, modifier = Modifier.size(LEADING_ICON_SIZE)) }
    }
    var leadingWidthPx by remember { mutableIntStateOf(0) }
    BoxWithConstraints(modifier.fillMaxWidth()) {
        val density = LocalDensity.current
        val measurer = rememberTextMeasurer()
        val headlineStyle = MaterialTheme.typography.bodyLarge
        val valueStyle = MaterialTheme.typography.bodyMedium
        val leadingReserve = if (leadingContent != null) {
            with(density) { if (leadingWidthPx > 0) leadingWidthPx.toDp() + 16.dp else 40.dp }
        } else {
            0.dp
        }
        val tagReserve = if (tag != null) {
            with(density) {
                measurer.measure(tag, style = MaterialTheme.typography.labelSmall, maxLines = 1, softWrap = false).size.width.toDp()
            } + 24.dp
        } else {
            0.dp
        }
        // Stack the status value beneath the label whenever both cannot sit cleanly on one line,
        // so long multi-part values never squeeze the label into narrow wrapped lines.
        val valueOverflowsRow = value != null && with(density) {
            val labelWidth = measurer.measure(label, style = headlineStyle, maxLines = 1, softWrap = false).size.width.toDp()
            val valueWidth = measurer.measure(value, style = valueStyle, maxLines = 1, softWrap = false).size.width.toDp()
            val available = maxWidth - ListItemInset * 2 - leadingReserve - tagReserve - 24.dp
            labelWidth + valueWidth > available
        }
        val stackValue = maxWidth < 320.dp || density.fontScale >= 1.4f || valueOverflowsRow
        val valueContent: (@Composable () -> Unit)? = value?.let { status ->
            {
                // A value that changes in place (Not set to Saved, a new choice) cross-fades.
                AnimatedContent(
                    targetState = status,
                    transitionSpec = { inPlaceFade() },
                    label = "row value",
                ) { shown ->
                    Text(
                        shown,
                        style = MaterialTheme.typography.bodyMedium,
                        color = valueColor ?: colors.onSurfaceVariant,
                    )
                }
            }
        }
        val detailContent: (@Composable () -> Unit)? = when {
            supportingContent != null -> supportingContent
            supporting != null -> { { Text(supporting, color = colors.onSurfaceVariant) } }
            else -> null
        }
        // A stacked value keeps its place above the detail lines rather than disappearing.
        val supportingSlot: (@Composable () -> Unit)? = when {
            stackValue && valueContent != null -> {
                {
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        valueContent()
                        detailContent?.invoke()
                    }
                }
            }
            else -> detailContent
        }
        // A stacked value keeps its place above the detail lines; the trailing slot stays put.
        val trailingContent: (@Composable () -> Unit)? = if (stackValue) {
            trailing
        } else {
            val slots = listOfNotNull(valueContent, trailing)
            when (slots.size) {
                0 -> null
                1 -> slots[0]
                else -> {
                    {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            slots.forEach { it() }
                        }
                    }
                }
            }
        }
        ListItem(
            modifier = Modifier.actionRow(onClickLabel = onClickLabel, onClick = onClick),
            // A label that changes in place (Export to Exporting, Generate to Regenerate) cross-fades.
            headlineContent = headlineContent ?: {
                AnimatedContent(
                    targetState = label to tag,
                    transitionSpec = { inPlaceFade() },
                    label = "row label",
                ) { (shownLabel, shownTag) -> TaggedText(shownLabel, shownTag, color = labelColor) }
            },
            colors = ListItemDefaults.colors(containerColor = containerColor),
            leadingContent = leadingContent?.let { content ->
                { Box(Modifier.onSizeChanged { leadingWidthPx = it.width }) { content() } }
            },
            supportingContent = supportingSlot,
            trailingContent = trailingContent,
        )
    }
}

/**
 * 只读信息行：与 [AppActionRow] 保持相同的对齐与换行堆叠规则，但不带点击反馈与交互语义。
 */
@Composable
internal fun AppInfoRow(
    label: String,
    modifier: Modifier = Modifier,
    value: String? = null,
    supporting: String? = null,
    containerColor: Color = Color.Transparent,
    leading: (@Composable () -> Unit)? = null,
    trailing: (@Composable () -> Unit)? = null,
) {
    val colors = MaterialTheme.colorScheme
    var leadingWidthPx by remember { mutableIntStateOf(0) }
    BoxWithConstraints(modifier.fillMaxWidth()) {
        val density = LocalDensity.current
        val measurer = rememberTextMeasurer()
        val headlineStyle = MaterialTheme.typography.bodyLarge
        val valueStyle = MaterialTheme.typography.bodyMedium
        val leadingReserve = if (leading != null) {
            with(density) { if (leadingWidthPx > 0) leadingWidthPx.toDp() + 16.dp else 40.dp }
        } else {
            0.dp
        }
        val valueOverflowsRow = value != null && with(density) {
            val labelWidth = measurer.measure(label, style = headlineStyle, maxLines = 1, softWrap = false).size.width.toDp()
            val valueWidth = measurer.measure(value, style = valueStyle, maxLines = 1, softWrap = false).size.width.toDp()
            val available = maxWidth - ListItemInset * 2 - leadingReserve - 24.dp
            labelWidth + valueWidth > available
        }
        val stackValue = maxWidth < 320.dp || density.fontScale >= 1.4f || valueOverflowsRow
        val valueContent: (@Composable () -> Unit)? = value?.let { status ->
            {
                Text(
                    status,
                    style = valueStyle,
                    color = colors.onSurfaceVariant,
                )
            }
        }
        val detailContent: (@Composable () -> Unit)? = supporting?.let {
            { Text(it, color = colors.onSurfaceVariant) }
        }
        val supportingSlot: (@Composable () -> Unit)? = when {
            stackValue && valueContent != null -> {
                {
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        valueContent()
                        detailContent?.invoke()
                    }
                }
            }
            else -> detailContent
        }
        val trailingContent: (@Composable () -> Unit)? = if (stackValue) {
            trailing
        } else {
            val slots = listOfNotNull(valueContent, trailing)
            when (slots.size) {
                0 -> null
                1 -> slots[0]
                else -> {
                    {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            slots.forEach { it() }
                        }
                    }
                }
            }
        }
        ListItem(
            headlineContent = { Text(label, color = colors.onSurface) },
            colors = ListItemDefaults.colors(containerColor = containerColor),
            leadingContent = leading?.let { content ->
                { Box(Modifier.onSizeChanged { leadingWidthPx = it.width }) { content() } }
            },
            supportingContent = supportingSlot,
            trailingContent = trailingContent,
        )
    }
}

/**
 * 紧凑型垂直标签-值展示，用于并排排列的指标槽位（如运行情况卡片中的时长、内存与 CPU）。
 */
@Composable
internal fun LabeledValue(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
    valueStyle: TextStyle = MaterialTheme.typography.bodyMedium,
) {
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(text = value, style = valueStyle, color = MaterialTheme.colorScheme.onSurface)
    }
}

/**
 * The buttons that finish a form or a step on a page: one row at the form's end, the main action
 * last, as in a dialog. design.md puts a form's main button on the right.
 */
@Composable
internal fun FormActions(modifier: Modifier = Modifier, content: @Composable RowScope.() -> Unit) {
    Row(
        modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
        verticalAlignment = Alignment.CenterVertically,
        content = content,
    )
}

@Composable
internal fun AddButton(onClick: () -> Unit) {
    // No fill, so it sits in the top bar the same way as the icon buttons beside it.
    ActionTextButton(
        onClick = onClick,
        modifier = Modifier.heightIn(min = 48.dp),
        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
    ) {
        AppIcon(R.drawable.ic_add, modifier = Modifier.size(INLINE_ICON_SIZE))
        Text(
            text = stringResource(R.string.add),
            modifier = Modifier.padding(start = 4.dp),
        )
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
        Modifier.size(CHECK_BADGE_SIZE)
            .background(if (selected) colors.primary else Color.Transparent, CircleShape)
            .border(1.5.dp, if (selected) colors.primary else colors.outline, CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        if (selected) {
            Icon(
                painterResource(R.drawable.ic_check),
                contentDescription = null,
                tint = colors.onPrimary,
                modifier = Modifier.size(CHECK_BADGE_ICON_SIZE),
            )
        }
    }
}


/** The selection circle, fading and growing in where a row's action was. */
@Composable
internal fun SelectionMark(visible: Boolean, checked: Boolean) {
    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(tween(SHORT_UI_TRANSITION_MS)) + scaleIn(tween(SHORT_UI_TRANSITION_MS), 0.8f),
        exit = fadeOut(tween(SHORT_UI_TRANSITION_MS)),
    ) {
        SelectionCircle(checked)
    }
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
internal fun facts(vararg parts: String?): String {
    val bound = parts.filter { !it.isNullOrEmpty() }
        .flatMap { it!!.split(FACT_SEPARATOR) }
        .map(::keepTogether)
    // A full-width closing bracket already carries its own space on the right, so a fact
    // such as "PRoot 环境（User）" is followed by the dot without one more: "）· 417 MB".
    return buildString {
        bound.forEachIndexed { index, fact ->
            if (index > 0) append(if (bound[index - 1].endsWith('）')) AFTER_FULL_WIDTH_SEPARATOR else FACT_SEPARATOR)
            append(fact)
        }
    }
}

private const val AFTER_FULL_WIDTH_SEPARATOR = "· "

/**
 * Keeps one fact on one line when it fits. Chinese and Japanese may break between any two
 * characters, so a word joiner goes between every character and spaces become no-break spaces.
 * Languages that separate words with spaces never break inside a word; there a short fact such as
 * "12.4 GB" is bound with no-break spaces, while a longer one keeps its spaces so it can wrap
 * between words instead of being forced apart mid-word when it is wider than the line.
 * A list inside one fact ("Debian 13, Ubuntu 26.04") may still wrap right after each list
 * separator, so its names stay whole while the list can span lines.
 *
 * Parts that arrive already bound, such as a plural resource's "1 min", are bound again
 * with the rest: treating any bound part as a finished fact once left "Up" free to break from
 * "1 min" and skipped Chinese joining entirely.
 */
internal fun keepTogether(fact: String): String {
    val plain = fact.replace(WORD_JOINER.toString(), "")
    // A space right after a list separator is where the list may wrap.
    val breakable = { index: Int -> index > 0 && plain[index - 1] in LIST_SEPARATORS }
    if (plain.any(::breaksBetweenCharacters)) {
        val breakBefore = { index: Int ->
            breakable(index) || (plain[index - 1] == ' ' && breakable(index - 1))
        }
        return buildString {
            plain.forEachIndexed { index, char ->
                if (index > 0 && !breakBefore(index)) append(WORD_JOINER)
                append(if (char == ' ' && !breakable(index)) NO_BREAK_SPACE else char)
            }
        }
    }
    // Count every gap between words, bound or not, so "Last used 3 days ago" stays long enough to wrap.
    val gaps = plain.indices.count { (plain[it] == ' ' || plain[it] == NO_BREAK_SPACE) && !breakable(it) }
    if (gaps > SHORT_FACT_SPACES) return plain
    return plain.mapIndexed { index, char -> if (char == ' ' && !breakable(index)) NO_BREAK_SPACE else char }
        .joinToString("")
}

/** After these a list inside a fact may wrap: the comma of ", " and the Chinese and Japanese "、". */
private val LIST_SEPARATORS = setOf(',', '，', '、', ';', '；')

private fun breaksBetweenCharacters(char: Char): Boolean =
    when (Character.UnicodeScript.of(char.code)) {
        Character.UnicodeScript.HAN, Character.UnicodeScript.HIRAGANA, Character.UnicodeScript.KATAKANA -> true
        else -> false
    }

/** Up to three words, such as a number with its unit or "3 days ago", stay together. */
private const val SHORT_FACT_SPACES = 2

/** The side padding Material's list item puts around its content. */
private val ListItemInset = 16.dp

/**
 * For rows inside a container that already has its own side padding, such as a dialog's text
 * area or a form: the rows reach past that padding by the list item's own inset, so their icons
 * and labels line up with the title and fields while their press area still spans the row.
 * Every dialog that lists rows puts them in one column with this modifier.
 */
internal fun Modifier.rowBleed(): Modifier = layout { measurable, constraints ->
    val bleed = ListItemInset.roundToPx()
    val wide = constraints.copy(
        minWidth = constraints.minWidth + bleed * 2,
        maxWidth = constraints.maxWidth + bleed * 2,
    )
    val placeable = measurable.measure(wide)
    layout(placeable.width - bleed * 2, placeable.height) { placeable.place(-bleed, 0) }
}

/** Between facts on one line; also used where one fact is drawn apart, such as a rolling number. */
internal const val FACT_SEPARATOR = " · "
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
                                .actionSelection(
                                    selected = active,
                                    role = Role.RadioButton,
                                    shape = CircleShape,
                                    inset = PaddingValues(0.dp),
                                    onClick = { onSelect(index) },
                                )
                                .padding(horizontal = 6.dp, vertical = 8.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            val icon: @Composable () -> Unit = {
                                option.icon?.let {
                                    Icon(painterResource(it), contentDescription = null, tint = tint, modifier = Modifier.size(INLINE_ICON_SIZE))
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
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    /** What this option means, for choices whose names alone don't tell them apart. */
    supporting: String? = null,
    /** A short qualifier set beside the name, such as "Experimental". */
    tag: String? = null,
    /** An option that can't be picked here stays in the list, dimmed, with its reason in [supporting]. */
    enabled: Boolean = true,
    trailingContent: (@Composable () -> Unit)? = null,
) {
    val colors = MaterialTheme.colorScheme
    ListItem(
        headlineContent = {
            TaggedText(label, tag, tagAlpha = if (enabled) 1f else DISABLED_CONTENT_ALPHA)
        },
        supportingContent = supporting?.let { { InPlaceText(it) } },
        leadingContent = { RadioButton(selected = selected, onClick = null, enabled = enabled) },
        trailingContent = trailingContent,
        colors = if (enabled) {
            ListItemDefaults.colors(containerColor = Color.Transparent)
        } else {
            ListItemDefaults.colors(
                containerColor = Color.Transparent,
                headlineColor = colors.onSurface.copy(alpha = DISABLED_CONTENT_ALPHA),
                supportingColor = colors.onSurfaceVariant.copy(alpha = DISABLED_CONTENT_ALPHA),
            )
        },
        modifier = Modifier.actionSelection(selected = selected, role = Role.RadioButton, enabled = enabled, onClick = onClick),
    )
}

/** A list row that toggles a switch; the whole row is the click target, the switch only shows state. */
@Composable
internal fun SwitchRow(
    label: String,
    checked: Boolean,
    modifier: Modifier = Modifier,
    supporting: String? = null,
    enabled: Boolean = true,
    leading: (@Composable () -> Unit)? = null,
    onChecked: (Boolean) -> Unit,
) {
    ListItem(
        headlineContent = { Text(label) },
        supportingContent = supporting?.let { { InPlaceText(it) } },
        leadingContent = leading,
        trailingContent = { Switch(checked = checked, onCheckedChange = null, enabled = enabled) },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = modifier.actionSwitch(checked = checked, enabled = enabled, onValueChange = onChecked),
    )
}

/** A list row that toggles a checkbox; the whole row is the click target and the box stays on the left. */
@Composable
internal fun CheckRow(
    label: String,
    checked: Boolean,
    modifier: Modifier = Modifier,
    supporting: String? = null,
    enabled: Boolean = true,
    trailing: (@Composable () -> Unit)? = null,
    onChecked: (Boolean) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    ListItem(
        headlineContent = { Text(label) },
        supportingContent = supporting?.let { { InPlaceText(it) } },
        leadingContent = { Checkbox(checked = checked, onCheckedChange = null, enabled = enabled) },
        trailingContent = trailing,
        colors = if (enabled) {
            ListItemDefaults.colors(containerColor = Color.Transparent)
        } else {
            ListItemDefaults.colors(
                containerColor = Color.Transparent,
                headlineColor = colors.onSurface.copy(alpha = DISABLED_CONTENT_ALPHA),
                supportingColor = colors.onSurfaceVariant.copy(alpha = DISABLED_CONTENT_ALPHA),
            )
        },
        modifier = modifier
            .heightIn(min = 48.dp)
            .actionCheckbox(checked = checked, enabled = enabled) { onChecked(!checked) },
    )
}

/** The cross-fade for content replaced in place: a label, a value, a state word. */
internal fun inPlaceFade() =
    fadeIn(tween(SHORT_UI_TRANSITION_MS)) togetherWith fadeOut(tween(SHORT_UI_TRANSITION_MS))

/**
 * Cross-fades between mutually exclusive states (loading, progress, result, empty vs. list)
 * using the shared short UI transition duration.
 */
@Composable
internal fun <T> StateSwap(
    targetState: T,
    modifier: Modifier = Modifier,
    contentAlignment: Alignment = Alignment.TopStart,
    label: String = "state swap",
    contentKey: (targetState: T) -> Any? = { it },
    content: @Composable AnimatedContentScope.(targetState: T) -> Unit,
) {
    AnimatedContent(
        targetState = targetState,
        modifier = modifier,
        transitionSpec = { inPlaceFade() },
        contentAlignment = contentAlignment,
        label = label,
        contentKey = contentKey,
        content = content,
    )
}

/**
 * Expands and fades in conditional content (errors, hints, disclosed sections) using the shared
 * short UI transition duration.
 */
@Composable
internal fun Reveal(
    visible: Boolean,
    modifier: Modifier = Modifier,
    label: String = "reveal",
    content: @Composable AnimatedVisibilityScope.() -> Unit,
) {
    AnimatedVisibility(
        visible = visible,
        modifier = modifier,
        enter = fadeIn(tween(SHORT_UI_TRANSITION_MS)) + expandVertically(tween(SHORT_UI_TRANSITION_MS)),
        exit = fadeOut(tween(SHORT_UI_TRANSITION_MS)) + shrinkVertically(tween(SHORT_UI_TRANSITION_MS)),
        label = label,
        content = content,
    )
}

/**
 * Supporting text slot for [OutlinedTextField] that always reserves its line so validation
 * errors fade in without shifting fields below. A reserved line changes the gap under its field,
 * so every field of a form passes one, null where the field never has anything to say.
 */
@Composable
internal fun FieldSupportingText(text: String?) {
    StateSwap(targetState = text, label = "field supporting") { shown ->
        // The blank only holds the line; a reader would announce it as "Space".
        if (shown == null) Text(" ", Modifier.clearAndSetSemantics {}) else Text(shown)
    }
}

/**
 * Gives a field the reason it is in error as its error semantics. Material only knows the
 * generic "Invalid input", so a reader would stop at that and never reach the supporting text
 * below the field. Put it first in the field's modifier chain so it wins over Material's own.
 */
internal fun Modifier.fieldError(message: String?): Modifier =
    if (message == null) this else semantics { error(message) }

/**
 * A row's supporting line that may change while shown, such as a root check going from
 * "Checking" to its result: the new text fades in over the old one.
 */
@Composable
private fun InPlaceText(text: String) {
    AnimatedContent(targetState = text, transitionSpec = { inPlaceFade() }, label = "row supporting") { shown ->
        Text(shown)
    }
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

/** The heading above a group of rows or a card, inset to line up with the rows' text. */
@Composable
internal fun HomeGroupHeading(title: String) {
    SectionHeading(
        title,
        modifier = Modifier.padding(start = 16.dp, top = 20.dp, bottom = 8.dp),
        style = MaterialTheme.typography.titleSmall.copy(color = MaterialTheme.colorScheme.onSurfaceVariant),
    )
}

/**
 * A group of rows inside a 20 dp `surfaceContainerLow` card, with an optional [HomeGroupHeading]
 * above it. Matches the home page's group cards.
 */
@Composable
internal fun RowGroup(
    title: String?,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(modifier) {
        if (title != null) HomeGroupHeading(title)
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(20.dp),
            color = MaterialTheme.colorScheme.surfaceContainerLow,
        ) {
            Column(content = content)
        }
    }
}

/** A small label above a control inside a group or form, such as a segmented choice or slider. */
@Composable
internal fun FieldLabel(text: String, modifier: Modifier = Modifier) {
    Text(text, modifier = modifier, style = MaterialTheme.typography.labelLarge)
}

/**
 * Holds a small mark (a status dot, a spinner, a bullet, an icon) in a box one line of [style]
 * tall, centred in it, for a Row aligned to the top of text that may wrap. A fixed top padding
 * only centres the mark for one font size: at 150 % the dot sat above the line's middle.
 */
@Composable
internal fun LineMark(style: TextStyle, content: @Composable () -> Unit) {
    val line = with(LocalDensity.current) { style.lineHeight.toDp() }
    Box(Modifier.height(line), contentAlignment = Alignment.Center) { content() }
}

/** The color of a healthy state: running, granted, done. */
internal val StatusGreen = Color(0xFF2E9D5B)

/** A short label beside a name that qualifies it, such as "Experimental"; it is not a button. */
/** A row headline with an optional [InlineTag] beside it. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TaggedText(text: String, tag: String?, color: Color = Color.Unspecified, tagAlpha: Float = 1f) {
    if (tag == null) {
        Text(text, color = color)
        return
    }
    // The tag moves to the next line as a whole when the text and tag don't fit side by side.
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(text, color = color, modifier = Modifier.align(Alignment.CenterVertically))
        InlineTag(tag, modifier = Modifier.align(Alignment.CenterVertically).alpha(tagAlpha))
    }
}

/** The search box above a filterable catalog list. */
@Composable
internal fun SearchField(query: String, onQueryChange: (String) -> Unit, placeholder: String, modifier: Modifier = Modifier) {
    OutlinedTextField(
        value = query,
        onValueChange = onQueryChange,
        modifier = modifier.fillMaxWidth(),
        placeholder = { Text(placeholder) },
        leadingIcon = { AppIcon(R.drawable.ic_search) },
        singleLine = true,
        shape = CircleShape,
    )
}

@Composable
internal fun InlineTag(text: String, modifier: Modifier = Modifier) {
    Surface(modifier = modifier, shape = RoundedCornerShape(6.dp), color = MaterialTheme.colorScheme.tertiaryContainer) {
        Text(
            text,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onTertiaryContainer,
        )
    }
}

/**
 * Height of the bars at the bottom of the home page. The tab bar and the selection bar replace
 * each other in place; at one height, a list scrolled to its end does not move when they swap.
 */
internal val BOTTOM_BAR_HEIGHT = 72.dp

/** 行首、顶栏及独立按钮图标尺寸。 */
internal val LEADING_ICON_SIZE = 24.dp

/** 行尾图标尺寸（右箭头、外链、行尾关闭等）。 */
internal val TRAILING_ICON_SIZE = 20.dp

/** 行内或按钮内跟随文字的图标尺寸（Material 按钮规格）。 */
internal val INLINE_ICON_SIZE = 18.dp

/** 行内跟随文字的小号加载指示器尺寸；独立大号指示器使用 Material 默认尺寸。 */
internal val INLINE_PROGRESS_SIZE = 16.dp

/** 对勾与状态圆圈徽标的外径尺寸。 */
internal val CHECK_BADGE_SIZE = 20.dp

/** 对勾与状态圆圈徽标内部图标尺寸。 */
internal val CHECK_BADGE_ICON_SIZE = 14.dp

/** Material's opacity for content that can't be used, so dimmed rows read the same everywhere. */
private const val DISABLED_CONTENT_ALPHA = 0.38f

/**
 * Keeps an item in place but out of use while another mode owns the page, such as the home
 * list's multi-select: it dims, takes no touches and leaves the accessibility tree. Staying in
 * place matters because removing items above the one under the finger makes the list jump.
 */
@Composable
internal fun Modifier.inactiveWhile(inactive: Boolean): Modifier = outOfUseWhile(inactive, DISABLED_CONTENT_ALPHA)

/**
 * Like [inactiveWhile] but fully transparent: the item disappears while still holding its
 * space, so whatever replaces it in that mode does not change the layout around it.
 */
@Composable
internal fun Modifier.hiddenWhile(hidden: Boolean): Modifier = outOfUseWhile(hidden, 0f)

@Composable
private fun Modifier.outOfUseWhile(outOfUse: Boolean, alpha: Float): Modifier {
    val shown by animateFloatAsState(if (outOfUse) alpha else 1f, tween(SHORT_UI_TRANSITION_MS), label = "out of use")
    return alpha(shown).then(
        if (outOfUse) {
            Modifier
                .pointerInput(Unit) {
                    // Only the press and the release are taken, before the content sees them, so
                    // nothing inside can be tapped; moves stay unconsumed, so a drag that starts
                    // here still scrolls the page around it.
                    awaitPointerEventScope {
                        while (true) {
                            awaitPointerEvent(PointerEventPass.Initial).changes.forEach { change ->
                                if (change.changedToDownIgnoreConsumed() || change.changedToUpIgnoreConsumed()) change.consume()
                            }
                        }
                    }
                }
                .clearAndSetSemantics {}
        } else {
            Modifier
        },
    )
}

/**
 * Data the app saved itself cannot be read back. Nothing was changed: the store stops writing
 * so the unreadable copy survives. The report entry appears when the build can send one, since
 * the app's own records breaking is never the person's doing.
 */
@Composable
internal fun StoredDataUnreadableNotice(
    title: String,
    body: String,
    onReport: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        color = colors.errorContainer,
    ) {
        Column(Modifier.padding(start = 16.dp, end = 16.dp, top = 14.dp, bottom = 14.dp)) {
            Text(title, style = MaterialTheme.typography.titleSmall, color = colors.onErrorContainer)
            Text(
                body,
                modifier = Modifier.padding(top = 4.dp),
                style = MaterialTheme.typography.bodySmall,
                color = colors.onErrorContainer,
            )
            onReport?.let { report ->
                // No side padding: the label lines up with the message above it.
                ActionTextButton(
                    onClick = report,
                    modifier = Modifier.padding(top = 4.dp),
                    contentPadding = PaddingValues(vertical = 12.dp),
                    contentColor = colors.onErrorContainer,
                ) { Text(stringResource(R.string.problem_report_entry)) }
            }
        }
    }
}

/**
 * Centered empty state for an empty page or section: icon in a circular container, heading,
 * one-line or short explanation, and an optional next-step action button.
 */
@Composable
internal fun EmptyState(
    icon: Int,
    title: String,
    body: String,
    modifier: Modifier = Modifier,
    action: (@Composable () -> Unit)? = null,
) {
    Column(
        modifier = modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Surface(shape = CircleShape, color = MaterialTheme.colorScheme.secondaryContainer) {
            Box(Modifier.size(64.dp), contentAlignment = Alignment.Center) {
                AppIcon(icon, modifier = Modifier.size(28.dp))
            }
        }
        SectionHeading(title, style = MaterialTheme.typography.headlineSmall.copy(textAlign = TextAlign.Center))
        Text(
            body,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier.widthIn(max = 360.dp),
        )
        if (action != null) Box(Modifier.padding(top = 8.dp)) { action() }
    }
}

/** The red warning that marks full access, wherever it can be chosen or is in force. */
@Composable
internal fun FullAccessMark(
    modifier: Modifier = Modifier,
    contentDescription: String? = stringResource(R.string.access_full_access),
) {
    Icon(
        painterResource(R.drawable.ic_warning),
        contentDescription = contentDescription,
        tint = MaterialTheme.colorScheme.error,
        modifier = modifier,
    )
}

/**
 * The warning shown before full access is granted: what it allows, accepted with "I understand".
 * A plugin's high-risk behaviors ask the same way, with their own wording.
 */
@Composable
internal fun FullAccessRiskDialog(
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    title: String = stringResource(R.string.access_full_access_risk_title),
    body: String = stringResource(R.string.access_full_access_risk_body),
    accept: String = stringResource(R.string.access_full_access_accept),
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { FullAccessMark(contentDescription = null) },
        title = { Text(title) },
        text = { Text(body) },
        confirmButton = { ActionTextButton(onClick = onConfirm) { Text(accept) } },
        dismissButton = { ActionTextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}
