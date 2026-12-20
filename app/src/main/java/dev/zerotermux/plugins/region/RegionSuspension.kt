package dev.zerotermux.plugins.region

import dev.zerotermux.plugins.runs.HookSkipReason

/**
 * What held a plugin back in a region: the kind most of the breaker's failures were (an error
 * the plugin reported, a timeout, or its process ending), or the person's own pause from the behavior overview (protocol 3, section 5.10).
 */
internal enum class SuspensionCause(val wireName: String) {
    Timeout("timeout"),
    Failure("failure"),
    Crash("crash"),
    Person("person"),
    ;

    companion object {
        fun parse(wireName: String): SuspensionCause? = entries.firstOrNull { it.wireName == wireName }
    }
}

/**
 * One plugin's registrations in one region held back by the breaker (protocol 3, section
 * 5.10). The plugin's other regions and contributions are not affected. [since] is epoch
 * milliseconds, for the plugin's detail page to say when and why.
 */
internal data class RegionSuspension(
    val pluginId: String,
    val region: RegionId,
    val cause: SuspensionCause,
    val since: Long,
)

/** The skip reason a call's trace gives for a link this suspension holds back. */
internal val RegionSuspension.skipReason: HookSkipReason
    get() = if (cause == SuspensionCause.Person) {
        HookSkipReason.PersonPaused
    } else {
        HookSkipReason.Suspended
    }
