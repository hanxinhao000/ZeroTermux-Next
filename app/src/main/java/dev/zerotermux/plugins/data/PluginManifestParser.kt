package dev.zerotermux.plugins.data

import java.net.URI
import org.json.JSONArray
import org.json.JSONObject
import dev.zerotermux.plugins.BackgroundTaskContribution
import dev.zerotermux.plugins.ColorSchemeContribution
import dev.zerotermux.plugins.EnvironmentActionContribution
import dev.zerotermux.plugins.ExtraKeysContribution
import dev.zerotermux.plugins.InfoRowContribution
import dev.zerotermux.plugins.LocalizedText
import dev.zerotermux.plugins.ManifestProblem
import dev.zerotermux.plugins.ManifestProblem.Kind
import dev.zerotermux.plugins.PanelContribution
import dev.zerotermux.plugins.PluginCapability
import dev.zerotermux.plugins.PluginContributions
import dev.zerotermux.plugins.PluginManifest
import dev.zerotermux.plugins.PLUGIN_ID
import dev.zerotermux.plugins.PACKAGE_MANAGER_KEYS
import dev.zerotermux.plugins.PluginRequires
import dev.zerotermux.plugins.PluginRunMode
import dev.zerotermux.plugins.RequiredCommand
import dev.zerotermux.plugins.RuntimeContribution
import dev.zerotermux.plugins.ServiceContribution
import dev.zerotermux.plugins.TerminalActionContribution
import dev.zerotermux.plugins.isSemanticVersion

/**
 * Outcome of [parsePluginManifest]: either the validated manifest or every problem found.
 * Parsing never stops at the first error, so one broken manifest reports all of them at once.
 */
internal sealed interface ManifestResult {
    data class Success(val manifest: PluginManifest) : ManifestResult

    /** [problems] lists every validation failure found while reading the document. */
    data class Failure(val problems: List<ManifestProblem>) : ManifestResult

    /**
     * The document asks for a newer app than [appVersionCode]: either `schema` names a
     * manifest format this build does not know, or `minAppVersion` exceeds it. Strict
     * validation is skipped because a newer manifest may use values this build cannot read.
     */
    data class NewerAppRequired(val minAppVersion: Int) : ManifestResult
}

/**
 * Reads the plugin.json text of a `.ztplugin` package into a [PluginManifest] (doc/runtime.md, Plugins).
 * Every rule is checked even after earlier ones fail; the result is [ManifestResult.Failure]
 * with all problems, or [ManifestResult.Success] only when nothing was reported.
 *
 * Required fields: `schema` (must be 2), `id`, `version` (semantic versioning), `minAppVersion`,
 * `name`, `summary`, `description` (each a text object with `en`), `developer`, `license`,
 * `source` (https). `environments` takes os-release words or `termux`; `capabilities` takes
 * only known values; `requires` declares script prerequisites; `contributes` holds the
 * extension points, each contribution needs a unique id and package-relative file paths.
 */
internal fun parsePluginManifest(json: String, appVersionCode: Int): ManifestResult {
    val document = when (val parsed = parseJsonDocument(json)) {
        is JsonDocument.Invalid -> {
            return ManifestResult.Failure(listOf(ManifestProblem(Kind.InvalidJson, "")))
        }
        is JsonDocument.Parsed -> parsed.value
    }
    if (document !is JSONObject) {
        return ManifestResult.Failure(listOf(ManifestProblem(Kind.NotObject, "")))
    }
    // The version check runs before strict validation: a manifest written for a newer
    // app may declare values this build cannot validate, so `schema` and `minAppVersion`
    // decide first whether the manifest is even meant for this app.
    versionGate(document, appVersionCode)?.let { return it }
    val problems = mutableListOf<ManifestProblem>()
    val manifest = readManifest(document, problems)
    return if (problems.isEmpty()) {
        ManifestResult.Success(manifest)
    } else {
        ManifestResult.Failure(problems)
    }
}

private fun readManifest(document: JSONObject, problems: MutableList<ManifestProblem>): PluginManifest {
    readSchema(document, problems)

    val id = readString(document, "id", "id", problems)
    if (id != null && !isPluginId(id)) {
        problems += ManifestProblem(Kind.InvalidId, "id")
    }
    val version = readString(document, "version", "version", problems)
    if (version != null && !isSemanticVersion(version)) {
        problems += ManifestProblem(Kind.InvalidVersion, "version")
    }
    val minAppVersion = readInt(document, "minAppVersion", "minAppVersion", problems)
    val name = readText(document, "name", "name", problems)
    val summary = readText(document, "summary", "summary", problems)
    val description = readText(document, "description", "description", problems)
    val developer = readString(document, "developer", "developer", problems)
    if (developer != null && developer.isBlank()) {
        problems += ManifestProblem(Kind.EmptyValue, "developer")
    }
    val license = readString(document, "license", "license", problems)
    if (license != null && license.isBlank()) {
        problems += ManifestProblem(Kind.EmptyValue, "license")
    }
    val source = readString(document, "source", "source", problems)
    if (source != null && !isHttpsUrl(source)) {
        problems += ManifestProblem(Kind.InvalidSource, "source")
    }
    val feedback = readOptionalString(document, "feedback", "feedback", problems)
    if (feedback != null && !isHttpsUrl(feedback)) {
        problems += ManifestProblem(Kind.InvalidSource, "feedback")
    }

    val contributions = readContributions(document, problems)
    val settings = readOptionalString(document, "settings", "settings", problems)
    if (settings != null && settings !in contributions.panels.map { it.id }) {
        problems += ManifestProblem(Kind.UnknownPanel, "settings")
    }

    return PluginManifest(
        id = id.orEmpty(),
        version = version.orEmpty(),
        minAppVersion = minAppVersion ?: 0,
        name = name,
        summary = summary,
        description = description,
        developer = developer.orEmpty(),
        license = license.orEmpty(),
        sourceUrl = source.orEmpty(),
        feedbackUrl = feedback,
        environments = readEnvironments(document, problems),
        capabilities = readCapabilities(document, problems),
        requires = readRequires(document, problems),
        contributions = contributions,
        settings = settings,
    )
}

/**
 * The lenient pre-check for [parsePluginManifest]: a readable `schema` above the supported
 * version, or a numeric `minAppVersion` above [appVersionCode], means the manifest was
 * written for a newer app. Anything unreadable or absent falls through to strict validation,
 * which reports the field itself.
 */
private fun versionGate(document: JSONObject, appVersionCode: Int): ManifestResult? {
    when (val schema = document.opt("schema")) {
        is Int -> if (schema > SUPPORTED_SCHEMA) return newerAppRequired(document, appVersionCode)
        is Long -> if (schema > SUPPORTED_SCHEMA.toLong()) return newerAppRequired(document, appVersionCode)
        else -> Unit
    }
    val min = document.opt("minAppVersion")
    val declared = when (min) {
        is Int -> min.toLong()
        is Long -> min
        else -> return null
    }
    return if (declared > appVersionCode) {
        ManifestResult.NewerAppRequired(declared.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
    } else {
        null
    }
}

/** The app version a manifest asks for when the gate fires on `schema`: the higher of its declared minAppVersion and just above this app. */
private fun newerAppRequired(document: JSONObject, appVersionCode: Int): ManifestResult {
    val declared = (document.opt("minAppVersion") as? Number)?.toLong() ?: 0L
    val needed = maxOf(declared, appVersionCode.toLong() + 1)
        .coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    return ManifestResult.NewerAppRequired(needed)
}

private fun readSchema(document: JSONObject, problems: MutableList<ManifestProblem>) {
    if (!isPresent(document, "schema")) {
        problems += ManifestProblem(Kind.MissingField, "schema")
        return
    }
    when (val value = document.opt("schema")) {
        is Int -> if (value != SUPPORTED_SCHEMA) problems += ManifestProblem(Kind.UnsupportedSchema, "schema")
        is Long -> if (value != SUPPORTED_SCHEMA.toLong()) problems += ManifestProblem(Kind.UnsupportedSchema, "schema")
        else -> problems += ManifestProblem(Kind.WrongType, "schema")
    }
}

/**
 * Whether [json] is a plugin.json written for manifest schema 1 — the installed-plugin scan
 * uses it to mark schema-1 installs as needing an update rather than reporting them tampered.
 */
internal fun isSchemaOneManifest(json: String): Boolean {
    val document = (parseJsonDocument(json) as? JsonDocument.Parsed)?.value as? JSONObject
        ?: return false
    return when (val schema = document.opt("schema")) {
        is Int -> schema == 1
        is Long -> schema == 1L
        else -> false
    }
}

/**
 * `environments` is an array of os-release words — an `ID` or `ID_LIKE` value, or the
 * literal `termux` — lowercased for matching; any non-blank string is accepted because the
 * set of distributions is open-ended.
 */
private fun readEnvironments(
    document: JSONObject,
    problems: MutableList<ManifestProblem>,
): Set<String>? {
    if (!isPresent(document, "environments")) return null
    val value = document.opt("environments")
    if (value !is JSONArray) {
        problems += ManifestProblem(Kind.WrongType, "environments")
        return null
    }
    val environments = mutableSetOf<String>()
    for (i in 0 until value.length()) {
        val path = "environments[$i]"
        when (val item = value.opt(i)) {
            is String -> {
                val word = item.trim().lowercase()
                if (word.isEmpty()) {
                    problems += ManifestProblem(Kind.EmptyValue, path)
                } else {
                    environments += word
                }
            }
            else -> problems += ManifestProblem(Kind.WrongType, path)
        }
    }
    return environments
}

/** The optional `requires` object: `root` plus the `commands` scripts need. */
private fun readRequires(
    document: JSONObject,
    problems: MutableList<ManifestProblem>,
): PluginRequires {
    if (!isPresent(document, "requires")) return PluginRequires()
    val value = document.opt("requires")
    if (value !is JSONObject) {
        problems += ManifestProblem(Kind.WrongType, "requires")
        return PluginRequires()
    }
    val root = when {
        !isPresent(value, "root") -> false
        value.opt("root") is Boolean -> value.optBoolean("root")
        else -> {
            problems += ManifestProblem(Kind.WrongType, "requires.root")
            false
        }
    }
    return PluginRequires(root = root, commands = readRequiredCommands(value, problems))
}

private fun readRequiredCommands(
    requires: JSONObject,
    problems: MutableList<ManifestProblem>,
): List<RequiredCommand> {
    if (!isPresent(requires, "commands")) return emptyList()
    val array = requires.opt("commands")
    if (array !is JSONArray) {
        problems += ManifestProblem(Kind.WrongType, "requires.commands")
        return emptyList()
    }
    return (0 until array.length()).mapNotNull { i ->
        val path = "requires.commands[$i]"
        val item = array.opt(i)
        if (item !is JSONObject) {
            problems += ManifestProblem(Kind.WrongType, path)
            return@mapNotNull null
        }
        val name = readString(item, "name", "$path.name", problems)
        if (name != null && name.isBlank()) {
            problems += ManifestProblem(Kind.EmptyValue, "$path.name")
        }
        if (!isPresent(item, "packages")) {
            problems += ManifestProblem(Kind.MissingField, "$path.packages")
            return@mapNotNull null
        }
        val packagesValue = item.opt("packages")
        if (packagesValue !is JSONObject) {
            problems += ManifestProblem(Kind.WrongType, "$path.packages")
            return@mapNotNull null
        }
        val packages = linkedMapOf<String, String>()
        val keys = packagesValue.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            val packagePath = "$path.packages.$key"
            if (key !in PACKAGE_MANAGER_KEYS) {
                problems += ManifestProblem(Kind.UnknownValue, packagePath)
                continue
            }
            when (val pkg = packagesValue.opt(key)) {
                is String -> if (pkg.isBlank()) {
                    problems += ManifestProblem(Kind.EmptyValue, packagePath)
                } else {
                    packages[key] = pkg
                }
                else -> problems += ManifestProblem(Kind.WrongType, packagePath)
            }
        }
        RequiredCommand(name = name.orEmpty(), packages = packages)
    }
}

private fun readCapabilities(
    document: JSONObject,
    problems: MutableList<ManifestProblem>,
): Set<PluginCapability> {
    if (!isPresent(document, "capabilities")) return emptySet()
    val value = document.opt("capabilities")
    if (value !is JSONArray) {
        problems += ManifestProblem(Kind.WrongType, "capabilities")
        return emptySet()
    }
    val capabilities = mutableSetOf<PluginCapability>()
    for (i in 0 until value.length()) {
        val path = "capabilities[$i]"
        when (val item = value.opt(i)) {
            is String -> {
                val capability = CAPABILITIES[item]
                if (capability == null) {
                    problems += ManifestProblem(Kind.UnknownValue, path)
                } else {
                    capabilities += capability
                }
            }
            else -> problems += ManifestProblem(Kind.WrongType, path)
        }
    }
    return capabilities
}

private fun readContributions(document: JSONObject, problems: MutableList<ManifestProblem>): PluginContributions {
    if (!isPresent(document, "contributes")) return PluginContributions()
    val value = document.opt("contributes")
    if (value !is JSONObject) {
        problems += ManifestProblem(Kind.WrongType, "contributes")
        return PluginContributions()
    }
    val panels = readPanels(value, problems)
    val panelIds = panels.map { it.id }.filter { it.isNotEmpty() }.toSet()
    return PluginContributions(
        colorSchemes = readColorSchemes(value, problems),
        extraKeys = readExtraKeys(value, problems),
        terminalActions = readTerminalActions(value, panelIds, problems),
        environmentActions = readEnvironmentActions(value, panelIds, problems),
        panels = panels,
        infoRows = readInfoRows(value, problems),
        runtimes = readRuntimes(value, problems),
        backgroundTasks = readBackgroundTasks(value, problems),
        services = readServices(value, problems),
    )
}

private fun readContributionArray(
    contributes: JSONObject,
    key: String,
    problems: MutableList<ManifestProblem>,
): JSONArray? {
    if (!isPresent(contributes, key)) return null
    val value = contributes.opt(key)
    if (value !is JSONArray) {
        problems += ManifestProblem(Kind.WrongType, "contributes.$key")
        return null
    }
    return value
}

private fun itemAt(array: JSONArray, index: Int, path: String, problems: MutableList<ManifestProblem>): JSONObject? {
    val item = array.opt(index)
    if (item !is JSONObject) {
        problems += ManifestProblem(Kind.WrongType, path)
        return null
    }
    return item
}

private fun readContributionId(
    item: JSONObject,
    path: String,
    seen: MutableSet<String>,
    problems: MutableList<ManifestProblem>,
): String {
    val idPath = "$path.id"
    val id = readString(item, "id", idPath, problems) ?: return ""
    if (!CONTRIBUTION_ID.matches(id)) {
        problems += ManifestProblem(Kind.InvalidId, idPath)
    } else if (!seen.add(id)) {
        problems += ManifestProblem(Kind.DuplicateId, idPath)
    }
    return id
}

private fun readColorSchemes(contributes: JSONObject, problems: MutableList<ManifestProblem>): List<ColorSchemeContribution> {
    val array = readContributionArray(contributes, "colorSchemes", problems) ?: return emptyList()
    val seen = mutableSetOf<String>()
    return (0 until array.length()).mapNotNull { i ->
        val path = "contributes.colorSchemes[$i]"
        val item = itemAt(array, i, path, problems) ?: return@mapNotNull null
        ColorSchemeContribution(
            id = readContributionId(item, path, seen, problems),
            name = readText(item, "name", "$path.name", problems),
            file = readPath(item, "file", "$path.file", problems),
        )
    }
}

private fun readExtraKeys(contributes: JSONObject, problems: MutableList<ManifestProblem>): List<ExtraKeysContribution> {
    val array = readContributionArray(contributes, "extraKeys", problems) ?: return emptyList()
    val seen = mutableSetOf<String>()
    return (0 until array.length()).mapNotNull { i ->
        val path = "contributes.extraKeys[$i]"
        val item = itemAt(array, i, path, problems) ?: return@mapNotNull null
        ExtraKeysContribution(
            id = readContributionId(item, path, seen, problems),
            name = readText(item, "name", "$path.name", problems),
            file = readPath(item, "file", "$path.file", problems),
        )
    }
}

private fun readTerminalActions(
    contributes: JSONObject,
    panelIds: Set<String>,
    problems: MutableList<ManifestProblem>,
): List<TerminalActionContribution> {
    val array = readContributionArray(contributes, "terminalActions", problems) ?: return emptyList()
    val seen = mutableSetOf<String>()
    return (0 until array.length()).mapNotNull { i ->
        val path = "contributes.terminalActions[$i]"
        val item = itemAt(array, i, path, problems) ?: return@mapNotNull null
        val script = readOptionalPath(item, "script", "$path.script", problems)
        val panel = readOptionalString(item, "panel", "$path.panel", problems)
        if (script == null && panel == null) {
            problems += ManifestProblem(Kind.NoAction, path)
        }
        if (script != null && panel != null) {
            problems += ManifestProblem(Kind.ConflictingAction, path)
        }
        if (panel != null && panel !in panelIds) {
            problems += ManifestProblem(Kind.UnknownPanel, "$path.panel")
        }
        TerminalActionContribution(
            id = readContributionId(item, path, seen, problems),
            title = readText(item, "title", "$path.title", problems),
            script = script,
            panel = panel,
            run = readRunMode(item, "$path.run", problems),
        )
    }
}

private fun readEnvironmentActions(
    contributes: JSONObject,
    panelIds: Set<String>,
    problems: MutableList<ManifestProblem>,
): List<EnvironmentActionContribution> {
    val array = readContributionArray(contributes, "environmentActions", problems) ?: return emptyList()
    val seen = mutableSetOf<String>()
    return (0 until array.length()).mapNotNull { i ->
        val path = "contributes.environmentActions[$i]"
        val item = itemAt(array, i, path, problems) ?: return@mapNotNull null
        val script = readOptionalPath(item, "script", "$path.script", problems)
        val panel = readOptionalString(item, "panel", "$path.panel", problems)
        if (script == null && panel == null) {
            problems += ManifestProblem(Kind.NoAction, path)
        }
        if (script != null && panel != null) {
            problems += ManifestProblem(Kind.ConflictingAction, path)
        }
        if (panel != null && panel !in panelIds) {
            problems += ManifestProblem(Kind.UnknownPanel, "$path.panel")
        }
        val runValue = readOptionalString(item, "run", "$path.run", problems)
        val run = runValue?.let {
            PluginRunMode.parse(it) ?: run {
                problems += ManifestProblem(Kind.UnknownValue, "$path.run")
                null
            }
        }
        EnvironmentActionContribution(
            id = readContributionId(item, path, seen, problems),
            title = readText(item, "title", "$path.title", problems),
            script = script,
            panel = panel,
            run = run,
        )
    }
}

private fun readPanels(contributes: JSONObject, problems: MutableList<ManifestProblem>): List<PanelContribution> {
    val array = readContributionArray(contributes, "panels", problems) ?: return emptyList()
    val seen = mutableSetOf<String>()
    return (0 until array.length()).mapNotNull { i ->
        val path = "contributes.panels[$i]"
        val item = itemAt(array, i, path, problems) ?: return@mapNotNull null
        PanelContribution(
            id = readContributionId(item, path, seen, problems),
            title = readText(item, "title", "$path.title", problems),
            schema = readPath(item, "schema", "$path.schema", problems),
            script = readPath(item, "script", "$path.script", problems),
            run = readRunMode(item, "$path.run", problems),
        )
    }
}

private fun readInfoRows(contributes: JSONObject, problems: MutableList<ManifestProblem>): List<InfoRowContribution> {
    val array = readContributionArray(contributes, "infoRows", problems) ?: return emptyList()
    val seen = mutableSetOf<String>()
    return (0 until array.length()).mapNotNull { i ->
        val path = "contributes.infoRows[$i]"
        val item = itemAt(array, i, path, problems) ?: return@mapNotNull null
        InfoRowContribution(
            id = readContributionId(item, path, seen, problems),
            label = readText(item, "label", "$path.label", problems),
            script = readPath(item, "script", "$path.script", problems),
        )
    }
}

private fun readRuntimes(contributes: JSONObject, problems: MutableList<ManifestProblem>): List<RuntimeContribution> {
    val array = readContributionArray(contributes, "runtimes", problems) ?: return emptyList()
    val seen = mutableSetOf<String>()
    return (0 until array.length()).mapNotNull { i ->
        val path = "contributes.runtimes[$i]"
        val item = itemAt(array, i, path, problems) ?: return@mapNotNull null
        RuntimeContribution(
            id = readContributionId(item, path, seen, problems),
            name = readText(item, "name", "$path.name", problems),
            create = readPath(item, "create", "$path.create", problems),
            start = readPath(item, "start", "$path.start", problems),
            stop = readPath(item, "stop", "$path.stop", problems),
            status = readPath(item, "status", "$path.status", problems),
        )
    }
}

private fun readBackgroundTasks(
    contributes: JSONObject,
    problems: MutableList<ManifestProblem>,
): List<BackgroundTaskContribution> {
    val array = readContributionArray(contributes, "backgroundTasks", problems) ?: return emptyList()
    val seen = mutableSetOf<String>()
    return (0 until array.length()).mapNotNull { i ->
        val path = "contributes.backgroundTasks[$i]"
        val item = itemAt(array, i, path, problems) ?: return@mapNotNull null
        val everyMinutes = readInt(item, "everyMinutes", "$path.everyMinutes", problems)
        if (everyMinutes != null && everyMinutes < MIN_BACKGROUND_MINUTES) {
            problems += ManifestProblem(Kind.InvalidInterval, "$path.everyMinutes")
        }
        BackgroundTaskContribution(
            id = readContributionId(item, path, seen, problems),
            title = readText(item, "title", "$path.title", problems),
            script = readPath(item, "script", "$path.script", problems),
            everyMinutes = everyMinutes ?: 0,
        )
    }
}

private fun readServices(contributes: JSONObject, problems: MutableList<ManifestProblem>): List<ServiceContribution> {
    val array = readContributionArray(contributes, "services", problems) ?: return emptyList()
    val seen = mutableSetOf<String>()
    return (0 until array.length()).mapNotNull { i ->
        val path = "contributes.services[$i]"
        val item = itemAt(array, i, path, problems) ?: return@mapNotNull null
        ServiceContribution(
            id = readContributionId(item, path, seen, problems),
            name = readText(item, "name", "$path.name", problems),
            script = readPath(item, "script", "$path.script", problems),
        )
    }
}

private fun readString(
    parent: JSONObject,
    key: String,
    path: String,
    problems: MutableList<ManifestProblem>,
): String? {
    if (!isPresent(parent, key)) {
        problems += ManifestProblem(Kind.MissingField, path)
        return null
    }
    val value = parent.opt(key)
    if (value !is String) {
        problems += ManifestProblem(Kind.WrongType, path)
        return null
    }
    return value
}

private fun readInt(
    parent: JSONObject,
    key: String,
    path: String,
    problems: MutableList<ManifestProblem>,
): Int? {
    if (!isPresent(parent, key)) {
        problems += ManifestProblem(Kind.MissingField, path)
        return null
    }
    val result = when (val value = parent.opt(key)) {
        is Int -> value
        is Long -> value.takeIf { it >= Int.MIN_VALUE && it <= Int.MAX_VALUE }?.toInt()
        else -> null
    }
    if (result == null) problems += ManifestProblem(Kind.WrongType, path)
    return result
}

/**
 * A text object maps BCP 47 language tags to strings; every value must be a string and a
 * non-blank `en` (any letter case) is required — it is the fallback every other tag drops to.
 */
private fun readText(
    parent: JSONObject,
    key: String,
    path: String,
    problems: MutableList<ManifestProblem>,
): LocalizedText {
    if (!isPresent(parent, key)) {
        problems += ManifestProblem(Kind.MissingField, path)
        return LocalizedText(emptyMap())
    }
    val value = parent.opt(key)
    if (value !is JSONObject) {
        problems += ManifestProblem(Kind.WrongType, path)
        return LocalizedText(emptyMap())
    }
    val texts = linkedMapOf<String, String>()
    val keys = value.keys()
    while (keys.hasNext()) {
        val tag = keys.next()
        if (tag.isBlank()) {
            problems += ManifestProblem(Kind.WrongType, path)
            continue
        }
        val text = value.opt(tag)
        if (text !is String) {
            problems += ManifestProblem(Kind.WrongType, "$path.$tag")
        } else {
            texts[tag] = text
        }
    }
    val en = texts.entries.firstOrNull { it.key.equals("en", ignoreCase = true) }?.value
    if (en.isNullOrBlank()) {
        problems += ManifestProblem(Kind.InvalidText, "$path.en")
    }
    return LocalizedText(texts)
}

private fun readPath(
    parent: JSONObject,
    key: String,
    path: String,
    problems: MutableList<ManifestProblem>,
): String {
    val value = readString(parent, key, path, problems) ?: return ""
    if (!isPackagePath(value)) problems += ManifestProblem(Kind.InvalidPath, path)
    return value
}

private fun readOptionalPath(
    parent: JSONObject,
    key: String,
    path: String,
    problems: MutableList<ManifestProblem>,
): String? {
    if (!isPresent(parent, key)) return null
    val value = parent.opt(key)
    if (value !is String) {
        problems += ManifestProblem(Kind.WrongType, path)
        return null
    }
    if (!isPackagePath(value)) problems += ManifestProblem(Kind.InvalidPath, path)
    return value
}

/** `run` is "background" or "session"; absent means background, anything else is reported. */
private fun readRunMode(
    parent: JSONObject,
    path: String,
    problems: MutableList<ManifestProblem>,
): PluginRunMode {
    if (!isPresent(parent, "run")) return PluginRunMode.Background
    return when (val value = parent.opt("run")) {
        "background" -> PluginRunMode.Background
        "session" -> PluginRunMode.Session
        else -> {
            problems += ManifestProblem(Kind.UnknownValue, path)
            PluginRunMode.Background
        }
    }
}

private fun readOptionalString(
    parent: JSONObject,
    key: String,
    path: String,
    problems: MutableList<ManifestProblem>,
): String? {
    if (!isPresent(parent, key)) return null
    val value = parent.opt(key)
    if (value !is String) {
        problems += ManifestProblem(Kind.WrongType, path)
        return null
    }
    return value
}

private fun isPresent(obj: JSONObject, key: String): Boolean {
    if (!obj.has(key)) return false
    val value = obj.opt(key)
    return value != null && value != JSONObject.NULL
}

private fun isPluginId(id: String): Boolean = PLUGIN_ID.matches(id) && '.' in id

/**
 * File references stay inside the package: relative paths with no absolute form, no `..`,
 * `.` or empty segments and no backslashes — the same containment rule zip entries follow.
 */
private fun isPackagePath(path: String): Boolean {
    if (path.isBlank() || path.startsWith("/") || '\\' in path) return false
    return path.split('/').all { it.isNotEmpty() && it != "." && it != ".." }
}

private fun isHttpsUrl(value: String): Boolean = try {
    val uri = URI(value)
    "https".equals(uri.scheme, ignoreCase = true) && !uri.host.isNullOrBlank()
} catch (e: Exception) {
    false
}

private val CONTRIBUTION_ID = Regex("[a-z0-9_-]{1,100}")
private const val MIN_BACKGROUND_MINUTES = 15
private const val SUPPORTED_SCHEMA = 2

private val CAPABILITIES = mapOf(
    "network" to PluginCapability.Network,
    "modify-files" to PluginCapability.ModifyFiles,
    "background" to PluginCapability.Background,
)
