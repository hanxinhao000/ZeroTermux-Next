package dev.zerotermux.plugins

import dev.zerotermux.plugins.region.RegionBehavior
import dev.zerotermux.plugins.region.RegionDeclaration
import dev.zerotermux.plugins.region.RegionId
import dev.zerotermux.plugins.region.RegionOrder
import dev.zerotermux.plugins.region.RegionSource

// Model types only schema 3 manifests fill in. They live apart from PluginManifest.kt so the
// schema 2 model stays as published; the schema 2 parser never produces any of them.

/**
 * Capabilities that exist only in schema 3. They are kept out of [PluginCapability] and
 * `HostCapability`, whose value lists are frozen with schema 2.
 */
internal enum class Schema3Capability(val wireName: String) {
    ReadEnvironments("read-environments"),
    ReadSessions("read-sessions"),
    Storage("storage"),
    Secrets("secrets"),
    PluginCalls("plugin-calls"),
    ;

    companion object {
        fun parse(value: String): Schema3Capability? = entries.firstOrNull { it.wireName == value }
    }
}

/** Which side of a call a one-shot intercept script is run for. */
internal enum class InterceptPhase(val wireName: String) {
    Before("before"),
    After("after"),
    ;

    companion object {
        fun parse(value: String): InterceptPhase? = entries.firstOrNull { it.wireName == value }
    }
}

/** What runs an `intercepts` entry's script inside the app instead of a process in the environment. */
internal enum class InterceptEngine(val wireName: String) {
    /** The app's JavaScript engine, in an isolated process; only for the terminal's streams. */
    Js("js"),
    ;

    companion object {
        fun parse(value: String): InterceptEngine? = entries.firstOrNull { it.wireName == value }
    }
}

/**
 * One `intercepts` entry: the most the plugin may do in [region]. A [script] makes it a static
 * registration handled by one-shot runs of that script in [phases], or, with an [engine], by
 * the app's engine running it for every chunk; without one a running program takes part, or
 * the app reads static data.
 */
internal data class InterceptDeclaration(
    val region: RegionId,
    val may: Set<RegionBehavior>,
    val order: RegionOrder,
    val experimental: Boolean,
    val script: String? = null,
    val phases: List<InterceptPhase> = emptyList(),
    val engine: InterceptEngine? = null,
) {
    /** The declaration the region registry checks and registers against. */
    fun toRegionDeclaration(): RegionDeclaration =
        RegionDeclaration(region, may, order, RegionSource.Schema3, experimental)
}

/** The plugin's one resident process (`contributes.program`) and when it starts on its own. */
internal data class ProgramContribution(
    val script: String,
    /** `environment.started` or `region:<id>`, as written. */
    val activation: List<String> = emptyList(),
)

/** How a settings row behaves. */
internal enum class SettingsEntryKind(val wireName: String) {
    Page("page"),
    Toggle("toggle"),
    Action("action"),
    ;

    companion object {
        fun parse(value: String): SettingsEntryKind? = entries.firstOrNull { it.wireName == value }
    }
}

/** A row the plugin adds to the last group of the settings page. */
internal data class SettingsEntryContribution(
    val id: String,
    val title: LocalizedText,
    val kind: SettingsEntryKind,
    /** Page or panel id, for [SettingsEntryKind.Page]. */
    val page: String? = null,
    val script: String? = null,
    val program: Boolean = false,
    val run: PluginRunMode? = null,
)

/** A terminal layout the person can pick; [file] is a `terminal-layout@1` document in the package. */
internal data class TerminalLayoutContribution(
    val id: String,
    val name: LocalizedText,
    val file: String,
)

/** What a terminal gesture, key, toolbar item or decoration may do: only the app's fixed actions. */
internal sealed interface TerminalAction {
    data class SendText(val text: String) : TerminalAction
    data class RunAction(val target: String) : TerminalAction
    data class OpenPage(val target: String) : TerminalAction
    data class HostCommand(val command: String) : TerminalAction
}

/** One gesture rebinding; a null [action] removes the default. */
internal data class TerminalGestureBinding(val gesture: String, val action: TerminalAction?)

internal data class TerminalGesturesContribution(
    val bindings: List<TerminalGestureBinding> = emptyList(),
    val wordCharacters: String? = null,
)

internal data class TerminalKeyBinding(val key: String, val action: TerminalAction?)

internal data class TerminalKeyboardContribution(
    val showOnOpen: Boolean? = null,
    val suggestions: Boolean? = null,
    val keys: List<TerminalKeyBinding> = emptyList(),
)

internal data class TerminalToolbarMove(val id: String, val after: String?)

internal data class TerminalToolbarAdd(
    val id: String,
    val label: LocalizedText,
    val icon: PluginIcon?,
    val action: TerminalAction,
    val after: String?,
)

internal data class TerminalToolbarContribution(
    val remove: List<String> = emptyList(),
    val move: List<TerminalToolbarMove> = emptyList(),
    val add: List<TerminalToolbarAdd> = emptyList(),
)

internal data class TerminalDecorationRule(
    val id: String,
    val match: String,
    val pattern: String?,
    val style: String,
    val action: TerminalAction?,
)

/**
 * Which component and event set a plugin's page files are checked against. One validator
 * serves both; the schema 2 set is frozen, and the schema 3 set starts equal and is the only
 * one new components may be added to.
 */
internal enum class PageRules {
    Schema2,
    Schema3,
    ;

    companion object {
        fun forSchema(schema: Int): PageRules = if (schema >= 3) Schema3 else Schema2
    }
}

/** The first app versionCode that reads schema 3 manifests; schema 3 plugins must ask for at least it. */
internal const val SCHEMA3_MIN_APP_VERSION = 6
