package dev.zerotermux.plugins.data

import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.plugins.ExportedOperation
import dev.zerotermux.plugins.InstalledPlugin
import dev.zerotermux.plugins.deps.PluginCallDenyReason
import dev.zerotermux.plugins.host.HostCallException

/**
 * Why a plugin-to-plugin call did not return a value. A subclass of [HostCallException] so
 * the protocol 2 channel reports the message as it always did; the protocol 3 host API
 * reads the subclass to pick its error code.
 */
internal sealed class ExportCallException(message: String) : HostCallException(message) {
    /** The dependency rules refuse the call. */
    class Denied(val denial: PluginCallDenyReason, message: String) : ExportCallException(message)

    /** The target plugin is installed but disabled. */
    class Disabled(message: String) : ExportCallException(message)

    /** The target ran and failed, or could not run; [timedOut] marks the 60 second limit. */
    class Failed(message: String, val timedOut: Boolean = false) : ExportCallException(message)
}

/** Serves exports a plugin's resident program handles (`program: true`); wired by the program host. */
internal fun interface ProgramExports {
    suspend fun call(
        caller: InstalledPlugin,
        callee: InstalledPlugin,
        environment: LinuxEnvironment,
        operation: ExportedOperation,
        args: Map<String, Any?>,
    ): Any?
}
