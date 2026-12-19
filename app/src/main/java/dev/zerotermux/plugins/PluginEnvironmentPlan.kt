package dev.zerotermux.plugins

import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.RuntimeProfile

/** One setting as it is now and as a plugin's response would leave it. */
internal data class PluginChange<T>(val before: T, val after: T)

/** The login shell now (null when it cannot be read) and the one asked for. */
internal data class PluginShellChange(val before: String?, val after: String)

/**
 * What an `environment` response would do to one environment, checked against the app's
 * current state and ready to show: the person confirms exactly these lines before anything
 * is written. A part the response asks for but that already holds is left out.
 */
internal data class PluginEnvironmentPlan(
    val environment: LinuxEnvironment,
    /** Custom names; a null side is the default name, which the response's blank name restores. */
    val name: PluginChange<String?>? = null,
    val profile: PluginChange<RuntimeProfile>? = null,
    /** Whether [profile]'s new side does not exist yet and is saved before the switch. */
    val createsProfile: Boolean = false,
    /** How many settings the response gave the new configuration. */
    val newProfileSettings: Int = 0,
    val loginShell: PluginShellChange? = null,
) {
    val isEmpty: Boolean get() = name == null && profile == null && loginShell == null
}

internal sealed interface PluginEnvironmentPlanResult {
    data class Ready(val plan: PluginEnvironmentPlan) : PluginEnvironmentPlanResult

    /** The response is invalid as a whole: [reason] goes to the log, the person sees a failure. */
    data class Invalid(val reason: String) : PluginEnvironmentPlanResult
}
