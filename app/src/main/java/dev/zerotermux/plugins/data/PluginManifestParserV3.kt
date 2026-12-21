package dev.zerotermux.plugins.data

import dev.zerotermux.plugins.CONTRIBUTION_ID
import dev.zerotermux.plugins.ExtraKeySpec
import dev.zerotermux.plugins.InterceptDeclaration
import dev.zerotermux.plugins.InterceptEngine
import dev.zerotermux.plugins.InterceptPhase
import dev.zerotermux.plugins.LocalizedText
import dev.zerotermux.plugins.ManifestProblem
import dev.zerotermux.plugins.ManifestProblem.Kind
import dev.zerotermux.plugins.PluginCapability
import dev.zerotermux.plugins.PluginIcon
import dev.zerotermux.plugins.PluginManifest
import dev.zerotermux.plugins.PluginRunMode
import dev.zerotermux.plugins.ProgramContribution
import dev.zerotermux.plugins.SCHEMA3_MIN_APP_VERSION
import dev.zerotermux.plugins.Schema3Capability
import dev.zerotermux.plugins.SettingsEntryContribution
import dev.zerotermux.plugins.SettingsEntryKind
import dev.zerotermux.plugins.TerminalAction
import dev.zerotermux.common.DecorationPattern
import dev.zerotermux.plugins.TerminalDecorationRule
import dev.zerotermux.plugins.TerminalGestureBinding
import dev.zerotermux.plugins.TerminalGesturesContribution
import dev.zerotermux.plugins.TerminalKeyBinding
import dev.zerotermux.plugins.TerminalKeyboardContribution
import dev.zerotermux.plugins.TerminalLayoutContribution
import dev.zerotermux.plugins.TerminalToolbarAdd
import dev.zerotermux.plugins.TerminalToolbarContribution
import dev.zerotermux.plugins.TerminalToolbarMove
import dev.zerotermux.plugins.host.HostCapability
import dev.zerotermux.plugins.region.RegionBehavior
import dev.zerotermux.plugins.region.RegionCategory
import dev.zerotermux.plugins.region.RegionContracts
import dev.zerotermux.plugins.region.RegionDeclaration
import dev.zerotermux.plugins.region.RegionDeclarationProblem
import dev.zerotermux.plugins.region.RegionId
import dev.zerotermux.plugins.region.RegionOrder
import dev.zerotermux.plugins.region.RegionSource
import dev.zerotermux.plugins.region.problemWith
import org.json.JSONArray
import org.json.JSONObject
import java.util.regex.PatternSyntaxException

/**
 * Reads plugin.json by its `schema`: 3 goes to [parsePluginManifestV3], everything else to the
 * frozen schema 2 parser, which also answers for schema 1 and for schemas newer than this app.
 */
internal fun readPluginManifest(json: String, appVersionCode: Int): ManifestResult {
    val document = (parseJsonDocument(json) as? JsonDocument.Parsed)?.value as? JSONObject
    return if (document != null && integerSchema(document) == 3L) {
        parsePluginManifestV3(json, appVersionCode)
    } else {
        parsePluginManifest(json, appVersionCode)
    }
}

/**
 * The `schema` value when it is a JSON integer; `3.0` and `3.5` are not versions, so they read as
 * null here and the schema 2 parser reports them as a wrong type, as it does for any non-integer.
 */
private fun integerSchema(document: JSONObject): Long? = when (val value = document.opt("schema")) {
    is Int -> value.toLong()
    is Long -> value
    else -> null
}

/**
 * The schema 3 front end (protocol spec 1.1-1.7). It inherits every schema 2 rule by handing
 * the schema 2 parser a view of the document with the schema 3 additions taken out and each
 * `program: true` handler replaced by a placeholder script, so both fronts produce the same
 * [PluginManifest] and report the same problems at the same paths. Everything schema 3 adds is
 * read and checked here, and unknown keys at any level are rejected.
 */
internal fun parsePluginManifestV3(json: String, appVersionCode: Int): ManifestResult {
    val document = when (val parsed = parseJsonDocument(json)) {
        is JsonDocument.Invalid -> return ManifestResult.Failure(listOf(ManifestProblem(Kind.InvalidJson, "")))
        is JsonDocument.Parsed -> parsed.value
    }
    if (document !is JSONObject) return ManifestResult.Failure(listOf(ManifestProblem(Kind.NotObject, "")))
    if (integerSchema(document) != 3L) {
        return ManifestResult.Failure(listOf(ManifestProblem(Kind.UnsupportedSchema, "schema")))
    }
    val declaredMin = (document.opt("minAppVersion") as? Number)?.toLong()
    if (declaredMin != null && declaredMin > appVersionCode) {
        return ManifestResult.NewerAppRequired(declaredMin.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
    }
    val reader = V3Reader(document)
    return reader.read(appVersionCode)
}

private const val PLACEHOLDER_SCRIPT = "program/placeholder.sh"

private val TOP_KEYS = setOf(
    "schema", "id", "version", "minAppVersion", "name", "summary", "description", "developer", "license",
    "source", "feedback", "icon", "environments", "capabilities", "dependencies", "exports", "requires",
    "contributes", "settings", "intercepts",
)

/** Keys of each schema 2 contribution list's items, plus `program` where a script may be replaced. */
private val ITEM_KEYS = mapOf(
    "colorSchemes" to setOf("id", "name", "file", "script", "program"),
    "extraKeys" to setOf("id", "name", "file", "script", "program"),
    "terminalActions" to setOf("id", "title", "script", "program", "panel", "run", "icon", "kind"),
    "environmentActions" to setOf("id", "title", "script", "program", "panel", "run"),
    "panels" to setOf("id", "title", "schema", "script", "program", "run", "info"),
    "pages" to setOf("id", "title", "file", "script", "program", "run", "info"),
    "infoRows" to setOf("id", "label", "script", "program"),
    "runtimes" to setOf("id", "name", "create", "start", "stop", "status"),
    "backgroundTasks" to setOf("id", "title", "script", "everyMinutes"),
    "services" to setOf("id", "name", "script"),
    "mcpTools" to setOf("id", "name", "description", "inputSchema", "script", "program", "permission"),
    "shortcuts" to setOf("id", "title", "target", "icon"),
    "onBoot" to setOf("id", "title", "script"),
    "secrets" to setOf("name", "description"),
)

private val NEW_CONTRIBUTES_KEYS = setOf(
    "program", "settingsEntries", "terminalLayouts", "terminalGestures", "terminalKeyboard",
    "terminalToolbar", "terminalDecorations",
)
private val OLD_CONTRIBUTES_KEYS = ITEM_KEYS.keys + setOf("extraKeyAdditions", "terminalStatus")

/** Lists whose items may use `program: true` instead of `script`, and whether `script` is then mandatory. */
private val PROGRAM_LISTS = mapOf(
    "colorSchemes" to false,
    "extraKeys" to false,
    "terminalActions" to false,
    "environmentActions" to false,
    "panels" to true,
    "pages" to true,
    "infoRows" to true,
    "mcpTools" to true,
)

/** Static contributes keys that stand for data the app reads itself, per surface region name. */
private val STATIC_KEYS = mapOf(
    "terminal.menu" to listOf("terminalActions"),
    "terminal.keys" to listOf("extraKeys", "extraKeyAdditions"),
    "terminal.status" to listOf("terminalStatus"),
    "terminal.colorScheme" to listOf("colorSchemes"),
    "environment.details" to listOf("infoRows", "environmentActions"),
    "home.entries" to listOf("shortcuts"),
    "settings.entries" to listOf("settingsEntries"),
    "terminal.layout" to listOf("terminalLayouts"),
    "terminal.gesture" to listOf("terminalGestures"),
    "terminal.keyboard" to listOf("terminalKeyboard"),
    "terminal.toolbar" to listOf("terminalToolbar"),
    "terminal.decorations" to listOf("terminalDecorations"),
)

/** New static key to the region it needs declared in `intercepts` (1.4). */
private val KEY_REGIONS = mapOf(
    "settingsEntries" to "settings.entries",
    "terminalLayouts" to "terminal.layout",
    "terminalGestures" to "terminal.gesture",
    "terminalKeyboard" to "terminal.keyboard",
    "terminalToolbar" to "terminal.toolbar",
    "terminalDecorations" to "terminal.decorations",
)

private const val MAX_ACTIVATIONS = 16
private const val MAX_SETTINGS_ENTRIES = 16
private const val MAX_TOOLBAR_ADDS = 8
private const val MAX_DECORATIONS = 32
private const val MAX_PATTERN = 256
private const val MAX_WORD_CHARACTERS = 32
private const val MAX_SEND_TEXT = 1024

private val GESTURES = setOf(
    "tap", "double-tap", "long-press", "swipe-left", "swipe-right", "swipe-up", "swipe-down", "pinch",
)
private val HOST_COMMANDS = setOf(
    "paste", "new-session", "switch-session", "toggle-keyboard", "font-larger", "font-smaller",
)
private val DECORATION_MATCHES = setOf("pattern", "osc8-link", "prompt")
private val DECORATION_STYLES = setOf("link", "highlight", "underline", "marker")
private val KEY_SYNTAX = Regex(
    "((ctrl|alt|shift|meta)\\+)*([a-z0-9]|enter|tab|esc|backspace|delete|up|down|left|right|home|end|" +
        "pageup|pagedown|f([1-9]|1[0-2])|volume-up|volume-down)",
)

private class V3Reader(private val document: JSONObject) {
    private val problems = mutableListOf<ManifestProblem>()
    private val contributes: JSONObject? = document.opt("contributes") as? JSONObject
    private val catalog = RegionContracts.catalog

    /** Item indexes that use `program: true`, per contributes list. */
    private val programIndexes = mutableMapOf<String, MutableSet<Int>>()
    private val programExtraKeys = mutableMapOf<Int, MutableSet<Int>>()
    private val programExports = mutableSetOf<Int>()
    private val programUsePaths = mutableListOf<String>()
    private var schema3Capabilities = emptySet<Schema3Capability>()
    private var intercepts = emptyList<InterceptDeclaration>()
    private var hasProgram = false

    private fun add(kind: Kind, path: String) {
        problems += ManifestProblem(kind, path)
    }

    fun read(appVersionCode: Int): ManifestResult {
        val min = (document.opt("minAppVersion") as? Number)?.toLong()
        if (min != null && min < SCHEMA3_MIN_APP_VERSION) add(Kind.MinAppVersionTooLow, "minAppVersion")
        checkKnownKeys()
        val capabilityWords = readCapabilityWords()
        val view = buildView()
        val exportExtras = readExportExtras()
        hasProgram = contributes?.let { present(it, "program") && it.opt("program") is JSONObject } == true
        val uiIds = uiIds()
        intercepts = readIntercepts()
        val program = readProgram()
        val settingsEntries = readSettingsEntries(uiIds)
        val layouts = readLayouts()
        val gestures = readGestures(uiIds)
        val keyboard = readKeyboard(uiIds)
        val toolbar = readToolbar(uiIds)
        val decorations = readDecorations(uiIds)
        checkSecretsCapability()
        checkEngineLicense()
        if (!hasProgram) programUsePaths.forEach { add(Kind.ProgramRequired, it) }
        requireDeclared(settingsEntries.isNotEmpty(), "settingsEntries")
        requireDeclared(layouts.isNotEmpty(), "terminalLayouts")
        requireDeclared(gestures != null, "terminalGestures")
        requireDeclared(keyboard != null, "terminalKeyboard")
        requireDeclared(toolbar != null, "terminalToolbar")
        requireDeclared(decorations.isNotEmpty(), "terminalDecorations")

        // The schema 2 parser reads the view; its problems join ours, its manifest gets the additions.
        return when (val inner = parsePluginManifest(view.toString(), appVersionCode)) {
            is ManifestResult.NewerAppRequired -> inner
            is ManifestResult.Failure -> ManifestResult.Failure(problems + inner.problems)
            is ManifestResult.Success -> {
                if (problems.isNotEmpty()) return ManifestResult.Failure(problems)
                val manifest = withProgramFlags(inner.manifest)
                ManifestResult.Success(
                    manifest.copy(
                        schema = 3,
                        intercepts = intercepts,
                        schema3Capabilities = schema3Capabilities,
                        capabilities = capabilityWords.legacy,
                        modifyEnvironment = capabilityWords.modifyEnvironment,
                        hostCapabilities = capabilityWords.host,
                        exports = manifest.exports.mapIndexed { i, op ->
                            val extra = exportExtras.getOrNull(i)
                            op.copy(
                                program = i in programExports,
                                script = if (i in programExports) "" else op.script,
                                description = extra?.description,
                                inputSchema = extra?.inputSchema,
                                outputSchema = extra?.outputSchema,
                            )
                        },
                        contributions = manifest.contributions.copy(
                            program = program,
                            settingsEntries = settingsEntries,
                            terminalLayouts = layouts,
                            terminalGestures = gestures,
                            terminalKeyboard = keyboard,
                            terminalToolbar = toolbar,
                            terminalDecorations = decorations,
                        ),
                    ),
                )
            }
        }
    }

    // region: keys

    private fun unknown(obj: JSONObject, allowed: Set<String>, path: String) {
        for (key in obj.keys()) {
            if (key !in allowed) add(Kind.UnknownKey, if (path.isEmpty()) key else "$path.$key")
        }
    }

    private fun objects(parent: JSONObject, key: String, path: String): List<Pair<JSONObject, String>> {
        val array = parent.opt(key) as? JSONArray ?: return emptyList()
        return (0 until array.length()).mapNotNull { i ->
            (array.opt(i) as? JSONObject)?.let { it to "$path[$i]" }
        }
    }

    private fun checkKnownKeys() {
        unknown(document, TOP_KEYS, "")
        objects(document, "dependencies", "dependencies").forEach { (o, p) -> unknown(o, setOf("id", "minVersion"), p) }
        objects(document, "exports", "exports").forEach { (o, p) ->
            unknown(o, setOf("id", "script", "program", "description", "inputSchema", "outputSchema"), p)
        }
        (document.opt("requires") as? JSONObject)?.let { requires ->
            unknown(requires, setOf("root", "commands"), "requires")
            objects(requires, "commands", "requires.commands").forEach { (o, p) -> unknown(o, setOf("name", "packages"), p) }
        }
        val c = contributes ?: return
        for (key in c.keys()) {
            if (key == "hooks") {
                add(Kind.ReplacedInSchema3, "contributes.hooks")
            } else if (key !in OLD_CONTRIBUTES_KEYS && key !in NEW_CONTRIBUTES_KEYS) {
                add(Kind.UnknownKey, "contributes.$key")
            }
        }
        for ((key, allowed) in ITEM_KEYS) {
            objects(c, key, "contributes.$key").forEach { (o, p) -> unknown(o, allowed, p) }
        }
        objects(c, "extraKeyAdditions", "contributes.extraKeyAdditions").forEach { (o, p) ->
            unknown(o, setOf("id", "name", "keys"), p)
            objects(o, "keys", "$p.keys").forEach { (k, kp) ->
                val allowed = when (k.opt("type")) {
                    "text" -> setOf("type", "text")
                    "script" -> setOf("type", "script", "program", "label", "icon", "run")
                    "page" -> setOf("type", "page", "label", "icon")
                    else -> null
                }
                if (allowed != null) unknown(k, allowed, kp)
            }
        }
        (c.opt("terminalStatus") as? JSONObject)?.let { unknown(it, setOf("script"), "contributes.terminalStatus") }
    }

    // endregion

    // region: capabilities

    private class CapabilityWords(
        val legacy: Set<PluginCapability>,
        val modifyEnvironment: Boolean,
        val host: Set<HostCapability>,
    )

    /**
     * Sorts the declared words into the schema 2 sets and the schema 3 set. The view the schema 2
     * parser reads has the schema 3 words swapped for a known one so indexes in problem paths
     * stay right; the sets built here replace what it derives from that view.
     */
    private fun readCapabilityWords(): CapabilityWords {
        val array = document.opt("capabilities") as? JSONArray
        val legacy = mutableSetOf<PluginCapability>()
        val host = mutableSetOf<HostCapability>()
        val extra = mutableSetOf<Schema3Capability>()
        var modify = false
        if (array != null) {
            for (i in 0 until array.length()) {
                val word = array.opt(i) as? String ?: continue
                val new = Schema3Capability.parse(word)
                when {
                    new != null -> extra += new
                    word == "network" -> legacy += PluginCapability.Network
                    word == "modify-files" -> legacy += PluginCapability.ModifyFiles
                    word == "background" -> legacy += PluginCapability.Background
                    word == "modify-environment" -> modify = true
                    else -> HostCapability.entries.firstOrNull { it.wireName == word }?.let { host += it }
                }
            }
        }
        schema3Capabilities = extra
        return CapabilityWords(legacy, modify, host)
    }

    private fun checkSecretsCapability() {
        val secrets = contributes?.opt("secrets") as? JSONArray
        if (secrets != null && secrets.length() > 0 && Schema3Capability.Secrets !in schema3Capabilities) {
            add(Kind.CapabilityRequired, "contributes.secrets")
        }
    }

    // endregion

    // region: the schema 2 view

    private fun buildView(): JSONObject {
        val view = JSONObject(document.toString())
        view.put("schema", 2)
        view.remove("intercepts")
        (view.opt("capabilities") as? JSONArray)?.let { caps ->
            for (i in 0 until caps.length()) {
                val word = caps.opt(i)
                if (word is String && Schema3Capability.parse(word) != null) caps.put(i, "network")
            }
        }
        (view.opt("exports") as? JSONArray)?.let { exports ->
            for (i in 0 until exports.length()) {
                val item = exports.opt(i) as? JSONObject ?: continue
                if (resolveHandler(item, "exports[$i]", mandatory = true)) programExports += i
            }
        }
        val c = view.opt("contributes") as? JSONObject ?: return view
        c.remove("hooks")
        NEW_CONTRIBUTES_KEYS.forEach(c::remove)
        for ((key, mandatory) in PROGRAM_LISTS) {
            val array = c.opt(key) as? JSONArray ?: continue
            for (i in 0 until array.length()) {
                val item = array.opt(i) as? JSONObject ?: continue
                if (resolveHandler(item, "contributes.$key[$i]", mandatory)) {
                    programIndexes.getOrPut(key) { mutableSetOf() } += i
                }
            }
        }
        val additions = c.opt("extraKeyAdditions") as? JSONArray
        if (additions != null) {
            for (i in 0 until additions.length()) {
                val keys = (additions.opt(i) as? JSONObject)?.opt("keys") as? JSONArray ?: continue
                for (j in 0 until keys.length()) {
                    val key = keys.opt(j) as? JSONObject ?: continue
                    if (key.opt("type") != "script") continue
                    if (resolveHandler(key, "contributes.extraKeyAdditions[$i].keys[$j]", mandatory = true)) {
                        programExtraKeys.getOrPut(i) { mutableSetOf() } += j
                    }
                }
            }
        }
        return view
    }

    /**
     * Applies the `script` / `program: true` rules to one item of the view and returns whether
     * the program handles it. A placeholder script stands in for the program so the schema 2
     * rules about handlers (one of script, panel, file) still apply to the rest of the item.
     */
    private fun resolveHandler(item: JSONObject, path: String, mandatory: Boolean): Boolean {
        val raw = item.opt("program")
        val program = when (raw) {
            null, JSONObject.NULL -> false
            is Boolean -> raw
            else -> {
                add(Kind.WrongType, "$path.program")
                false
            }
        }
        item.remove("program")
        val hasScript = present(item, "script")
        if (!program) {
            if (mandatory && !hasScript) {
                add(Kind.ConflictingHandler, path)
                item.put("script", PLACEHOLDER_SCRIPT)
            }
            return false
        }
        programUsePaths += path
        if (hasScript) add(Kind.ConflictingHandler, path)
        if (item.opt("run") == "session") add(Kind.ConflictingRun, path)
        if (present(item, "panel")) {
            add(Kind.ConflictingHandler, path)
        } else if (!hasScript) {
            item.put("script", PLACEHOLDER_SCRIPT)
        }
        return true
    }

    private fun withProgramFlags(manifest: PluginManifest): PluginManifest {
        val c = manifest.contributions
        fun idx(key: String) = programIndexes[key].orEmpty()
        return manifest.copy(
            contributions = c.copy(
                colorSchemes = c.colorSchemes.mapIndexed { i, x ->
                    if (i in idx("colorSchemes")) x.copy(script = null, program = true) else x
                },
                extraKeys = c.extraKeys.mapIndexed { i, x ->
                    if (i in idx("extraKeys")) x.copy(script = null, program = true) else x
                },
                terminalActions = c.terminalActions.mapIndexed { i, x ->
                    if (i in idx("terminalActions")) x.copy(script = null, program = true) else x
                },
                environmentActions = c.environmentActions.mapIndexed { i, x ->
                    if (i in idx("environmentActions")) x.copy(script = null, program = true) else x
                },
                panels = c.panels.mapIndexed { i, x ->
                    if (i in idx("panels")) x.copy(script = "", program = true) else x
                },
                pages = c.pages.mapIndexed { i, x ->
                    if (i in idx("pages")) x.copy(script = "", program = true) else x
                },
                infoRows = c.infoRows.mapIndexed { i, x ->
                    if (i in idx("infoRows")) x.copy(script = "", program = true) else x
                },
                mcpTools = c.mcpTools.mapIndexed { i, x ->
                    if (i in idx("mcpTools")) x.copy(script = "", program = true) else x
                },
                extraKeyAdditions = c.extraKeyAdditions.mapIndexed { i, addition ->
                    val flagged = programExtraKeys[i].orEmpty()
                    if (flagged.isEmpty()) {
                        addition
                    } else {
                        addition.copy(
                            keys = addition.keys.mapIndexed { j, key ->
                                if (j in flagged && key is ExtraKeySpec.Script) key.copy(script = "", program = true) else key
                            },
                        )
                    }
                },
            ),
        )
    }

    // endregion

    // region: exports

    private class ExportExtra(val description: LocalizedText?, val inputSchema: String?, val outputSchema: String?)

    private fun readExportExtras(): List<ExportExtra> {
        val array = document.opt("exports") as? JSONArray ?: return emptyList()
        return (0 until array.length()).map { i ->
            val item = array.opt(i) as? JSONObject ?: return@map ExportExtra(null, null, null)
            val path = "exports[$i]"
            ExportExtra(
                description = if (present(item, "description")) text(item, "description", "$path.description") else null,
                inputSchema = schemaText(item, "inputSchema", path),
                outputSchema = schemaText(item, "outputSchema", path),
            )
        }
    }

    private fun schemaText(item: JSONObject, key: String, path: String): String? {
        if (!present(item, key)) return null
        val value = item.opt(key)
        if (value !is JSONObject) {
            add(Kind.WrongType, "$path.$key")
            return null
        }
        return value.toString()
    }

    // endregion

    // region: intercepts and program

    private fun readIntercepts(): List<InterceptDeclaration> {
        if (!present(document, "intercepts")) return emptyList()
        val array = document.opt("intercepts") as? JSONArray
        if (array == null) {
            add(Kind.WrongType, "intercepts")
            return emptyList()
        }
        val seen = mutableSetOf<RegionId>()
        val result = mutableListOf<InterceptDeclaration>()
        for (i in 0 until array.length()) {
            val path = "intercepts[$i]"
            val item = array.opt(i) as? JSONObject
            if (item == null) {
                add(Kind.WrongType, path)
                continue
            }
            unknown(item, setOf("region", "may", "order", "experimental", "script", "phases", "engine"), path)
            readIntercept(item, path, seen)?.let { result += it }
        }
        return result
    }

    private fun readIntercept(item: JSONObject, path: String, seen: MutableSet<RegionId>): InterceptDeclaration? {
        val regionText = string(item, "region", "$path.region")
        val region = regionText?.let(RegionId::parse)
        if (regionText != null && region == null) add(Kind.InvalidId, "$path.region")
        val (may, mayRawCount) = readMay(item, path)
        val order = when {
            !present(item, "order") -> RegionOrder.Normal
            else -> (item.opt("order") as? String)?.let(RegionOrder::parse) ?: run {
                add(if (item.opt("order") is String) Kind.UnknownValue else Kind.WrongType, "$path.order")
                RegionOrder.Normal
            }
        }
        val experimental = when {
            !present(item, "experimental") -> false
            item.opt("experimental") is Boolean -> item.optBoolean("experimental")
            else -> {
                add(Kind.WrongType, "$path.experimental")
                false
            }
        }
        val script = optionalPath(item, "script", "$path.script")
        val engine = readEngine(item, path, script)
        if (region == null) return null

        val declaration = RegionDeclaration(
            region, may, order, RegionSource.Schema3, experimental,
        )
        val declarationProblem = if (!seen.add(region)) {
            RegionDeclarationProblem.DuplicateRegion
        } else {
            catalog.problemWith(declaration)
        }
        // An all-unknown `may` was already reported word by word; do not add a second NoBehaviors.
        if (declarationProblem != null && !(declarationProblem == RegionDeclarationProblem.NoBehaviors && mayRawCount > 0)) {
            add(declarationKind(declarationProblem), path)
        }
        val contract = catalog.find(region)
        if (engine != null) {
            checkEngineEntry(item, path, may, contract?.category)
            return InterceptDeclaration(region, may, order, experimental, script, engine = engine)
        }
        val phases = readPhases(item, path, script, may, contract?.category)
        if (script == null) checkProgramHandled(region, contract?.category, path)
        return InterceptDeclaration(region, may, order, experimental, script, phases)
    }

    /** `engine` names how the entry's script runs; it needs the script it runs. */
    private fun readEngine(item: JSONObject, path: String, script: String?): InterceptEngine? {
        if (!present(item, "engine")) return null
        val word = item.opt("engine") as? String
        val engine = word?.let(InterceptEngine::parse)
        if (engine == null) {
            add(if (word == null) Kind.WrongType else Kind.UnknownValue, "$path.engine")
            return null
        }
        if (script == null && !present(item, "script")) add(Kind.MissingField, "$path.script")
        return engine
    }

    /**
     * The engine runs only on the terminal's streams, where a program's round trip is too slow
     * for typing (plan E6), and there only to rewrite or drop chunks: watching output is what
     * `stream/chunk` is for. Its script runs for every chunk, so there are no phases.
     */
    private fun checkEngineEntry(item: JSONObject, path: String, may: Set<RegionBehavior>, category: RegionCategory?) {
        if (present(item, "phases")) add(Kind.InvalidPhases, "$path.phases")
        if (category == null) return
        if (category != RegionCategory.Streaming) {
            add(Kind.EngineNotAllowed, "$path.engine")
        } else if (may.none { it == RegionBehavior.ModifyArgs || it == RegionBehavior.Cancel }) {
            add(Kind.EngineNotAllowed, "$path.may")
        }
    }

    /**
     * Research D10: a script the app's engine runs calls the host through bindings inside the
     * app, so the plugin and the app are one program under the GPL and the plugin's license
     * must be compatible with GPL-3.0.
     */
    private fun checkEngineLicense() {
        if (intercepts.none { it.engine != null }) return
        val license = document.opt("license") as? String ?: return
        if (!gplCompatibleLicense(license)) add(Kind.LicenseNotGplCompatible, "license")
    }

    private fun readMay(item: JSONObject, path: String): Pair<Set<RegionBehavior>, Int> {
        if (!present(item, "may")) {
            add(Kind.MissingField, "$path.may")
            return emptySet<RegionBehavior>() to 1
        }
        val array = item.opt("may") as? JSONArray
        if (array == null) {
            add(Kind.WrongType, "$path.may")
            return emptySet<RegionBehavior>() to 1
        }
        val may = linkedSetOf<RegionBehavior>()
        for (j in 0 until array.length()) {
            val word = array.opt(j) as? String
            if (word == null) {
                add(Kind.WrongType, "$path.may[$j]")
                continue
            }
            val behavior = RegionBehavior.parse(word)
            when {
                behavior == null -> add(Kind.UnknownValue, "$path.may[$j]")
                !may.add(behavior) -> add(Kind.DuplicateId, "$path.may[$j]")
            }
        }
        return may to array.length()
    }

    private fun declarationKind(problem: RegionDeclarationProblem): Kind = when (problem) {
        RegionDeclarationProblem.UnknownRegion -> Kind.UnknownRegion
        RegionDeclarationProblem.UnsupportedVersion -> Kind.UnsupportedRegionVersion
        RegionDeclarationProblem.NoBehaviors -> Kind.NoBehaviors
        RegionDeclarationProblem.BehaviorNotOffered -> Kind.BehaviorNotOffered
        RegionDeclarationProblem.ExperimentalNotAccepted -> Kind.ExperimentalNotAccepted
        RegionDeclarationProblem.DuplicateRegion -> Kind.DuplicateRegion
    }

    /** `script` and `phases` go together, only blocking and notification regions take a script (1.3). */
    private fun readPhases(
        item: JSONObject,
        path: String,
        script: String?,
        may: Set<RegionBehavior>,
        category: RegionCategory?,
    ): List<InterceptPhase> {
        if (script == null) {
            if (present(item, "phases")) add(Kind.InvalidPhases, "$path.phases")
            return emptyList()
        }
        if (category == RegionCategory.Streaming || category == RegionCategory.Surface) {
            add(Kind.ScriptNotAllowed, "$path.script")
            return emptyList()
        }
        val array = item.opt("phases") as? JSONArray
        if (array == null || array.length() == 0) {
            add(Kind.InvalidPhases, "$path.phases")
            return emptyList()
        }
        val phases = linkedSetOf<InterceptPhase>()
        var valid = true
        for (j in 0 until array.length()) {
            val phase = (array.opt(j) as? String)?.let(InterceptPhase::parse)
            if (phase == null || !phases.add(phase)) valid = false
        }
        val needsBefore = may.any { it == RegionBehavior.ModifyArgs || it == RegionBehavior.Cancel || it == RegionBehavior.Replace }
        val needsAfter = RegionBehavior.ModifyResult in may
        val consistent = valid &&
            (category != RegionCategory.Notification || phases == setOf(InterceptPhase.After)) &&
            (!needsBefore || InterceptPhase.Before in phases) &&
            (!needsAfter || InterceptPhase.After in phases)
        if (!consistent) add(Kind.InvalidPhases, "$path.phases")
        return phases.toList()
    }

    /** An intercept without a script needs the app's static data or the program to take part. */
    private fun checkProgramHandled(region: RegionId, category: RegionCategory?, path: String) {
        if (category == null) return
        val covered = category == RegionCategory.Surface && staticDataPresent(region.name)
        if (covered || hasProgram) return
        add(if (category == RegionCategory.Surface) Kind.NoHandler else Kind.ProgramRequired, path)
    }

    private fun staticDataPresent(regionName: String): Boolean {
        if (regionName == "plugin.settings") return present(document, "settings")
        val c = contributes ?: return false
        return STATIC_KEYS[regionName].orEmpty().any { key ->
            when (val value = c.opt(key)) {
                is JSONArray -> value.length() > 0
                is JSONObject -> true
                else -> false
            }
        }
    }

    private fun readProgram(): ProgramContribution? {
        val c = contributes ?: return null
        if (!present(c, "program")) return null
        val obj = c.opt("program") as? JSONObject
        if (obj == null) {
            add(Kind.WrongType, "contributes.program")
            return null
        }
        unknown(obj, setOf("script", "activation"), "contributes.program")
        val script = requiredPath(obj, "script", "contributes.program.script")
        val activation = mutableListOf<String>()
        if (present(obj, "activation")) {
            val array = obj.opt("activation") as? JSONArray
            if (array == null) {
                add(Kind.WrongType, "contributes.program.activation")
            } else {
                if (array.length() > MAX_ACTIVATIONS) add(Kind.InvalidActivation, "contributes.program.activation")
                for (i in 0 until array.length()) {
                    val path = "contributes.program.activation[$i]"
                    val word = array.opt(i) as? String
                    if (word == null) {
                        add(Kind.WrongType, path)
                    } else if (word in activation || !activationUsable(word)) {
                        add(Kind.InvalidActivation, path)
                    } else {
                        activation += word
                    }
                }
            }
        }
        return script?.let { ProgramContribution(it, activation) }
    }

    private fun activationUsable(word: String): Boolean {
        if (word == "environment.started") return true
        if (!word.startsWith("region:")) return false
        val region = RegionId.parse(word.removePrefix("region:")) ?: return false
        return intercepts.any { it.region == region && it.script == null }
    }

    // endregion

    // region: new contributes keys

    private fun uiIds(): Set<String> {
        val c = contributes ?: return emptySet()
        return listOf("panels", "pages").flatMap { key -> ids(c, key) }.toSet()
    }

    private fun ids(parent: JSONObject, key: String): List<String> =
        objects(parent, key, key).mapNotNull { (o, _) -> o.opt("id") as? String }

    /** A new static key stands for a region the manifest must declare with `modify-result`. */
    private fun requireDeclared(used: Boolean, key: String) {
        if (!used) return
        val regionName = KEY_REGIONS.getValue(key)
        val declared = intercepts.any { it.region.name == regionName && RegionBehavior.ModifyResult in it.may }
        if (!declared) add(Kind.RegionNotDeclared, "contributes.$key")
    }

    private fun readSettingsEntries(uiIds: Set<String>): List<SettingsEntryContribution> {
        val c = contributes ?: return emptyList()
        val array = array(c, "settingsEntries", "contributes.settingsEntries") ?: return emptyList()
        if (array.length() > MAX_SETTINGS_ENTRIES) add(Kind.InvalidKey, "contributes.settingsEntries")
        val seen = mutableSetOf<String>()
        return (0 until array.length()).mapNotNull { i ->
            val path = "contributes.settingsEntries[$i]"
            val item = objectAt(array, i, path) ?: return@mapNotNull null
            unknown(item, setOf("id", "title", "kind", "page", "script", "program", "run"), path)
            val id = contributionId(item, path, seen)
            val title = text(item, "title", "$path.title")
            val kindText = string(item, "kind", "$path.kind")
            val kind = kindText?.let(SettingsEntryKind::parse)
            if (kindText != null && kind == null) add(Kind.UnknownValue, "$path.kind")
            val program = programFlag(item, path)
            val script = optionalPath(item, "script", "$path.script")
            val page = if (present(item, "page")) string(item, "page", "$path.page") else null
            val run = optionalRun(item, path)
            when (kind) {
                SettingsEntryKind.Page -> {
                    if (page == null) add(Kind.MissingField, "$path.page")
                    else if (page !in uiIds) add(Kind.UnknownPanel, "$path.page")
                    if (script != null || program) add(Kind.ConflictingHandler, path)
                    if (run != null) add(Kind.UnknownKey, "$path.run")
                }
                SettingsEntryKind.Toggle, SettingsEntryKind.Action -> {
                    if (page != null) add(Kind.UnknownKey, "$path.page")
                    if ((script != null) == program) add(Kind.ConflictingHandler, path)
                    if (program) programUsePaths += path
                    if (run != null) {
                        if (kind == SettingsEntryKind.Toggle) {
                            add(Kind.UnknownKey, "$path.run")
                        } else if (program && run == PluginRunMode.Session) {
                            add(Kind.ConflictingRun, path)
                        }
                    }
                }
                null -> Unit
            }
            if (kind == null) null else SettingsEntryContribution(id, title, kind, page, script, program, run)
        }
    }

    private fun readLayouts(): List<TerminalLayoutContribution> {
        val c = contributes ?: return emptyList()
        val array = array(c, "terminalLayouts", "contributes.terminalLayouts") ?: return emptyList()
        val seen = mutableSetOf<String>()
        return (0 until array.length()).mapNotNull { i ->
            val path = "contributes.terminalLayouts[$i]"
            val item = objectAt(array, i, path) ?: return@mapNotNull null
            unknown(item, setOf("id", "name", "file"), path)
            val id = contributionId(item, path, seen)
            val name = text(item, "name", "$path.name")
            val file = requiredPath(item, "file", "$path.file")
            if (file == null) null else TerminalLayoutContribution(id, name, file)
        }
    }

    private fun terminalRule(path: String) = add(Kind.InvalidTerminalRule, path)

    private fun readGestures(uiIds: Set<String>): TerminalGesturesContribution? {
        val c = contributes ?: return null
        val obj = terminalObject(c, "terminalGestures") ?: return null
        val base = "contributes.terminalGestures"
        unknown(obj, setOf("bindings", "selection"), base)
        val bindings = mutableListOf<TerminalGestureBinding>()
        val array = obj.opt("bindings") as? JSONArray
        if (present(obj, "bindings") && array == null) add(Kind.WrongType, "$base.bindings")
        val seen = mutableSetOf<String>()
        for (i in 0 until (array?.length() ?: 0)) {
            val path = "$base.bindings[$i]"
            val item = objectAt(array!!, i, path) ?: continue
            unknown(item, setOf("gesture", "action"), path)
            val gesture = string(item, "gesture", "$path.gesture")
            if (gesture != null && (gesture !in GESTURES || !seen.add(gesture))) terminalRule("$path.gesture")
            val action = actionOrNull(item, path, uiIds)
            if (gesture != null) bindings += TerminalGestureBinding(gesture, action)
        }
        var wordCharacters: String? = null
        val selection = obj.opt("selection")
        if (present(obj, "selection")) {
            if (selection !is JSONObject) {
                add(Kind.WrongType, "$base.selection")
            } else {
                unknown(selection, setOf("wordCharacters"), "$base.selection")
                wordCharacters = optionalString(selection, "wordCharacters", "$base.selection.wordCharacters")
                if (wordCharacters != null &&
                    (wordCharacters.length > MAX_WORD_CHARACTERS || wordCharacters.any { it.isISOControl() })
                ) {
                    terminalRule("$base.selection.wordCharacters")
                }
            }
        }
        return TerminalGesturesContribution(bindings, wordCharacters)
    }

    private fun readKeyboard(uiIds: Set<String>): TerminalKeyboardContribution? {
        val c = contributes ?: return null
        val obj = terminalObject(c, "terminalKeyboard") ?: return null
        val base = "contributes.terminalKeyboard"
        unknown(obj, setOf("showOnOpen", "suggestions", "keys"), base)
        val keys = mutableListOf<TerminalKeyBinding>()
        val array = obj.opt("keys") as? JSONArray
        if (present(obj, "keys") && array == null) add(Kind.WrongType, "$base.keys")
        val seen = mutableSetOf<String>()
        for (i in 0 until (array?.length() ?: 0)) {
            val path = "$base.keys[$i]"
            val item = objectAt(array!!, i, path) ?: continue
            unknown(item, setOf("key", "action"), path)
            val key = string(item, "key", "$path.key")
            if (key != null && (!KEY_SYNTAX.matches(key) || !seen.add(key))) terminalRule("$path.key")
            val action = actionOrNull(item, path, uiIds)
            if (key != null) keys += TerminalKeyBinding(key, action)
        }
        return TerminalKeyboardContribution(
            showOnOpen = optionalBoolean(obj, "showOnOpen", "$base.showOnOpen"),
            suggestions = optionalBoolean(obj, "suggestions", "$base.suggestions"),
            keys = keys,
        )
    }

    private fun readToolbar(uiIds: Set<String>): TerminalToolbarContribution? {
        val c = contributes ?: return null
        val obj = terminalObject(c, "terminalToolbar") ?: return null
        val base = "contributes.terminalToolbar"
        unknown(obj, setOf("remove", "move", "add"), base)
        val remove = mutableListOf<String>()
        val removeArray = obj.opt("remove") as? JSONArray
        if (present(obj, "remove") && removeArray == null) add(Kind.WrongType, "$base.remove")
        for (i in 0 until (removeArray?.length() ?: 0)) {
            val id = removeArray!!.opt(i) as? String
            if (id == null || !CONTRIBUTION_ID.matches(id)) terminalRule("$base.remove[$i]") else remove += id
        }
        val move = mutableListOf<TerminalToolbarMove>()
        val moveArray = obj.opt("move") as? JSONArray
        if (present(obj, "move") && moveArray == null) add(Kind.WrongType, "$base.move")
        for (i in 0 until (moveArray?.length() ?: 0)) {
            val path = "$base.move[$i]"
            val item = objectAt(moveArray!!, i, path) ?: continue
            unknown(item, setOf("id", "after"), path)
            val id = string(item, "id", "$path.id")
            val after = afterId(item, path)
            if (id != null) move += TerminalToolbarMove(id, after)
        }
        val adds = mutableListOf<TerminalToolbarAdd>()
        val addArray = obj.opt("add") as? JSONArray
        if (present(obj, "add") && addArray == null) add(Kind.WrongType, "$base.add")
        if ((addArray?.length() ?: 0) > MAX_TOOLBAR_ADDS) terminalRule("$base.add")
        val seen = mutableSetOf<String>()
        for (i in 0 until (addArray?.length() ?: 0)) {
            val path = "$base.add[$i]"
            val item = objectAt(addArray!!, i, path) ?: continue
            unknown(item, setOf("id", "label", "icon", "action", "after"), path)
            val id = contributionId(item, path, seen)
            val label = text(item, "label", "$path.label")
            val icon = optionalIcon(item, path)
            val action = if (present(item, "action")) {
                actionAt(item.opt("action"), "$path.action", uiIds)
            } else {
                add(Kind.MissingField, "$path.action")
                null
            }
            val after = afterId(item, path)
            if (action != null) adds += TerminalToolbarAdd(id, label, icon, action, after)
        }
        return TerminalToolbarContribution(remove, move, adds)
    }

    private fun afterId(item: JSONObject, path: String): String? {
        if (!item.has("after") || item.isNull("after")) return null
        val value = item.opt("after") as? String
        if (value == null || !CONTRIBUTION_ID.matches(value)) terminalRule("$path.after")
        return value
    }

    private fun readDecorations(uiIds: Set<String>): List<TerminalDecorationRule> {
        val c = contributes ?: return emptyList()
        val array = array(c, "terminalDecorations", "contributes.terminalDecorations") ?: return emptyList()
        if (array.length() > MAX_DECORATIONS) terminalRule("contributes.terminalDecorations")
        val seen = mutableSetOf<String>()
        return (0 until array.length()).mapNotNull { i ->
            val path = "contributes.terminalDecorations[$i]"
            val item = objectAt(array, i, path) ?: return@mapNotNull null
            unknown(item, setOf("id", "match", "pattern", "style", "action"), path)
            val id = contributionId(item, path, seen)
            val match = string(item, "match", "$path.match")
            if (match != null && match !in DECORATION_MATCHES) terminalRule("$path.match")
            val style = string(item, "style", "$path.style")
            if (style != null && style !in DECORATION_STYLES) terminalRule("$path.style")
            val pattern = optionalString(item, "pattern", "$path.pattern")
            if (match == "pattern" && pattern == null) add(Kind.MissingField, "$path.pattern")
            if (match != null && match != "pattern" && pattern != null) terminalRule("$path.pattern")
            if (pattern != null && !validPattern(pattern)) terminalRule("$path.pattern")
            val action = if (present(item, "action")) actionAt(item.opt("action"), "$path.action", uiIds) else null
            if (match == null || style == null) null else TerminalDecorationRule(id, match, pattern, style, action)
        }
    }

    private fun validPattern(pattern: String): Boolean {
        if (pattern.isEmpty() || pattern.length > MAX_PATTERN) return false
        // The terminal draws with its own linear-time engine, so the platform's syntax is not the test.
        return try {
            DecorationPattern.compile(pattern)
            true
        } catch (e: PatternSyntaxException) {
            false
        }
    }

    private fun terminalObject(c: JSONObject, key: String): JSONObject? {
        if (!present(c, key)) return null
        val obj = c.opt(key) as? JSONObject
        if (obj == null) add(Kind.WrongType, "contributes.$key")
        return obj
    }

    /** `action` is required in bindings; JSON null removes the default. */
    private fun actionOrNull(item: JSONObject, path: String, uiIds: Set<String>): TerminalAction? {
        if (!item.has("action")) {
            add(Kind.MissingField, "$path.action")
            return null
        }
        if (item.isNull("action")) return null
        return actionAt(item.opt("action"), "$path.action", uiIds)
    }

    /** One fixed host action (6.5); anything else is a terminal rule violation. */
    private fun actionAt(value: Any?, path: String, uiIds: Set<String>): TerminalAction? {
        if (value !is JSONObject) {
            add(Kind.WrongType, path)
            return null
        }
        unknown(value, setOf("kind", "text", "target", "command"), path)
        val terminalActionIds = contributes?.let { ids(it, "terminalActions") }.orEmpty().toSet()
        return when (value.opt("kind")) {
            "send-text" -> {
                val text = value.opt("text") as? String
                if (text == null || text.isEmpty() || text.length > MAX_SEND_TEXT) {
                    terminalRule("$path.text")
                    null
                } else {
                    TerminalAction.SendText(text)
                }
            }
            "run-action" -> targetOf(value, path, terminalActionIds)?.let(TerminalAction::RunAction)
            "open-page" -> targetOf(value, path, uiIds)?.let(TerminalAction::OpenPage)
            "host-command" -> {
                val command = value.opt("command") as? String
                if (command == null || command !in HOST_COMMANDS) {
                    terminalRule("$path.command")
                    null
                } else {
                    TerminalAction.HostCommand(command)
                }
            }
            else -> {
                terminalRule("$path.kind")
                null
            }
        }
    }

    private fun targetOf(action: JSONObject, path: String, allowed: Set<String>): String? {
        val target = action.opt("target") as? String
        if (target == null || target !in allowed) {
            terminalRule("$path.target")
            return null
        }
        return target
    }

    // endregion

    // region: small readers

    private fun present(obj: JSONObject, key: String): Boolean = obj.has(key) && !obj.isNull(key)

    private fun array(parent: JSONObject, key: String, path: String): JSONArray? {
        if (!present(parent, key)) return null
        val value = parent.opt(key) as? JSONArray
        if (value == null) add(Kind.WrongType, path)
        return value
    }

    private fun objectAt(array: JSONArray, index: Int, path: String): JSONObject? {
        val value = array.opt(index) as? JSONObject
        if (value == null) add(Kind.WrongType, path)
        return value
    }

    private fun string(obj: JSONObject, key: String, path: String): String? {
        if (!present(obj, key)) {
            add(Kind.MissingField, path)
            return null
        }
        val value = obj.opt(key) as? String
        if (value == null) add(Kind.WrongType, path)
        return value
    }

    private fun optionalString(obj: JSONObject, key: String, path: String): String? =
        if (present(obj, key)) string(obj, key, path) else null

    private fun optionalBoolean(obj: JSONObject, key: String, path: String): Boolean? {
        if (!present(obj, key)) return null
        val value = obj.opt(key) as? Boolean
        if (value == null) add(Kind.WrongType, path)
        return value
    }

    private fun programFlag(item: JSONObject, path: String): Boolean {
        if (!present(item, "program")) return false
        val value = item.opt("program") as? Boolean
        if (value == null) add(Kind.WrongType, "$path.program")
        return value == true
    }

    private fun contributionId(item: JSONObject, path: String, seen: MutableSet<String>): String {
        val id = string(item, "id", "$path.id") ?: return ""
        if (!CONTRIBUTION_ID.matches(id)) {
            add(Kind.InvalidId, "$path.id")
        } else if (!seen.add(id)) {
            add(Kind.DuplicateId, "$path.id")
        }
        return id
    }

    private fun text(parent: JSONObject, key: String, path: String): LocalizedText {
        if (!present(parent, key)) {
            add(Kind.MissingField, path)
            return LocalizedText(emptyMap())
        }
        val value = parent.opt(key) as? JSONObject
        if (value == null) {
            add(Kind.WrongType, path)
            return LocalizedText(emptyMap())
        }
        val texts = linkedMapOf<String, String>()
        for (tag in value.keys()) {
            val text = value.opt(tag) as? String
            if (tag.isBlank()) add(Kind.WrongType, path) else if (text == null) add(Kind.WrongType, "$path.$tag") else texts[tag] = text
        }
        val en = texts.entries.firstOrNull { it.key.equals("en", ignoreCase = true) }?.value
        if (en.isNullOrBlank()) add(Kind.InvalidText, "$path.en")
        return LocalizedText(texts)
    }

    private fun requiredPath(obj: JSONObject, key: String, path: String): String? {
        val value = string(obj, key, path) ?: return null
        if (!isPackagePath(value)) add(Kind.InvalidPath, path)
        return value
    }

    private fun optionalPath(obj: JSONObject, key: String, path: String): String? =
        if (present(obj, key)) requiredPath(obj, key, path) else null

    private fun isPackagePath(path: String): Boolean {
        if (path.isBlank() || path.startsWith("/") || '\\' in path) return false
        return path.split('/').all { it.isNotEmpty() && it != "." && it != ".." }
    }

    private fun optionalRun(item: JSONObject, path: String): PluginRunMode? {
        if (!present(item, "run")) return null
        val value = item.opt("run") as? String
        if (value == null) {
            add(Kind.WrongType, "$path.run")
            return null
        }
        return PluginRunMode.parse(value) ?: run {
            add(Kind.UnknownValue, "$path.run")
            null
        }
    }

    private fun optionalIcon(item: JSONObject, path: String): PluginIcon? {
        if (!present(item, "icon")) return null
        val value = item.opt("icon") as? String
        if (value == null) {
            add(Kind.WrongType, "$path.icon")
            return null
        }
        return PluginIcon.parse(value) ?: run {
            add(Kind.UnknownValue, "$path.icon")
            null
        }
    }

    // endregion
}

/**
 * GPL-3.0 compatible SPDX licenses (the FSF's list of GPL-compatible free software licenses,
 * as SPDX identifiers). GPL-2.0-only is not among them: it cannot be combined with GPL-3.0.
 */
private val GPL_COMPATIBLE_LICENSES = setOf(
    "GPL-3.0-only", "GPL-3.0-or-later", "GPL-2.0-or-later",
    "AGPL-3.0-only", "AGPL-3.0-or-later",
    "LGPL-2.1-only", "LGPL-2.1-or-later", "LGPL-3.0-only", "LGPL-3.0-or-later",
    "Apache-2.0", "MIT", "MIT-0", "X11", "ISC", "0BSD", "BSD-2-Clause", "BSD-3-Clause",
    "Zlib", "BSL-1.0", "MPL-2.0", "Artistic-2.0", "Unlicense", "CC0-1.0",
)

private val LICENSE_WORD_GAP = Regex("\\s+")

/**
 * Whether the SPDX expression [license] lets the plugin be combined with GPL-3.0: a single
 * identifier from the list, `A OR B` when any choice is, `A AND B` when every part is.
 * Parentheses and `WITH` exceptions are not read; such expressions are refused.
 */
internal fun gplCompatibleLicense(license: String): Boolean {
    val words = license.trim().split(LICENSE_WORD_GAP)
    if (words.size % 2 == 0) return false
    val ids = words.filterIndexed { i, _ -> i % 2 == 0 }
    val operators = words.filterIndexed { i, _ -> i % 2 == 1 }.toSet()
    if (operators.size > 1 || operators.any { it != "OR" && it != "AND" }) return false
    return if ("OR" in operators) ids.any { it in GPL_COMPATIBLE_LICENSES } else ids.all { it in GPL_COMPATIBLE_LICENSES }
}

/**
 * Joins the declarations translated from a schema 2 style key (such as `terminalActions` to
 * `terminal.menu@1`) with the manifest's own `intercepts` for the same region: behaviors are
 * the union, order and experimental come from the `intercepts` entry (protocol spec 1.3).
 * Regions only one side declares pass through unchanged.
 */
internal fun mergeRegionDeclarations(
    translated: List<RegionDeclaration>,
    declared: List<RegionDeclaration>,
): List<RegionDeclaration> {
    val declaredByRegion = declared.associateBy { it.region }
    val merged = translated.map { base ->
        val own = declaredByRegion[base.region] ?: return@map base
        own.copy(may = own.may + base.may)
    }
    val translatedRegions = translated.map { it.region }.toSet()
    return merged + declared.filter { it.region !in translatedRegions }
}
