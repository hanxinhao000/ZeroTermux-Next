package dev.zerotermux.plugins.region

import dev.zerotermux.plugins.ContributionKind
import dev.zerotermux.plugins.ExtraKeySpec
import dev.zerotermux.plugins.PluginManifest

/**
 * The schema 2 manifest keys the translation table covers, in the order it translates them.
 * [kind] is the item a key shows under in "What it changes"; null for a top-level field,
 * which shows under none.
 */
internal enum class Schema2Key(val key: String, val kind: ContributionKind?) {
    ColorSchemes("colorSchemes", ContributionKind.ColorScheme),
    ExtraKeys("extraKeys", ContributionKind.ExtraKeys),

    // Keys added after the selected layout change the same row a layout does.
    ExtraKeyAdditions("extraKeyAdditions", ContributionKind.ExtraKeys),
    TerminalActions("terminalActions", ContributionKind.TerminalAction),
    EnvironmentActions("environmentActions", ContributionKind.EnvironmentAction),
    Panels("panels", ContributionKind.Panel),
    Pages("pages", ContributionKind.Page),
    InfoRows("infoRows", ContributionKind.InfoRow),
    Runtimes("runtimes", ContributionKind.Runtime),
    BackgroundTasks("backgroundTasks", ContributionKind.BackgroundTask),
    Services("services", ContributionKind.Service),
    McpTools("mcpTools", ContributionKind.McpTool),
}

/**
 * A host facility a schema 2 key reaches outside the regions (research 3.2): what the new
 * architecture keeps as a host API rather than a flow point plugins take part in.
 */
internal enum class Schema2Facility(val wireName: String) {
    /** The plugin's own pages and panels, which the app draws with its own components. */
    PluginInterface("plugin-interface"),

    /** A script the app's scheduler runs periodically. */
    ScheduledTask("scheduled-task"),

    /** A process the environment keeps running while it is up. */
    EnvironmentService("environment-service"),

    /**
     * A tool the app's MCP service offers its clients. Research 3.2 names an `mcp.tools`
     * region for it; the catalog has none yet, so the tools stay a facility until it does.
     */
    McpTool("mcp-tool"),
}

/** What one translated contribution becomes. */
internal sealed interface Schema2Use {
    /** A link in [region] that uses [behavior]. */
    data class Region(val region: RegionId, val behavior: RegionBehavior) : Schema2Use

    data class Facility(val facility: Schema2Facility) : Schema2Use
}

/**
 * One translated contribution: [key] and [entry] name it in the manifest, [use] is what it
 * became. A contribution that reaches two regions, or a region and a facility, yields one
 * part for each.
 */
internal data class Schema2Part(
    val key: Schema2Key,
    /** The entry's id under [key]; null for a key that holds one value. */
    val entry: String?,
    val use: Schema2Use,
    /** The contribution's behavior is a script run inside an environment. */
    val runsScript: Boolean,
) {
    /** The manifest key path, such as `colorSchemes.static-scheme`. */
    val path: String get() = if (entry == null) key.key else "${key.key}.$entry"
}

/**
 * Everything a schema 2 plugin may take part in, fixed by the translation table. This is the
 * only source of an old plugin's reach in the region system: each contribution gets exactly
 * the behaviors schema 2 implied for it, so an old plugin can never cancel, change or replace
 * anything it could not before, and new regions have no schema 2 spelling at all.
 */
internal data class Schema2Translation(
    val pluginId: String,
    /** Key by key in [Schema2Key] order, each key's entries in manifest order. */
    val parts: List<Schema2Part>,
) {
    /**
     * One declaration per region the parts use, in region id order: the behaviors its parts
     * use, sourced from their paths. Schema 2 declarations ignore the tier; their place in a
     * chain is fixed innermost.
     */
    val declarations: List<RegionDeclaration>
        get() = parts.mapNotNull { part -> (part.use as? Schema2Use.Region)?.let { part to it } }
            .groupBy { (_, use) -> use.region }
            .toSortedMap(compareBy { it.toString() })
            .map { (region, uses) ->
                RegionDeclaration(
                    region = region,
                    may = uses.mapTo(LinkedHashSet()) { (_, use) -> use.behavior },
                    order = RegionOrder.Normal,
                    source = RegionSource.Schema2(uses.map { (part, _) -> part.path }.distinct()),
                )
            }
}

/** The translation table: what each contribution in [manifest] becomes. */
internal fun translateSchema2(manifest: PluginManifest): Schema2Translation {
    val contributions = manifest.contributions
    val parts = buildList {
        contributions.colorSchemes.forEach {
            add(supplying(Schema2Key.ColorSchemes, it.id, RegionContracts.TerminalColorScheme, it.script != null))
        }
        contributions.extraKeys.forEach {
            add(supplying(Schema2Key.ExtraKeys, it.id, RegionContracts.TerminalKeys, it.script != null))
        }
        contributions.extraKeyAdditions.forEach { addition ->
            // A page key opens one of the plugin's pages or panels, whose own part runs the script.
            val runsScript = addition.keys.any { it is ExtraKeySpec.Script }
            add(supplying(Schema2Key.ExtraKeyAdditions, addition.id, RegionContracts.TerminalKeys, runsScript))
        }
        // An action that opens a page or panel runs no script itself; that page's part does.
        contributions.terminalActions.forEach {
            add(supplying(Schema2Key.TerminalActions, it.id, RegionContracts.TerminalMenu, it.script != null))
        }
        contributions.environmentActions.forEach {
            add(supplying(Schema2Key.EnvironmentActions, it.id, RegionContracts.EnvironmentDetails, it.script != null))
        }
        contributions.panels.forEach {
            add(using(Schema2Key.Panels, it.id, Schema2Facility.PluginInterface, runsScript = true))
        }
        contributions.pages.forEach {
            add(using(Schema2Key.Pages, it.id, Schema2Facility.PluginInterface, runsScript = true))
        }
        contributions.infoRows.forEach {
            add(supplying(Schema2Key.InfoRows, it.id, RegionContracts.EnvironmentDetails, runsScript = true))
        }
        // A runtime's scripts carry out the start and the stop of the environments it runs, in
        // place of the host's own implementation; only those environments, as the contracts say.
        contributions.runtimes.forEach {
            for (region in listOf(RegionContracts.EnvironmentStart, RegionContracts.EnvironmentStop)) {
                add(link(Schema2Key.Runtimes, it.id, region, RegionBehavior.Replace, runsScript = true))
            }
        }
        contributions.backgroundTasks.forEach {
            add(using(Schema2Key.BackgroundTasks, it.id, Schema2Facility.ScheduledTask, runsScript = true))
        }
        contributions.services.forEach {
            add(using(Schema2Key.Services, it.id, Schema2Facility.EnvironmentService, runsScript = true))
        }
        contributions.mcpTools.forEach {
            add(using(Schema2Key.McpTools, it.id, Schema2Facility.McpTool, runsScript = true))
        }
    }
    return Schema2Translation(manifest.id, parts)
}

/** A part that hands a surface its data ahead of drawing: the one behavior surfaces offer. */
private fun supplying(key: Schema2Key, entry: String?, surface: RegionContract, runsScript: Boolean) =
    Schema2Part(key, entry, Schema2Use.Region(surface.id, RegionBehavior.ModifyResult), runsScript)

private fun link(
    key: Schema2Key,
    entry: String?,
    region: RegionContract,
    behavior: RegionBehavior,
    runsScript: Boolean,
) = Schema2Part(key, entry, Schema2Use.Region(region.id, behavior), runsScript)

private fun using(key: Schema2Key, entry: String?, facility: Schema2Facility, runsScript: Boolean) =
    Schema2Part(key, entry, Schema2Use.Facility(facility), runsScript)

/**
 * The translation as stable text for golden files, one item per line: each region with the
 * behaviors its declaration allows, then the parts behind it in translation order; then each
 * facility with its parts. A part line ends in `script` when the part runs one.
 */
internal fun Schema2Translation.describe(): String = buildString {
    append("plugin ").append(pluginId).append('\n')
    for (declaration in declarations) {
        append("region ").append(declaration.region).append(" may ")
        append(RegionBehavior.entries.filter { it in declaration.may }.joinToString(" ") { it.wireName })
        append('\n')
        for (part in parts) {
            val use = part.use as? Schema2Use.Region ?: continue
            if (use.region != declaration.region) continue
            append("  ").append(part.path).append(' ').append(use.behavior.wireName)
            if (part.runsScript) append(" script")
            append('\n')
        }
    }
    for (facility in Schema2Facility.entries) {
        val users = parts.filter { (it.use as? Schema2Use.Facility)?.facility == facility }
        if (users.isEmpty()) continue
        append("facility ").append(facility.wireName).append('\n')
        for (part in users) {
            append("  ").append(part.path)
            if (part.runsScript) append(" script")
            append('\n')
        }
    }
}
