package dev.zerotermux.plugins.region

/** What tripped a region's breaker: the failure that was the last of the run. */
internal enum class SuspensionCause(val wireName: String) {
    Timeout("timeout"),
    Failure("failure"),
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
