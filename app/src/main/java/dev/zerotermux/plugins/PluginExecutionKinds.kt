package dev.zerotermux.plugins

/**
 * How a plugin's code runs, as the install and details pages must describe it: scripts and
 * programs run in the environment with the environment's file access, while an intercept
 * with `"engine": "js"` runs in the app's isolated engine process and can only transform the
 * terminal text passing through. The pages word their warnings from these two answers.
 */

/** Whether any intercept is handled by the app's JavaScript engine. */
internal val PluginManifest.usesJsEngine: Boolean
    get() = intercepts.any { it.engine == InterceptEngine.Js }

/**
 * Whether the plugin has a script or program that runs inside an environment. Intercept
 * scripts with an engine are not counted: they never leave the engine process.
 */
internal val PluginManifest.runsEnvironmentCode: Boolean
    get() = hasScriptContributions ||
        contributions.program != null ||
        contributions.settingsEntries.any { it.script != null || it.program } ||
        intercepts.any { it.engine == null && it.script != null }

/** True when the only code the plugin runs is its JavaScript intercepts. */
internal val PluginManifest.runsOnlyJs: Boolean
    get() = usesJsEngine && !runsEnvironmentCode
