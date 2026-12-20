package dev.zerotermux.plugins

import dev.zerotermux.R
import dev.zerotermux.plugins.region.RegionBehavior
import dev.zerotermux.plugins.region.RegionCatalog
import dev.zerotermux.plugins.region.RegionContracts
import dev.zerotermux.plugins.region.RegionDeclaration
import dev.zerotermux.plugins.region.RegionId
import dev.zerotermux.plugins.region.RegionSensitivity

/**
 * The "Behavior" group of "What it changes" for schema 3 plugins (plugin-v3 research 5.7):
 * one sentence per region and behavior a manifest declares, grouped by functional area.
 * Schema 2 plugins never reach this file; their changes stay in [DeclaredChanges].
 */

/** The functional areas the install and detail pages group behaviors by; enum order is display order. */
internal enum class BehaviorGroup(val labelRes: Int) {
    Environment(R.string.plugin_behavior_group_environment),
    SessionTerminal(R.string.plugin_behavior_group_session_terminal),
    Files(R.string.plugin_behavior_group_files),
    Ssh(R.string.plugin_behavior_group_ssh),
    Plugin(R.string.plugin_behavior_group_plugin),
    Sync(R.string.plugin_behavior_group_sync),
    RunConfig(R.string.plugin_behavior_group_run_config),
    Settings(R.string.plugin_behavior_group_settings),
}

/** One sentence of the "Behavior" group: what a plugin may do in [region] with [behavior]. */
internal data class BehaviorLine(
    val region: RegionId,
    val behavior: RegionBehavior,
    val sensitivity: RegionSensitivity,
    val group: BehaviorGroup,
    val textRes: Int,
    /** The region or this behavior may change in any version; the page says so. */
    val experimental: Boolean,
) {
    /** High-risk lines get the full-access warning icon and confirmation. */
    val highRisk: Boolean get() = sensitivity == RegionSensitivity.HighRisk
}

internal data class BehaviorGroupLines(val group: BehaviorGroup, val lines: List<BehaviorLine>)

/**
 * The area a region belongs to. Written out per domain rather than guessed so a new region
 * domain fails its test until someone decides where users find it.
 */
internal fun groupOf(region: RegionId): BehaviorGroup = when (region.domain) {
    "environment" -> BehaviorGroup.Environment
    "session", "terminal" -> BehaviorGroup.SessionTerminal
    "files" -> BehaviorGroup.Files
    "ssh" -> BehaviorGroup.Ssh
    "plugin" -> BehaviorGroup.Plugin
    "sync" -> BehaviorGroup.Sync
    "runConfig" -> BehaviorGroup.RunConfig
    // The home page entries are the app's own surface, listed with the settings page's.
    "settings", "home" -> BehaviorGroup.Settings
    else -> error("no behavior group for region domain ${region.domain}")
}

/** The sentence for each (region, behavior) the catalog offers. Every offered pair has one. */
private val BEHAVIOR_TEXT: Map<RegionId, Map<RegionBehavior, Int>> = mapOf(
        RegionContracts.EnvironmentCreate.id to mapOf(
            RegionBehavior.Observe to R.string.plugin_behavior_environment_create_observe,
            RegionBehavior.ModifyArgs to R.string.plugin_behavior_environment_create_modify_args,
            RegionBehavior.Cancel to R.string.plugin_behavior_environment_create_cancel,
        ),
        RegionContracts.EnvironmentStart.id to mapOf(
            RegionBehavior.Observe to R.string.plugin_behavior_environment_start_observe,
            RegionBehavior.ModifyArgs to R.string.plugin_behavior_environment_start_modify_args,
            RegionBehavior.Cancel to R.string.plugin_behavior_environment_start_cancel,
            RegionBehavior.Replace to R.string.plugin_behavior_environment_start_replace,
        ),
        RegionContracts.EnvironmentStop.id to mapOf(
            RegionBehavior.Observe to R.string.plugin_behavior_environment_stop_observe,
            RegionBehavior.Replace to R.string.plugin_behavior_environment_stop_replace,
        ),
        RegionContracts.SessionOpen.id to mapOf(
            RegionBehavior.Observe to R.string.plugin_behavior_session_open_observe,
            RegionBehavior.ModifyArgs to R.string.plugin_behavior_session_open_modify_args,
            RegionBehavior.Cancel to R.string.plugin_behavior_session_open_cancel,
            RegionBehavior.Replace to R.string.plugin_behavior_session_open_replace,
        ),
        RegionContracts.SessionClose.id to mapOf(
            RegionBehavior.Observe to R.string.plugin_behavior_session_close_observe,
        ),
        RegionContracts.SessionOutput.id to mapOf(
            RegionBehavior.Observe to R.string.plugin_behavior_session_output_observe,
            RegionBehavior.ModifyArgs to R.string.plugin_behavior_session_output_modify_args,
        ),
        RegionContracts.SessionInput.id to mapOf(
            RegionBehavior.Observe to R.string.plugin_behavior_session_input_observe,
            RegionBehavior.ModifyArgs to R.string.plugin_behavior_session_input_modify_args,
            RegionBehavior.Cancel to R.string.plugin_behavior_session_input_cancel,
            RegionBehavior.Replace to R.string.plugin_behavior_session_input_replace,
        ),
        RegionContracts.TerminalMenu.id to mapOf(
            RegionBehavior.ModifyResult to R.string.plugin_behavior_terminal_menu_modify_result,
        ),
        RegionContracts.TerminalKeys.id to mapOf(
            RegionBehavior.ModifyResult to R.string.plugin_behavior_terminal_keys_modify_result,
        ),
        RegionContracts.TerminalStatus.id to mapOf(
            RegionBehavior.ModifyResult to R.string.plugin_behavior_terminal_status_modify_result,
        ),
        RegionContracts.TerminalColorScheme.id to mapOf(
            RegionBehavior.ModifyResult to R.string.plugin_behavior_terminal_color_scheme_modify_result,
        ),
        RegionContracts.EnvironmentDetails.id to mapOf(
            RegionBehavior.ModifyResult to R.string.plugin_behavior_environment_details_modify_result,
        ),
        RegionContracts.PluginSettings.id to mapOf(
            RegionBehavior.ModifyResult to R.string.plugin_behavior_plugin_settings_modify_result,
        ),
        RegionContracts.HomeEntries.id to mapOf(
            RegionBehavior.ModifyResult to R.string.plugin_behavior_home_entries_modify_result,
        ),
        RegionContracts.SettingsEntries.id to mapOf(
            RegionBehavior.ModifyResult to R.string.plugin_behavior_settings_entries_modify_result,
        ),
        RegionContracts.TerminalLayout.id to mapOf(
            RegionBehavior.ModifyResult to R.string.plugin_behavior_terminal_layout_modify_result,
        ),
        RegionContracts.TerminalGesture.id to mapOf(
            RegionBehavior.ModifyResult to R.string.plugin_behavior_terminal_gesture_modify_result,
        ),
        RegionContracts.TerminalKeyboard.id to mapOf(
            RegionBehavior.ModifyResult to R.string.plugin_behavior_terminal_keyboard_modify_result,
        ),
        RegionContracts.TerminalToolbar.id to mapOf(
            RegionBehavior.ModifyResult to R.string.plugin_behavior_terminal_toolbar_modify_result,
        ),
        RegionContracts.TerminalDecorations.id to mapOf(
            RegionBehavior.ModifyResult to R.string.plugin_behavior_terminal_decorations_modify_result,
        ),
        RegionContracts.TerminalRender.id to mapOf(
            RegionBehavior.ModifyResult to R.string.plugin_behavior_terminal_render_modify_result,
        ),
)

/** The sentence for [behavior] in [region], or null when the catalog has no such pair. */
internal fun behaviorTextRes(region: RegionId, behavior: RegionBehavior): Int? = BEHAVIOR_TEXT[region]?.get(behavior)

/**
 * The lines for a schema 3 plugin's [declarations], one per declared region and behavior, in
 * catalog order and then behavior order. A declaration the catalog no longer offers is
 * skipped: the loader already dropped it with a note on the detail page (protocol 3, 1.7).
 */
internal fun behaviorLines(
    declarations: List<RegionDeclaration>,
    catalog: RegionCatalog = RegionContracts.catalog,
): List<BehaviorLine> {
    val byRegion = declarations.associateBy { it.region }
    return catalog.contracts.flatMap { contract ->
        val declaration = byRegion[contract.id] ?: return@flatMap emptyList()
        RegionBehavior.entries.filter { it in declaration.may }.mapNotNull { behavior ->
            val terms = contract.behaviors[behavior] ?: return@mapNotNull null
            BehaviorLine(
                region = contract.id,
                behavior = behavior,
                sensitivity = terms.sensitivity,
                group = groupOf(contract.id),
                textRes = behaviorTextRes(contract.id, behavior) ?: return@mapNotNull null,
                experimental = contract.isExperimental(behavior),
            )
        }
    }
}

/** [lines] split by area in display order; areas without lines are left out. */
internal fun behaviorGroups(lines: List<BehaviorLine>): List<BehaviorGroupLines> =
    BehaviorGroup.entries.mapNotNull { group ->
        lines.filter { it.group == group }.takeIf { it.isNotEmpty() }?.let { BehaviorGroupLines(group, it) }
    }

/** The most sensitive line's level, or null when there are no lines. */
internal fun List<BehaviorLine>.highestSensitivity(): RegionSensitivity? = maxOfOrNull { it.sensitivity }

/**
 * The lines the update newly asks for. [old] is null when the installed version is not a
 * schema 3 plugin, so every line of [new] counts as new: the plugin changed models and the
 * person should read it all again (protocol 3, 1.9). Between two schema 3 versions a line is
 * new when its region and behavior were not declared before, which also lists a stronger
 * behavior such as cancel added to observe.
 */
internal fun addedBehaviorLines(
    old: List<RegionDeclaration>?,
    new: List<RegionDeclaration>,
    catalog: RegionCatalog = RegionContracts.catalog,
): List<BehaviorLine> {
    val newLines = behaviorLines(new, catalog)
    if (old == null) return newLines
    val known = behaviorLines(old, catalog).map { it.region to it.behavior }.toSet()
    return newLines.filter { (it.region to it.behavior) !in known }
}
