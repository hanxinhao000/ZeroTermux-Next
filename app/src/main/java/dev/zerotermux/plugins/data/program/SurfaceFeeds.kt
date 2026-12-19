package dev.zerotermux.plugins.data.program

import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.plugins.EnvironmentActionContribution
import dev.zerotermux.plugins.EnvironmentPluginAction
import dev.zerotermux.plugins.ExtraKeySpec
import dev.zerotermux.plugins.InstalledPlugin
import dev.zerotermux.plugins.LocalizedText
import dev.zerotermux.plugins.PluginColorSchemeEntry
import dev.zerotermux.plugins.PluginExtraKey
import dev.zerotermux.plugins.PluginIcon
import dev.zerotermux.plugins.PluginKeyLayoutEntry
import dev.zerotermux.plugins.PluginSettingsRow
import dev.zerotermux.plugins.PluginTerminalColors
import dev.zerotermux.plugins.PushedItem
import dev.zerotermux.plugins.SettingsEntryKind
import dev.zerotermux.plugins.SettingsRowAction
import dev.zerotermux.plugins.ShortcutContribution
import dev.zerotermux.plugins.TerminalActionContribution
import dev.zerotermux.plugins.TerminalActionKind
import dev.zerotermux.plugins.TerminalPluginAction
import dev.zerotermux.plugins.data.TerminalLayouts
import dev.zerotermux.plugins.layout.PluginTerminalLayoutEntry
import dev.zerotermux.plugins.layout.TerminalLayoutKey
import dev.zerotermux.plugins.layout.TerminalLayoutSource
import dev.zerotermux.plugins.layout.TerminalLayoutTargets
import dev.zerotermux.plugins.region.RegionContracts
import dev.zerotermux.plugins.region.RegionId
import dev.zerotermux.plugins.uiTarget
import org.json.JSONArray
import org.json.JSONObject

/*
 * What programs pushed into the interface regions, turned into the item types the pages
 * already draw (protocol 3 spec 4.3). Items follow the app's own and the translated schema 2
 * items, one plugin after the other in the order [PluginRegionRegistry.surfaceOrder] gives; a
 * pushed item runs nothing itself: it opens a page of its plugin, points at one of its
 * contributions, or goes back to the program that pushed it. Values reached these functions
 * through ProgramSurfaces, so they already keep their region's contract and name only
 * contributions the plugin has; a value that does not read as expected is skipped, never
 * guessed at.
 */

private val MENU = RegionContracts.TerminalMenu.id
private val KEYS = RegionContracts.TerminalKeys.id
private val LAYOUTS = RegionContracts.TerminalLayout.id
private val SCHEMES = RegionContracts.TerminalColorScheme.id
private val DETAILS = RegionContracts.EnvironmentDetails.id
private val HOME = RegionContracts.HomeEntries.id
private val SETTINGS = RegionContracts.SettingsEntries.id
private val PLUGIN_SETTINGS = RegionContracts.PluginSettings.id

/** One plugin's pushed value for a region, with the scope it was pushed for. */
internal class PushedValue(
    val plugin: InstalledPlugin,
    val environmentId: Long,
    val session: Long?,
    val value: JSONObject,
)

/**
 * The values pushed to [region] that reach [environment] and, when given, [session]: a
 * plugin's value for the session wins over its value for the whole environment. Only enabled
 * plugins that apply to the environment take part, in [plugins]' order.
 */
internal fun pushedFor(
    values: Map<SurfaceKey, JSONObject>,
    region: RegionId,
    plugins: List<InstalledPlugin>,
    environment: LinuxEnvironment,
    session: Long?,
): List<PushedValue> {
    if (values.isEmpty()) return emptyList()
    return plugins.filter { it.enabled && it.appliesTo(environment) }.mapNotNull { plugin ->
        session?.let { id -> values[SurfaceKey(plugin.id, environment.id, region, id)]?.let { PushedValue(plugin, environment.id, id, it) } }
            ?: values[SurfaceKey(plugin.id, environment.id, region, null)]?.let { PushedValue(plugin, environment.id, null, it) }
    }
}

/**
 * The environment-wide values pushed to [region] by enabled plugins, whichever environment
 * their program runs in: regions the person's choice is global for (color schemes, key
 * layouts, home entries, settings rows) draw what every instance offers. A plugin's value
 * from the lowest environment id comes first, so the same item pushed by two instances
 * appears once.
 */
internal fun pushedAnywhere(
    values: Map<SurfaceKey, JSONObject>,
    region: RegionId,
    plugins: List<InstalledPlugin>,
): List<PushedValue> {
    if (values.isEmpty()) return emptyList()
    return plugins.filter { it.enabled }.flatMap { plugin ->
        values.entries
            .filter { (key, _) -> key.pluginId == plugin.id && key.region == region && key.session == null }
            .sortedBy { it.key.environmentId }
            .map { (key, value) -> PushedValue(plugin, key.environmentId, null, value) }
    }
}

private fun JSONObject.items(name: String): List<JSONObject> =
    optJSONArray(name)?.let { array -> (0 until array.length()).mapNotNull { array.optJSONObject(it) } }.orEmpty()

private fun JSONObject.localized(name: String): LocalizedText? = optJSONObject(name)?.let { text ->
    LocalizedText(text.keys().asSequence().associateWith { text.getString(it) })
}

private fun JSONObject.word(name: String): String? = optString(name).ifEmpty { null }

private fun JSONObject.icon(): PluginIcon? = word("icon")?.let(PluginIcon::parse)

/** The More menu entries programs pushed for [session]'s environment, after the schema 2 ones. */
internal fun menuActionsOf(
    values: Map<SurfaceKey, JSONObject>,
    environment: LinuxEnvironment,
    session: Long?,
    plugins: List<InstalledPlugin>,
): List<TerminalPluginAction> = pushedFor(values, MENU, plugins, environment, session).flatMap { pushed ->
    pushed.value.items("entries").mapNotNull { item ->
        val id = item.word("id") ?: return@mapNotNull null
        val title = item.localized("title") ?: return@mapNotNull null
        val opens = item.word("opens")
        TerminalPluginAction(
            plugin = pushed.plugin,
            action = TerminalActionContribution(
                id = id, title = title, script = null, panel = opens, icon = item.icon(),
                kind = item.word("kind")?.let(TerminalActionKind::parse) ?: TerminalActionKind.Action,
                program = true,
            ),
            target = opens?.let(pushed.plugin.manifest::uiTarget),
            pushed = PushedItem(MENU, pushed.session),
        )
    }
}

/**
 * The environment details rows programs pushed that do something when tapped: the ones that
 * open a page, and the ones without a reading, which go back to the program. Rows that only
 * show a reading are [environmentRowsOf]'s.
 */
internal fun environmentActionsOf(
    values: Map<SurfaceKey, JSONObject>,
    environment: LinuxEnvironment,
    plugins: List<InstalledPlugin>,
): List<EnvironmentPluginAction> = pushedFor(values, DETAILS, plugins, environment, null).flatMap { pushed ->
    pushed.value.items("rows").mapNotNull { row ->
        val id = row.word("id") ?: return@mapNotNull null
        val title = row.localized("title") ?: return@mapNotNull null
        val opens = row.word("opens")
        if (opens == null && row.word("text") != null) return@mapNotNull null
        EnvironmentPluginAction(
            plugin = pushed.plugin,
            action = EnvironmentActionContribution(id = id, title = title, script = null, panel = opens, program = true),
            target = opens?.let(pushed.plugin.manifest::uiTarget),
            pushed = PushedItem(DETAILS, null),
        )
    }
}

/** The color schemes programs pushed; the colors key names follow the data file: `foreground`, `background`, `cursor`, `ansi0` to `ansi15`. */
internal fun colorSchemesOf(
    values: Map<SurfaceKey, JSONObject>,
    plugins: List<InstalledPlugin>,
): List<PluginColorSchemeEntry> = pushedAnywhere(values, SCHEMES, plugins).flatMap { pushed ->
    pushed.value.items("schemes").mapNotNull { item ->
        val id = item.word("id") ?: return@mapNotNull null
        val name = item.localized("name") ?: return@mapNotNull null
        val colors = item.optJSONObject("colors")?.let(::readColors) ?: return@mapNotNull null
        PluginColorSchemeEntry(pushed.plugin.id, id, name, colors)
    }
}.distinctBy { it.key }

private const val ANSI_COUNT = 16

private fun readColors(map: JSONObject): PluginTerminalColors? {
    val foreground = color(map.word("foreground")) ?: return null
    val background = color(map.word("background")) ?: return null
    val cursor = if (map.has("cursor")) color(map.word("cursor")) ?: return null else null
    val ansi = (0 until ANSI_COUNT).map { color(map.word("ansi$it")) ?: return null }
    return PluginTerminalColors(foreground, background, cursor, ansi)
}

private fun color(text: String?): Int? {
    val hex = text?.removePrefix("#") ?: return null
    if (hex.length != 6 && hex.length != 8) return null
    val parsed = hex.toLongOrNull(16) ?: return null
    return if (hex.length == 6) (parsed or 0xFF000000L).toInt() else parsed.toInt()
}

private const val MAX_KEY_ROWS = 5
private const val MAX_KEYS_PER_ROW = 14
private const val MAX_KEY_LABEL = 64

/**
 * The key layouts programs pushed. A layout that breaks the data file's caps (rows, keys per
 * row, label length) is left out whole, as an invalid layout file is.
 */
internal fun keyLayoutsOf(
    values: Map<SurfaceKey, JSONObject>,
    plugins: List<InstalledPlugin>,
): List<PluginKeyLayoutEntry> = pushedAnywhere(values, KEYS, plugins).flatMap { pushed ->
    pushed.value.items("layouts").mapNotNull { item ->
        val id = item.word("id") ?: return@mapNotNull null
        val name = item.localized("name") ?: return@mapNotNull null
        val rows = readRows(item.optJSONArray("rows")) ?: return@mapNotNull null
        PluginKeyLayoutEntry(pushed.plugin.id, id, name, rows)
    }
}.distinctBy { it.key }

/**
 * The terminal layouts programs pushed (terminal.layout@1 `layouts`), checked here rather than
 * at the push: the contract only knows a tree is an object, and a tree that cannot be drawn is
 * still offered, with its check, so the person's pick of it falls back and says why (spec 6.3).
 */
internal fun terminalLayoutsOf(
    values: Map<SurfaceKey, JSONObject>,
    plugins: List<InstalledPlugin>,
): List<PluginTerminalLayoutEntry> = pushedAnywhere(values, LAYOUTS, plugins).flatMap { pushed ->
    val contributions = pushed.plugin.manifest.contributions
    val targets = TerminalLayoutTargets((contributions.pages.map { it.id } + contributions.panels.map { it.id }).toSet())
    pushed.value.items("layouts").mapNotNull { item ->
        val id = item.word("id") ?: return@mapNotNull null
        val name = item.localized("name") ?: return@mapNotNull null
        PluginTerminalLayoutEntry(
            TerminalLayoutKey(pushed.plugin.id, id),
            name,
            TerminalLayouts.checkDocument(item.opt("tree"), targets),
            TerminalLayoutSource.Program,
        )
    }
}.distinctBy { it.key }

private fun readRows(array: JSONArray?): List<List<String>>? {
    array ?: return null
    val rows = (0 until array.length()).map { index ->
        val row = array.optJSONArray(index) ?: return null
        if (row.length() > MAX_KEYS_PER_ROW) return null
        (0 until row.length()).map { column ->
            val key = (row.opt(column) as? String)?.trim() ?: return null
            if (key.isEmpty() || key.length > MAX_KEY_LABEL || key.any(Char::isISOControl)) return null
            key
        }
    }.filter { it.isNotEmpty() }
    return rows.takeIf { it.isNotEmpty() && it.size <= MAX_KEY_ROWS }
}

/**
 * The keys programs pushed to append after the selected layout. A text key sends its text; an
 * action or page key opens the page or panel its target names. A key pointing at one of the
 * plugin's actions is left out here: running it needs the action list of the session, which
 * the terminal page matches it with ([PluginExtraKey.spec] stays a page or text key).
 */
internal fun extraKeysOf(
    values: Map<SurfaceKey, JSONObject>,
    environment: LinuxEnvironment,
    plugins: List<InstalledPlugin>,
): List<PluginExtraKey> = pushedFor(values, KEYS, plugins, environment, null).flatMap { pushed ->
    pushed.value.items("additions").mapIndexedNotNull { index, key ->
        val plugin = pushed.plugin
        val spec: ExtraKeySpec
        var target: dev.zerotermux.plugins.PluginUiTarget? = null
        when (key.word("kind")) {
            "text" -> spec = ExtraKeySpec.Text(key.word("text") ?: return@mapIndexedNotNull null)
            "page", "action" -> {
                val page = key.word("target") ?: return@mapIndexedNotNull null
                target = plugin.manifest.uiTarget(page) ?: return@mapIndexedNotNull null
                spec = ExtraKeySpec.Page(page, key.localized("label"), key.icon())
            }
            else -> return@mapIndexedNotNull null
        }
        PluginExtraKey(plugin, "$PUSHED_KEYS_ID", index, spec, target)
    }
}

/** The addition id pushed keys carry in [PluginExtraKey.additionId], which no manifest contribution can use. */
internal const val PUSHED_KEYS_ID = "pushed"

/** The home entries programs pushed, as the same declarations a manifest's `shortcuts` make. */
internal fun homeShortcutsOf(
    values: Map<SurfaceKey, JSONObject>,
    plugin: InstalledPlugin,
): List<ShortcutContribution> = pushedAnywhere(values, HOME, listOf(plugin)).flatMap { pushed ->
    pushed.value.items("entries").mapNotNull { item ->
        ShortcutContribution(
            id = item.word("id") ?: return@mapNotNull null,
            title = item.localized("title") ?: return@mapNotNull null,
            target = item.word("target") ?: return@mapNotNull null,
            icon = item.icon(),
        )
    }
}.distinctBy { it.id }

/** The page or panel a program pushed as [pluginId]'s own settings, which the detail page opens in place of the manifest's. */
internal fun pushedSettingsOpens(values: Map<SurfaceKey, JSONObject>, pluginId: String): String? =
    values.entries.filter { (key, _) -> key.pluginId == pluginId && key.region == PLUGIN_SETTINGS && key.session == null }
        .sortedBy { it.key.environmentId }
        .firstNotNullOfOrNull { it.value.word("opens") }

/** The settings rows programs pushed for the last group of the settings page. */
internal fun pushedSettingsRows(
    values: Map<SurfaceKey, JSONObject>,
    plugins: List<InstalledPlugin>,
): List<PluginSettingsRow> = pushedAnywhere(values, SETTINGS, plugins).flatMap { pushed ->
    pushed.value.items("rows").mapNotNull { row ->
        val id = row.word("id") ?: return@mapNotNull null
        val title = row.localized("title") ?: return@mapNotNull null
        val program = SettingsRowAction.Program(PushedItem(SETTINGS, null), pushed.environmentId)
        when (row.word("kind")?.let(SettingsEntryKind::parse)) {
            SettingsEntryKind.Page ->
                PluginSettingsRow.Page(pushed.plugin, id, title, row.word("opens") ?: return@mapNotNull null, pushed.environmentId)
            SettingsEntryKind.Toggle ->
                PluginSettingsRow.Toggle(pushed.plugin, id, title, row.optBoolean("state"), program)
            SettingsEntryKind.Action -> PluginSettingsRow.Action(pushed.plugin, id, title, program)
            null -> null
        }
    }
}.distinctBy { it.key }
