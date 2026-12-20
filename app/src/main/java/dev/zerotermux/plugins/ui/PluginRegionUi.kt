package dev.zerotermux.plugins.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.runtime.key
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import dev.zerotermux.R
import dev.zerotermux.common.ActionIconButton
import dev.zerotermux.common.ActionTextButton
import dev.zerotermux.common.CenteredList
import dev.zerotermux.common.ChoiceRow
import dev.zerotermux.common.FullAccessMark
import dev.zerotermux.common.FullAccessRiskDialog
import dev.zerotermux.common.HomeGroupHeading
import dev.zerotermux.common.InlineTag
import dev.zerotermux.common.LineMark
import dev.zerotermux.common.SectionHeading
import dev.zerotermux.common.StateSwap
import dev.zerotermux.common.facts
import dev.zerotermux.common.keepTogether
import dev.zerotermux.common.rememberNow
import dev.zerotermux.common.relativeTime
import dev.zerotermux.common.stringResource
import dev.zerotermux.plugins.BehaviorLine
import dev.zerotermux.plugins.OverviewGroup
import dev.zerotermux.plugins.OverviewPlugin
import dev.zerotermux.plugins.OverviewRegion
import dev.zerotermux.plugins.ReplaceStanding
import dev.zerotermux.plugins.LocalizedText
import dev.zerotermux.plugins.RegionPlan
import dev.zerotermux.plugins.ReplacerContest
import dev.zerotermux.plugins.behaviorGroups
import dev.zerotermux.plugins.behaviorTextRes
import dev.zerotermux.plugins.labelRes
import dev.zerotermux.plugins.region.RegionId
import dev.zerotermux.plugins.region.RegionSuspension
import dev.zerotermux.plugins.region.SuspensionCause
import dev.zerotermux.plugins.regionLabelRes

/**
 * The "Behavior" group of "What it changes": one line per declared behavior under the area it
 * belongs to. A high-risk line carries the warning mark full access uses, so the same danger
 * looks the same wherever the app asks about it.
 */
@Composable
internal fun BehaviorChangeGroup(lines: List<BehaviorLine>, title: String = stringResource(R.string.plugin_changes_behavior)) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(title, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
        behaviorGroups(lines).forEach { group ->
            Text(
                stringResource(group.group.labelRes),
                modifier = Modifier.padding(top = 4.dp),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            group.lines.forEach { line -> BehaviorLineRow(line) }
        }
    }
}

@Composable
private fun BehaviorLineRow(line: BehaviorLine) {
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.Top) {
        // Both marks sit in one text-line-wide column so the sentences start at the same edge at any font size.
        val mark = with(LocalDensity.current) { MaterialTheme.typography.bodyMedium.lineHeight.toDp() }
        LineMark(MaterialTheme.typography.bodyMedium) {
            Box(Modifier.width(mark), contentAlignment = Alignment.Center) {
                if (line.highRisk) {
                    FullAccessMark(Modifier.size(mark), contentDescription = stringResource(R.string.plugin_behavior_high_risk))
                } else {
                    Box(Modifier.size(5.dp).background(MaterialTheme.colorScheme.onSurfaceVariant, CircleShape))
                }
            }
        }
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(stringResource(line.textRes), style = MaterialTheme.typography.bodyMedium)
            if (line.experimental) InlineTag(stringResource(R.string.runtime_experimental))
        }
    }
}

/**
 * The warning text for the code a plugin runs: the no-sandbox sentence applies to scripts and
 * programs, the engine sentence to JS intercepts, and a plugin with both gets both.
 */
internal fun behaviorRiskBody(usesJsEngine: Boolean, runsEnvironmentCode: Boolean): Int = when {
    usesJsEngine && runsEnvironmentCode -> R.string.plugin_behavior_risk_body_both
    usesJsEngine -> R.string.plugin_behavior_risk_body_js
    else -> R.string.plugin_behavior_risk_body
}

/** The same warning full access asks before it is granted, worded for a plugin's high-risk behaviors. */
@Composable
internal fun BehaviorRiskDialog(body: Int, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    FullAccessRiskDialog(
        onConfirm = onConfirm,
        onDismiss = onDismiss,
        title = stringResource(R.string.plugin_behavior_risk_title),
        body = stringResource(body),
        accept = stringResource(R.string.plugin_behavior_risk_accept),
    )
}

/**
 * One radio list per contest: which of the plugins that can take over the same action takes
 * effect. [selected] holds the pick for each region; [thisPlugin] is marked, as the plugin
 * being installed or enabled.
 */
@Composable
internal fun ReplacerChoices(
    contests: List<ReplacerContest>,
    names: Map<String, LocalizedText>,
    selected: Map<RegionId, String?>,
    onSelect: (RegionId, String) -> Unit,
    thisPlugin: String? = null,
) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        contests.forEach { contest ->
            Text(
                stringResource(regionLabelRes(contest.region)),
                modifier = Modifier.padding(top = 4.dp),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            contest.candidates.forEach { id ->
                ChoiceRow(
                    label = names[id]?.resolve() ?: id,
                    selected = selected[contest.region] == id,
                    onClick = { onSelect(contest.region, id) },
                    supporting = if (id == thisPlugin) stringResource(R.string.plugin_replacer_this) else null,
                )
            }
        }
    }
}

/** The pick shown for each contest: the person's earlier decision, otherwise a plugin that is already in place. */
internal fun defaultReplacerPicks(contests: List<ReplacerContest>, thisPlugin: String): Map<RegionId, String> =
    contests.mapNotNull { contest ->
        (contest.chosen ?: contest.incumbent ?: contest.candidates.firstOrNull { it != thisPlugin })?.let { contest.region to it }
    }.toMap()

/**
 * Asks which replacer to use before a plugin is enabled where another one already replaces
 * the same action. Nothing is saved until [onConfirm].
 */
@Composable
internal fun ReplacerChoiceDialog(
    contests: List<ReplacerContest>,
    names: Map<String, LocalizedText>,
    thisPlugin: String,
    onConfirm: (Map<RegionId, String>) -> Unit,
    onDismiss: () -> Unit,
) {
    var picks by rememberSaveable(contests) {
        mutableStateOf<Map<String, String>>(defaultReplacerPicks(contests, thisPlugin).mapKeys { it.key.toString() })
    }
    val byRegion = contests.associate { it.region to picks[it.region.toString()] }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.plugin_replacer_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.plugin_replacer_body), color = MaterialTheme.colorScheme.onSurfaceVariant)
                ReplacerChoices(
                    contests, names, byRegion,
                    onSelect = { region, id -> picks = picks + (region.toString() to id) },
                    thisPlugin = thisPlugin,
                )
            }
        },
        dismissButton = { ActionTextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
        confirmButton = {
            ActionTextButton(onClick = { onConfirm(byRegion.mapNotNull { (region, id) -> id?.let { region to it } }.toMap()) }) {
                Text(stringResource(R.string.plugin_replacer_enable))
            }
        },
    )
}

/** What a plugin's detail page shows and edits about its place in regions. */
internal class PluginRegionDetail(
    val contests: List<ReplacerContest>,
    /** The regions this plugin is left out of, with the plugin picked instead. */
    val supersededBy: List<Pair<RegionId, String>>,
    val suspensions: List<RegionSuspension>,
    val onChooseReplacer: (RegionId, String, List<String>) -> Unit,
    val onResume: (RegionId) -> Unit,
) {
    val isEmpty: Boolean get() = contests.isEmpty() && suspensions.isEmpty()
}

/** The replacement section: who is picked where several plugins can take over, and a note where this one lost. */
@Composable
internal fun PluginReplacerSection(
    detail: PluginRegionDetail,
    pluginId: String,
    names: Map<String, LocalizedText>,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        detail.supersededBy.forEach { (region, winner) ->
            Text(
                stringResource(R.string.plugin_superseded, keepTogether(names[winner]?.resolve() ?: winner), stringResource(regionLabelRes(region))),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.error,
            )
        }
        if (detail.contests.any { it.chosen == null }) {
            Text(
                stringResource(R.string.plugin_replacer_undecided),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        ReplacerChoices(
            contests = detail.contests,
            names = names,
            selected = detail.contests.associate { it.region to it.chosen },
            onSelect = { region, id ->
                detail.onChooseReplacer(region, id, detail.contests.first { it.region == region }.candidates)
            },
            thisPlugin = pluginId,
        )
    }
}

/** A region a plugin was paused in, with the way back: the breaker only lets go when the person asks. */
@Composable
internal fun PausedBehaviorRow(suspension: RegionSuspension, onResume: () -> Unit) {
    val now = rememberNow()
    ListItem(
        headlineContent = { Text(stringResource(regionLabelRes(suspension.region))) },
        supportingContent = {
            Text(
                facts(
                    stringResource(
                        when (suspension.cause) {
                            SuspensionCause.Timeout -> R.string.plugin_paused_timeout
                            SuspensionCause.Failure -> R.string.plugin_paused_failure
                            SuspensionCause.Crash -> R.string.plugin_paused_crash
                            SuspensionCause.Person -> R.string.plugin_paused_person
                        },
                    ),
                    relativeTime(suspension.since, now),
                ),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        },
        trailingContent = { ActionTextButton(onClick = onResume) { Text(stringResource(R.string.plugin_resume)) } },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
    )
}

/**
 * "Behavior order": for each region several plugins take part in, the order they act in.
 * A plugin moves within its tier only, so the page offers no move across a tier line; the
 * developer's declaration fixes the tier.
 */
@Composable
internal fun PluginOrderPage(
    plan: RegionPlan,
    names: Map<String, LocalizedText>,
    onOrder: (RegionId, List<String>) -> Unit,
    modifier: Modifier = Modifier,
) {
    CenteredList(modifier) {
        item(key = "note") {
            Text(
                stringResource(R.string.plugin_order_note),
                modifier = Modifier.animateItem().padding(horizontal = 16.dp),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        plan.orders.forEach { section ->
            item(key = "region-${section.region}") {
                Column(Modifier.animateItem()) { HomeGroupHeading(stringResource(regionLabelRes(section.region))) }
            }
            items(section.rows, key = { "${section.region}-${it.pluginId}" }) { row ->
                val index = section.rows.indexOf(row)
                val name = names[row.pluginId]?.resolve() ?: row.pluginId
                val canUp = index > 0 && section.rows[index - 1].tier == row.tier
                val canDown = index < section.rows.lastIndex && section.rows[index + 1].tier == row.tier
                OrderPluginRow(
                    name = name,
                    tier = stringResource(row.tier.labelRes),
                    canUp = canUp,
                    canDown = canDown,
                    onUp = { onOrder(section.region, section.rows.map { it.pluginId }.swapped(index, index - 1)) },
                    onDown = { onOrder(section.region, section.rows.map { it.pluginId }.swapped(index, index + 1)) },
                    modifier = Modifier.animateItem(),
                )
            }
        }
    }
}

private fun List<String>.swapped(a: Int, b: Int): List<String> = toMutableList().also { it[a] = this[b]; it[b] = this[a] }

@Composable
private fun OrderPluginRow(
    name: String,
    tier: String,
    canUp: Boolean,
    canDown: Boolean,
    onUp: () -> Unit,
    onDown: () -> Unit,
    modifier: Modifier = Modifier,
) {
    ListItem(
        modifier = modifier,
        headlineContent = { Text(name) },
        supportingContent = { Text(tier, color = MaterialTheme.colorScheme.onSurfaceVariant) },
        trailingContent = {
            Row {
                ActionIconButton(onClick = onUp, enabled = canUp) {
                    Icon(painterResource(R.drawable.ic_arrow_upward), contentDescription = stringResource(R.string.plugin_order_move_up, name))
                }
                ActionIconButton(onClick = onDown, enabled = canDown) {
                    Icon(
                        painterResource(R.drawable.ic_arrow_upward),
                        contentDescription = stringResource(R.string.plugin_order_move_down, name),
                        modifier = Modifier.rotate(180f),
                    )
                }
            }
        },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
    )
}

/**
 * "Behavior changes": every place where an enabled plugin may change what the app does, by
 * area, with the plugins that act there in the order they act and a pause for each. A pause
 * holds one plugin back in one place only; the plugin's other places and the plugin itself
 * stay as they are.
 */
@Composable
internal fun PluginBehaviorOverviewPage(
    groups: List<OverviewGroup>,
    names: Map<String, LocalizedText>,
    onPause: (String, RegionId) -> Unit,
    onResume: (String, RegionId) -> Unit,
    modifier: Modifier = Modifier,
) {
    CenteredList(modifier) {
        item(key = "note") {
            Text(
                stringResource(R.string.plugin_behaviors_note),
                modifier = Modifier.animateItem().padding(horizontal = 16.dp),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        groups.forEach { group ->
            item(key = "group-${group.group}") {
                Column(Modifier.animateItem()) { HomeGroupHeading(stringResource(group.group.labelRes)) }
            }
            items(group.regions, key = { "region-${it.region}" }) { region ->
                OverviewRegionCard(region, names, onPause, onResume, Modifier.animateItem())
            }
        }
    }
}

@Composable
private fun OverviewRegionCard(
    region: OverviewRegion,
    names: Map<String, LocalizedText>,
    onPause: (String, RegionId) -> Unit,
    onResume: (String, RegionId) -> Unit,
    modifier: Modifier = Modifier,
) {
    val regionName = stringResource(regionLabelRes(region.region))
    Surface(modifier.fillMaxWidth(), shape = RoundedCornerShape(20.dp), color = MaterialTheme.colorScheme.surfaceContainerLow) {
        Column(Modifier.padding(vertical = 8.dp)) {
            SectionHeading(
                regionName,
                modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 4.dp),
                style = MaterialTheme.typography.titleMedium,
            )
            region.plugins.forEach { row ->
                key(row.pluginId) {
                    val name = names[row.pluginId]?.resolve() ?: row.pluginId
                    OverviewPluginRow(
                        name = name,
                        region = region.region,
                        regionName = regionName,
                        row = row,
                        count = region.plugins.size,
                        ordered = region.ordered,
                        onPause = { onPause(row.pluginId, region.region) },
                        onResume = { onResume(row.pluginId, region.region) },
                    )
                }
            }
        }
    }
}

@Composable
private fun OverviewPluginRow(
    name: String,
    region: RegionId,
    regionName: String,
    row: OverviewPlugin,
    count: Int,
    ordered: Boolean,
    onPause: () -> Unit,
    onResume: () -> Unit,
) {
    val paused = row.pause
    // The catalog's own sentence for each behavior says what it does in this very region.
    val sentences = row.behaviors.mapNotNull { behaviorTextRes(region, it) }.map { stringResource(it) }
    val standing = when (row.replace) {
        ReplaceStanding.Provides -> stringResource(R.string.plugin_behaviors_provides)
        ReplaceStanding.PassedOver -> stringResource(R.string.plugin_behaviors_passed_over)
        ReplaceStanding.Undecided -> stringResource(R.string.plugin_replacer_undecided_short)
        null -> null
    }
    ListItem(
        headlineContent = { Text(name) },
        supportingContent = {
            StateSwap(targetState = paused?.cause, label = "behavior pause") { cause ->
                Column {
                    sentences.forEach { Text(it, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                    val status = facts(
                        standing,
                        if (ordered) stringResource(R.string.plugin_behaviors_position, row.position, count) else null,
                    )
                    if (status.isNotEmpty()) Text(status, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (cause != null) {
                        Text(
                            stringResource(
                                when (cause) {
                                    SuspensionCause.Person -> R.string.plugin_paused_person
                                    SuspensionCause.Timeout -> R.string.plugin_paused_timeout
                                    SuspensionCause.Failure -> R.string.plugin_paused_failure
                                    SuspensionCause.Crash -> R.string.plugin_paused_crash
                            SuspensionCause.Crash -> R.string.plugin_paused_crash
                                },
                            ),
                            color = if (cause == SuspensionCause.Person) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error,
                        )
                    }
                }
            }
        },
        trailingContent = {
            val label = stringResource(if (paused == null) R.string.plugin_pause else R.string.plugin_resume)
            val description = stringResource(
                if (paused == null) R.string.plugin_pause_in else R.string.plugin_resume_in,
                keepTogether(name),
                keepTogether(regionName),
            )
            ActionTextButton(
                onClick = if (paused == null) onPause else onResume,
                modifier = Modifier.semantics { contentDescription = description },
            ) { Text(label) }
        },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
    )
}
