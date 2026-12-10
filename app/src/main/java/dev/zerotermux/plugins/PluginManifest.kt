package dev.zerotermux.plugins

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
    /**
     * os-release words the plugin's scripts understand (`ID` or an `ID_LIKE` word, lowercased)
     * plus the literal `termux`; null means every environment. Matching lives in
     * [PluginManifest.scriptsApplyTo]-adjacent helpers in PluginRequires.kt.
     */
    val environments: Set<String>?,
    val capabilities: Set<PluginCapability>,
    /** What the plugin's scripts need before they may run; empty means no requirements. */
    val requires: PluginRequires,
    val contributions: PluginContributions,
    /** Id of a panel in [contributions] the plugin detail page opens as its settings; null hides the entry. */
    val settings: String? = null,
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
     * True: script contributions appear only where scripts run as uid 0 (rootfs under chroot
     * or as PRoot's fake root, plugin runtimes, and chroot-ng's real root is NOT root — see
     * PluginScript.scriptRunsAsRoot for the per-runtime answer).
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
 * The plugin id format shared by the manifest parser and the script launcher: 3 to 100
 * characters of lowercase letters, digits, `.`, `-` and `_`, starting with a letter or digit.
 */
internal val PLUGIN_ID = Regex("[a-z0-9][a-z0-9._-]{2,99}")

/** What a plugin's scripts may do beyond reading; shown to people before install and on updates. */
internal enum class PluginCapability { Network, ModifyFiles, Background }

internal data class PluginContributions(
    val colorSchemes: List<ColorSchemeContribution> = emptyList(),
    val extraKeys: List<ExtraKeysContribution> = emptyList(),
    val terminalActions: List<TerminalActionContribution> = emptyList(),
    val environmentActions: List<EnvironmentActionContribution> = emptyList(),
    val panels: List<PanelContribution> = emptyList(),
    val infoRows: List<InfoRowContribution> = emptyList(),
    val runtimes: List<RuntimeContribution> = emptyList(),
    val backgroundTasks: List<BackgroundTaskContribution> = emptyList(),
    val services: List<ServiceContribution> = emptyList(),
)

// Every path below is relative to the package root and stays inside it.

/** A terminal color scheme; the file holds foreground, background, cursor and the 16 ANSI colors. */
internal data class ColorSchemeContribution(val id: String, val name: LocalizedText, val file: String)

/** An extra-keys layout; the file holds rows of keys in Termux's extra-keys format. */
internal data class ExtraKeysContribution(val id: String, val name: LocalizedText, val file: String)

/** An item in the terminal's More menu: runs [script] in the current session, or opens [panel]. */
internal data class TerminalActionContribution(
    val id: String,
    val title: LocalizedText,
    val script: String?,
    /** Id of a panel contributed by the same plugin. */
    val panel: String?,
    /** How the script runs; background keeps it in the app's registry, session opens a terminal. */
    val run: PluginRunMode = PluginRunMode.Background,
)

/** A row in an environment's plugin group: runs [script] in that environment, or opens [panel]. */
internal data class EnvironmentActionContribution(
    val id: String,
    val title: LocalizedText,
    val script: String?,
    /** Id of a panel contributed by the same plugin. */
    val panel: String?,
    /** How the script run is delivered; null is the protocol default (background). */
    val run: PluginRunMode? = null,
)

/** A form or list the app draws with its own components; [script] supplies and receives the data. */
internal data class PanelContribution(
    val id: String,
    val title: LocalizedText,
    val schema: String,
    val script: String,
    /** How panel.submit runs; panel.load always answers inside its own timeout. */
    val run: PluginRunMode = PluginRunMode.Background,
)

/** One line of text on the environment details page, produced by [script]. */
internal data class InfoRowContribution(val id: String, val label: LocalizedText, val script: String)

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
