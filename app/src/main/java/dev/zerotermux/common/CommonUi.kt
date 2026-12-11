package dev.zerotermux.common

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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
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
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import kotlinx.coroutines.delay
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.alpha
import androidx.compose.animation.scaleIn
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.layout.layout
import dev.zerotermux.R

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
internal fun AppActionRow(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    value: String? = null,
    icon: Int? = null,
    destructive: Boolean = false,
    containerColor: Color = Color.Unspecified,
    supporting: String? = null,
    /** Replaces [supporting] when the detail needs more than one styled line. */
    supportingContent: (@Composable () -> Unit)? = null,
    /** [value]'s color when the dimmed default does not fit it, such as an available update. */
    valueColor: Color? = null,
    leading: (@Composable () -> Unit)? = null,
    /** A short qualifier set beside the label, such as "Community". */
    tag: String? = null,
    /**
     * For a row inside a container that already has its own side padding, such as a dialog:
     * the row reaches past that padding by the list item's own inset, so its icon and label
     * line up with the fields above while its press area still spans the row.
     */
    alignToContainer: Boolean = false,
) {
    val colors = MaterialTheme.colorScheme
    val labelColor = if (destructive) colors.error else colors.onSurface
    val bleed = if (alignToContainer) Modifier.layout { measurable, constraints ->
        val inset = ListItemInset.roundToPx()
        val placeable = measurable.measure(constraints.copy(
            minWidth = constraints.minWidth + inset * 2,
            maxWidth = constraints.maxWidth + inset * 2,
        ))
        layout(placeable.width - inset * 2, placeable.height) { placeable.place(-inset, 0) }
    } else Modifier
    BoxWithConstraints(modifier.then(bleed).fillMaxWidth()) {
        val stackValue = maxWidth < 320.dp || LocalDensity.current.fontScale >= 1.4f
        val valueContent: (@Composable () -> Unit)? = value?.let { status ->
            {
                Text(
                    status,
                    style = MaterialTheme.typography.bodyMedium,
                    color = valueColor ?: colors.onSurfaceVariant,
                )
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
        val leadingContent: (@Composable () -> Unit)? = leading ?: icon?.let { drawable ->
            { Icon(painterResource(drawable), contentDescription = null, tint = labelColor) }
        }
        ListItem(
            modifier = Modifier.actionRow(onClick = onClick),
            headlineContent = { TaggedText(label, tag, color = labelColor) },
            colors = ListItemDefaults.colors(containerColor = containerColor),
            leadingContent = leadingContent,
            supportingContent = supportingSlot,
            trailingContent = if (stackValue) null else valueContent,
        )
    }
}

@Composable
internal fun AddButton(onClick: () -> Unit) {
    // No fill, so it sits in the top bar the same way as the icon buttons beside it.
    ActionTextButton(
        onClick = onClick,
        modifier = Modifier.heightIn(min = 48.dp),
        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
    ) {
        AppIcon(R.drawable.ic_add, modifier = Modifier.size(20.dp))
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
internal fun facts(vararg parts: String?): String =
    parts.filter { !it.isNullOrEmpty() }
        .flatMap { it!!.split(FACT_SEPARATOR) }
        .joinToString(FACT_SEPARATOR) { fact -> keepTogether(fact) }

/**
 * Keeps one fact on one line when it fits. Chinese and Japanese may break between any two
 * characters, so a word joiner goes between every character and spaces become no-break spaces.
 * Languages that separate words with spaces never break inside a word; there a short fact such as
 * "12.4 GB" is bound with no-break spaces, while a longer one keeps its spaces so it can wrap
 * between words instead of being forced apart mid-word when it is wider than the line.
 * A fact that already binds its own parts (a list of names, each kept whole) is left as it is,
 * so it can still wrap at the separators between them.
 */
internal fun keepTogether(fact: String): String = when {
    fact.any { it == NO_BREAK_SPACE || it == WORD_JOINER } -> fact
    fact.any(::breaksBetweenCharacters) -> buildString {
        fact.forEachIndexed { index, char ->
            if (index > 0) append(WORD_JOINER)
            append(if (char == ' ') NO_BREAK_SPACE else char)
        }
    }
    fact.count { it == ' ' } <= SHORT_FACT_SPACES -> fact.replace(' ', NO_BREAK_SPACE)
    else -> fact
}

private fun breaksBetweenCharacters(char: Char): Boolean =
    when (Character.UnicodeScript.of(char.code)) {
        Character.UnicodeScript.HAN, Character.UnicodeScript.HIRAGANA, Character.UnicodeScript.KATAKANA -> true
        else -> false
    }

/** Up to three words, such as a number with its unit or "3 days ago", stay together. */
private const val SHORT_FACT_SPACES = 2

/** The side padding Material's list item puts around its content. */
private val ListItemInset = 16.dp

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
        supportingContent = supporting?.let { { Text(it) } },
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
    onChecked: (Boolean) -> Unit,
) {
    ListItem(
        headlineContent = { Text(label) },
        supportingContent = supporting?.let { { Text(it) } },
        trailingContent = { Switch(checked = checked, onCheckedChange = null, enabled = enabled) },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = modifier.actionSwitch(checked = checked, enabled = enabled, onValueChange = onChecked),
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

/** The heading above a group of rows or a card, inset to line up with the rows' text. */
@Composable
internal fun HomeGroupHeading(title: String) {
    SectionHeading(
        title,
        modifier = Modifier.padding(start = 16.dp, top = 20.dp, bottom = 8.dp),
        style = MaterialTheme.typography.titleSmall.copy(color = MaterialTheme.colorScheme.onSurfaceVariant),
    )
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
                    awaitPointerEventScope {
                        while (true) awaitPointerEvent(PointerEventPass.Initial).changes.forEach { it.consume() }
                    }
                }
                .clearAndSetSemantics {}
        } else {
            Modifier
        },
    )
}
