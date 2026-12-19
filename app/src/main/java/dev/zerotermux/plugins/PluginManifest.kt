package dev.zerotermux.plugins

import dev.zerotermux.plugins.deps.PluginDependency
import dev.zerotermux.plugins.host.HostCapability

/**
 * A plugin as its plugin.json describes it (doc/runtime.md, Plugins). Plugins carry no Android code: every
 * behaviour is a script run inside an environment, and the app shows a plugin only through these
 * fixed extension points, so what the manifest declares is all a plugin can change on screen.
 */
internal data class PluginManifest(
    /** Reverse-domain identifier, lowercase letters, digits, dots, hyphens and underscores. */
    val id: String,
    /** Semantic version, compared to decide updates. */
    val version: String,
    /** Lowest app versionCode the plugin works with. */
    val minAppVersion: Int,
    val name: LocalizedText,
    val summary: LocalizedText,
    val description: LocalizedText,
    val developer: String,
    /** SPDX identifier. */
    val license: String,
    val sourceUrl: String,
    /** Issue tracker or feedback page; null hides the row on the detail page. */
    val feedbackUrl: String? = null,
    /** Package-relative path to a monochrome 24x24 SVG icon; null uses the fallback initial. */
    val icon: String? = null,
    /**
     * os-release words the plugin's scripts understand (`ID` or an `ID_LIKE` word, lowercased)
     * plus the literal `termux`; null means every environment. Matching lives in
     * [PluginManifest.scriptsApplyTo]-adjacent helpers in PluginRequires.kt.
     */
    val environments: Set<String>?,
    val capabilities: Set<PluginCapability>,
    /**
     * The `modify-environment` capability: scripts may ask to change the environment they
     * run in (name, runtime profile, login shell). It sits outside [capabilities] because
     * it gates a protocol request kind rather than describing a reach, and "What it
     * changes" shows it through [dev.zerotermux.plugins.PluginExecChange.ModifyEnvironment].
     */
    val modifyEnvironment: Boolean = false,
    /**
     * Phone capabilities the plugin's scripts may request over the host-call channel
     * (`notify`, `clipboard`, `share`, `open`, `pick-file`, `save-file`, `vibrate`).
     */
    val hostCapabilities: Set<HostCapability> = emptySet(),
    /** Other plugins this plugin requires, each with a minimum semantic version. */
    val dependencies: List<PluginDependency> = emptyList(),
    /** Public operations other plugins declaring a dependency on this one may invoke via `call`. */
    val exports: List<ExportedOperation> = emptyList(),
    /** What the plugin's scripts need before they may run; empty means no requirements. */
    val requires: PluginRequires,
    val contributions: PluginContributions,
    /**
     * Id of a page or panel in [contributions] the plugin detail page opens as its settings;
     * null hides the entry.
     */
    val settings: String? = null,
    /** The manifest schema this was read from; the runtime picks the script protocol by it. */
    val schema: Int = 2,
    /** Schema 3 `intercepts`: the most the plugin may do in each region. Empty for schema 2. */
    val intercepts: List<InterceptDeclaration> = emptyList(),
    /** Schema 3 capabilities beyond the schema 2 sets; always empty for schema 2. */
    val schema3Capabilities: Set<Schema3Capability> = emptySet(),
)

/**
 * Plugin text keyed by BCP 47 language tag. `en` is required and is the fallback; resolution
 * tries the UI locale's full tag, then its language part, then `en`.
 */
internal data class LocalizedText(val texts: Map<String, String>) {
    /** The text for [localeTag]; falls back to the language part, then to English. */
    fun resolve(localeTag: String): String {
        val tag = localeTag.trim()
        if (tag.isNotEmpty()) {
            find(tag)?.let { return it }
            val language = tag.substringBefore('-')
            if (language != tag) find(language)?.let { return it }
        }
        return find("en").orEmpty()
    }

    private fun find(tag: String): String? =
        texts.entries.firstOrNull { it.key.equals(tag, ignoreCase = true) }?.value
}

/**
 * What a plugin's scripts need from an environment before its script contributions may
 * appear there (doc/plugins.md, `requires`). Both parts are optional; a manifest without
 * `requires` parses to [PluginRequires] with nothing set.
 */
internal data class PluginRequires(
    /**
     * True: script contributions appear only where scripts run as uid 0 inside the
     * environment (see PluginScript.scriptRunsAsRoot for the per-runtime answer).
     */
    val root: Boolean = false,
    /** Commands the scripts need; each entry maps package-manager keys to package names. */
    val commands: List<RequiredCommand> = emptyList(),
)

/**
 * One command a plugin's scripts call, e.g. `bash`. [packages] maps a package-manager key —
 * the same keys [dev.zerotermux.environment.PackageManager.manifestKey] produces — to the
 * package name that provides the command on that manager.
 */
internal data class RequiredCommand(
    val name: String,
    val packages: Map<String, String>,
)

/**
 * The plugin id shape: 3 to 100 characters of lowercase letters, digits, `.`, `-` and
 * `_`, starting with a letter or digit.
 */
internal val PLUGIN_ID = Regex("[a-z0-9][a-z0-9._-]{2,99}")

/**
 * Whether [id] may name a plugin: [PLUGIN_ID] plus the required dot — `mirror` alone is
 * not an id, `dev.example.mirror` is. Shared by the manifest parser and the per-plugin
 * stores that key files and secrets by plugin id.
 */
internal fun isPluginId(id: String): Boolean = PLUGIN_ID.matches(id) && '.' in id

/**
 * Contribution id and secret name rule: 1 to 100 characters of lowercase letters, digits,
 * `-` and `_`. Shared by the manifest parser and per-plugin secret storage.
 */
internal val CONTRIBUTION_ID = Regex("[a-z0-9_-]{1,100}")

/** What a plugin's scripts may do beyond reading; shown to people before install and on updates. */
internal enum class PluginCapability { Network, ModifyFiles, Background }

/** How a terminal menu item behaves; [Action] runs once, [Toggle] flips a state the script reports. */
internal enum class TerminalActionKind(val wireName: String) {
    Action("action"),
    Toggle("toggle"),
    ;

    companion object {
        /** The kind a manifest's `kind` value names, or null when it names something else. */
        fun parse(value: String): TerminalActionKind? = entries.firstOrNull { it.wireName == value }
    }
}

internal data class PluginContributions(
    val colorSchemes: List<ColorSchemeContribution> = emptyList(),
    val extraKeys: List<ExtraKeysContribution> = emptyList(),
    val extraKeyAdditions: List<ExtraKeyAdditionContribution> = emptyList(),
    val terminalActions: List<TerminalActionContribution> = emptyList(),
    val environmentActions: List<EnvironmentActionContribution> = emptyList(),
    val panels: List<PanelContribution> = emptyList(),
    val pages: List<PageContribution> = emptyList(),
    val infoRows: List<InfoRowContribution> = emptyList(),
    val runtimes: List<RuntimeContribution> = emptyList(),
    val backgroundTasks: List<BackgroundTaskContribution> = emptyList(),
    val services: List<ServiceContribution> = emptyList(),
    val mcpTools: List<McpToolContribution> = emptyList(),
    val hooks: Map<PluginHookEvent, String> = emptyMap(),
    val shortcuts: List<ShortcutContribution> = emptyList(),
    val onBoot: List<OnBootContribution> = emptyList(),
    val secrets: List<SecretContribution> = emptyList(),
    val terminalStatus: TerminalStatusContribution? = null,
    // Schema 3 only; all empty for schema 2.
    val program: ProgramContribution? = null,
    val settingsEntries: List<SettingsEntryContribution> = emptyList(),
    val terminalLayouts: List<TerminalLayoutContribution> = emptyList(),
    val terminalGestures: TerminalGesturesContribution? = null,
    val terminalKeyboard: TerminalKeyboardContribution? = null,
    val terminalToolbar: TerminalToolbarContribution? = null,
    val terminalDecorations: List<TerminalDecorationRule> = emptyList(),
)

// Every path below is relative to the package root and stays inside it.

/**
 * A terminal color scheme; the data is either a package [file] the app reads or a [script]
 * that generates the same format per environment (`data.load`). Exactly one is set.
 */
internal data class ColorSchemeContribution(
    val id: String,
    val name: LocalizedText,
    val file: String?,
    val script: String? = null,
    /** Schema 3: the plugin's program supplies the data; [script] is null then. */
    val program: Boolean = false,
)

/** An extra-keys layout; same file-or-script source rule as [ColorSchemeContribution]. */
internal data class ExtraKeysContribution(
    val id: String,
    val name: LocalizedText,
    val file: String?,
    val script: String? = null,
    val program: Boolean = false,
)

/**
 * Keys appended to whatever layout the user picked, after that layout's own rows. Action
 * keys show [ExtraKeySpec.Script.label]/[ExtraKeySpec.Script.icon] or
 * [ExtraKeySpec.Page.label]/[ExtraKeySpec.Page.icon]; a text key's text is its label.
 */
internal data class ExtraKeyAdditionContribution(
    val id: String,
    val name: LocalizedText,
    val keys: List<ExtraKeySpec>,
)

/** One appended key: [Text] sends text, [Script] runs a script, [Page] opens a plugin UI page. */
internal sealed interface ExtraKeySpec {
    data class Text(val text: String) : ExtraKeySpec

    /** Runs [script]; [run] follows the same rules as action `run` (null is the default). */
    data class Script(
        val script: String,
        val label: LocalizedText?,
        val icon: PluginIcon?,
        val run: PluginRunMode? = null,
        /** Schema 3: the program handles the key; [script] is empty then. */
        val program: Boolean = false,
    ) : ExtraKeySpec

    /** Opens the page or panel [page] names (an id from `pages` or `panels`). */
    data class Page(
        val page: String,
        val label: LocalizedText?,
        val icon: PluginIcon?,
    ) : ExtraKeySpec
}

/**
 * An item in the terminal's More menu: runs [script] in the current session, or opens the
 * page or panel [panel] names. [icon] picks one of the app's own icons; [kind] Toggle makes
 * the item a switch whose state the script's `info` call reports.
 */
internal data class TerminalActionContribution(
    val id: String,
    val title: LocalizedText,
    val script: String?,
    /** Id of a page or panel contributed by the same plugin. */
    val panel: String?,
    /** How the script runs; background keeps it in the app's registry, session opens a terminal. */
    val run: PluginRunMode = PluginRunMode.Background,
    val icon: PluginIcon? = null,
    val kind: TerminalActionKind = TerminalActionKind.Action,
    /** Schema 3: the program handles the action; [script] is null then. */
    val program: Boolean = false,
)

/** A row in an environment's plugin group: runs [script] in that environment, or opens [panel]. */
internal data class EnvironmentActionContribution(
    val id: String,
    val title: LocalizedText,
    val script: String?,
    /** Id of a page or panel contributed by the same plugin. */
    val panel: String?,
    /** How the script run is delivered; null is the protocol default (background). */
    val run: PluginRunMode? = null,
    val program: Boolean = false,
)

/** A form or list the app draws with its own components; [script] supplies and receives the data. */
internal data class PanelContribution(
    val id: String,
    val title: LocalizedText,
    val schema: String,
    val script: String,
    /** How panel.submit runs; panel.load always answers inside its own timeout. */
    val run: PluginRunMode = PluginRunMode.Background,
    /** A note about the panel's content, opened from an info button beside its title. */
    val info: LocalizedText? = null,
    /** Schema 3: the program serves the panel; [script] is empty then. */
    val program: Boolean = false,
)

/**
 * A component-model page the app draws from its [file]; [script] answers `ui.load` (values,
 * options, items) and `ui.event` (user actions). [run] follows the same rules as panel `run`.
 */
internal data class PageContribution(
    val id: String,
    val title: LocalizedText,
    val file: String,
    val script: String,
    /** How ui.event submissions run; ui.load always answers inside its own timeout. */
    val run: PluginRunMode = PluginRunMode.Background,
    /** A note about the page's content, opened from an info button beside its title. */
    val info: LocalizedText? = null,
    val program: Boolean = false,
)

/**
 * An MCP tool the plugin serves: [script] answers `mcp.call` requests. [name] is the
 * tool name MCP clients see; [description] is what they read. [inputSchema] is the JSON
 * Schema of the tool's input parameters, kept as its canonical JSON text. [permission] is
 * the access tier the tool needs.
 */
internal data class McpToolContribution(
    val id: String,
    val name: String,
    val description: LocalizedText,
    val inputSchema: String,
    val script: String,
    val permission: McpToolPermission,
    val program: Boolean = false,
)

/** The access tier an MCP tool requires; wire values are `read`, `operate` and `delete`. */
internal enum class McpToolPermission(val wireName: String) {
    /** Reads state only; no side effects. */
    Read("read"),

    /** May change things inside the environment but cannot delete or alter settings. */
    Operate("operate"),

    /** May delete data or modify settings — the highest tier. */
    Delete("delete"),
    ;

    companion object {
        /** The tier a manifest's `permission` value names, or null when unknown. */
        fun parse(value: String): McpToolPermission? = entries.firstOrNull { it.wireName == value }
    }
}

/** One line of text on the environment details page, produced by [script]. */
internal data class InfoRowContribution(
    val id: String,
    val label: LocalizedText,
    val script: String,
    val program: Boolean = false,
)

/** A new kind of environment, driven by four scripts. */
internal data class RuntimeContribution(
    val id: String,
    val name: LocalizedText,
    val create: String,
    val start: String,
    val stop: String,
    val status: String,
)

internal data class BackgroundTaskContribution(
    val id: String,
    val title: LocalizedText,
    val script: String,
    val everyMinutes: Int,
)

/**
 * A process the environment runs while it is up: [script] answers `service.start` when the
 * environment starts and `service.stop` before the environment's process tree is killed.
 */
internal data class ServiceContribution(val id: String, val name: LocalizedText, val script: String)

/** Environment and session lifecycle events a plugin may hook a script onto. */
internal enum class PluginHookEvent(val wireName: String) {
    EnvironmentCreated("environment.created"),
    EnvironmentBeforeStart("environment.beforeStart"),
    EnvironmentStarted("environment.started"),
    EnvironmentBeforeStop("environment.beforeStop"),
    SessionOpened("session.opened"),
    ;

    companion object {
        fun parse(value: String): PluginHookEvent? = entries.firstOrNull { it.wireName == value }
    }
}

/** A desktop shortcut contribution pointing to an existing action, panel or page id of the same plugin. */
internal data class ShortcutContribution(
    val id: String,
    val title: LocalizedText,
    val target: String,
    val icon: PluginIcon? = null,
)

/** A script contributed to run on device boot when the user enables it and the plugin declares `background`. */
internal data class OnBootContribution(
    val id: String,
    val title: LocalizedText?,
    val script: String,
)

/** A named secret a plugin asks the user to store for `secret.get` host calls. */
internal data class SecretContribution(
    val name: String,
    val description: LocalizedText,
)

/** A persistent script that emits `{"status", "action"}` lines while a terminal session is open. */
internal data class TerminalStatusContribution(
    val script: String,
)

/** A public operation exported by the plugin for inter-plugin `call` requests. */
internal data class ExportedOperation(
    val id: String,
    val script: String,
    /** Schema 3: the program serves the operation; [script] is empty then. */
    val program: Boolean = false,
    /** Schema 3: what the operation does, for developers and tools. */
    val description: LocalizedText? = null,
    /** Schema 3: JSON Schema text of the arguments; kept as written, not validated by the app. */
    val inputSchema: String? = null,
    val outputSchema: String? = null,
)
